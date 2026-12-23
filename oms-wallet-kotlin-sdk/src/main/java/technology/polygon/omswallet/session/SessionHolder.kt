package technology.polygon.omswallet.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import technology.polygon.omswallet.OMSWalletExpiredSession
import technology.polygon.omswallet.OMSWalletGuestSessionAuth
import technology.polygon.omswallet.OMSWalletSession
import technology.polygon.omswallet.OMSWalletSessionChangeEvent
import technology.polygon.omswallet.models.Wallet
import technology.polygon.omswallet.storage.OMSWalletSessionMetadataStore
import technology.polygon.omswallet.wallet.CredentialSigner
import technology.polygon.omswallet.wallet.OidcRedirectAuthStore
import technology.polygon.omswallet.wallet.SessionChangeDispatcher

/** How a sign-in ends. */
internal sealed interface SessionEnd {
    /** Signed out, superseded, failed or invalid: the record, pending redirect and key are deleted. */
    data object Cleared : SessionEnd

    /** Another sign-in replaced its key: only what still names this sign-in's key is deleted. */
    data object Replaced : SessionEnd

    /** Its credential ended: the record stays; only this sign-in's redirect and key are deleted. */
    class Expired(
        val session: OMSWalletExpiredSession?,
    ) : SessionEnd
}

/**
 * What changed the session, for its change event. [Activation] (a wallet became active) is published
 * as a wallet change when a wallet was active before, and as a sign-in otherwise.
 */
internal sealed interface SessionChange {
    data object Activation : SessionChange

    data object ExpiryUpdated : SessionChange

    /** The session switched to another identity with the same key: a guest upgraded by a link. */
    data object SignedIn : SessionChange

    data object SignedOut : SessionChange

    data class Expired(
        val expiredSession: OMSWalletExpiredSession,
    ) : SessionChange
}

/** A session change listener; a registration of its own, so one listener can be added twice. */
private class SessionChangeRegistration(
    val listener: (OMSWalletSessionChangeEvent) -> Unit,
)

/** One step at a time, in call order. */
private val storageDispatcher = Dispatchers.IO.limitedParallelism(1)

/**
 * Runs [block], which reads or writes storage, the Keystore or attestation data, on the IO
 * dispatcher. As with a plain call, the caller's cancellation neither skips it nor drops its result.
 */
internal suspend fun <T> offCallerThread(block: () -> T): T = withContext(NonCancellable) { withContext(storageDispatcher) { block() } }

/**
 * The one writer of a scope's session: its state, its stored record, its keys and its change events.
 * Everything but [onSessionChange] is called inside [locked].
 */
internal class SessionHolder(
    private val sessionStore: OMSWalletSessionMetadataStore?,
    private val oidcRedirectAuthStore: OidcRedirectAuthStore?,
    private val sessionKey: CredentialSigner,
    private val guestKey: CredentialSigner?,
    private val dispatcher: SessionChangeDispatcher,
) {
    @PublishedApi
    internal val lock = Any()

    var state: SessionState = SessionState.SignedOut
        private set

    /** Counts `signOut` calls, so that one made after a sign-in call also wins over its later start. */
    var signOuts = 0

    private val listeners = mutableListOf<SessionChangeRegistration>()

    /** The active wallet and session of the last published change; a change is published only when they differ. */
    private var publishedState: Pair<Wallet?, OMSWalletSession?> = null to null

    /** Changes not yet delivered, each with the listeners registered when it happened. */
    private val pendingChanges = ArrayDeque<Pair<OMSWalletSessionChangeEvent, List<SessionChangeRegistration>>>()
    private var deliveryScheduled = false
    private var dispatchDue = false

    /** The last expiry, replayed to listeners added before the next sign-in or sign-out. */
    private var latestExpiredChange: OMSWalletSessionChangeEvent.Expired? = null

    /**
     * Runs [block] under the scope's lock. Changes it queued are dispatched once no lock is held, so a
     * dispatcher that runs inline never calls a listener under it.
     */
    inline fun <T> locked(block: () -> T): T {
        try {
            return synchronized(lock) { block() }
        } finally {
            if (!Thread.holdsLock(lock)) dispatchDueChanges()
        }
    }

    fun key(slot: KeySlot): CredentialSigner =
        when (slot) {
            KeySlot.Session -> sessionKey
            KeySlot.Guest -> checkNotNull(guestKey) { "No guest credential signer configured" }
        }

    fun isCurrent(owner: SessionOwner): Boolean = owner === state || owner === state.login

    fun requireCurrent(owner: SessionOwner) {
        if (!isCurrent(owner)) throw SessionChangedException()
    }

    /** The only way into a state; [end] is the only way out of a sign-in. */
    fun <S : SessionState> install(next: S): S {
        state.login?.cancelWork()
        state = next
        return next
    }

    /**
     * Ends the current sign-in. [how] decides what is deleted and which event is published; every
     * cleanup step runs, and the first failure is returned with the others suppressed.
     */
    fun end(how: SessionEnd): Throwable? {
        val ending = state.login
        install(SessionState.SignedOut)
        var failure: Throwable? = null

        fun attempt(step: () -> Unit) {
            try {
                step()
            } catch (throwable: Throwable) {
                failure?.addSuppressed(throwable) ?: run { failure = throwable }
            }
        }

        // Only Cleared deletes whatever is there; another sign-in may have stored since.
        val ownOnly = how != SessionEnd.Cleared

        fun isOwn(signerAddress: String?) = signerAddress != null && signerAddress == ending?.keyId
        if (how !is SessionEnd.Expired) {
            attempt { if (!ownOnly || isOwn(sessionStore?.load()?.signerAddress)) sessionStore?.clear() }
        }
        attempt { if (!ownOnly || isOwn(oidcRedirectAuthStore?.load()?.signerAddress)) oidcRedirectAuthStore?.clear() }
        attempt { releaseKey(ending, ownOnly) }
        when (how) {
            SessionEnd.Cleared, SessionEnd.Replaced -> {
                forgetExpiry()
                publish(SessionChange.SignedOut)
            }

            is SessionEnd.Expired -> {
                how.session?.let { publish(SessionChange.Expired(it)) }
            }
        }
        return failure
    }

    /**
     * Deletes the ended sign-in's key; with [ownOnly], only while it is still that sign-in's, as a newer
     * one may have stored another. The guest key outlives a guest session: it is the guest's only way
     * back to its wallets, deleted only by `deleteGuestAccount`. Once the guest was upgraded it signs
     * the linked account's session, and goes when that session ends.
     */
    private fun releaseKey(
        login: Login?,
        ownOnly: Boolean,
    ) {
        val slot = login?.slot ?: KeySlot.Session
        val auth = login?.grant?.auth
        if (slot == KeySlot.Guest && (auth == null || auth is OMSWalletGuestSessionAuth)) return
        val key = key(slot)
        if (ownOnly) login?.keyId?.let(key::clearIfCredentialId) else key.clear()
    }

    fun storedSnapshot(): OMSWalletSessionSnapshot? = sessionStore?.load()

    /** Stores [snapshot] as the current sign-in's record. */
    fun save(snapshot: OMSWalletSessionSnapshot) {
        sessionStore?.save(snapshot.copy(guestSigner = state.login?.slot == KeySlot.Guest))
    }

    /** Rewrites the current sign-in's record; one deleted or stored by another sign-in is left alone. */
    fun update(snapshot: OMSWalletSessionSnapshot) {
        if (sessionStore?.load()?.signerAddress == state.login?.keyId) save(snapshot)
    }

    fun onSessionChange(listener: (OMSWalletSessionChangeEvent) -> Unit): () -> Unit {
        val registration = SessionChangeRegistration(listener)
        locked {
            listeners += registration
            val replay = latestExpiredChange
            if (replay != null && state !is SessionState.Active) queue(replay, listOf(registration))
        }
        return { locked { listeners -= registration } }
    }

    /**
     * Publishes a change of the active wallet or session to the listeners registered now. Every change
     * except an expiry is published only when they differ from the last published ones. Call it once
     * the change is complete; listeners run later.
     */
    fun publish(change: SessionChange) {
        val snapshot = state.snapshot()
        val wallet = snapshot?.wallet
        val session = snapshot?.toPublicSession()
        val previous = publishedState
        val expiredSession = (change as? SessionChange.Expired)?.expiredSession?.takeIf { wallet == null }
        if (expiredSession == null && previous == (wallet to session)) return
        publishedState = wallet to session
        val event =
            when {
                expiredSession != null -> {
                    OMSWalletSessionChangeEvent.Expired(expiredSession).also { latestExpiredChange = it }
                }

                wallet != null && session != null -> {
                    latestExpiredChange = null
                    when {
                        change == SessionChange.ExpiryUpdated -> {
                            OMSWalletSessionChangeEvent.ExpiryUpdated(wallet, session)
                        }

                        change == SessionChange.SignedIn -> {
                            OMSWalletSessionChangeEvent.SignedIn(wallet, session)
                        }

                        previous.first != null -> {
                            OMSWalletSessionChangeEvent.WalletChanged(wallet, session)
                        }

                        else -> {
                            OMSWalletSessionChangeEvent.SignedIn(wallet, session)
                        }
                    }
                }

                else -> {
                    OMSWalletSessionChangeEvent.SignedOut
                }
            }
        queue(event, listeners.toList())
    }

    /** The state later changes compare with, without publishing: a session restored at creation. */
    fun markPublished() {
        val snapshot = state.snapshot()
        publishedState = snapshot?.wallet to snapshot?.toPublicSession()
    }

    /** A sign-out or new sign-in makes an earlier expiry old news, whether or not a change is published. */
    fun forgetExpiry() {
        latestExpiredChange = null
    }

    private fun queue(
        event: OMSWalletSessionChangeEvent,
        to: List<SessionChangeRegistration>,
    ) {
        if (to.isEmpty()) return
        pendingChanges.addLast(event to to)
        if (deliveryScheduled) return
        deliveryScheduled = true
        dispatchDue = true
    }

    @PublishedApi
    internal fun dispatchDueChanges() {
        val due = synchronized(lock) { dispatchDue.also { dispatchDue = false } }
        if (due) dispatcher.dispatch(::deliver)
    }

    /** Delivers queued changes in order; a change a listener causes is delivered after the ones before it. */
    private fun deliver() {
        while (true) {
            val (event, to) =
                synchronized(lock) {
                    pendingChanges.removeFirstOrNull()
                        ?: run {
                            deliveryScheduled = false
                            return
                        }
                }
            for (registration in to) {
                if (!synchronized(lock) { registration in listeners }) continue
                try {
                    registration.listener(event)
                } catch (_: Throwable) {
                    // App callbacks must not change SDK operation results.
                }
            }
        }
    }
}
