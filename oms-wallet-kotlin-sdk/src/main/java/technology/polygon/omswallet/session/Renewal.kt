package technology.polygon.omswallet.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletOperation
import technology.polygon.omswallet.OMSWalletResponseException
import technology.polygon.omswallet.OMSWalletSessionException
import technology.polygon.omswallet.auth.guestSessionContinues
import technology.polygon.omswallet.auth.isGuestSession
import technology.polygon.omswallet.auth.startGuestReauthLocked
import technology.polygon.omswallet.internal.generated.waas.ErrorKind
import technology.polygon.omswallet.internal.generated.waas.WebRpcError
import technology.polygon.omswallet.internal.generated.waas.WebRpcTransportException
import technology.polygon.omswallet.models.Wallet
import technology.polygon.omswallet.session.Login
import technology.polygon.omswallet.session.SessionChange
import technology.polygon.omswallet.session.SessionChangedException
import technology.polygon.omswallet.session.SessionEnd
import technology.polygon.omswallet.session.SessionOwner
import technology.polygon.omswallet.session.SessionState
import technology.polygon.omswallet.session.expiresAtEpochMillis
import technology.polygon.omswallet.session.hasPassedLifetimeCap
import technology.polygon.omswallet.session.isExpired
import technology.polygon.omswallet.session.toExpiredSession
import technology.polygon.omswallet.toOMSWalletException
import technology.polygon.omswallet.utils.OMSWalletIsoTimestamps
import technology.polygon.omswallet.waas.SignedRequestDeadline
import technology.polygon.omswallet.waas.SignedRequestNotSentException
import technology.polygon.omswallet.wallet.WalletClient
import java.util.concurrent.TimeoutException
import kotlin.coroutines.resume

/** The one GetCredential in flight for [state]. */
internal class Renewal(
    val state: SessionState,
) {
    val outcome = CompletableDeferred<RenewalOutcome>()
}

/** What reading the session credential's current expiry with GetCredential came to. */
internal sealed interface RenewalOutcome {
    /** WaaS confirmed the credential and its expiry was applied to the session. */
    data object Renewed : RenewalOutcome

    /** WaaS rejected the credential (7202/7203, or 7207 from GetCredential) and the session was ended. */
    data object Ended : RenewalOutcome

    /** WaaS could not be reached, failed, or returned an unparseable expiry; the session is unchanged. */
    data class Unreachable(
        val cause: Throwable,
    ) : RenewalOutcome

    /** Not read, or not applied: the state was left, or the key was busy and nobody was waiting. */
    data object Skipped : RenewalOutcome
}

/**
 * Reads [state]'s expiry once the app is in the foreground, unless its read is already pending.
 * The read extends a live session like any signed request, so a process started in the background
 * waits for the app to be used. Leaving the state cancels the wait, so a process that never shows
 * UI does not keep this client registered with the Application.
 */
internal fun WalletClient.readExpiryInForeground(state: SessionState) {
    val read =
        holder.locked {
            val login = state.login
            if (holder.state !== state || login == null || login.read?.isCompleted == false) return
            runtime.sessionScope
                .launch(start = CoroutineStart.LAZY) { readExpiry(state, login) }
                .also { login.read = it }
        }
    read.start()
}

/**
 * Reads again after 60 seconds, doubling up to 15 minutes, while WaaS cannot be reached, so a
 * session read offline is settled soon after the network returns. A guest WaaS confirmed whose
 * expiry is still past by the device clock is read again the same way.
 */
internal suspend fun WalletClient.readExpiry(
    state: SessionState,
    login: Login,
) {
    var retryDelayMillis = CREDENTIAL_RETRY_INITIAL_DELAY_MILLIS
    try {
        var readBefore = holder.locked { login.readAt }
        while (true) {
            awaitForeground()
            // A read that succeeded meanwhile (a wallet call's) has already applied the expiry.
            if (holder.locked { holder.state !== state || login.readAt != readBefore }) return
            val outcome = renewInBackground(state)
            holder.locked {
                if (holder.state !== state) return
                if (outcome is RenewalOutcome.Unreachable || outcome == RenewalOutcome.Skipped) {
                    // Leave the stored expiry due for a read on the next successful signed request.
                    login.refreshAttemptedAt = null
                } else {
                    if (state.snapshot()?.isExpired(runtime.now()) != true) return
                    if (outcome != RenewalOutcome.Renewed || !isGuestSession(state)) {
                        expireSessionLocked(state)
                        return
                    }
                }
                readBefore = login.readAt
            }
            awaitScheduled(retryDelayMillis)
            retryDelayMillis = minOf(retryDelayMillis * 2, CREDENTIAL_RETRY_MAX_DELAY_MILLIS)
        }
    } catch (throwable: CancellationException) {
        throw throwable
    } catch (_: Throwable) {
        // The read is best effort; local expiry stays in effect.
    }
}

internal suspend fun WalletClient.awaitForeground(): Unit =
    suspendCancellableCoroutine { continuation ->
        val cancel = foregroundRunner.runInForeground { continuation.resume(Unit) }
        continuation.invokeOnCancellation { cancel() }
    }

internal suspend fun WalletClient.awaitScheduled(delayMillis: Long): Unit =
    suspendCancellableCoroutine { continuation ->
        val task = runtime.sessionExpiryScheduler.schedule(delayMillis) { continuation.resume(Unit) }
        continuation.invokeOnCancellation { task.cancel() }
    }

internal fun WalletClient.scheduleSessionExpiryLocked(state: SessionState) {
    holder.requireCurrent(state)
    val login = state.login ?: return
    login.expiryTask?.cancel()
    login.expiryTask = null
    val expiresAt = state.snapshot()?.expiresAtEpochMillis() ?: return
    login.expiryTask =
        runtime.sessionExpiryScheduler.schedule(maxOf(0L, expiresAt - runtime.now())) {
            runtime.sessionChangeDispatcher.dispatch {
                onSessionExpiryTimer(state)
            }
        }
}

/**
 * Sign-in: the session's expiry was read by a request sent at [readAt], so both refresh clocks
 * restart. A restored sign-in records neither: an earlier process may have sent requests after
 * its last read, so the first successful signed request reads again.
 */
internal fun WalletClient.markCredentialReadLocked(
    login: Login,
    readAt: Long,
) {
    login.readAt = readAt
    login.refreshAttemptedAt = runtime.now()
}

/**
 * Settles a locally expired [called] before an operation uses it: past the lifetime cap it has
 * ended, and otherwise its expiry is read and the session kept or ended by the answer. A guest goes
 * on once WaaS confirms or renews its credential, whatever the device clock says. The operation
 * stays with [called]: the check that follows fails once that state was left.
 */
internal suspend fun WalletClient.settleExpiry(
    operation: OMSWalletOperation?,
    called: SessionState,
) {
    var capPassed = false
    holder.locked {
        val snapshot = called.snapshot()
        if (holder.state !== called || snapshot?.isExpired(runtime.now()) != true) return
        // Past its lifetime cap the session has ended, whatever WaaS would say.
        capPassed = snapshot.hasPassedLifetimeCap(runtime.now())
        if (capPassed) expireSessionLocked(called)
    }
    val outcome =
        if (capPassed) RenewalOutcome.Ended else renew(called, SignedRequestDeadline(signedRequestTimeoutMillis))
    when (outcome) {
        is RenewalOutcome.Unreachable -> {
            val cause = outcome.cause
            // The read never left this client (its deadline passed first): a request error.
            throw if (cause is SignedRequestNotSentException && operation != null) cause.toOMSWalletException(operation) else cause
        }

        RenewalOutcome.Ended -> {
            if (guestSessionContinues(called)) return
        }

        RenewalOutcome.Renewed, RenewalOutcome.Skipped -> {
            if (outcome == RenewalOutcome.Renewed && isGuestSession(called)) return
            val stillExpired =
                holder.locked {
                    (holder.state === called && called.snapshot()?.isExpired(runtime.now()) == true)
                        .also { if (it) expireSessionLocked(called) }
                }
            if (!stillExpired) return
        }
    }
    throw OMSWalletSessionException(
        code = OMSWalletErrorCode.SessionExpired,
        operation = operation,
        message = "Wallet session expired",
    )
}

/** Reads the expiry through the background launcher, unless the key is busy. */
internal suspend fun WalletClient.renewInBackground(state: SessionState): RenewalOutcome =
    suspendCancellableCoroutine { continuation ->
        runtime.credentialRefreshLauncher.launch { continuation.resume(renew(state, deadline = null)) }
    }

internal fun WalletClient.launchRenewal(state: SessionState) {
    try {
        runtime.credentialRefreshLauncher.launch { renew(state, deadline = null) }
    } catch (_: Throwable) {
        // Background refresh is best effort; local expiry stays in effect.
    }
}

/** WaaS refused a wallet request of [owner] as unauthorized: GetCredential tells whether it revoked the credential. */
internal fun WalletClient.refreshRejectedCredential(owner: SessionOwner) {
    holder.locked { holder.state.takeIf { holder.isCurrent(owner) } }?.let(::launchRenewal)
}

/**
 * Reads the session credential's current expiry from WaaS. One read per state runs at a time, shared
 * by everyone who needs it, and its result is applied only while that state is current. It runs
 * apart from its callers, so cancelling one of them cancels only that wait.
 *
 * A caller that needs the answer passes a [deadline], which bounds it like a signed request: for
 * the key's turn, for a read another caller started, and for GetCredential itself. When the bound
 * passes first, the outcome is [RenewalOutcome.Unreachable] with a not-sent error. Without one the
 * read runs only if the key is free.
 */
internal suspend fun WalletClient.renew(
    state: SessionState,
    deadline: SignedRequestDeadline?,
): RenewalOutcome {
    var started = false
    val (login, renewal) =
        holder.locked {
            val login = state.login
            if (holder.state !== state || login?.grant == null) return RenewalOutcome.Skipped
            login to
                (login.renewal?.takeIf { it.state === state } ?: Renewal(state).also { login.renewal = it }.also { started = true })
        }
    if (started) {
        runtime.sessionScope.launch {
            var outcome: RenewalOutcome = RenewalOutcome.Skipped
            try {
                val credentialId = signingCredentialId(state)
                // GetCredential takes the remaining time of the same deadline.
                val read = suspend { requestCredentialExpiry(state, deadline) }
                outcome =
                    if (deadline == null) {
                        runtime.keyQueue.inFreeTurn(credentialId, read) ?: RenewalOutcome.Skipped
                    } else {
                        runtime.keyQueue.inTurn(credentialId, deadline, read)
                    }
            } catch (throwable: Throwable) {
                outcome = RenewalOutcome.Unreachable(throwable)
            } finally {
                holder.locked { if (login.renewal === renewal) login.renewal = null }
                renewal.outcome.complete(outcome)
            }
        }
    }
    if (started || deadline == null) return renewal.outcome.await()
    val shared =
        deadline.within { renewal.outcome.await() }
            ?: return RenewalOutcome.Unreachable(
                SignedRequestNotSentException(TimeoutException("Credential refresh timed out waiting for the refresh in flight")),
            )
    // A skipped background read does not answer a caller that needs one.
    return if (shared == RenewalOutcome.Skipped) renew(state, deadline) else shared
}

internal suspend fun WalletClient.requestCredentialExpiry(
    state: SessionState,
    deadline: SignedRequestDeadline?,
): RenewalOutcome {
    val login = checkNotNull(state.login)
    holder.locked {
        login.refreshAttemptedAt = runtime.now()
    }
    val expiresAt =
        try {
            waas
                .signed(state, deadline = deadline)
                .getCredential()
                .credential.expiresAt
        } catch (throwable: CancellationException) {
            throw throwable
        } catch (throwable: WebRpcError) {
            if (throwable.errorKind == ErrorKind.UNAUTHORIZED) {
                // GetCredential involves no wallet, so 7207 means WaaS revoked this credential: a guest
                // signs in again with its key, and the session ends only if that fails.
                endSessionRejectedByServer(state)
                return RenewalOutcome.Ended
            }
            // A guest session outlives a KeyNotFound or KeyExpired: it is signing in again.
            if (throwable.errorKind in CREDENTIAL_ENDED && isGuestSession(state)) {
                return RenewalOutcome.Ended
            }
            return RenewalOutcome.Unreachable(throwable)
        } catch (throwable: WebRpcTransportException) {
            return when (val cause = throwable.cause.let { (it as? SignedRequestNotSentException)?.cause ?: it }) {
                is OMSWalletSessionException -> {
                    if (cause.code == OMSWalletErrorCode.SessionExpired) {
                        RenewalOutcome.Ended
                    } else {
                        RenewalOutcome.Skipped
                    }
                }

                is SessionChangedException -> {
                    RenewalOutcome.Skipped
                }

                else -> {
                    RenewalOutcome.Unreachable(throwable)
                }
            }
        } catch (_: SessionChangedException) {
            return RenewalOutcome.Skipped
        } catch (throwable: Throwable) {
            return RenewalOutcome.Unreachable(throwable)
        }
    return holder.locked {
        val grant = login.grant
        if (holder.state !== state || grant == null) {
            return@locked RenewalOutcome.Skipped
        }
        if (OMSWalletIsoTimestamps.parseEpochMillis(expiresAt) == null) {
            return@locked RenewalOutcome.Unreachable(
                OMSWalletResponseException(message = "Credential expiry response is invalid"),
            )
        }
        login.grant = grant.copy(expiresAt = expiresAt)
        if (state is SessionState.Active) {
            try {
                holder.update(state.snapshot())
            } catch (_: Throwable) {
                // The in-memory expiry is still current; the next refresh persists it again.
            }
        }
        login.readAt = runtime.now()
        scheduleSessionExpiryLocked(state)
        holder.publish(SessionChange.ExpiryUpdated)
        RenewalOutcome.Renewed
    }
}

/** Whether [credentialId] signs the current verified session; switching wallets keeps it. */
internal fun WalletClient.isCurrentSessionCredentialLocked(credentialId: String): Boolean {
    val login = holder.state.login ?: return false
    return login.keyId == credentialId && login.grant != null
}

/**
 * Ends the session signed by [credentialId] when WaaS rejects it (7202 KeyNotFound, 7203
 * KeyExpired). Returns whether the session continues: a guest session signs in again instead.
 */
internal fun WalletClient.endSessionRejectedForCredential(credentialId: String): Boolean {
    val state =
        holder.locked {
            if (!isCurrentSessionCredentialLocked(credentialId)) return false
            holder.state
        }
    endSessionRejectedByServer(state)
    return holder.locked { holder.state === state }
}

/**
 * Ends the session when WaaS rejects its credential (7202 KeyNotFound, 7203 KeyExpired, or 7207
 * Unauthorized from GetCredential). A guest session signs in again with its key instead.
 */
internal fun WalletClient.endSessionRejectedByServer(state: SessionState) {
    holder.locked {
        if (holder.state !== state || state.snapshot() == null) return
        // Without a parseable expiry there is no expiry to report; still end the session.
        if (!expireSessionLocked(state)) endIfCurrent(state)
    }
}

/** After a successful authenticated call, refreshes the expiry in the background when due. */
internal fun WalletClient.refreshCredentialIfDue(owner: SessionOwner) {
    val due =
        holder.locked {
            val login = holder.state.login
            if (login == null || !holder.isCurrent(owner) || login.renewal != null) return
            val attemptedAt = login.refreshAttemptedAt
            holder.state.takeIf { attemptedAt == null || runtime.now() - attemptedAt >= CREDENTIAL_REFRESH_INTERVAL_MILLIS }
        }
    due?.let(::launchRenewal)
}

/**
 * Expiry timer: at local expiry, ends a session whose lifetime cap has passed, or whose expiry
 * WaaS cannot extend (a pending wallet selection), and otherwise
 * reads its expiry once the app is in the foreground: WaaS may have extended it.
 */
internal fun WalletClient.onSessionExpiryTimer(state: SessionState) {
    holder.locked {
        if (holder.state !== state) return
        val snapshot = state.snapshot() ?: return
        val now = runtime.now()
        if (!snapshot.isExpired(now)) {
            scheduleSessionExpiryLocked(state)
            return
        }
        if (snapshot.wallet == null || snapshot.hasPassedLifetimeCap(now)) {
            expireSessionLocked(state)
            return
        }
    }
    readExpiryInForeground(state)
}

/** Ends [state]'s session as expired and returns whether it did (it needs a parseable expiry). */
internal fun WalletClient.expireSessionLocked(
    state: SessionState,
    expiredAt: String? = null,
    reauthenticateGuest: Boolean = true,
): Boolean {
    val expired = state.snapshot()?.toExpiredSession(expiredAt) ?: return false
    // A guest signs in again with its key instead: the session continues, unannounced.
    if (reauthenticateGuest && startGuestReauthLocked(state)) return true
    if (holder.state !== state) return false
    holder.end(SessionEnd.Expired(expired))
    return true
}

internal const val CREDENTIAL_REFRESH_INTERVAL_MILLIS: Long = 6 * 60 * 60 * 1000L

internal const val CREDENTIAL_RETRY_INITIAL_DELAY_MILLIS: Long = 60_000L

internal const val CREDENTIAL_RETRY_MAX_DELAY_MILLIS: Long = 15 * 60_000L

internal val CREDENTIAL_ENDED = setOf(ErrorKind.KEY_NOT_FOUND, ErrorKind.KEY_EXPIRED)
