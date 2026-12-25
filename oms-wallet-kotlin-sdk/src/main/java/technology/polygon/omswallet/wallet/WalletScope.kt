package technology.polygon.omswallet.wallet

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import technology.polygon.omswallet.OMSWalletAttestationPolicy
import technology.polygon.omswallet.session.SessionHolder
import technology.polygon.omswallet.session.SessionState
import technology.polygon.omswallet.waas.KeyQueue
import java.util.Timer
import java.util.TimerTask

internal class WalletScopeRuntime(
    publishableKey: String,
    val holder: SessionHolder,
    val oidcRedirectAuthStore: OidcRedirectAuthStore?,
    val guestKey: CredentialSigner?,
    val guestAccountStore: GuestAccountStore?,
    val sessionExpiryScheduler: SessionExpiryScheduler,
    val sessionChangeDispatcher: SessionChangeDispatcher,
    val credentialRefreshLauncher: CredentialRefreshLauncher,
    val now: () -> Long,
    /** The policy of the client that created the scope; every client sharing it must use the same one. */
    val attestationPolicy: OMSWalletAttestationPolicy,
) {
    /**
     * The publishable key the scope's requests carry: the one of the latest client created for it.
     * A scope is the wallet API origin and project, so a rotated key for the same project keeps the
     * session, and requests from every client of the scope switch to the new key (an older key may
     * have been revoked). A request in flight keeps the key it was sent with.
     */
    @Volatile
    var publishableKey: String = publishableKey

    var initialized = false

    /** The state still to be ended for a stored record that cannot be restored, until that succeeds. */
    var pendingDiscard: SessionState? = null

    /** Held by the one guest sign-in or guest link that is running. */
    val guestKeyMutex = Mutex()

    /** Keeps credential refreshes from overlapping other signed session requests. */
    val keyQueue = KeyQueue()

    /** Runs what outlives its caller: the expiry reads and renewals. Cancelling a caller only stops its wait. */
    val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
}

internal object WalletScopeRuntimeRegistry {
    private val registryLock = Any()
    private val runtimes = mutableMapOf<String, WalletScopeRuntime>()

    fun runtimeFor(
        scopeKey: String,
        create: () -> WalletScopeRuntime,
    ): WalletScopeRuntime =
        synchronized(registryLock) {
            runtimes.getOrPut(scopeKey, create)
        }
}

internal fun interface SessionExpiryScheduler {
    fun schedule(
        delayMillis: Long,
        action: () -> Unit,
    ): SessionExpiryTask
}

internal fun interface SessionExpiryTask {
    fun cancel()
}

/** Runs session work and session change listeners later, on the main thread in an app. */
internal fun interface SessionChangeDispatcher {
    fun dispatch(action: () -> Unit)
}

/** Starts fire-and-forget credential expiry refreshes off the caller's thread. */
internal fun interface CredentialRefreshLauncher {
    fun launch(block: suspend () -> Unit)
}

internal object BackgroundCredentialRefreshLauncher : CredentialRefreshLauncher {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun launch(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (_: Throwable) {
                // Refresh outcomes are handled by the block; nothing may escape to the app.
            }
        }
    }
}

internal object TimerSessionExpiryScheduler : SessionExpiryScheduler {
    override fun schedule(
        delayMillis: Long,
        action: () -> Unit,
    ): SessionExpiryTask {
        val timer = Timer("oms-wallet-session-expiry", true)
        val task =
            object : TimerTask() {
                override fun run() {
                    action()
                }
            }
        timer.schedule(task, delayMillis)
        return SessionExpiryTask {
            task.cancel()
            timer.cancel()
        }
    }
}

/**
 * Posts to the main thread, also from the main thread, so listeners never run inside the call that
 * made a change (which may hold the session lock). Runs inline only without a main looper (JVM tests).
 */
internal object AndroidMainThreadSessionChangeDispatcher : SessionChangeDispatcher {
    override fun dispatch(action: () -> Unit) {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        val posted = mainLooper != null && runCatching { Handler(mainLooper).post(action) }.getOrDefault(false)
        if (!posted) {
            action()
        }
    }
}
