package technology.polygon.omswallet.auth

import technology.polygon.omswallet.OMSWalletOperation
import technology.polygon.omswallet.OMSWalletResponseException
import technology.polygon.omswallet.OMSWalletSessionAuth
import technology.polygon.omswallet.internal.generated.waas.AuthMode
import technology.polygon.omswallet.internal.generated.waas.CommitVerifierRequest
import technology.polygon.omswallet.internal.generated.waas.CompleteAuthRequest
import technology.polygon.omswallet.internal.generated.waas.IdentityType
import technology.polygon.omswallet.models.WalletType
import technology.polygon.omswallet.session.Commitment
import technology.polygon.omswallet.session.Grant
import technology.polygon.omswallet.session.KeySlot
import technology.polygon.omswallet.session.Login
import technology.polygon.omswallet.session.OMSWalletSessionExpiryBounds
import technology.polygon.omswallet.session.SessionChangedException
import technology.polygon.omswallet.session.SessionOwner
import technology.polygon.omswallet.session.SessionState
import technology.polygon.omswallet.session.endIfCurrent
import technology.polygon.omswallet.session.endSessionLocked
import technology.polygon.omswallet.session.markCredentialReadLocked
import technology.polygon.omswallet.session.offCallerThread
import technology.polygon.omswallet.session.scheduleSessionExpiryLocked
import technology.polygon.omswallet.session.walletId
import technology.polygon.omswallet.utils.OMSWalletIsoTimestamps
import technology.polygon.omswallet.waas.VerifierCommitment
import technology.polygon.omswallet.waas.WalletAuthCompletion
import technology.polygon.omswallet.waas.toVerifierCommitment
import technology.polygon.omswallet.waas.toWalletAuthCompletion
import technology.polygon.omswallet.wallet.CompleteAuthResult
import technology.polygon.omswallet.wallet.PendingOidcRedirectAuth
import technology.polygon.omswallet.wallet.PendingWalletSelection
import technology.polygon.omswallet.wallet.WalletAuthChallenge
import technology.polygon.omswallet.wallet.WalletClient
import technology.polygon.omswallet.wallet.WalletClient.Companion.DEFAULT_SESSION_LIFETIME_SECONDS
import technology.polygon.omswallet.wallet.WalletClient.Companion.MAX_SESSION_LIFETIME_SECONDS
import technology.polygon.omswallet.wallet.WalletSelectionBehavior
import technology.polygon.omswallet.wallet.activateForSelection
import technology.polygon.omswallet.wallet.activateForSession
import technology.polygon.omswallet.wallet.requestClaimWallet
import technology.polygon.omswallet.wallet.requestCreateWallet
import technology.polygon.omswallet.wallet.requestUseWallet
import technology.polygon.omswallet.wallet.walletsFromAuthResponse

/** Ends the current sign-in and starts one signed by the key of [slot]. */
internal suspend fun WalletClient.beginSignIn(
    slot: KeySlot,
    operation: OMSWalletOperation? = null,
    signOuts: Int = holder.locked { holder.signOuts },
): SessionState.SigningIn =
    offCallerThread {
        holder.locked {
            if (holder.signOuts != signOuts) throw SessionChangedException()
            runtime.initialized = true
            endSessionLocked(operation)
            holder.install(SessionState.SigningIn(Login(slot)))
        }
    }

/** Ends a sign-in that failed, unless it has since been replaced or has a wallet. */
internal suspend fun WalletClient.endFailedSignIn(login: Login) {
    offCallerThread {
        holder.locked {
            if (holder.state.login === login && holder.state !is SessionState.Active) endIfCurrent(holder.state)
        }
    }
}

internal suspend inline fun <T> WalletClient.endingSignInOnFailure(
    login: Login,
    block: () -> T,
): T =
    try {
        block()
    } catch (throwable: Throwable) {
        endFailedSignIn(login)
        throw throwable
    }

/** Records that the CommitVerifier of [signingIn] was answered; the key that signed it is its key. */
internal fun WalletClient.commitSignInLocked(
    signingIn: SessionState.SigningIn,
    challenge: String,
    verifier: String,
) {
    holder.requireCurrent(signingIn)
    val login = signingIn.login
    val key = holder.key(login.slot)
    login.keyId = checkNotNull(key.existingCredentialId())
    login.keyType = key.signingAlgorithm
    signingIn.commitment = Commitment(challenge = challenge, verifier = verifier)
}

/** Records that WaaS verified [signingIn]: it is signed in, with no wallet yet. */
internal fun WalletClient.verifySignIn(
    signingIn: SessionState.SigningIn,
    signIn: SignInCompletion,
    sessionAuth: OMSWalletSessionAuth,
    walletType: WalletType,
): SessionState.Choosing =
    holder.locked {
        holder.requireCurrent(signingIn)
        val login = signingIn.login
        login.grant = Grant(signIn.auth.credential.expiresAt, sessionAuth, signIn.expiryBounds())
        val choosing = holder.install(SessionState.Choosing(login, walletType))
        markCredentialReadLocked(login, readAt = signIn.sentAt)
        scheduleSessionExpiryLocked(choosing)
        choosing
    }

internal suspend fun WalletClient.commitVerifier(
    owner: SessionOwner,
    request: CommitVerifierRequest,
): VerifierCommitment =
    waas
        .attested(owner, allowCredentialCreation = true)
        .commitVerifier(request)
        .toVerifierCommitment()

/** Sends CompleteAuth; the session's lifetime counts from the send time the result keeps. */
internal suspend fun WalletClient.completeAuth(
    owner: SessionOwner,
    proof: Proof,
    lifetimeSeconds: UInt,
): SignInCompletion {
    val sentAt = runtime.now()
    val request =
        CompleteAuthRequest(
            identityType = proof.identityType,
            authMode = proof.authMode,
            verifier = proof.verifier,
            answer = proof.answer,
            lifetime = lifetimeSeconds,
        )
    val auth = waas.attested(owner).completeAuth(request).toWalletAuthCompletion()
    return SignInCompletion(auth, sentAt, lifetimeSeconds)
}

/** A guest's identity is its signing key, so there is nothing to prove beyond the signature. */
internal suspend fun WalletClient.completeDeviceAuth(
    owner: SessionOwner,
    verifier: String,
): SignInCompletion {
    val proof = Proof(IdentityType.Device, AuthMode.Device, verifier, "")
    val signIn = completeAuth(owner, proof, DEFAULT_SESSION_LIFETIME_SECONDS.toUInt())
    if (signIn.auth.identity.type != IdentityType.Device) {
        throw OMSWalletResponseException(message = "Guest sign-in returned a non-device identity")
    }
    return signIn
}

internal suspend fun WalletClient.completeWalletAuth(
    signIn: SignInCompletion,
    walletType: WalletType,
    walletSelection: WalletSelectionBehavior,
    sessionAuth: OMSWalletSessionAuth,
    signingIn: SessionState.SigningIn,
): CompleteAuthResult {
    val completeAuth = signIn.auth
    val choosing = verifySignIn(signingIn, signIn, sessionAuth, walletType)
    return try {
        val wallets = walletsFromAuthResponse(completeAuth, choosing)
        holder.locked { holder.requireCurrent(choosing) }
        if (walletSelection == WalletSelectionBehavior.Manual) {
            CompleteAuthResult.WalletSelection(
                pendingSelection =
                    PendingWalletSelection(
                        walletType = walletType,
                        wallets = wallets.filter { it.type == walletType },
                        claimableWallets = completeAuth.claimableWallets.filter { it.type == walletType },
                        credential = completeAuth.credential,
                        selectWalletAction = { walletId ->
                            activateForSelection(choosing) { requestUseWallet(walletId, choosing) }
                        },
                        createAndSelectWalletAction = { reference ->
                            activateForSelection(choosing) { requestCreateWallet(walletType, reference, choosing) }
                        },
                        claimAndSelectWalletAction = { walletId ->
                            activateForSelection(choosing) { requestClaimWallet(walletId, choosing) }
                        },
                    ),
            )
        } else {
            // Owned wallet first, then a claimable (preallocated) one, then a new wallet.
            val ownedWallet = wallets.firstOrNull { it.type == walletType }
            val claimableWallet =
                if (ownedWallet == null) completeAuth.claimableWallets.firstOrNull { it.type == walletType } else null
            val selected =
                activateForSession(choosing) {
                    when {
                        ownedWallet != null -> requestUseWallet(ownedWallet.id, choosing)
                        claimableWallet != null -> requestClaimWallet(claimableWallet.id, choosing)
                        else -> requestCreateWallet(walletType, null, choosing)
                    }
                }
            CompleteAuthResult.WalletSelected(
                wallet = selected.wallet,
                wallets = if (ownedWallet == null) wallets + selected.wallet else wallets,
                credential = completeAuth.credential,
                claimableWallets = completeAuth.claimableWallets.filter { it.id != claimableWallet?.id },
            )
        }
    } catch (throwable: Throwable) {
        endFailedSignIn(choosing.login)
        throw throwable
    }
}

internal fun requireWaasSessionLifetimeSeconds(sessionLifetimeSeconds: Long): UInt {
    require(sessionLifetimeSeconds in 1L..MAX_SESSION_LIFETIME_SECONDS) {
        "sessionLifetimeSeconds must be an integer between 1 and $MAX_SESSION_LIFETIME_SECONDS"
    }
    return sessionLifetimeSeconds.toUInt()
}

/** The answer to a commitment, for CompleteAuth, LinkAccount or LinkAndSwitchAccount. */
internal class Proof(
    val identityType: IdentityType,
    val authMode: AuthMode,
    val verifier: String,
    val answer: String,
)

internal fun redirectProof(
    pending: PendingOidcRedirectAuth,
    code: String,
) = Proof(
    RedirectWaasTypes.identityType(pending.identityType),
    RedirectWaasTypes.authMode(pending.authMode),
    pending.verifier,
    code,
)

internal fun idTokenProof(
    verifier: String,
    idToken: String,
) = Proof(IdentityType.OIDC, AuthMode.IDToken, verifier, idToken)

/** Email sign-in and email link alike: WaaS checks sha256(challenge + code). */
internal fun emailProof(
    verifier: String,
    challenge: String,
    code: String,
) = Proof(IdentityType.Email, AuthMode.OTP, verifier, WalletAuthChallenge.hashAnswer(challenge = challenge, code = code))

/** A CompleteAuth response with its request's send time and requested lifetime in seconds. */
internal class SignInCompletion(
    val auth: WalletAuthCompletion,
    val sentAt: Long,
    val lifetimeSeconds: UInt,
) {
    /**
     * WaaS sets a new credential's expiry to `min(sign-in + idle window, sign-in + lifetime)`, so the
     * lifetime cap is the later of the lifetime from the send time and the expiry itself. Null when
     * the expiry does not parse or is not after the send time.
     */
    fun expiryBounds(): OMSWalletSessionExpiryBounds? {
        val expiresAt = OMSWalletIsoTimestamps.parseEpochMillis(auth.credential.expiresAt) ?: return null
        if (expiresAt <= sentAt) return null
        return OMSWalletSessionExpiryBounds(
            ceilingEpochMillis = maxOf(sentAt + lifetimeSeconds.toLong() * 1_000L, expiresAt),
        )
    }
}
