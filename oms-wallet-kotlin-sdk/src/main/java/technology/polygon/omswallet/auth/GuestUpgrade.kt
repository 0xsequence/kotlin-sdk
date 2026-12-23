package technology.polygon.omswallet.auth

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import technology.polygon.omswallet.OMSWalletAttestationException
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletGuestSessionAuth
import technology.polygon.omswallet.OMSWalletOperation
import technology.polygon.omswallet.OMSWalletResponseException
import technology.polygon.omswallet.OMSWalletSessionAuth
import technology.polygon.omswallet.OMSWalletSessionException
import technology.polygon.omswallet.OMSWalletStorageException
import technology.polygon.omswallet.internal.generated.waas.ErrorKind
import technology.polygon.omswallet.internal.generated.waas.Identity
import technology.polygon.omswallet.internal.generated.waas.IdentityType
import technology.polygon.omswallet.internal.generated.waas.LinkAccountRequest
import technology.polygon.omswallet.internal.generated.waas.LinkAndSwitchAccountRequest
import technology.polygon.omswallet.internal.generated.waas.ListAccountsRequest
import technology.polygon.omswallet.internal.generated.waas.UseWalletRequest
import technology.polygon.omswallet.internal.generated.waas.WaasClient
import technology.polygon.omswallet.internal.generated.waas.WebRpcError
import technology.polygon.omswallet.models.LinkedAccount
import technology.polygon.omswallet.models.WalletType
import technology.polygon.omswallet.session.CREDENTIAL_ENDED
import technology.polygon.omswallet.session.Grant
import technology.polygon.omswallet.session.KeySlot
import technology.polygon.omswallet.session.Login
import technology.polygon.omswallet.session.SessionChange
import technology.polygon.omswallet.session.SessionChangedException
import technology.polygon.omswallet.session.SessionOwner
import technology.polygon.omswallet.session.SessionState
import technology.polygon.omswallet.session.endIfCurrent
import technology.polygon.omswallet.session.expireSessionLocked
import technology.polygon.omswallet.session.markCredentialReadLocked
import technology.polygon.omswallet.session.scheduleSessionExpiryLocked
import technology.polygon.omswallet.session.walletId
import technology.polygon.omswallet.toOMSWalletException
import technology.polygon.omswallet.utils.OMSWalletIsoTimestamps
import technology.polygon.omswallet.waas.SignedRequestNotSentException
import technology.polygon.omswallet.waas.WalletAuthCompletion
import technology.polygon.omswallet.waas.deviceCommitRequest
import technology.polygon.omswallet.waas.toModel
import technology.polygon.omswallet.waas.toWalletAuthCompletion
import technology.polygon.omswallet.waas.toWalletCredential
import technology.polygon.omswallet.wallet.GuestAccountRecord
import technology.polygon.omswallet.wallet.WalletClient
import technology.polygon.omswallet.wallet.WalletClient.Companion.DEFAULT_SESSION_LIFETIME_SECONDS
import technology.polygon.omswallet.wallet.listWalletsPage
import technology.polygon.omswallet.wallet.pages
import technology.polygon.omswallet.wallet.requestUseWallet
import technology.polygon.omswallet.wallet.walletsFromAuthResponse
import technology.polygon.omswallet.internal.generated.waas.Page as WaasPage

internal suspend fun listAccountsPage(
    client: WaasClient,
    walletId: String,
    cursor: String?,
): Pair<List<LinkedAccount>, String?> {
    val response = client.listAccounts(ListAccountsRequest(walletId = walletId, page = cursor?.let { WaasPage(cursor = it) }))
    return response.accounts.map { it.toModel() } to response.page?.cursor?.takeIf { it.isNotBlank() }
}

/** The sign-in of [caller], with its credential read by an attested GetCredential. */
private suspend fun WalletClient.signInOfCaller(
    caller: LinkedAccount,
    owner: SessionOwner,
): WalletAuthCompletion =
    WalletAuthCompletion(
        wallets = emptyList(),
        nextWalletsCursor = null,
        claimableWallets = emptyList(),
        email = caller.email,
        identity =
            Identity(
                type = IdentityType.fromWireValue(caller.identity.type),
                iss = caller.identity.issuer,
                sub = caller.identity.subject,
            ),
        credential =
            waas
                .attested(owner)
                .getCredential()
                .credential
                .toWalletCredential(),
    )

internal fun WalletClient.loadGuestRecord(operation: OMSWalletOperation): GuestAccountRecord? {
    val record =
        try {
            guestAccountStore?.load()
        } catch (throwable: Throwable) {
            throw OMSWalletStorageException(
                operation = operation,
                message = "Guest account could not be read",
                cause = throwable,
            )
        }
    return record?.takeIf {
        it.version == GuestAccountRecord.VERSION &&
            it.projectId == projectId &&
            it.walletApiUrl == environment.walletApiUrl
    }
}

internal fun WalletClient.saveGuestRecord(
    record: GuestAccountRecord?,
    walletType: WalletType,
    walletId: String,
    operation: OMSWalletOperation,
) {
    try {
        checkNotNull(guestAccountStore).save(
            GuestAccountRecord(
                version = GuestAccountRecord.VERSION,
                projectId = projectId,
                walletApiUrl = environment.walletApiUrl,
                walletIds = record?.walletIds.orEmpty() + (walletType.wireValue to walletId),
            ),
        )
    } catch (throwable: Throwable) {
        throw OMSWalletStorageException(
            operation = operation,
            message = "Guest account persistence failed",
            cause = throwable,
        )
    }
}

internal fun guestWalletUnreachable(
    operation: OMSWalletOperation,
    cause: Throwable,
) = OMSWalletSessionException(
    code = OMSWalletErrorCode.GuestWalletUnreachable,
    operation = operation,
    message =
        "The guest wallet is not reachable with this device key. If the guest was upgraded, " +
            "sign in with the linked account; deleteGuestAccount starts a new guest.",
    cause = cause,
)

internal fun WalletClient.isGuestSession(state: SessionState): Boolean =
    holder.locked {
        holder.state === state && state.login?.grant?.auth is OMSWalletGuestSessionAuth
    }

private fun WalletClient.isStillGuest(login: Login): Boolean =
    holder.locked {
        holder.state.login === login && login.grant?.auth is OMSWalletGuestSessionAuth
    }

private fun WalletClient.activeWalletIdOf(login: Login): String =
    holder.locked {
        holder.requireCurrent(login)
        checkNotNull((holder.state as? SessionState.Active)?.wallet?.id) { "No wallet selected" }
    }

/**
 * Signs the guest in again with its key and binds the active wallet to the new sign-in; a wallet
 * switched to meanwhile is bound and kept. With [linkOperation], for a link, it first binds every
 * other wallet the guest owns, as the sign-in lists them, and returns them all. A wallet WaaS
 * reports gone or no longer the guest's (7300, 7301) is left out, or fails the link as unreachable
 * when it is the active one; any other failure fails the call, so a link never leaves a guest
 * wallet behind. Runs outside the signed transport: its own requests take the credential's turns.
 * Call it holding [WalletScopeRuntime.guestKeyMutex].
 */
private suspend fun WalletClient.refreshGuestSession(
    login: Login,
    linkOperation: OMSWalletOperation? = null,
): List<String> {
    val commitment = commitVerifier(login, deviceCommitRequest())
    val signIn = completeDeviceAuth(login, commitment.verifier)
    val auth = signIn.auth
    val bound = mutableListOf<String>()
    if (linkOperation != null) {
        val activeWalletId = activeWalletIdOf(login)
        for (walletId in walletsFromAuthResponse(auth, login).map { it.id }.distinct()) {
            if (walletId == activeWalletId) continue
            try {
                requestUseWallet(walletId, login)
                bound += walletId
            } catch (throwable: WebRpcError) {
                if (throwable.errorKind !in WALLET_NOT_REACHABLE) throw throwable
            }
        }
    }
    var walletId: String
    do {
        walletId = activeWalletIdOf(login)
        try {
            requestUseWallet(walletId, login)
        } catch (throwable: WebRpcError) {
            if (linkOperation == null || throwable.errorKind !in WALLET_NOT_REACHABLE) throw throwable
            throw guestWalletUnreachable(linkOperation, throwable)
        }
    } while (walletId != activeWalletIdOf(login))
    applyRenewedCredential(
        login = login,
        signIn = signIn,
        sessionAuth = OMSWalletGuestSessionAuth,
        change = SessionChange.ExpiryUpdated,
    )
    return (bound + walletId).distinct()
}

/**
 * Stores the credential a sign-in of the guest session's own key returned; the sign-in and its
 * wallet stay. The record is saved first, so a failed save leaves the session as it was. A null
 * [change] leaves publishing to the caller.
 */
private fun WalletClient.applyRenewedCredential(
    login: Login,
    signIn: SignInCompletion,
    sessionAuth: OMSWalletSessionAuth,
    change: SessionChange?,
) {
    holder.locked {
        holder.requireCurrent(login)
        val active = holder.state as? SessionState.Active
        if (active == null || login.grant?.auth !is OMSWalletGuestSessionAuth) throw SessionChangedException()
        val renewed = Grant(signIn.auth.credential.expiresAt, sessionAuth, signIn.expiryBounds())
        try {
            holder.update(
                active.snapshot().copy(expiresAt = renewed.expiresAt, auth = renewed.auth, expiryBounds = renewed.expiryBounds),
            )
        } catch (throwable: Throwable) {
            throw OMSWalletStorageException(message = "Failed to persist wallet session", cause = throwable)
        }
        login.grant = renewed
        markCredentialReadLocked(login, readAt = signIn.sentAt)
        holder.forgetExpiry()
        scheduleSessionExpiryLocked(active)
        change?.let(holder::publish)
    }
}

/**
 * Keeps a guest session going past its credential's end by signing in again with the guest key,
 * in the background and once for everyone who needs it. Returns false when [state] is not a
 * guest session its key can continue, so it ends as usual.
 */
internal fun WalletClient.startGuestReauthLocked(state: SessionState): Boolean {
    val login = (state as? SessionState.Active)?.login ?: return false
    if (login.grant?.auth !is OMSWalletGuestSessionAuth || login.slot != KeySlot.Guest) return false
    // A key that is gone would sign in as a new guest, who cannot reach this wallet.
    if (runCatching { holder.key(login.slot).existingCredentialId() }.getOrNull() != login.keyId) return false
    if (holder.state !== state) return false
    if (login.guestReauth != null) return true
    val reauth = CompletableDeferred<Boolean>()
    login.guestReauth = reauth
    try {
        runtime.credentialRefreshLauncher.launch {
            var continued = false
            try {
                runtime.guestKeyMutex.withLock {
                    val signedIn =
                        try {
                            signGuestInAgain(login)
                            true
                        } catch (_: Throwable) {
                            false
                        }
                    holder.locked {
                        // An upgrade that could not bind its wallet still leaves the account's session.
                        continued = holder.state.login === login && (signedIn || !isStillGuest(login))
                        if (login.guestReauth === reauth) login.guestReauth = null
                        if (!continued) endSessionAfterGuestReauthLocked(login)
                    }
                }
            } finally {
                reauth.complete(continued)
            }
        }
    } catch (_: Throwable) {
        login.guestReauth = null
        reauth.complete(false)
        return false
    }
    return true
}

/**
 * Signs the guest in again, unless an upgrade made the session the account's. An upgrade whose
 * answer was lost is settled first: a guest sign-in would take the key back from the account.
 * Call it holding [WalletScopeRuntime.guestKeyMutex].
 */
private suspend fun WalletClient.signGuestInAgain(login: Login) {
    login.unsettledUpgrade?.let {
        try {
            settleGuestUpgrade(login, it, OMSWalletOperation.WalletUseWallet)
        } catch (throwable: WebRpcError) {
            // An upgraded key would have a fresh credential, so an ended one is still the guest's.
            if (throwable.errorKind !in CREDENTIAL_ENDED) throw throwable
            login.unsettledUpgrade = null
        }
    }
    if (isStillGuest(login)) refreshGuestSession(login)
}

/** Ends the session of [login] as expired, unless it is no longer the guest's. */
private fun WalletClient.endSessionAfterGuestReauthLocked(login: Login) {
    if (!isStillGuest(login)) return
    val state = holder.state
    if (!expireSessionLocked(state, reauthenticateGuest = false)) endIfCurrent(state)
}

/** Waits for a guest re-auth in flight; true when the session of [state] continues. */
internal suspend fun WalletClient.guestSessionContinues(state: SessionState): Boolean {
    val reauth = holder.locked { state.login?.guestReauth }
    if (reauth != null) return reauth.await()
    // It may have finished already; a re-auth that failed ended the session.
    return holder.locked {
        holder.state === state && state.snapshot() != null
    }
}

/**
 * The wallets a link adds the account to: the active wallet, or for a guest every wallet the
 * guest owns, after signing in again so the link passes WaaS's recent-sign-in (step-up) check.
 * An upgrade whose outcome is unknown is checked first: a guest sign-in would take the key back.
 */
internal suspend fun WalletClient.linkWalletIds(
    activeSession: SessionState.Active,
    operation: OMSWalletOperation,
): List<String> {
    val login = activeSession.login
    holder.locked { holder.requireCurrent(activeSession) }
    if (!isStillGuest(login)) return listOf(activeSession.walletId)
    return runtime.guestKeyMutex.withLock {
        login.unsettledUpgrade?.let { settleGuestUpgrade(login, it, operation) }
        if (isStillGuest(login)) refreshGuestSession(login, operation) else listOf(activeSession.walletId)
    }
}

/**
 * Links the verified account to [walletIds], the active wallet among them. A guest's session
 * switches to that account, which replaces the guest on every wallet it owns now; the guest key
 * keeps signing the session.
 */
internal suspend fun WalletClient.linkAccount(
    walletIds: List<String>,
    proof: Proof,
    authOf: (WalletAuthCompletion) -> OMSWalletSessionAuth,
    activeSession: SessionState.Active,
    operation: OMSWalletOperation,
) {
    val login = activeSession.login
    holder.locked { holder.requireCurrent(activeSession) }
    if (isStillGuest(login)) {
        val upgraded =
            runtime.guestKeyMutex.withLock {
                val unsettled = login.unsettledUpgrade
                if (unsettled != null && settleGuestUpgrade(login, unsettled, operation)) {
                    return@withLock unsettled.verifier == proof.verifier
                }
                if (!isStillGuest(login)) return@withLock false
                upgradeGuest(login, proof, authOf, operation)
                true
            }
        if (upgraded) return
    }
    if (activeSession.walletId !in walletIds) {
        throw OMSWalletSessionException(operation = operation, message = "The active session changed since the link started")
    }
    waas.attested(login).linkAccount(
        LinkAccountRequest(
            walletIds = walletIds,
            identityType = proof.identityType,
            authMode = proof.authMode,
            verifier = proof.verifier,
            answer = proof.answer,
        ),
    )
}

/**
 * Moves the guest's wallets, session and key to the verified account. Call it holding
 * [WalletScopeRuntime.guestKeyMutex].
 */
private suspend fun WalletClient.upgradeGuest(
    login: Login,
    proof: Proof,
    authOf: (WalletAuthCompletion) -> OMSWalletSessionAuth,
    operation: OMSWalletOperation,
) {
    val lifetimeSeconds = DEFAULT_SESSION_LIFETIME_SECONDS.toUInt()

    suspend fun linkAndSwitch(ids: List<String>) {
        val sentAt = runtime.now()
        val unsettled = UnsettledGuestUpgrade(proof.identityType, proof.verifier, sentAt, lifetimeSeconds, authOf)
        // Marked before it is sent: only a refusal or a stored account session settles it.
        login.unsettledUpgrade = unsettled
        val auth =
            try {
                waas
                    .attested(login)
                    .linkAndSwitchAccount(
                        LinkAndSwitchAccountRequest(
                            walletIds = ids,
                            identityType = proof.identityType,
                            authMode = proof.authMode,
                            verifier = proof.verifier,
                            answer = proof.answer,
                            lifetime = lifetimeSeconds,
                        ),
                    ).toWalletAuthCompletion()
            } catch (throwable: CancellationException) {
                throw throwable
            } catch (throwable: Throwable) {
                if (!isUpgradeOutcomeUnknown(throwable)) {
                    login.unsettledUpgrade = null
                    throw throwable
                }
                // An answer that failed attestation fails the call; the next attempt asks WaaS again.
                if (throwable.toOMSWalletException(operation) is OMSWalletAttestationException) throw throwable
                val finished =
                    try {
                        settleGuestUpgrade(login, unsettled, operation)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Throwable) {
                        false
                    }
                if (finished) return
                throw throwable
            }
        finishGuestUpgrade(login, SignInCompletion(auth, sentAt, lifetimeSeconds), authOf(auth), false, operation)
    }
    // Listed again: a wallet created or imported since the link started moves too.
    val walletIds = pages { listWalletsPage(it, login) }.toList().flatten().map { it.id }
    try {
        linkAndSwitch(walletIds)
    } catch (throwable: CancellationException) {
        throw throwable
    } catch (throwable: Throwable) {
        // A guest sign-in after the upgrade would take the key back from the account.
        if (!isStillGuest(login)) throw throwable
        // A guest sign-in since the link started leaves its wallets unbound (`Unauthorized`).
        val needsSignIn =
            (throwable as? WebRpcError)?.errorKind == ErrorKind.UNAUTHORIZED ||
                throwable.toOMSWalletException(operation).code == OMSWalletErrorCode.StepUpRequired
        if (!needsSignIn) throw throwable
        linkAndSwitch(refreshGuestSession(login, operation))
    }
}

/**
 * Whether WaaS may have committed the upgrade that failed with [throwable]: no answer, a 5xx, an
 * answer not proven to be WaaS's, or a commitment an earlier attempt already used.
 */
private fun isUpgradeOutcomeUnknown(throwable: Throwable): Boolean {
    if (throwable.hasInChain<SignedRequestNotSentException>() || throwable is SessionChangedException) return false
    if (throwable !is WebRpcError) return true
    return throwable.errorKind == ErrorKind.COMMITMENT_CONSUMED || throwable.code < 0 || throwable.status >= 500
}

/**
 * Asks WaaS whose key signs this session, after an upgrade whose answer was lost, and finishes the
 * upgrade if it is the account's. Returns whether it is. The requests are attested like the upgrade
 * itself: believing a false answer would end with the guest key deleted.
 */
private suspend fun WalletClient.settleGuestUpgrade(
    login: Login,
    unsettled: UnsettledGuestUpgrade,
    operation: OMSWalletOperation,
): Boolean {
    val walletId = activeWalletIdOf(login)
    waas
        .attested(login)
        .useWallet(UseWalletRequest(walletId = walletId))
        .wallet
        .toModel()
    val caller =
        pages { listAccountsPage(waas.attested(login), walletId, it) }
            .mapNotNull { page -> page.firstOrNull { it.isCaller } }
            .firstOrNull()
    if (caller?.identity?.type == IdentityType.Device.wireValue) {
        login.unsettledUpgrade = null
        return false
    }
    if (caller == null || caller.identity.type != unsettled.identityType.wireValue) {
        throw OMSWalletResponseException(message = "ListAccounts response does not name the linked account")
    }
    val account = caller
    val auth = signInOfCaller(account, login)
    if (OMSWalletIsoTimestamps.parseEpochMillis(auth.credential.expiresAt) == null) {
        throw OMSWalletResponseException(message = "Credential expiry response is invalid")
    }
    finishGuestUpgrade(
        login = login,
        signIn = SignInCompletion(auth, unsettled.sentAt, unsettled.lifetimeSeconds),
        sessionAuth = unsettled.authOf(auth),
        walletBound = walletId == activeWalletIdOf(login),
        operation = operation,
    )
    return true
}

/**
 * Makes the session the account's: stores it, binds the wallet, then publishes the sign-in. WaaS
 * has switched the key, so a wallet that cannot be bound leaves the session the account's.
 */
private suspend fun WalletClient.finishGuestUpgrade(
    login: Login,
    signIn: SignInCompletion,
    sessionAuth: OMSWalletSessionAuth,
    walletBound: Boolean,
    operation: OMSWalletOperation,
) {
    holder.locked {
        holder.requireCurrent(login)
        // Stored before the wallet is bound, so a process killed now does not restore a guest.
        applyRenewedCredential(login, signIn, sessionAuth, change = null)
        login.unsettledUpgrade = null
        login.emailLink = null
        try {
            guestAccountStore?.clear()
        } catch (_: Throwable) {
            // The upgrade stands; a stale guest record only points at wallets the key no longer reaches.
        }
    }
    try {
        // The switch leaves the session's wallet bindings dormant.
        if (!walletBound) bindWalletAfterUpgrade(login, operation)
    } finally {
        holder.locked {
            if (holder.state.login === login) holder.publish(SessionChange.SignedIn)
        }
    }
}

private suspend fun WalletClient.bindWalletAfterUpgrade(
    login: Login,
    operation: OMSWalletOperation,
) {
    var resends = 0
    while (true) {
        val walletId = activeWalletIdOf(login)
        try {
            requestUseWallet(walletId, login)
            if (walletId == activeWalletIdOf(login)) return
        } catch (throwable: CancellationException) {
            throw throwable
        } catch (throwable: Throwable) {
            val backoffMillis = UPGRADE_BIND_BACKOFF_MILLIS.getOrNull(resends++)
            if (backoffMillis == null || throwable.toOMSWalletException(operation).retryable != true) throw throwable
            delay(backoffMillis)
        }
    }
}

/** A guest upgrade as it was sent, for finishing it when its answer is lost. */
internal class UnsettledGuestUpgrade(
    val identityType: IdentityType,
    val verifier: String,
    val sentAt: Long,
    val lifetimeSeconds: UInt,
    val authOf: (WalletAuthCompletion) -> OMSWalletSessionAuth,
)

private inline fun <reified T : Throwable> Throwable.hasInChain(): Boolean = generateSequence(this) { it.cause }.any { it is T }

/** WaaS's answers to UseWallet for a wallet that is gone or in another scope (7300) or not the caller's (7301). */
internal val WALLET_NOT_REACHABLE = setOf(ErrorKind.WALLET_NOT_FOUND, ErrorKind.ACCOUNT_NOT_FOUND)

/** Waits before each resend of the `UseWallet` that ends a guest upgrade. */
private val UPGRADE_BIND_BACKOFF_MILLIS = listOf(500L, 1_500L)
