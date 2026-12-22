package technology.polygon.omswallet.waas

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Gives the requests signed with one credential one turn at a time, first come first served;
 * credential refreshes (GetCredential) take turns the same way. Requests signed with different
 * credentials (a new sign-in creates a new key) do not wait for each other.
 *
 * WaaS accepts a credential's nonce only above the last one it accepted, with an atomic conditional
 * write (`:nonce > LastNonce`, waas v1.2.0 data/credential.go:741,837,894), so concurrent requests
 * that reach it out of order are rejected with 7206. A request draws its nonce from the credential's
 * single nonce store, signs, and is sent within its turn, so its nonce is above that of every
 * request that turned before it and none of them is rejected. Requests from other processes or
 * devices with the same credential are not ordered, which the 7206 resends still cover.
 */
internal class SignedRequestGate {
    private class CredentialTurns {
        val turn = Mutex()

        /** Requests and refreshes holding or waiting for [turn]; the entry is dropped at zero. */
        var users = 0
    }

    private val lock = Any()
    private val turnsByCredential = mutableMapOf<String, CredentialTurns>()

    suspend fun <T> request(
        credentialId: String,
        deadline: SignedRequestDeadline,
        block: suspend () -> T,
    ): T {
        val turns = join(credentialId)
        try {
            var holdsTurn = false
            try {
                withTimeout(deadline.remainingMillisBeforeSend()) {
                    turns.turn.lock()
                    holdsTurn = true
                }
            } catch (timedOut: TimeoutCancellationException) {
                // A turn that arrived as the deadline passed is kept: the deadline check before
                // sending stops the request. Without the turn, nothing was taken and nothing is sent.
                if (!holdsTurn) {
                    // The caller's own timeout stays a cancellation.
                    currentCoroutineContext().ensureActive()
                    throw SignedRequestNotSentException(TimeoutException("Signed request timed out waiting for its turn"))
                }
            }
            try {
                return block()
            } finally {
                turns.turn.unlock()
            }
        } finally {
            leave(credentialId, turns)
        }
    }

    /** Takes a turn for a refresh only when no request holds or waits for one; false when busy. */
    fun tryBeginRefresh(credentialId: String): Boolean =
        synchronized(lock) {
            val turns = turnsByCredential.getOrPut(credentialId) { CredentialTurns() }
            if (!turns.turn.tryLock()) return@synchronized false
            turns.users += 1
            true
        }

    /**
     * Waits for the turns of the requests already waiting, then takes one for a refresh. Without a
     * turn by [deadline], throws [SignedRequestNotSentException]: the refresh was never sent.
     */
    suspend fun beginRefresh(
        credentialId: String,
        deadline: SignedRequestDeadline,
    ) {
        val turns = join(credentialId)
        var holdsTurn = false
        try {
            withTimeout(deadline.remainingMillisBeforeSend()) {
                turns.turn.lock()
                holdsTurn = true
            }
        } catch (throwable: Throwable) {
            // A turn that arrived as the deadline passed is kept; the read's own deadline check stops it.
            if (holdsTurn) return
            leave(credentialId, turns)
            currentCoroutineContext().ensureActive()
            if (throwable is TimeoutCancellationException) {
                throw SignedRequestNotSentException(TimeoutException("Credential refresh timed out waiting for its turn"))
            }
            throw throwable
        }
    }

    fun endRefresh(credentialId: String) {
        val turns = synchronized(lock) { requireNotNull(turnsByCredential[credentialId]) }
        turns.turn.unlock()
        leave(credentialId, turns)
    }

    private fun join(credentialId: String): CredentialTurns =
        synchronized(lock) {
            turnsByCredential.getOrPut(credentialId) { CredentialTurns() }.also { it.users += 1 }
        }

    private fun leave(
        credentialId: String,
        turns: CredentialTurns,
    ) {
        synchronized(lock) {
            turns.users -= 1
            if (turns.users == 0 && turnsByCredential[credentialId] === turns) turnsByCredential.remove(credentialId)
        }
    }
}

/**
 * A signed request failed before its HTTP call started (at the gate, while signing, or because its
 * deadline passed), so WaaS never received it.
 */
internal class SignedRequestNotSentException(
    cause: Throwable,
) : Exception(cause.message, cause)

/** The one deadline of a signed request: its gate wait, signing, nonce resends, and HTTP calls. */
internal class SignedRequestDeadline(
    timeoutMillis: Long,
) : AbstractCoroutineContextElement(SignedRequestDeadline) {
    /**
     * Carries a deadline that started before the request, such as an operation's awaited
     * credential refresh, which waits for its credential's turn before it sends GetCredential.
     */
    companion object Key : CoroutineContext.Key<SignedRequestDeadline> {
        suspend fun current(): SignedRequestDeadline? = currentCoroutineContext()[Key]
    }

    private val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)

    /** Runs [block] until the deadline; null when the deadline passes first. */
    suspend fun <T> within(block: suspend () -> T): T? {
        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        return if (remainingMillis <= 0) null else withTimeoutOrNull(remainingMillis) { block() }
    }

    /**
     * The milliseconds left. Once none are, throws [SignedRequestNotSentException], so a request
     * whose signing finished after the deadline is never sent.
     */
    fun remainingMillisBeforeSend(): Long {
        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (remainingMillis <= 0) {
            throw SignedRequestNotSentException(TimeoutException("Signed request timed out before it was sent"))
        }
        return remainingMillis
    }
}
