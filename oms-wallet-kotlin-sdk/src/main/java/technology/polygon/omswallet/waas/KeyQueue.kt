package technology.polygon.omswallet.waas

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
internal class KeyQueue {
    private val turns = ConcurrentHashMap<String, Mutex>()

    /**
     * Runs [block] in a turn of [credentialId]. Without a turn by [deadline], throws
     * [SignedRequestNotSentException] and [block] never runs.
     */
    suspend fun <T> inTurn(
        credentialId: String,
        deadline: SignedRequestDeadline,
        block: suspend () -> T,
    ): T {
        val turn = turnOf(credentialId)
        var held = false
        try {
            try {
                withTimeout(deadline.remainingMillisBeforeSend()) {
                    turn.lock()
                    held = true
                }
            } catch (timedOut: TimeoutCancellationException) {
                // A turn that arrived as the deadline passed is kept: the deadline check before
                // sending stops the request.
                if (!held) {
                    // The caller's own timeout stays a cancellation.
                    currentCoroutineContext().ensureActive()
                    throw SignedRequestNotSentException(TimeoutException("Signed request timed out waiting for its turn"))
                }
            }
            return block()
        } finally {
            if (held) turn.unlock()
        }
    }

    /** Runs [block] only when nothing holds or waits for a turn of [credentialId]; null otherwise. */
    suspend fun <T : Any> inFreeTurn(
        credentialId: String,
        block: suspend () -> T,
    ): T? {
        val turn = turnOf(credentialId)
        if (!turn.tryLock()) return null
        try {
            return block()
        } finally {
            turn.unlock()
        }
    }

    private fun turnOf(credentialId: String): Mutex = turns.getOrPut(credentialId) { Mutex() }
}

/**
 * A signed request failed before its HTTP call started (at its turn, while signing, or because its
 * deadline passed), so WaaS never received it.
 */
internal class SignedRequestNotSentException(
    cause: Throwable,
) : Exception(cause.message, cause)

/** The one deadline of a signed request: its turn, signing, nonce resends, and HTTP calls. */
internal class SignedRequestDeadline(
    timeoutMillis: Long,
) {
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
