package technology.polygon.omswallet.session

import kotlinx.coroutines.CompletableDeferred
import technology.polygon.omswallet.OMSWalletExpiredSession
import technology.polygon.omswallet.OMSWalletSession
import technology.polygon.omswallet.OMSWalletSessionAuth
import technology.polygon.omswallet.models.Wallet
import technology.polygon.omswallet.models.WalletType
import technology.polygon.omswallet.utils.OMSWalletIsoTimestamps
import technology.polygon.omswallet.wallet.CredentialRefreshInFlight
import technology.polygon.omswallet.wallet.SessionExpiryTask
import technology.polygon.omswallet.wallet.UnsettledGuestUpgrade
import technology.polygon.omswallet.wallet.WalletSigningAlgorithm

/** A session as it is stored, and as tests read it. */
internal data class OMSWalletSessionSnapshot(
    val challenge: String? = null,
    val verifier: String? = null,
    /** Selected wallet; set only for a completed (active) wallet session. */
    val wallet: Wallet? = null,
    val signerAddress: String? = null,
    val signerKeyType: WalletSigningAlgorithm? = null,
    val expiresAt: String? = null,
    val auth: OMSWalletSessionAuth? = null,
    /** WaaS's idle window and lifetime ceiling for this credential; null when unknown. */
    val expiryBounds: OMSWalletSessionExpiryBounds? = null,
    /**
     * Whether the guest key signs this session (persisted as `signerSlot: "guest"`). Only the
     * persisted record carries it; in memory it is [Login.slot].
     */
    val guestSigner: Boolean = false,
) {
    val walletId: String? get() = wallet?.id

    val walletAddress: String? get() = wallet?.address
}

/**
 * The session's lifetime cap, derived from its sign-in: WaaS never moves the credential's expiry past
 * [ceilingEpochMillis].
 */
internal data class OMSWalletSessionExpiryBounds(
    val ceilingEpochMillis: Long,
)

/** The session was signed out, replaced, or switched to another wallet while an operation ran. */
internal class SessionChangedException : IllegalStateException("Wallet session changed before operation completed")

/** Which key signs a sign-in's requests: the session key, or the guest key kept apart from it. */
internal enum class KeySlot { Session, Guest }

/** What a request belongs to: a [SessionState], or a [Login] whatever its wallet. */
internal sealed interface SessionOwner

/** The credential WaaS verified for a sign-in. */
internal data class Grant(
    val expiresAt: String,
    val auth: OMSWalletSessionAuth,
    val expiryBounds: OMSWalletSessionExpiryBounds?,
)

/** One sign-in: `===` answers whether something still belongs to it. Changed only under the holder's lock. */
internal class Login(
    val slot: KeySlot,
) : SessionOwner {
    var keyId: String? = null
    var keyType: WalletSigningAlgorithm? = null
    var grant: Grant? = null

    /**
     * When this process last read the credential's expiry: the send time of the sign-in
     * CompleteAuth or the time the last successful GetCredential was applied. Null after a
     * restore until a read succeeds; failed or skipped refreshes do not move it.
     */
    var readAt: Long? = null

    /**
     * When GetCredential was last sent, or the session signed in; paces background refreshes. Null
     * after a restore until the restore read reaches WaaS, so the next successful signed request reads.
     */
    var refreshAttemptedAt: Long? = null

    /** The GetCredential refresh shared by concurrent callers. */
    var refresh: CredentialRefreshInFlight? = null

    var expiryTask: SessionExpiryTask? = null

    /**
     * The state whose session read is waiting, running, or retrying, so the timer and a restore
     * never start a second one. A wallet switch is a new state: the older read no longer counts and
     * is cancelled by the next read, so it never blocks it.
     */
    var readOwner: SessionState? = null

    /** Cancels the session read waiting for the app to come to the foreground or for its retry. */
    var cancelRead: (() -> Unit)? = null

    /** Next delay before retrying a session read that could not reach WaaS. */
    var readRetryDelayMillis: Long? = null

    /** The guest re-auth in flight, shared by everyone who needs that sign-in to continue. */
    var guestReauth: CompletableDeferred<Boolean>? = null

    /** A guest upgrade sent to WaaS whose outcome is not known yet. */
    var unsettledUpgrade: UnsettledGuestUpgrade? = null

    /** Stops what waits on this sign-in; the holder calls it when the sign-in is replaced. */
    fun cancelWork() {
        expiryTask?.cancel()
        expiryTask = null
        cancelRead.also { cancelRead = null }?.invoke()
    }
}

/** The answer a committed sign-in waits for. */
internal data class Commitment(
    val challenge: String,
    val verifier: String,
)

internal class PendingEmailSignIn(
    val email: String,
    val sessionLifetimeSeconds: UInt,
)

internal class PendingEmailLink(
    val email: String,
    val verifier: String,
    val challenge: String,
    val walletIds: List<String>,
)

/** What the session is. A new instance is a new state: a sign-in step or a wallet switch. */
internal sealed interface SessionState : SessionOwner {
    val login: Login?

    fun snapshot(): OMSWalletSessionSnapshot?

    data object SignedOut : SessionState {
        override val login: Login? = null

        override fun snapshot(): OMSWalletSessionSnapshot? = null
    }

    /** Reads as signed out until WaaS answers CommitVerifier and [commitment] is set. */
    class SigningIn(
        override val login: Login,
    ) : SessionState {
        var commitment: Commitment? = null

        /** Set while an emailed code is awaited. */
        var email: PendingEmailSignIn? = null

        override fun snapshot(): OMSWalletSessionSnapshot? =
            commitment?.let {
                OMSWalletSessionSnapshot(
                    challenge = it.challenge,
                    verifier = it.verifier,
                    signerAddress = login.keyId,
                    signerKeyType = login.keyType,
                )
            }
    }

    /** Signed in, with no wallet selected yet. */
    class Choosing(
        override val login: Login,
        val walletType: WalletType,
    ) : SessionState {
        override fun snapshot(): OMSWalletSessionSnapshot = login.snapshot(wallet = null)
    }

    class Active(
        override val login: Login,
        val wallet: Wallet,
    ) : SessionState {
        /** The email link waiting for its code. */
        var emailLink: PendingEmailLink? = null

        override fun snapshot(): OMSWalletSessionSnapshot = login.snapshot(wallet)
    }
}

private fun Login.snapshot(wallet: Wallet?): OMSWalletSessionSnapshot =
    OMSWalletSessionSnapshot(
        wallet = wallet,
        signerAddress = keyId,
        signerKeyType = keyType,
        expiresAt = grant?.expiresAt,
        auth = grant?.auth,
        expiryBounds = grant?.expiryBounds,
    )

internal fun OMSWalletSessionSnapshot.expiresAtEpochMillis(): Long? = expiresAt?.let(OMSWalletIsoTimestamps::parseEpochMillis)

internal fun OMSWalletSessionSnapshot.isExpired(referenceTime: Long): Boolean {
    val expiresAt = expiresAtEpochMillis() ?: return false
    return expiresAt <= referenceTime
}

/** Whether the session's lifetime cap has passed: it has ended, whatever WaaS would say. */
internal fun OMSWalletSessionSnapshot.hasPassedLifetimeCap(now: Long): Boolean = expiryBounds?.let { now >= it.ceilingEpochMillis } == true

/** Public session metadata for an active wallet session; null while signed out or pending. */
internal fun OMSWalletSessionSnapshot.toPublicSession(): OMSWalletSession? {
    if (wallet == null) return null
    val expiresAt = expiresAt?.takeIf(String::isNotBlank) ?: return null
    val auth = auth ?: return null
    return OMSWalletSession(expiresAt = expiresAt, auth = auth)
}

/**
 * The expired session, ended at [expiredAt] or else its expiry; [OMSWalletExpiredSession.wallet] is
 * null when a manual wallet selection was pending. Null without a parseable expiry.
 */
internal fun OMSWalletSessionSnapshot.toExpiredSession(expiredAt: String? = null): OMSWalletExpiredSession? {
    expiresAtEpochMillis() ?: return null
    val expiresAt = expiresAt ?: return null
    val auth = auth ?: return null
    return OMSWalletExpiredSession(
        wallet = wallet,
        session = OMSWalletSession(expiresAt = expiresAt, auth = auth),
        expiredAt = expiredAt ?: expiresAt,
    )
}
