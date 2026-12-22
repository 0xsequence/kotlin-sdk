package technology.polygon.omswallet.wallet

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.crypto.digests.KeccakDigest
import technology.polygon.omswallet.Network
import technology.polygon.omswallet.OMSWalletAttestationException
import technology.polygon.omswallet.OMSWalletAttestationPolicy
import technology.polygon.omswallet.OMSWalletEmailSessionAuth
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletException
import technology.polygon.omswallet.OMSWalletExpiredSession
import technology.polygon.omswallet.OMSWalletGuestSessionAuth
import technology.polygon.omswallet.OMSWalletOAuth2SessionAuth
import technology.polygon.omswallet.OMSWalletOidcSessionAuth
import technology.polygon.omswallet.OMSWalletOidcSessionAuthFlow
import technology.polygon.omswallet.OMSWalletOperation
import technology.polygon.omswallet.OMSWalletRequestException
import technology.polygon.omswallet.OMSWalletResponseException
import technology.polygon.omswallet.OMSWalletSelectionException
import technology.polygon.omswallet.OMSWalletSession
import technology.polygon.omswallet.OMSWalletSessionAuth
import technology.polygon.omswallet.OMSWalletSessionChangeEvent
import technology.polygon.omswallet.OMSWalletSessionException
import technology.polygon.omswallet.OMSWalletStorageException
import technology.polygon.omswallet.OMSWalletTransactionException
import technology.polygon.omswallet.OMSWalletValidationException
import technology.polygon.omswallet.SolanaNetwork
import technology.polygon.omswallet.TronNetwork
import technology.polygon.omswallet.asWalletOutcomeUnconfirmed
import technology.polygon.omswallet.indexer.IndexerClient
import technology.polygon.omswallet.internal.generated.waas.Account
import technology.polygon.omswallet.internal.generated.waas.AuthMode
import technology.polygon.omswallet.internal.generated.waas.AuthPurpose
import technology.polygon.omswallet.internal.generated.waas.AuthorizeRemoteAccessRequest
import technology.polygon.omswallet.internal.generated.waas.Ciphersuite
import technology.polygon.omswallet.internal.generated.waas.ClaimWalletRequest
import technology.polygon.omswallet.internal.generated.waas.CommitVerifierRequest
import technology.polygon.omswallet.internal.generated.waas.CompleteAuthRequest
import technology.polygon.omswallet.internal.generated.waas.CompleteAuthResponse
import technology.polygon.omswallet.internal.generated.waas.ContractCallGrant
import technology.polygon.omswallet.internal.generated.waas.CreateWalletRequest
import technology.polygon.omswallet.internal.generated.waas.ERC20TransferGrant
import technology.polygon.omswallet.internal.generated.waas.ErrorKind
import technology.polygon.omswallet.internal.generated.waas.ExecuteRequest
import technology.polygon.omswallet.internal.generated.waas.GetIDTokenRequest
import technology.polygon.omswallet.internal.generated.waas.GetRecipientKeyRequest
import technology.polygon.omswallet.internal.generated.waas.GetSessionRequest
import technology.polygon.omswallet.internal.generated.waas.GetSessionUsageRequest
import technology.polygon.omswallet.internal.generated.waas.Grant
import technology.polygon.omswallet.internal.generated.waas.GrantKind
import technology.polygon.omswallet.internal.generated.waas.Grants
import technology.polygon.omswallet.internal.generated.waas.HPKEPayload
import technology.polygon.omswallet.internal.generated.waas.Identity
import technology.polygon.omswallet.internal.generated.waas.IdentityType
import technology.polygon.omswallet.internal.generated.waas.ImportWalletRequest
import technology.polygon.omswallet.internal.generated.waas.InspectCredentialRequest
import technology.polygon.omswallet.internal.generated.waas.IsValidMessageSignatureRequest
import technology.polygon.omswallet.internal.generated.waas.IsValidTypedDataSignatureRequest
import technology.polygon.omswallet.internal.generated.waas.KeyFormat
import technology.polygon.omswallet.internal.generated.waas.LambdaWebRpcTransport
import technology.polygon.omswallet.internal.generated.waas.LinkAccountRequest
import technology.polygon.omswallet.internal.generated.waas.LinkAndSwitchAccountRequest
import technology.polygon.omswallet.internal.generated.waas.ListAccessRequest
import technology.polygon.omswallet.internal.generated.waas.ListAccountsRequest
import technology.polygon.omswallet.internal.generated.waas.ListWalletsRequest
import technology.polygon.omswallet.internal.generated.waas.NativeTransferGrant
import technology.polygon.omswallet.internal.generated.waas.ParamConstraint
import technology.polygon.omswallet.internal.generated.waas.PrepareEthereumContractCallRequest
import technology.polygon.omswallet.internal.generated.waas.PrepareEthereumTransactionRequest
import technology.polygon.omswallet.internal.generated.waas.PrepareResponse
import technology.polygon.omswallet.internal.generated.waas.PrepareSolanaTransferRequest
import technology.polygon.omswallet.internal.generated.waas.PrepareTronContractCallRequest
import technology.polygon.omswallet.internal.generated.waas.PrepareTronTransactionRequest
import technology.polygon.omswallet.internal.generated.waas.RevokeAccessRequest
import technology.polygon.omswallet.internal.generated.waas.RuleOperation
import technology.polygon.omswallet.internal.generated.waas.SignMessageRequest
import technology.polygon.omswallet.internal.generated.waas.SignTypedDataRequest
import technology.polygon.omswallet.internal.generated.waas.SolanaRecipient
import technology.polygon.omswallet.internal.generated.waas.TransactionStatusRequest
import technology.polygon.omswallet.internal.generated.waas.TransportPurpose
import technology.polygon.omswallet.internal.generated.waas.TypedDataDomainPin
import technology.polygon.omswallet.internal.generated.waas.TypedDataSignGrant
import technology.polygon.omswallet.internal.generated.waas.UnlinkAccountRequest
import technology.polygon.omswallet.internal.generated.waas.UsageWindow
import technology.polygon.omswallet.internal.generated.waas.UseWalletRequest
import technology.polygon.omswallet.internal.generated.waas.WEBRPC_SCHEMA_VERSION
import technology.polygon.omswallet.internal.generated.waas.WaasApi
import technology.polygon.omswallet.internal.generated.waas.WaasClient
import technology.polygon.omswallet.internal.generated.waas.WaasPublicClient
import technology.polygon.omswallet.internal.generated.waas.WebRpcError
import technology.polygon.omswallet.internal.generated.waas.WebRpcHttpResponse
import technology.polygon.omswallet.internal.generated.waas.WebRpcTransportException
import technology.polygon.omswallet.internal.generated.waas.decodeWebRpcError
import technology.polygon.omswallet.models.AbiArg
import technology.polygon.omswallet.models.AccessGrant
import technology.polygon.omswallet.models.AccessGrantPage
import technology.polygon.omswallet.models.AccessGrantType
import technology.polygon.omswallet.models.AuthorizedRemoteAccess
import technology.polygon.omswallet.models.ContractCallParamConstraint
import technology.polygon.omswallet.models.EncryptedWalletImportKeyMaterial
import technology.polygon.omswallet.models.FeeOption
import technology.polygon.omswallet.models.FeeOptionSelection
import technology.polygon.omswallet.models.FeeOptionSelector
import technology.polygon.omswallet.models.FeeOptionWithBalance
import technology.polygon.omswallet.models.FeeToken
import technology.polygon.omswallet.models.LinkedAccount
import technology.polygon.omswallet.models.OMSWalletIdentity
import technology.polygon.omswallet.models.Page
import technology.polygon.omswallet.models.RemoteAccessSession
import technology.polygon.omswallet.models.RemoteCredentialMetadata
import technology.polygon.omswallet.models.SendTransactionRequest
import technology.polygon.omswallet.models.SendTransactionResponse
import technology.polygon.omswallet.models.SmartSessionGrant
import technology.polygon.omswallet.models.SmartSessionGrantUsage
import technology.polygon.omswallet.models.SmartSessionRuleOperation
import technology.polygon.omswallet.models.SmartSessionUsageWindow
import technology.polygon.omswallet.models.SmartSessionWindowUsage
import technology.polygon.omswallet.models.SolanaBalance
import technology.polygon.omswallet.models.TokenBalance
import technology.polygon.omswallet.models.TransactionMode
import technology.polygon.omswallet.models.TransactionStatus
import technology.polygon.omswallet.models.TransactionStatusPollingOptions
import technology.polygon.omswallet.models.TransactionStatusResolution
import technology.polygon.omswallet.models.TransactionStatusResponse
import technology.polygon.omswallet.models.TronBalance
import technology.polygon.omswallet.models.TypedDataFieldConstraint
import technology.polygon.omswallet.models.Wallet
import technology.polygon.omswallet.models.WalletCredential
import technology.polygon.omswallet.models.WalletImportCipherSuite
import technology.polygon.omswallet.models.WalletImportPrivateKey
import technology.polygon.omswallet.models.WalletImportRecipientKey
import technology.polygon.omswallet.models.WalletKeyOrigin
import technology.polygon.omswallet.models.WalletType
import technology.polygon.omswallet.network.OMSWalletEnvironment
import technology.polygon.omswallet.network.OMSWalletHttpClient
import technology.polygon.omswallet.network.OMSWalletJson
import technology.polygon.omswallet.runOMSWalletOperation
import technology.polygon.omswallet.session.OMSWalletSessionExpiryBounds
import technology.polygon.omswallet.session.OMSWalletSessionSnapshot
import technology.polygon.omswallet.session.OMSWalletSessionStateMachine
import technology.polygon.omswallet.session.SessionRevisionChangedException
import technology.polygon.omswallet.storage.InvalidSessionMetadataException
import technology.polygon.omswallet.storage.OMSWalletSessionMetadataStore
import technology.polygon.omswallet.toOMSWalletException
import technology.polygon.omswallet.utils.OMSWalletIsoTimestamps
import technology.polygon.omswallet.utils.formatUnits
import technology.polygon.omswallet.withHttpStatus
import java.math.BigInteger
import java.security.SecureRandom
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import technology.polygon.omswallet.internal.generated.waas.AbiArg as WaasAbiArg
import technology.polygon.omswallet.internal.generated.waas.CredentialInfo as WaasCredentialInfo
import technology.polygon.omswallet.internal.generated.waas.CredentialMetadata as WaasCredentialMetadata
import technology.polygon.omswallet.internal.generated.waas.CredentialType as WaasCredentialType
import technology.polygon.omswallet.internal.generated.waas.FeeOption as WaasFeeOption
import technology.polygon.omswallet.internal.generated.waas.FeeOptionSelection as WaasFeeOptionSelection
import technology.polygon.omswallet.internal.generated.waas.FeeToken as WaasFeeToken
import technology.polygon.omswallet.internal.generated.waas.GrantUsage as WaasGrantUsage
import technology.polygon.omswallet.internal.generated.waas.KeyOrigin as WaasKeyOrigin
import technology.polygon.omswallet.internal.generated.waas.ListAccessResponse as WaasListAccessResponse
import technology.polygon.omswallet.internal.generated.waas.NetworkFamily as WaasNetworkFamily
import technology.polygon.omswallet.internal.generated.waas.Page as WaasPage
import technology.polygon.omswallet.internal.generated.waas.SessionInfo as WaasSessionInfo
import technology.polygon.omswallet.internal.generated.waas.TransactionMode as WaasTransactionMode
import technology.polygon.omswallet.internal.generated.waas.TransactionStatus as WaasTransactionStatus
import technology.polygon.omswallet.internal.generated.waas.TransactionStatusResponse as WaasTransactionStatusResponse
import technology.polygon.omswallet.internal.generated.waas.TypedDataFieldConstraint as WaasTypedDataFieldConstraint
import technology.polygon.omswallet.internal.generated.waas.Wallet as WaasWallet
import technology.polygon.omswallet.internal.generated.waas.WalletType as WaasWalletType

private class PendingEmailAuth(
    val email: String,
    val sessionRevision: Long,
    val sessionLifetimeSeconds: UInt,
)

private class PendingEmailLink(
    val email: String,
    val verifier: String,
    val challenge: String,
    val walletIds: List<String>,
    val sessionRevision: Long,
)

private class WalletScopeRuntime(
    publishableKey: String,
    val walletSession: OMSWalletSessionStateMachine,
    val sessionStore: OMSWalletSessionMetadataStore?,
    val oidcRedirectAuthStore: OidcRedirectAuthStore?,
    val signer: SlottedCredentialSigner,
    val guestAccountStore: GuestAccountStore?,
    val sessionExpiryScheduler: SessionExpiryScheduler,
    val sessionChangeDispatcher: SessionChangeDispatcher,
    val credentialRefreshLauncher: CredentialRefreshLauncher,
    val now: () -> Long,
    /** The policy of the client that created the scope; every client sharing it must use the same one. */
    val attestationPolicy: OMSWalletAttestationPolicy,
) {
    val lifecycleLock = Any()

    /**
     * The publishable key the scope's requests carry: the one of the latest client created for it.
     * A scope is the wallet API origin and project, so a rotated key for the same project keeps the
     * session, and requests from every client of the scope switch to the new key (an older key may
     * have been revoked). A request in flight keeps the key it was sent with.
     */
    @Volatile
    var publishableKey: String = publishableKey

    /** Session change listeners of every client of the scope, in registration order. */
    val sessionChangeListeners = mutableListOf<SessionChangeRegistration>()

    /** The active wallet and session of the last published change; a change is published only when they differ. */
    var publishedState: Pair<Wallet?, OMSWalletSession?> = null to null

    /** Changes not yet delivered, each with the listeners registered when it happened. */
    val pendingSessionChanges = ArrayDeque<Pair<OMSWalletSessionChangeEvent, List<SessionChangeRegistration>>>()
    var sessionChangeDeliveryScheduled = false

    /** The last expiry, replayed to listeners added before the next sign-in or sign-out. */
    var latestExpiredChange: OMSWalletSessionChangeEvent.Expired? = null
    var initialized = false
    var initializationCleanupPending = false
    var sessionExpiryTask: SessionExpiryTask? = null

    /** Cancels the session read waiting for the app to come to the foreground or for its retry. */
    var cancelSessionRead: (() -> Unit)? = null

    /**
     * The session revision whose read is waiting, running, or retrying, so the timer and a restore
     * never start a second one. A wallet switch starts a new revision: the older read no longer
     * counts and is cancelled by the next read, so it never blocks it.
     */
    var sessionReadRevision: Long? = null
    var pendingEmailAuth: PendingEmailAuth? = null

    /** The email link waiting for its code; tied to the session revision it started in. */
    var pendingEmailLink: PendingEmailLink? = null

    /** The guest re-auth in flight, shared by everyone who needs that sign-in to continue. */
    var guestReauth: GuestReauth? = null

    /** Held by the one guest sign-in or guest link that is running. */
    val guestKeyMutex = Mutex()

    /** A guest upgrade sent to WaaS whose outcome is not known yet. */
    var unsettledGuestUpgrade: UnsettledGuestUpgrade? = null

    /** The single in-flight GetCredential refresh shared by concurrent callers. */
    var credentialRefresh: CredentialRefreshInFlight? = null

    /**
     * When this process last read the current credential's expiry: the send time of the sign-in
     * CompleteAuth or the time the last successful GetCredential was applied. Null after a
     * restore until a read succeeds; failed or skipped refreshes do not move it.
     */
    var credentialReadAt: Long? = null

    /**
     * When GetCredential was last sent, or the session signed in; paces background refreshes. Null
     * after a restore until the restore read reaches WaaS, so the next successful signed request reads.
     */
    var credentialRefreshAttemptedAt: Long? = null

    /** Next delay before retrying a session read that could not reach WaaS. */
    var sessionReadRetryDelayMillis: Long? = null

    /** Keeps credential refreshes from overlapping other signed session requests. */
    val signedRequestGate = SignedRequestGate()
}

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
private class SignedRequestGate {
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

    /** Requests and refreshes holding or waiting for a turn of [credentialId]. */
    fun users(credentialId: String): Int = synchronized(lock) { turnsByCredential[credentialId]?.users ?: 0 }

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
private class SignedRequestDeadline(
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

private class CredentialRefreshInFlight(
    val revision: Long,
    val result: CompletableDeferred<CredentialRefreshOutcome>,
)

/** Result of reading the session credential's current expiry with GetCredential. */
private sealed interface CredentialRefreshOutcome {
    /** WaaS confirmed the credential and its expiry was applied to the session. */
    data object Refreshed : CredentialRefreshOutcome

    /** WaaS rejected the credential (7202/7203, or 7207 from GetCredential) and the session was ended. */
    data object Ended : CredentialRefreshOutcome

    /** WaaS could not be reached, failed, or returned an unparseable expiry; the session is unchanged. */
    data class Unavailable(
        val cause: Throwable,
    ) : CredentialRefreshOutcome

    /** The session changed while the refresh ran; its result was not applied. */
    data object Stale : CredentialRefreshOutcome

    /**
     * A background refresh was skipped because a signed session request was in flight, or the
     * refresh shared by this caller was cancelled.
     */
    data object Busy : CredentialRefreshOutcome
}

/** Control flow for a session check that found the session locally expired. */
private class LocallyExpiredSession(
    val revision: Long,
) : RuntimeException(null, null, false, false)

/** What a session check does about an expiry that is past by the device clock. */
private enum class LocalExpiry {
    /** Read the current expiry from WaaS first. */
    Read,

    /** WaaS was asked, so the session ends. */
    End,

    /** WaaS just confirmed or renewed a guest's credential: go on, whatever the device clock says. */
    Confirmed,
}

private object WalletScopeRuntimeRegistry {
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

private fun OmsRelayOidcProvider.relayPathComponent(): String =
    when {
        this === OmsRelayOidcProviders.google -> "google"
        this === OmsRelayOidcProviders.apple -> "apple"
        else -> error("Unsupported OMS relay OIDC provider")
    }

private const val DEFAULT_GOOGLE_OIDC_CLIENT_ID: String =
    "913882656162-7l4ofa0ou2hqo90umlkenhdop1f5inba.apps.googleusercontent.com"
private const val DEFAULT_APPLE_OIDC_CLIENT_ID: String = "service.oms.polygon.technology"

class WalletClient private constructor(
    private val projectId: String,
    private val environment: OMSWalletEnvironment,
    private val transport: OMSWalletHttpClient,
    private val runtime: WalletScopeRuntime,
    private val oidcNonceGenerator: () -> String,
    private val defaultStatusPolling: TransactionStatusPollingOptions,
    private val transactionStatusDelay: suspend (Long) -> Unit,
    private val monotonicNanos: () -> Long,
    private val attestation: WaasAttestationCheck?,
    private val foregroundRunner: ForegroundRunner,
    private val signedRequestTimeoutMillis: Long,
) {
    companion object {
        /**
         * Default requested wallet session lifetime in seconds (180 days, the maximum).
         */
        const val DEFAULT_SESSION_LIFETIME_SECONDS: Long = 15_552_000L

        /**
         * Maximum requested wallet session lifetime in seconds (180 days). The wallet service extends a
         * session's expiry with use up to the requested lifetime.
         */
        const val MAX_SESSION_LIFETIME_SECONDS: Long = 15_552_000L

        @JvmSynthetic
        internal fun create(
            publishableKey: String,
            projectId: String,
            environment: OMSWalletEnvironment,
            transport: OMSWalletHttpClient = OMSWalletHttpClient(),
            walletSession: OMSWalletSessionStateMachine? = null,
            sessionStore: OMSWalletSessionMetadataStore? = null,
            oidcRedirectAuthStore: OidcRedirectAuthStore? = null,
            oidcNonceGenerator: () -> String = OidcRedirectAuth::generateNonce,
            credentialSigner: CredentialSigner? = null,
            guestCredentialSigner: CredentialSigner? = null,
            guestAccountStore: GuestAccountStore? = null,
            defaultStatusPolling: TransactionStatusPollingOptions = TransactionStatusPollingOptions(),
            transactionStatusDelay: suspend (Long) -> Unit = { delay(it) },
            monotonicNanos: () -> Long = System::nanoTime,
            sessionExpiryScheduler: SessionExpiryScheduler = TimerSessionExpiryScheduler,
            sessionChangeDispatcher: SessionChangeDispatcher = AndroidMainThreadSessionChangeDispatcher,
            credentialRefreshLauncher: CredentialRefreshLauncher = BackgroundCredentialRefreshLauncher,
            now: () -> Long = System::currentTimeMillis,
            projectScopeKey: String? = null,
            walletImportTrustedPcr0s: Set<String>? = null,
            attestationCheck: WaasAttestationCheck? = null,
            foregroundRunner: ForegroundRunner = ImmediateForegroundRunner,
            signedRequestTimeoutMillis: Long = SIGNED_REQUEST_TIMEOUT_MILLIS,
        ): WalletClient {
            val attestation = attestationCheck ?: walletImportTrustedPcr0s?.let(::EnclaveAttestationCheck)
            val attestationPolicy = (attestation as? EnclaveAttestationCheck)?.policy ?: OMSWalletAttestationPolicy.Pinned
            val createRuntime = {
                WalletScopeRuntime(
                    publishableKey = publishableKey,
                    walletSession = walletSession ?: OMSWalletSessionStateMachine(),
                    sessionStore = sessionStore,
                    oidcRedirectAuthStore = oidcRedirectAuthStore,
                    signer = SlottedCredentialSigner(credentialSigner ?: MissingCredentialSigner, guestCredentialSigner),
                    guestAccountStore = guestAccountStore,
                    sessionExpiryScheduler = sessionExpiryScheduler,
                    sessionChangeDispatcher = sessionChangeDispatcher,
                    credentialRefreshLauncher = credentialRefreshLauncher,
                    now = now,
                    attestationPolicy = attestationPolicy,
                )
            }
            val runtime =
                projectScopeKey?.let { scopeKey ->
                    WalletScopeRuntimeRegistry.runtimeFor(scopeKey, createRuntime)
                } ?: createRuntime()
            // The scope has one session, so a client with another policy could sign it in under rules
            // the first client does not accept.
            if (runtime.attestationPolicy != attestationPolicy) {
                throw OMSWalletValidationException(
                    message =
                        "Another OMSWallet for this project already holds the wallet session with " +
                            "attestationPolicy ${runtime.attestationPolicy}. Pass the same attestationPolicy to use that wallet.",
                )
            }
            runtime.publishableKey = publishableKey
            return WalletClient(
                projectId = projectId,
                environment = environment,
                transport = transport,
                runtime = runtime,
                oidcNonceGenerator = oidcNonceGenerator,
                defaultStatusPolling = defaultStatusPolling,
                transactionStatusDelay = transactionStatusDelay,
                monotonicNanos = monotonicNanos,
                attestation = attestation,
                foregroundRunner = foregroundRunner,
                signedRequestTimeoutMillis = signedRequestTimeoutMillis,
            )
        }
    }

    private val walletSession: OMSWalletSessionStateMachine = runtime.walletSession
    private val sessionStore: OMSWalletSessionMetadataStore? = runtime.sessionStore
    private val oidcRedirectAuthStore: OidcRedirectAuthStore? = runtime.oidcRedirectAuthStore
    private val signer: SlottedCredentialSigner = runtime.signer
    private val guestAccountStore: GuestAccountStore? = runtime.guestAccountStore
    private val gateway: WaasWalletGateway =
        WaasWalletGateway(
            publishableKey = { runtime.publishableKey },
            environment = environment,
            transport = transport,
            authorizeSignedRequest = ::authorizeSignedRequest,
            onSessionCredentialRejected = ::endSessionRejectedForCredential,
            onSessionCredentialAccepted = ::refreshCredentialIfDue,
            onSessionCredentialUnauthorized = ::launchCredentialRefresh,
            signedRequestGate = runtime.signedRequestGate,
            signingCredentialId = ::signingCredentialId,
            attestation = attestation,
            signedRequestTimeoutMillis = signedRequestTimeoutMillis,
        )
    private val indexerClient: IndexerClient =
        IndexerClient.create(
            publishableKey = { runtime.publishableKey },
            environment = environment,
            transport = transport,
        )

    /** The newest publishable key of this client's session scope, which every client of it sends. */
    internal val currentPublishableKey: String
        get() = runtime.publishableKey

    internal val hasPendingSignIn: Boolean
        get() =
            synchronized(runtime.lifecycleLock) {
                val snapshot = walletSession.snapshot() ?: return@synchronized false
                snapshot.walletAddress.isNullOrBlank()
            }

    /**
     * The active wallet, or null until auth completes or a session is restored,
     * while a manual wallet selection is pending, and after sign-out or session
     * expiry. Same shape as [listWallets] entries;
     * branch on [Wallet.type] before using [Wallet.address] with family-specific
     * code.
     */
    val activeWallet: Wallet?
        get() = synchronized(runtime.lifecycleLock) { walletSession.snapshot()?.wallet }

    /**
     * Expiry and auth metadata for the active wallet session. Non-null exactly
     * when [activeWallet] is.
     *
     * Pending email OTP, OIDC redirect, and manual wallet-selection state are
     * intentionally not exposed here.
     */
    val session: OMSWalletSession?
        get() = synchronized(runtime.lifecycleLock) { walletSession.snapshot()?.toPublicSession() }

    /**
     * Calls [listener] on the main thread after every change of [activeWallet] or [session], in
     * order and after the change (never during the call that made it). Subscribe first, then read
     * [activeWallet] and [session], so no change is missed. A listener added while signed out first
     * receives the last [OMSWalletSessionChangeEvent.Expired], if a session expired since the last
     * sign-in or sign-out (for example while the app was not running). Every client of the same
     * project and environment shares the session, so its listeners hear every change. The returned
     * function unsubscribes; call it when the listener's owner goes away (for example in
     * `ViewModel.onCleared`).
     */
    fun onSessionChange(listener: (OMSWalletSessionChangeEvent) -> Unit): () -> Unit {
        val registration = SessionChangeRegistration(listener)
        synchronized(runtime.lifecycleLock) {
            runtime.sessionChangeListeners += registration
            val replay = runtime.latestExpiredChange
            if (replay != null && walletSession.snapshot()?.wallet == null) {
                queueSessionChangeLocked(replay, listOf(registration))
            }
        }
        return {
            synchronized(runtime.lifecycleLock) {
                runtime.sessionChangeListeners -= registration
            }
        }
    }

    /**
     * Publishes a change of [activeWallet] or [session] to the listeners registered now. Every change
     * except an expiry is published only when they differ from the last published ones. Call it under
     * [WalletScopeRuntime.lifecycleLock] once the change is complete; listeners run later.
     */
    private fun publishSessionChangeLocked(change: SessionChange) {
        val snapshot = walletSession.snapshot()
        val wallet = snapshot?.wallet
        val session = snapshot?.toPublicSession()
        val previous = runtime.publishedState
        val expiredSession = (change as? SessionChange.Expired)?.expiredSession?.takeIf { wallet == null }
        if (expiredSession == null && previous == (wallet to session)) return
        runtime.publishedState = wallet to session
        val event =
            when {
                expiredSession != null -> {
                    OMSWalletSessionChangeEvent.Expired(expiredSession).also { runtime.latestExpiredChange = it }
                }

                wallet != null && session != null -> {
                    runtime.latestExpiredChange = null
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
        queueSessionChangeLocked(event, runtime.sessionChangeListeners.toList())
    }

    /** The state later changes compare with, without publishing: a session restored at creation. */
    private fun setPublishedSessionStateLocked() {
        val snapshot = walletSession.snapshot()
        runtime.publishedState = snapshot?.wallet to snapshot?.toPublicSession()
    }

    private fun queueSessionChangeLocked(
        event: OMSWalletSessionChangeEvent,
        listeners: List<SessionChangeRegistration>,
    ) {
        if (listeners.isEmpty()) return
        runtime.pendingSessionChanges.addLast(event to listeners)
        if (runtime.sessionChangeDeliveryScheduled) return
        runtime.sessionChangeDeliveryScheduled = true
        runtime.sessionChangeDispatcher.dispatch(::deliverSessionChanges)
    }

    /** Delivers queued changes in order; a change a listener causes is delivered after the ones before it. */
    private fun deliverSessionChanges() {
        while (true) {
            val (event, listeners) =
                synchronized(runtime.lifecycleLock) {
                    runtime.pendingSessionChanges.removeFirstOrNull()
                        ?: run {
                            runtime.sessionChangeDeliveryScheduled = false
                            return
                        }
                }
            for (registration in listeners) {
                val registered = synchronized(runtime.lifecycleLock) { registration in runtime.sessionChangeListeners }
                if (!registered) continue
                try {
                    registration.listener(event)
                } catch (_: Throwable) {
                    // App callbacks must not change SDK operation results.
                }
            }
        }
    }

    internal val signerAddress: String?
        get() = synchronized(runtime.lifecycleLock) { walletSession.snapshot()?.signerAddress }

    /**
     * Installs [snapshot] as the current session with its expiry read just now, as after sign-in.
     * Unlike [restorePersistedSession], it does not treat the expiry as possibly stale.
     */
    internal fun restoreSession(snapshot: OMSWalletSessionSnapshot) {
        synchronized(runtime.lifecycleLock) {
            runtime.initialized = true
            clearLatestSessionExpiredEventLocked()
            val revision = walletSession.restore(snapshot)
            setPublishedSessionStateLocked()
            markCredentialReadLocked(readAt = runtime.now())
            scheduleSessionExpiryLocked(snapshot, revision)
        }
    }

    internal fun snapshotSession(): OMSWalletSessionSnapshot? = synchronized(runtime.lifecycleLock) { walletSession.snapshot() }

    /** Signed requests and refreshes holding or waiting for a turn of the signer's credential. */
    internal fun signedRequestTurnUsers(): Int = runtime.signedRequestGate.users(signingCredentialId())

    /**
     * The credential whose turns a signed request takes: the signer's key, read before queueing, or
     * "" before a sign-in creates one.
     */
    private fun signingCredentialId(): String = runCatching { signer.existingCredentialId() }.getOrNull().orEmpty()

    /** Whether the signer still holds the key [snapshot] signed in with; expiry clears the key but keeps the record. */
    private fun signerHoldsKeyOf(snapshot: OMSWalletSessionSnapshot): Boolean =
        !snapshot.signerAddress.isNullOrBlank() && signingCredentialId() == snapshot.signerAddress

    internal fun restorePersistedSession(): Boolean {
        var restoredRevision: Long? = null
        val restored =
            synchronized(runtime.lifecycleLock) {
                if (runtime.initialized) {
                    return@synchronized walletSession.snapshot()?.walletId?.isNotBlank() == true
                }
                if (runtime.initializationCleanupPending) {
                    clearInvalidPersistedSessionLocked()
                    runtime.initializationCleanupPending = false
                    runtime.initialized = true
                    return@synchronized false
                }
                val snapshot =
                    try {
                        sessionStore?.load()
                    } catch (throwable: InvalidSessionMetadataException) {
                        runtime.initializationCleanupPending = true
                        clearInvalidPersistedSessionLocked()
                        runtime.initializationCleanupPending = false
                        runtime.initialized = true
                        return@synchronized false
                    } catch (throwable: Throwable) {
                        throw OMSWalletStorageException(
                            message = "Failed to restore wallet session",
                            cause = throwable,
                        )
                    }
                if (snapshot == null) {
                    clearConsumedOidcRedirectAuthLocked()
                    runtime.initialized = true
                    return@synchronized false
                }
                // A guest session is signed by the guest key; without a guest signer it is not restorable.
                signer.usesGuest = snapshot.guestSigner && signer.guest != null
                // A passed expiry may have been extended on WaaS, so the restored session's read decides,
                // unless its lifetime cap has passed too. Without its signing key, an earlier launch already
                // ended it (keeping the record as the sign-in hint), so it is replayed as expired again.
                // A guest session whose key is still here is restored instead: its key signs in again.
                val guestCanContinue = snapshot.auth is OMSWalletGuestSessionAuth && signer.usesGuest && signerHoldsKeyOf(snapshot)
                if (snapshot.isExpired(runtime.now()) && !guestCanContinue &&
                    (snapshot.hasPassedLifetimeCap(runtime.now()) || !signerHoldsKeyOf(snapshot))
                ) {
                    walletSession.clear()
                    clearSessionExpiryTaskLocked()
                    runCatching { oidcRedirectAuthStore?.clear() }
                    runCatching { releaseSessionKeyLocked(snapshot.auth, endedOnItsOwn = true, credentialId = snapshot.signerAddress) }
                    recordSessionExpiredLocked(snapshot)
                    runtime.initialized = true
                    return@synchronized false
                }
                val existingSignerAddress =
                    try {
                        signer.existingCredentialId()
                    } catch (throwable: Throwable) {
                        throw OMSWalletStorageException(
                            message = "Failed to restore wallet session",
                            cause = throwable,
                        )
                    }
                val isRestorable =
                    snapshot.wallet != null &&
                        !snapshot.expiresAt.isNullOrBlank() &&
                        !snapshot.signerAddress.isNullOrBlank() &&
                        snapshot.auth != null &&
                        snapshot.signerKeyType == signer.signingAlgorithm &&
                        existingSignerAddress == snapshot.signerAddress
                if (!isRestorable) {
                    runtime.initializationCleanupPending = true
                    clearInvalidPersistedSessionLocked()
                    runtime.initializationCleanupPending = false
                    runtime.initialized = true
                    return@synchronized false
                }
                clearLatestSessionExpiredEventLocked()
                val revision = walletSession.restore(snapshot)
                setPublishedSessionStateLocked()
                markSessionRestoredLocked()
                scheduleSessionExpiryLocked(snapshot, revision)
                clearConsumedOidcRedirectAuthLocked()
                runtime.initialized = true
                restoredRevision = revision
                true
            }
        // The stored expiry may predate server-side sliding; read the current one.
        restoredRevision?.let(::readSessionExpiryInForeground)
        return restored
    }

    /**
     * Reads the session's expiry with GetCredential once the app is in the foreground, unless a read
     * is already pending. The read extends a live session like any signed request, so a process
     * started in the background waits for the app to be used. Used after a restore and by the expiry
     * timer.
     */
    private fun readSessionExpiryInForeground(requiredSessionRevision: Long) {
        val readBefore =
            synchronized(runtime.lifecycleLock) {
                if (walletSession.revision() != requiredSessionRevision ||
                    runtime.sessionReadRevision == requiredSessionRevision
                ) {
                    return
                }
                // A read left from before a wallet switch is replaced, with a fresh backoff.
                cancelSessionReadLocked()
                runtime.sessionReadRevision = requiredSessionRevision
                runtime.sessionReadRetryDelayMillis = null
                runtime.credentialReadAt
            }
        readSessionExpiryInForeground(requiredSessionRevision, readBefore)
    }

    /**
     * Ending the session cancels the wait, so a process that never shows UI does not keep this
     * client registered with the Application. A read that succeeded since [readBefore] (for example
     * a wallet call's) has already applied the expiry, so this one is skipped.
     */
    private fun readSessionExpiryInForeground(
        requiredSessionRevision: Long,
        readBefore: Long?,
    ) {
        try {
            val cancel =
                foregroundRunner.runInForeground {
                    val current =
                        synchronized(runtime.lifecycleLock) {
                            runtime.cancelSessionRead = null
                            if (walletSession.revision() != requiredSessionRevision) return@synchronized false
                            (runtime.credentialReadAt == readBefore).also { if (!it) finishSessionReadLocked() }
                        }
                    if (current) {
                        launchCredentialRefresh(requiredSessionRevision) { outcome ->
                            onSessionRead(requiredSessionRevision, outcome)
                        }
                    }
                }
            // A read that already ran here may have scheduled its retry, whose cancel is kept.
            val stillCurrent =
                synchronized(runtime.lifecycleLock) {
                    (walletSession.revision() == requiredSessionRevision).also { current ->
                        if (current && runtime.cancelSessionRead == null) runtime.cancelSessionRead = cancel
                    }
                }
            if (!stillCurrent) cancel()
        } catch (_: Throwable) {
            // The read is best effort; local expiry stays in effect.
            synchronized(runtime.lifecycleLock) {
                if (walletSession.revision() == requiredSessionRevision) finishSessionReadLocked()
            }
        }
    }

    /**
     * A read that could not reach WaaS keeps the session and is retried with backoff, each time once
     * the app is in the foreground, so a session read offline is settled soon after the network
     * returns.
     */
    private fun onSessionRead(
        requiredSessionRevision: Long,
        outcome: CredentialRefreshOutcome,
    ) {
        synchronized(runtime.lifecycleLock) {
            if (walletSession.revision() != requiredSessionRevision) return
            if (outcome is CredentialRefreshOutcome.Unavailable || outcome == CredentialRefreshOutcome.Busy) {
                // Leave the stored expiry due for a read on the next successful signed request.
                runtime.credentialRefreshAttemptedAt = null
                scheduleSessionReadRetryLocked(requiredSessionRevision)
                return
            }
            finishSessionReadLocked()
            val snapshot = walletSession.snapshot() ?: return
            if (snapshot.isExpired(runtime.now())) {
                expireSessionLocked(snapshot, requiredSessionRevision)
            }
        }
    }

    private fun scheduleSessionReadRetryLocked(requiredSessionRevision: Long) {
        val delayMillis = runtime.sessionReadRetryDelayMillis ?: CREDENTIAL_RETRY_INITIAL_DELAY_MILLIS
        runtime.sessionReadRetryDelayMillis = minOf(delayMillis * 2, CREDENTIAL_RETRY_MAX_DELAY_MILLIS)
        val readBefore = runtime.credentialReadAt
        cancelSessionReadLocked()
        val task =
            runtime.sessionExpiryScheduler.schedule(delayMillis) {
                synchronized(runtime.lifecycleLock) { runtime.cancelSessionRead = null }
                readSessionExpiryInForeground(requiredSessionRevision, readBefore)
            }
        runtime.cancelSessionRead = { task.cancel() }
    }

    private fun finishSessionReadLocked() {
        runtime.sessionReadRevision = null
        runtime.sessionReadRetryDelayMillis = null
        runtime.cancelSessionRead = null
    }

    private fun cancelSessionReadLocked() {
        runtime.cancelSessionRead.also { runtime.cancelSessionRead = null }?.invoke()
    }

    private fun clearInvalidPersistedSessionLocked() {
        clearSessionUnlocked(
            clearOidcRedirectAuth = true,
            operation = null,
            throwOnFailure = true,
            requiredSessionRevision = null,
        )
    }

    private fun clearConsumedOidcRedirectAuthLocked() {
        runCatching {
            if (oidcRedirectAuthStore?.load()?.consumed == true) {
                oidcRedirectAuthStore.clear()
            }
        }
    }

    /**
     * Ends the wallet session and deletes its key. Sign in again to use a wallet.
     *
     * Main error codes: [OMSWalletErrorCode.StorageError] (the session is still cleared in memory).
     */
    fun signOut() {
        clearSession(
            clearOidcRedirectAuth = true,
            operation = OMSWalletOperation.WalletSignOut,
        )
    }

    private fun clearSession(
        clearOidcRedirectAuth: Boolean,
        operation: OMSWalletOperation? = null,
        throwOnFailure: Boolean = true,
        requiredSessionRevision: Long? = null,
    ): Long? =
        synchronized(runtime.lifecycleLock) {
            runtime.initialized = true
            clearSessionUnlocked(
                clearOidcRedirectAuth = clearOidcRedirectAuth,
                operation = operation,
                throwOnFailure = throwOnFailure,
                requiredSessionRevision = requiredSessionRevision,
            )
        }

    private fun clearSessionUnlocked(
        clearOidcRedirectAuth: Boolean,
        operation: OMSWalletOperation?,
        throwOnFailure: Boolean,
        requiredSessionRevision: Long?,
    ): Long? {
        val endingAuth = walletSession.snapshot()?.auth
        if (!walletSession.clear(requiredSessionRevision)) {
            return null
        }
        runtime.pendingEmailAuth = null
        runtime.pendingEmailLink = null
        val clearedRevision = walletSession.revision()
        clearSessionExpiryTaskLocked()
        cancelSessionReadLocked()
        runtime.sessionReadRevision = null
        runtime.sessionReadRetryDelayMillis = null

        var cleanupFailure: Throwable? = null

        fun attemptCleanup(block: () -> Unit) {
            try {
                block()
            } catch (throwable: Throwable) {
                cleanupFailure?.addSuppressed(throwable) ?: run { cleanupFailure = throwable }
            }
        }

        attemptCleanup { sessionStore?.clear() }
        if (clearOidcRedirectAuth) {
            attemptCleanup { oidcRedirectAuthStore?.clear() }
        }
        attemptCleanup { releaseSessionKeyLocked(endingAuth, endedOnItsOwn = false) }
        clearLatestSessionExpiredEventLocked()
        publishSessionChangeLocked(SessionChange.SignedOut)

        if (throwOnFailure) {
            cleanupFailure?.let { failure ->
                throw OMSWalletStorageException(
                    operation = operation,
                    message = "Failed to clear all wallet session data",
                    cause = failure,
                )
            }
        }
        return clearedRevision
    }

    /**
     * Deletes the ended session's key, or, when the session ended on its own, only while it is still
     * [credentialId] (a newer sign-in may have stored another), and switches back to the session key slot. The
     * guest key outlives a guest session: it is the guest's only way back to its wallets, deleted
     * only by `deleteGuestAccount`. Once the guest was upgraded it signs the linked account's
     * session, and goes when that session ends.
     */
    private fun releaseSessionKeyLocked(
        endingAuth: OMSWalletSessionAuth?,
        endedOnItsOwn: Boolean,
        credentialId: String? = null,
    ) {
        fun release(key: CredentialSigner) {
            if (endedOnItsOwn) credentialId?.let(key::clearIfCredentialId) else key.clear()
        }
        if (signer.usesGuest) {
            signer.usesGuest = false
            if (endingAuth != null && endingAuth !is OMSWalletGuestSessionAuth) release(checkNotNull(signer.guest))
            return
        }
        release(signer)
    }

    private fun clearSessionAfterFailure(
        clearOidcRedirectAuth: Boolean = true,
        requiredSessionRevision: Long? = null,
    ) {
        clearSession(
            clearOidcRedirectAuth = clearOidcRedirectAuth,
            throwOnFailure = false,
            requiredSessionRevision = requiredSessionRevision,
        )
    }

    private fun saveNewPendingOidcRedirectAuth(
        store: OidcRedirectAuthStore,
        pending: PendingOidcRedirectAuth,
        requiredSessionRevision: Long,
    ) {
        synchronized(runtime.lifecycleLock) {
            walletSession.requireRevision(requiredSessionRevision)
            store.save(pending)
        }
    }

    private fun loadPendingOidcRedirectAuth(store: OidcRedirectAuthStore): PendingOidcRedirectAuth? =
        synchronized(runtime.lifecycleLock) {
            store.load()
        }

    private fun consumeOidcRedirectAuth(
        store: OidcRedirectAuthStore,
        pending: PendingOidcRedirectAuth,
    ): Boolean =
        synchronized(runtime.lifecycleLock) {
            val flowIdentifier = pending.flowIdentifier
            val current = store.load()
            if (
                current?.flowIdentifier != flowIdentifier ||
                current.consumed
            ) {
                false
            } else {
                store.save(current.copy(consumed = true))
                true
            }
        }

    private fun <T> withOidcRedirectAuthOwnership(
        pending: PendingOidcRedirectAuth,
        block: () -> T,
    ): T =
        synchronized(runtime.lifecycleLock) {
            val current = oidcRedirectAuthStore?.load()
            check(current?.flowIdentifier == pending.flowIdentifier && current.consumed) {
                "OIDC redirect auth flow is stale"
            }
            block()
        }

    private fun clearSessionAfterOidcRedirectFailure(
        pending: PendingOidcRedirectAuth,
        requiredSessionRevision: Long,
    ) {
        runCatching {
            withOidcRedirectAuthOwnership(pending) {
                clearSessionAfterFailure(
                    clearOidcRedirectAuth = false,
                    requiredSessionRevision = requiredSessionRevision,
                )
            }
        }
    }

    private fun clearPendingOidcRedirectAuthBestEffort(
        store: OidcRedirectAuthStore,
        pending: PendingOidcRedirectAuth,
    ) {
        runCatching {
            synchronized(runtime.lifecycleLock) {
                if (store.load()?.flowIdentifier == pending.flowIdentifier) {
                    store.clear()
                }
            }
        }
    }

    /**
     * Emails a one-time code to [email]; pass it to [completeEmailAuth]. Replaces any current session.
     *
     * Main error codes: [OMSWalletErrorCode.RequestFailed], [OMSWalletErrorCode.HttpError],
     * [OMSWalletErrorCode.AttestationVerificationFailed].
     */
    suspend fun startEmailAuth(
        email: String,
        sessionLifetimeSeconds: Long = DEFAULT_SESSION_LIFETIME_SECONDS,
    ): Unit =
        runOMSWalletOperation(OMSWalletOperation.WalletStartEmailAuth) {
            val validatedSessionLifetimeSeconds =
                requireWaasSessionLifetimeSeconds(sessionLifetimeSeconds)
            var ownedSessionRevision =
                checkNotNull(clearSession(clearOidcRedirectAuth = true)) {
                    "Unable to start wallet auth"
                }
            try {
                val response = gateway.commitEmailVerifier(email, ownedSessionRevision)

                ownedSessionRevision =
                    synchronized(runtime.lifecycleLock) {
                        walletSession.requireRevision(ownedSessionRevision)
                        val pendingSessionRevision =
                            walletSession.replaceForPendingAuth(
                                challenge = response.challenge,
                                verifier = response.verifier,
                                signerAddress = checkNotNull(signer.existingCredentialId()),
                                signerKeyType = signer.signingAlgorithm,
                                requiredRevision = ownedSessionRevision,
                            )
                        runtime.pendingEmailAuth =
                            PendingEmailAuth(
                                email = email,
                                sessionRevision = pendingSessionRevision,
                                sessionLifetimeSeconds = validatedSessionLifetimeSeconds,
                            )
                        pendingSessionRevision
                    }
            } catch (throwable: CancellationException) {
                clearSessionAfterFailure(requiredSessionRevision = ownedSessionRevision)
                throw throwable
            } catch (throwable: Throwable) {
                clearSessionAfterFailure(requiredSessionRevision = ownedSessionRevision)
                throw throwable
            }
        }

    /**
     * Signs in with an OIDC ID token your app already holds; the wallet is then ready to use.
     *
     * Main error codes: [OMSWalletErrorCode.RequestFailed], [OMSWalletErrorCode.AttestationVerificationFailed].
     */
    suspend fun signInWithOidcIdToken(
        idToken: String,
        issuer: String,
        audience: String,
        walletType: WalletType = WalletType.Ethereum,
        walletSelection: WalletSelectionBehavior = WalletSelectionBehavior.Automatic,
        sessionLifetimeSeconds: Long = DEFAULT_SESSION_LIFETIME_SECONDS,
        provider: String? = null,
        providerLabel: String? = null,
    ): CompleteAuthResult =
        runOMSWalletOperation(OMSWalletOperation.WalletSignInWithOidcIdToken) {
            completeOidcIdTokenAuth(
                idToken = idToken,
                issuer = issuer,
                audience = audience,
                walletType = walletType,
                walletSelection = walletSelection,
                provider = provider,
                providerLabel = providerLabel,
                sessionLifetimeSeconds =
                    requireWaasSessionLifetimeSeconds(
                        sessionLifetimeSeconds,
                    ),
            )
        }

    private suspend fun completeOidcIdTokenAuth(
        idToken: String,
        issuer: String,
        audience: String,
        walletType: WalletType,
        walletSelection: WalletSelectionBehavior,
        provider: String?,
        providerLabel: String?,
        sessionLifetimeSeconds: UInt,
    ): CompleteAuthResult {
        var ownedSessionRevision =
            checkNotNull(clearSession(clearOidcRedirectAuth = true)) {
                "Unable to start wallet auth"
            }
        try {
            val response =
                gateway.commitOidcIdTokenVerifier(
                    idToken = idToken,
                    issuer = issuer,
                    audience = audience,
                    requiredSessionRevision = ownedSessionRevision,
                )

            ownedSessionRevision =
                synchronized(runtime.lifecycleLock) {
                    walletSession.requireRevision(ownedSessionRevision)
                    walletSession.replaceForPendingAuth(
                        challenge = response.challenge,
                        verifier = response.verifier,
                        signerAddress = checkNotNull(signer.existingCredentialId()),
                        signerKeyType = signer.signingAlgorithm,
                        requiredRevision = ownedSessionRevision,
                    )
                }

            val signIn =
                completeOidcIdTokenSignIn(
                    idToken = idToken,
                    sessionLifetimeSeconds = sessionLifetimeSeconds,
                    requiredSessionRevision = ownedSessionRevision,
                )
            return completeWalletAuth(
                signIn = signIn,
                walletType = walletType,
                walletSelection = walletSelection,
                sessionAuth =
                    oidcIdTokenSessionAuth(
                        issuer = issuer,
                        provider = provider,
                        providerLabel = providerLabel,
                        completeAuth = signIn.auth,
                    ),
                requiredSessionRevision = ownedSessionRevision,
                onSessionRevisionChanged = { ownedSessionRevision = it },
            )
        } catch (throwable: CancellationException) {
            clearSessionAfterFailure(requiredSessionRevision = ownedSessionRevision)
            throw throwable
        } catch (throwable: Throwable) {
            clearSessionAfterFailure(requiredSessionRevision = ownedSessionRevision)
            throw throwable
        }
    }

    /**
     * Starts a redirect sign-in: open the returned authorization URL, then pass the callback URL to
     * [handleOidcRedirectCallback].
     *
     * Main error codes: [OMSWalletErrorCode.ValidationError], [OMSWalletErrorCode.StorageError],
     * [OMSWalletErrorCode.RequestFailed].
     */
    suspend fun startOidcRedirectAuth(
        provider: OmsRelayOidcProvider,
        omsRelayReturnUri: String,
        walletType: WalletType = WalletType.Ethereum,
        walletSelection: WalletSelectionBehavior? = null,
        sessionLifetimeSeconds: Long? = null,
        loginHint: String? = null,
    ): StartOidcRedirectAuthResult =
        startOidcRedirectAuth(
            redirect = resolveOidcRedirect(provider, omsRelayReturnUri),
            walletType = walletType,
            walletSelection = walletSelection,
            sessionLifetimeSeconds = sessionLifetimeSeconds,
            authorizeParams = emptyMap(),
            loginHint = loginHint,
        )

    /**
     * Starts a redirect sign-in: open the returned authorization URL, then pass the callback URL to
     * [handleOidcRedirectCallback].
     *
     * This overload uses your own provider configuration.
     */
    suspend fun startOidcRedirectAuth(
        provider: CustomOidcProviderConfig,
        walletType: WalletType = WalletType.Ethereum,
        walletSelection: WalletSelectionBehavior? = null,
        sessionLifetimeSeconds: Long? = null,
        loginHint: String? = null,
        authorizeParams: Map<String, String> = emptyMap(),
    ): StartOidcRedirectAuthResult =
        startOidcRedirectAuth(
            redirect = resolveOidcRedirect(provider),
            walletType = walletType,
            walletSelection = walletSelection,
            sessionLifetimeSeconds = sessionLifetimeSeconds,
            authorizeParams = authorizeParams,
            loginHint = loginHint,
        )

    private fun resolveOidcRedirect(
        provider: OmsRelayOidcProvider,
        omsRelayReturnUri: String,
    ): ResolvedOidcRedirect {
        require(omsRelayReturnUri.isNotBlank()) { "omsRelayReturnUri must not be blank" }
        val uris =
            OidcRedirectUris(
                oauthRedirectUri = derivedRelayRedirectUri(provider.relayPathComponent()),
                expectedCallbackUri = omsRelayReturnUri,
                stateRedirectUri = omsRelayReturnUri,
            )
        return when (provider.relayPathComponent()) {
            "google" -> {
                ResolvedOidcRedirect(
                    issuer = GOOGLE_ISSUER,
                    clientId = DEFAULT_GOOGLE_OIDC_CLIENT_ID,
                    authorizationUrl = "https://accounts.google.com/o/oauth2/v2/auth",
                    providerName = "google",
                    providerLabel = "Google",
                    scopes = listOf("openid", "email", "profile"),
                    providerAuthorizeParams = mapOf("access_type" to "offline", "prompt" to "consent"),
                    authMode = OidcAuthMode.AuthCodePKCE,
                    identityType = OAuthIdentityType.Oidc,
                    uris = uris,
                )
            }

            "apple" -> {
                ResolvedOidcRedirect(
                    issuer = APPLE_ISSUER,
                    clientId = DEFAULT_APPLE_OIDC_CLIENT_ID,
                    authorizationUrl = "https://appleid.apple.com/auth/authorize",
                    providerName = "apple",
                    providerLabel = "Apple",
                    scopes = listOf("openid", "email"),
                    providerAuthorizeParams = mapOf("response_mode" to "form_post"),
                    authMode = OidcAuthMode.AuthCodePKCE,
                    identityType = OAuthIdentityType.Oidc,
                    uris = uris,
                )
            }

            else -> {
                error("Unsupported OMS relay OIDC provider")
            }
        }
    }

    private fun resolveOidcRedirect(provider: CustomOidcProviderConfig): ResolvedOidcRedirect {
        require(provider.providerRedirectUri.isNotBlank()) { "providerRedirectUri must not be blank" }
        return ResolvedOidcRedirect(
            issuer = provider.issuer,
            clientId = provider.clientId,
            authorizationUrl = provider.authorizationUrl,
            providerName = provider.provider,
            providerLabel = provider.providerLabel,
            scopes = provider.scopes,
            providerAuthorizeParams = provider.authorizeParams,
            authMode = provider.authMode,
            identityType = provider.identityType,
            uris =
                OidcRedirectUris(
                    oauthRedirectUri = provider.providerRedirectUri,
                    expectedCallbackUri = provider.providerRedirectUri,
                    stateRedirectUri = null,
                ),
        )
    }

    private suspend fun startOidcRedirectAuth(
        redirect: ResolvedOidcRedirect,
        walletType: WalletType,
        walletSelection: WalletSelectionBehavior?,
        sessionLifetimeSeconds: Long?,
        authorizeParams: Map<String, String>,
        loginHint: String?,
    ): StartOidcRedirectAuthResult =
        runOMSWalletOperation(OMSWalletOperation.WalletStartOidcRedirectAuth) {
            val redirectAuthStore =
                requireNotNull(oidcRedirectAuthStore) {
                    "OIDC redirect auth requires an OIDC redirect auth store"
                }
            val previousSessionEmail =
                synchronized(runtime.lifecycleLock) { walletSession.snapshot()?.auth?.email }
            val requestedSessionLifetimeSeconds =
                sessionLifetimeSeconds?.also {
                    requireWaasSessionLifetimeSeconds(it)
                }
            var ownedSessionRevision =
                checkNotNull(clearSession(clearOidcRedirectAuth = true)) {
                    "Unable to start wallet auth"
                }
            try {
                val response =
                    gateway.commitOidcRedirectVerifier(
                        identityType = RedirectWaasTypes.identityType(redirect.identityType),
                        issuer = redirect.issuer,
                        clientId = redirect.clientId,
                        redirectUri = redirect.uris.oauthRedirectUri,
                        authMode = RedirectWaasTypes.authMode(redirect.authMode),
                        requiredSessionRevision = ownedSessionRevision,
                    )
                val nonce = oidcNonceGenerator()
                val state =
                    OidcRedirectAuth.encodeState(
                        nonce = nonce,
                        scope = projectId,
                        redirectUri = redirect.uris.stateRedirectUri,
                    )

                ownedSessionRevision =
                    synchronized(runtime.lifecycleLock) {
                        walletSession.requireRevision(ownedSessionRevision)
                        walletSession.replaceForPendingAuth(
                            challenge = response.challenge,
                            verifier = response.verifier,
                            signerAddress = checkNotNull(signer.existingCredentialId()),
                            signerKeyType = signer.signingAlgorithm,
                            requiredRevision = ownedSessionRevision,
                        )
                    }
                val signerAddress =
                    synchronized(runtime.lifecycleLock) {
                        walletSession.requireRevision(ownedSessionRevision)
                        checkNotNull(signer.existingCredentialId())
                    }
                val pending =
                    PendingOidcRedirectAuth(
                        verifier = response.verifier,
                        challenge = response.challenge,
                        nonce = nonce,
                        authMode = redirect.authMode,
                        identityType = redirect.identityType,
                        redirectUri = redirect.uris.expectedCallbackUri,
                        issuer = redirect.issuer,
                        provider = redirect.providerName ?: builtInOidcProviderForIssuer(redirect.issuer),
                        providerLabel = redirect.providerLabel ?: builtInOidcProviderLabelForIssuer(redirect.issuer),
                        projectId = projectId,
                        walletType = walletType.wireValue,
                        walletSelection = walletSelection,
                        sessionLifetimeSeconds = requestedSessionLifetimeSeconds,
                        signerAddress = signerAddress,
                        signerKeyType = signer.signingAlgorithm,
                    )
                try {
                    saveNewPendingOidcRedirectAuth(
                        store = redirectAuthStore,
                        pending = pending,
                        requiredSessionRevision = ownedSessionRevision,
                    )
                } catch (throwable: CancellationException) {
                    throw throwable
                } catch (throwable: Throwable) {
                    throw OMSWalletStorageException(
                        operation = OMSWalletOperation.WalletStartOidcRedirectAuth,
                        message = "OIDC redirect auth state persistence failed",
                        cause = throwable,
                    )
                }
                try {
                    walletSession.requireRevision(ownedSessionRevision)
                } catch (throwable: Throwable) {
                    clearPendingOidcRedirectAuthBestEffort(redirectAuthStore, pending)
                    throw throwable
                }

                val authorizationUrl =
                    OidcRedirectAuth.buildAuthorizationUrl(
                        authorizationUrl = redirect.authorizationUrl,
                        clientId = redirect.clientId,
                        scopes = redirect.scopes,
                        redirectUri = redirect.uris.oauthRedirectUri,
                        state = state,
                        challenge = response.challenge,
                        usePkce = redirect.authMode.usesPkce,
                        loginHint = loginHintForProvider(redirect.issuer, loginHint ?: previousSessionEmail),
                        authorizeParams = redirect.providerAuthorizeParams + authorizeParams,
                    )

                StartOidcRedirectAuthResult(
                    authorizationUrl = authorizationUrl,
                )
            } catch (throwable: CancellationException) {
                clearSessionAfterFailure(requiredSessionRevision = ownedSessionRevision)
                throw throwable
            } catch (throwable: Throwable) {
                clearSessionAfterFailure(requiredSessionRevision = ownedSessionRevision)
                throw throwable
            }
        }

    /**
     * Completes a redirect sign-in from the app link that opened the app; other links are ignored.
     *
     * Main error codes: [OMSWalletErrorCode.SignInCancelled], [OMSWalletErrorCode.ValidationError],
     * [OMSWalletErrorCode.RequestFailed].
     */
    suspend fun handleOidcRedirectCallback(
        callbackUrl: String?,
        walletSelection: WalletSelectionBehavior? = null,
        sessionLifetimeSeconds: Long? = null,
    ): OidcRedirectAuthResult =
        runOMSWalletOperation(OMSWalletOperation.WalletHandleOidcRedirectCallback) {
            if (callbackUrl.isNullOrBlank()) {
                return@runOMSWalletOperation OidcRedirectAuthResult.NotOidcRedirectCallback
            }

            // A malformed escape makes an unrelated link not a callback; in this redirect's own it is refused.
            val parsed = runCatching { OidcRedirectAuth.parseCallbackUrl(callbackUrl) }
            if (parsed.getOrNull()?.hasOidcResponse == false) {
                return@runOMSWalletOperation OidcRedirectAuthResult.NotOidcRedirectCallback
            }
            val nothingPending =
                if (parsed.isSuccess) OidcRedirectAuthResult.NoPendingAuth else OidcRedirectAuthResult.NotOidcRedirectCallback

            val redirectAuthStore = oidcRedirectAuthStore ?: return@runOMSWalletOperation nothingPending
            val pending = loadPendingOidcRedirectAuth(redirectAuthStore) ?: return@runOMSWalletOperation nothingPending
            // A link callback is for handleOidcRedirectLinkCallback.
            if (pending.linkWalletIds != null) return@runOMSWalletOperation OidcRedirectAuthResult.NotOidcRedirectCallback
            // A URL with a malformed escape in its query does not parse as a URI, so match what precedes it.
            val matchedUrl = if (parsed.isSuccess) callbackUrl else callbackUrl.substringBefore('?')
            if (!OidcRedirectAuth.matchesRedirectUri(matchedUrl, pending.redirectUri)) {
                return@runOMSWalletOperation OidcRedirectAuthResult.NotOidcRedirectCallback
            }
            val callback = parsed.getOrThrow()

            val state = callback.state ?: return@runOMSWalletOperation OidcRedirectAuthResult.NotOidcRedirectCallback
            val stateMatches =
                runCatching {
                    OidcRedirectAuth.validateState(state, pending)
                }.isSuccess
            if (!stateMatches) {
                return@runOMSWalletOperation OidcRedirectAuthResult.NotOidcRedirectCallback
            }
            val consumed =
                try {
                    consumeOidcRedirectAuth(redirectAuthStore, pending)
                } catch (throwable: Throwable) {
                    throw OMSWalletStorageException(
                        operation = OMSWalletOperation.WalletHandleOidcRedirectCallback,
                        message = "OIDC redirect auth state consumption failed",
                        cause = throwable,
                    )
                }
            if (!consumed) {
                return@runOMSWalletOperation OidcRedirectAuthResult.NoPendingAuth
            }
            var ownedSessionRevision =
                synchronized(runtime.lifecycleLock) { walletSession.revision() }

            try {
                callback.error?.let { error ->
                    throw providerFailure(
                        error,
                        callback.errorDescription,
                        OMSWalletOperation.WalletHandleOidcRedirectCallback,
                    )
                }
                val code = requireNotNull(callback.code) { "OIDC callback URL is missing code" }
                ownedSessionRevision = restorePendingOidcRedirectAuth(pending, ownedSessionRevision)
                val resolvedWalletSelection =
                    walletSelection
                        ?: pending.walletSelection
                        ?: WalletSelectionBehavior.Automatic
                val validatedSessionLifetimeSeconds =
                    requireWaasSessionLifetimeSeconds(
                        sessionLifetimeSeconds
                            ?: pending.sessionLifetimeSeconds
                            ?: DEFAULT_SESSION_LIFETIME_SECONDS,
                    )

                val sentAt = runtime.now()
                val auth =
                    gateway.completeOidcRedirectAuth(
                        identityType = RedirectWaasTypes.identityType(pending.identityType),
                        verifier = pending.verifier,
                        code = code,
                        authMode = RedirectWaasTypes.authMode(pending.authMode),
                        sessionLifetimeSeconds = validatedSessionLifetimeSeconds,
                        requiredSessionRevision = ownedSessionRevision,
                    )
                OidcRedirectAuthResult.Completed(
                    result =
                        completeWalletAuth(
                            signIn = SignInCompletion(auth, sentAt, validatedSessionLifetimeSeconds),
                            walletType = pending.walletType.toWalletType(),
                            walletSelection = resolvedWalletSelection,
                            sessionAuth = oidcRedirectSessionAuth(pending = pending, completeAuth = auth),
                            requiredSessionRevision = ownedSessionRevision,
                            oidcRedirectAuthOwnership = pending,
                            onSessionRevisionChanged = { ownedSessionRevision = it },
                        ),
                )
            } catch (throwable: CancellationException) {
                clearSessionAfterOidcRedirectFailure(pending, ownedSessionRevision)
                throw throwable
            } catch (throwable: Throwable) {
                val failure = throwable.toOMSWalletException(OMSWalletOperation.WalletHandleOidcRedirectCallback)
                clearSessionAfterOidcRedirectFailure(pending, ownedSessionRevision)
                throw failure
            } finally {
                clearPendingOidcRedirectAuthBestEffort(redirectAuthStore, pending)
            }
        }

    private suspend fun completeEmailSignIn(
        code: String,
        sessionLifetimeSeconds: UInt,
        requiredSessionRevision: Long,
    ): SignInCompletion {
        val snapshot =
            try {
                synchronized(runtime.lifecycleLock) {
                    walletSession.requireRevision(requiredSessionRevision)
                    walletSession.requirePendingAuth()
                }
            } catch (throwable: IllegalStateException) {
                throw OMSWalletSessionException(
                    operation = OMSWalletOperation.WalletCompleteEmailAuth,
                    message = NO_PENDING_EMAIL_SIGN_IN,
                    cause = throwable,
                )
            }
        val sentAt = runtime.now()
        val auth =
            gateway.completeEmailAuth(
                verifier = snapshot.verifier,
                challenge = snapshot.challenge,
                code = code,
                sessionLifetimeSeconds = sessionLifetimeSeconds,
                requiredSessionRevision = requiredSessionRevision,
            )
        return SignInCompletion(auth, sentAt, sessionLifetimeSeconds)
    }

    private suspend fun completeOidcIdTokenSignIn(
        idToken: String,
        sessionLifetimeSeconds: UInt,
        requiredSessionRevision: Long,
    ): SignInCompletion {
        val snapshot =
            synchronized(runtime.lifecycleLock) {
                walletSession.requireRevision(requiredSessionRevision)
                walletSession.requirePendingAuth()
            }
        val sentAt = runtime.now()
        val auth =
            gateway.completeOidcIdTokenAuth(
                verifier = snapshot.verifier,
                idToken = idToken,
                sessionLifetimeSeconds = sessionLifetimeSeconds,
                requiredSessionRevision = requiredSessionRevision,
            )
        return SignInCompletion(auth, sentAt, sessionLifetimeSeconds)
    }

    /**
     * Completes the sign-in [startEmailAuth] started with the emailed [code]; the wallet is then ready to use
     * (or pick one from the result when [walletSelection] is manual).
     *
     * Main error codes: [OMSWalletErrorCode.CodeIncorrect], [OMSWalletErrorCode.CodeExpired],
     * [OMSWalletErrorCode.SessionMissing] (no sign-in in progress).
     */
    suspend fun completeEmailAuth(
        code: String,
        walletSelection: WalletSelectionBehavior = WalletSelectionBehavior.Automatic,
        walletType: WalletType = WalletType.Ethereum,
    ): CompleteAuthResult =
        runOMSWalletOperation(OMSWalletOperation.WalletCompleteEmailAuth) {
            val requiredSessionRevision =
                synchronized(runtime.lifecycleLock) {
                    walletSession.revision()
                }
            val pendingEmailAuth =
                synchronized(runtime.lifecycleLock) {
                    runtime.pendingEmailAuth
                        ?.takeIf { it.sessionRevision == requiredSessionRevision }
                        ?: throw OMSWalletSessionException(
                            operation = OMSWalletOperation.WalletCompleteEmailAuth,
                            message = NO_PENDING_EMAIL_SIGN_IN,
                        )
                }
            val signIn =
                try {
                    completeEmailSignIn(
                        code = code,
                        sessionLifetimeSeconds = pendingEmailAuth.sessionLifetimeSeconds,
                        requiredSessionRevision = requiredSessionRevision,
                    )
                } catch (throwable: Throwable) {
                    // An unverifiable CompleteAuth response means the answer may already have been
                    // used, so a retry must restart sign-in rather than resubmit this verifier. The
                    // generated client wraps transport failures, so classify through the SDK mapping.
                    // A wrong code keeps the attempt for another try.
                    if (throwable !is CancellationException &&
                        throwable.toOMSWalletException(OMSWalletOperation.WalletCompleteEmailAuth) is OMSWalletAttestationException
                    ) {
                        synchronized(runtime.lifecycleLock) {
                            if (runtime.pendingEmailAuth === pendingEmailAuth) {
                                runtime.pendingEmailAuth = null
                            }
                        }
                    }
                    throw throwable
                }
            val result =
                completeWalletAuth(
                    signIn = signIn,
                    walletType = walletType,
                    walletSelection = walletSelection,
                    sessionAuth = OMSWalletEmailSessionAuth(email = signIn.auth.email ?: pendingEmailAuth.email),
                    requiredSessionRevision = requiredSessionRevision,
                )
            synchronized(runtime.lifecycleLock) {
                if (runtime.pendingEmailAuth === pendingEmailAuth) {
                    runtime.pendingEmailAuth = null
                }
            }
            result
        }

    /**
     * Selects an existing wallet by its wallet id.
     */
    suspend fun useWallet(walletId: String): WalletActivationResult =
        runOMSWalletOperation(OMSWalletOperation.WalletUseWallet) {
            useWalletForCurrentSession(walletId, requireWalletSelectionOrActiveSession())
        }

    private suspend fun useWalletForCurrentSession(
        walletId: String,
        requiredSessionRevision: Long,
        oidcRedirectAuthOwnership: PendingOidcRedirectAuth? = null,
        onSessionRevisionChanged: ((Long) -> Unit)? = null,
    ): WalletActivationResult =
        activateWalletForCurrentSession(requiredSessionRevision, oidcRedirectAuthOwnership, onSessionRevisionChanged) {
            requestUseWallet(walletId, requiredSessionRevision)
        }

    /**
     * Claims a preallocated wallet offered in [CompleteAuthResult.WalletSelected.claimableWallets] or
     * [PendingWalletSelection.claimableWallets] and selects it, like [useWallet]. Claiming links the
     * wallet to the signed-in identity, so it is listed with the owned wallets afterwards. During a
     * pending manual selection, prefer [PendingWalletSelection.claimAndSelectWallet].
     */
    suspend fun claimWallet(walletId: String): WalletActivationResult =
        runOMSWalletOperation(OMSWalletOperation.WalletClaimWallet) {
            claimWalletForCurrentSession(walletId, requireWalletSelectionOrActiveSession())
        }

    private suspend fun claimWalletForCurrentSession(
        walletId: String,
        requiredSessionRevision: Long,
        oidcRedirectAuthOwnership: PendingOidcRedirectAuth? = null,
        onSessionRevisionChanged: ((Long) -> Unit)? = null,
    ): WalletActivationResult =
        activateWalletForCurrentSession(requiredSessionRevision, oidcRedirectAuthOwnership, onSessionRevisionChanged) {
            gateway.claimWallet(walletId, requiredSessionRevision)
        }

    /** Runs [requestWallet] and selects and persists the wallet it returns as the active wallet. */
    private suspend fun activateWalletForCurrentSession(
        requiredSessionRevision: Long,
        oidcRedirectAuthOwnership: PendingOidcRedirectAuth?,
        onSessionRevisionChanged: ((Long) -> Unit)?,
        requestWallet: suspend () -> Wallet,
    ): WalletActivationResult {
        requireWalletSelectionOrActiveSession(requiredSessionRevision)
        val wallet = requestWallet()
        return withOptionalOidcRedirectAuthOwnership(oidcRedirectAuthOwnership) {
            val selectedSessionRevision =
                walletSession.selectWallet(
                    wallet = wallet,
                    requiredRevision = requiredSessionRevision,
                )
            onSessionRevisionChanged?.invoke(selectedSessionRevision)
            persistSelectedWallet(wallet, selectedSessionRevision)
        }
    }

    /**
     * Creates and selects a new wallet for the authenticated user.
     */
    suspend fun createWallet(
        walletType: WalletType = WalletType.Ethereum,
        reference: String? = null,
    ): WalletActivationResult =
        runOMSWalletOperation(OMSWalletOperation.WalletCreateWallet) {
            createWalletForCurrentSession(
                walletType,
                reference,
                requireWalletSelectionOrActiveSession(),
            )
        }

    /** Imports and activates an Ethereum, Solana, or Tron private key through the attested import transport. */
    suspend fun importWallet(
        privateKey: WalletImportPrivateKey,
        reference: String? = null,
    ): WalletActivationResult =
        runOMSWalletOperation(OMSWalletOperation.WalletImportWallet) {
            val context = walletImportActivationContext(privateKey.walletType)
            WalletImportCrypto.validateReference(reference)
            val plaintext = WalletImportCrypto.plaintext(privateKey)
            try {
                val recipient =
                    gateway.getWalletImportRecipientKey(
                        WalletImportCipherSuite.MlKem768X25519Sha256Aes256Gcm,
                        context.revision,
                    )
                val sealed =
                    WalletImportCrypto.sealXWingAes256Gcm(
                        WalletImportBase64.decodeCanonical(recipient.publicKey, "recipient publicKey"),
                        plaintext,
                    )
                val wallet =
                    gateway.importWallet(
                        walletType = privateKey.walletType,
                        keyMaterial =
                            EncryptedWalletImportKeyMaterial(
                                keyId = recipient.keyId,
                                cipherSuite = recipient.cipherSuite,
                                encapsulatedKey = WalletImportBase64.encode(sealed.first),
                                ciphertext = WalletImportBase64.encode(sealed.second),
                            ),
                        reference = reference,
                        requiredSessionRevision = context.revision,
                    )
                activateImportedWallet(wallet, context)
            } finally {
                plaintext.fill(0)
            }
        }

    /** Fetches an attested recipient key for caller-managed wallet-import encryption. */
    suspend fun getWalletImportRecipientKey(cipherSuite: WalletImportCipherSuite): WalletImportRecipientKey =
        runOMSWalletOperation(OMSWalletOperation.WalletGetImportRecipientKey) {
            val revision = requireWalletSelectionOrActiveSession()
            gateway.getWalletImportRecipientKey(cipherSuite, revision).also {
                requireWalletSelectionOrActiveSession(revision)
            }
        }

    /** Imports and activates caller-encrypted private-key material. */
    suspend fun importEncryptedWallet(
        walletType: WalletType,
        keyMaterial: EncryptedWalletImportKeyMaterial,
        reference: String? = null,
    ): WalletActivationResult =
        runOMSWalletOperation(OMSWalletOperation.WalletImportEncryptedWallet) {
            val context = walletImportActivationContext(walletType)
            WalletImportCrypto.validateReference(reference)
            val wallet = gateway.importWallet(walletType, keyMaterial, reference, context.revision)
            activateImportedWallet(wallet, context)
        }

    private suspend fun walletImportActivationContext(walletType: WalletType): WalletImportActivationContext {
        val revision = requireWalletSelectionOrActiveSession()
        return synchronized(runtime.lifecycleLock) {
            val snapshot = walletSession.requireSnapshot(revision)
            val pendingId = snapshot.pendingWalletSelectionId
            if (pendingId != null) {
                require(snapshot.pendingWalletType == walletType) {
                    "Pending wallet selection requires a ${snapshot.pendingWalletType?.wireValue} wallet"
                }
                WalletImportActivationContext.Pending(
                    id = pendingId,
                    signerAddress = requireNotNull(snapshot.signerAddress),
                    signerKeyType = snapshot.signerKeyType,
                    revision = revision,
                )
            } else {
                WalletImportActivationContext.Active(
                    walletId =
                        snapshot.walletId?.takeIf(String::isNotBlank)
                            ?: throw OMSWalletSessionException(
                                message = "No wallet selected. Call selectWallet or createAndSelectWallet on the pending selection.",
                            ),
                    revision = revision,
                )
            }
        }
    }

    private fun activateImportedWallet(
        wallet: Wallet,
        context: WalletImportActivationContext,
    ): WalletActivationResult =
        synchronized(runtime.lifecycleLock) {
            walletSession.requireRevision(context.revision)
            val selectedRevision =
                when (context) {
                    is WalletImportActivationContext.Active -> {
                        check(walletSession.requireSnapshot().walletId == context.walletId) { "Active wallet session changed" }
                        walletSession.selectWallet(wallet, context.revision)
                    }

                    is WalletImportActivationContext.Pending -> {
                        walletSession.selectWalletForPendingSelection(
                            pendingWalletSelectionId = context.id,
                            signerAddress = context.signerAddress,
                            signerKeyType = context.signerKeyType,
                            wallet = wallet,
                        )
                    }
                }
            persistSelectedWallet(wallet, selectedRevision)
        }

    private suspend fun createWalletForCurrentSession(
        walletType: WalletType,
        reference: String?,
        requiredSessionRevision: Long,
        oidcRedirectAuthOwnership: PendingOidcRedirectAuth? = null,
        onSessionRevisionChanged: ((Long) -> Unit)? = null,
    ): WalletActivationResult =
        activateWalletForCurrentSession(requiredSessionRevision, oidcRedirectAuthOwnership, onSessionRevisionChanged) {
            requestCreateWallet(walletType, reference, requiredSessionRevision)
        }

    private suspend fun useWalletForPendingSelection(
        pendingWalletSelectionId: Long,
        signerAddress: String,
        signerKeyType: WalletSigningAlgorithm?,
        walletId: String,
    ): WalletActivationResult =
        activateWalletForPendingSelection(pendingWalletSelectionId, signerAddress, signerKeyType) { requiredSessionRevision ->
            requestUseWallet(walletId, requiredSessionRevision)
        }

    private suspend fun claimWalletForPendingSelection(
        pendingWalletSelectionId: Long,
        signerAddress: String,
        signerKeyType: WalletSigningAlgorithm?,
        walletId: String,
    ): WalletActivationResult =
        activateWalletForPendingSelection(pendingWalletSelectionId, signerAddress, signerKeyType) { requiredSessionRevision ->
            gateway.claimWallet(walletId, requiredSessionRevision)
        }

    /** Runs [requestWallet] and completes the pending selection with the wallet it returns. */
    private suspend fun activateWalletForPendingSelection(
        pendingWalletSelectionId: Long,
        signerAddress: String,
        signerKeyType: WalletSigningAlgorithm?,
        requestWallet: suspend (requiredSessionRevision: Long) -> Wallet,
    ): WalletActivationResult {
        val requiredSessionRevision =
            requirePendingWalletSelection(pendingWalletSelectionId, signerAddress, signerKeyType)
        val wallet = requestWallet(requiredSessionRevision)
        return synchronized(runtime.lifecycleLock) {
            walletSession.requireRevision(requiredSessionRevision)
            val selectedSessionRevision =
                walletSession.selectWalletForPendingSelection(
                    pendingWalletSelectionId = pendingWalletSelectionId,
                    signerAddress = signerAddress,
                    signerKeyType = signerKeyType,
                    wallet = wallet,
                )
            persistSelectedWallet(wallet, selectedSessionRevision)
        }
    }

    private suspend fun createWalletForPendingSelection(
        pendingWalletSelectionId: Long,
        signerAddress: String,
        signerKeyType: WalletSigningAlgorithm?,
        walletType: WalletType,
        reference: String?,
    ): WalletActivationResult =
        activateWalletForPendingSelection(pendingWalletSelectionId, signerAddress, signerKeyType) { requiredSessionRevision ->
            requestCreateWallet(walletType, reference, requiredSessionRevision)
        }

    private suspend fun requirePendingWalletSelection(
        pendingWalletSelectionId: Long,
        signerAddress: String,
        signerKeyType: WalletSigningAlgorithm?,
    ): Long =
        refreshingLocalExpiry(OMSWalletOperation.PendingWalletSelection) { expiry ->
            checkPendingWalletSelection(pendingWalletSelectionId, signerAddress, signerKeyType, expiry)
        }

    private fun checkPendingWalletSelection(
        pendingWalletSelectionId: Long,
        signerAddress: String,
        signerKeyType: WalletSigningAlgorithm?,
        expiry: LocalExpiry,
    ): Long {
        val revision =
            synchronized(runtime.lifecycleLock) {
                val snapshot = walletSession.snapshot()
                if (snapshot?.isExpired(runtime.now()) == true) {
                    if (expiry == LocalExpiry.Read) throw LocallyExpiredSession(walletSession.revision())
                    expireSessionLocked(snapshot, walletSession.revision())
                    return@synchronized null
                }
                try {
                    walletSession.requirePendingWalletSelection(
                        pendingWalletSelectionId = pendingWalletSelectionId,
                        signerAddress = signerAddress,
                        signerKeyType = signerKeyType,
                    )
                    val currentRevision = walletSession.revision()
                    requireActiveCredentialLocked(currentRevision)
                    currentRevision
                } catch (throwable: IllegalStateException) {
                    throw OMSWalletSelectionException(
                        code = OMSWalletErrorCode.WalletSelectionStale,
                        operation = OMSWalletOperation.PendingWalletSelection,
                        message = throwable.message ?: "Pending wallet selection is no longer active",
                        cause = throwable,
                    )
                }
            }
        return revision
            ?: throw OMSWalletSessionException(
                code = OMSWalletErrorCode.SessionExpired,
                operation = OMSWalletOperation.PendingWalletSelection,
                message = "Wallet session expired",
            )
    }

    private suspend fun requestUseWallet(
        walletId: String,
        requiredSessionRevision: Long,
    ): Wallet = gateway.useWallet(walletId, requiredSessionRevision)

    private suspend fun requestCreateWallet(
        walletType: WalletType,
        reference: String?,
        requiredSessionRevision: Long,
    ): Wallet = gateway.createWallet(walletType, reference, requiredSessionRevision)

    private fun persistSelectedWallet(
        wallet: Wallet,
        selectedSessionRevision: Long,
    ): WalletActivationResult =
        synchronized(runtime.lifecycleLock) {
            try {
                persistCurrentSession(selectedSessionRevision)
                WalletActivationResult(wallet = wallet)
            } catch (throwable: Throwable) {
                clearSessionAfterFailure(requiredSessionRevision = selectedSessionRevision)
                throw throwable
            }
        }

    /**
     * Lists all wallets available to the authenticated credential.
     */
    suspend fun listWallets(): List<Wallet> =
        runOMSWalletOperation(OMSWalletOperation.WalletListWallets) {
            val requiredSessionRevision = requireWalletSelectionOrActiveSession()
            val wallets = mutableListOf<Wallet>()
            var cursor: String? = null
            do {
                val response =
                    gateway.listWallets(cursor, requiredSessionRevision)
                wallets += response.wallets
                cursor = response.nextCursor
            } while (cursor != null)
            wallets
        }

    private suspend fun walletsFromAuthResponse(
        completeAuth: WalletAuthCompletion,
        requiredSessionRevision: Long,
    ): List<Wallet> {
        val wallets = completeAuth.wallets.toMutableList()
        var cursor = completeAuth.nextWalletsCursor
        while (cursor != null) {
            val response = gateway.listWallets(cursor, requiredSessionRevision)
            wallets += response.wallets
            cursor = response.nextCursor
        }
        return wallets
    }

    private suspend fun completeWalletAuth(
        signIn: SignInCompletion,
        walletType: WalletType,
        walletSelection: WalletSelectionBehavior,
        sessionAuth: OMSWalletSessionAuth,
        requiredSessionRevision: Long,
        oidcRedirectAuthOwnership: PendingOidcRedirectAuth? = null,
        onSessionRevisionChanged: ((Long) -> Unit)? = null,
    ): CompleteAuthResult {
        val completeAuth = signIn.auth
        val (pendingWalletSelectionId, pendingSessionRevision) =
            withOptionalOidcRedirectAuthOwnership(oidcRedirectAuthOwnership) {
                walletSession
                    .markAuthVerified(
                        expiresAt = completeAuth.credential.expiresAt,
                        auth = sessionAuth,
                        walletType = walletType,
                        expiryBounds = signIn.expiryBounds(),
                        requiredRevision = requiredSessionRevision,
                    ).also { (_, revision) -> onSessionRevisionChanged?.invoke(revision) }
            }
        val pendingSnapshot =
            withOptionalOidcRedirectAuthOwnership(oidcRedirectAuthOwnership) {
                walletSession.requireRevision(pendingSessionRevision)
                walletSession.requireSnapshot().also {
                    markCredentialReadLocked(readAt = signIn.sentAt)
                    scheduleSessionExpiryLocked(it, pendingSessionRevision)
                }
            }
        val pendingSignerAddress = requireNotNull(pendingSnapshot.signerAddress) { "No active signer" }
        val pendingSignerKeyType = pendingSnapshot.signerKeyType
        return try {
            val wallets = walletsFromAuthResponse(completeAuth, pendingSessionRevision)
            withOptionalOidcRedirectAuthOwnership(oidcRedirectAuthOwnership) {
                walletSession.requireRevision(pendingSessionRevision)
            }
            if (walletSelection == WalletSelectionBehavior.Manual) {
                CompleteAuthResult.WalletSelection(
                    pendingSelection =
                        PendingWalletSelection(
                            walletType = walletType,
                            wallets = wallets.filter { it.type == walletType },
                            claimableWallets = completeAuth.claimableWallets.filter { it.type == walletType },
                            credential = completeAuth.credential,
                            selectWalletAction = { walletId ->
                                useWalletForPendingSelection(
                                    pendingWalletSelectionId = pendingWalletSelectionId,
                                    signerAddress = pendingSignerAddress,
                                    signerKeyType = pendingSignerKeyType,
                                    walletId = walletId,
                                )
                            },
                            createAndSelectWalletAction = { reference ->
                                createWalletForPendingSelection(
                                    pendingWalletSelectionId = pendingWalletSelectionId,
                                    signerAddress = pendingSignerAddress,
                                    signerKeyType = pendingSignerKeyType,
                                    walletType = walletType,
                                    reference = reference,
                                )
                            },
                            claimAndSelectWalletAction = { walletId ->
                                claimWalletForPendingSelection(
                                    pendingWalletSelectionId = pendingWalletSelectionId,
                                    signerAddress = pendingSignerAddress,
                                    signerKeyType = pendingSignerKeyType,
                                    walletId = walletId,
                                )
                            },
                        ),
                )
            } else {
                // Owned wallet first, then a claimable (preallocated) one, then a new wallet.
                val ownedWallet = wallets.firstOrNull { it.type == walletType }
                val claimableWallet =
                    if (ownedWallet == null) completeAuth.claimableWallets.firstOrNull { it.type == walletType } else null
                val selected =
                    when {
                        ownedWallet != null -> {
                            useWalletForCurrentSession(
                                walletId = ownedWallet.id,
                                requiredSessionRevision = pendingSessionRevision,
                                oidcRedirectAuthOwnership = oidcRedirectAuthOwnership,
                                onSessionRevisionChanged = onSessionRevisionChanged,
                            )
                        }

                        claimableWallet != null -> {
                            claimWalletForCurrentSession(
                                walletId = claimableWallet.id,
                                requiredSessionRevision = pendingSessionRevision,
                                oidcRedirectAuthOwnership = oidcRedirectAuthOwnership,
                                onSessionRevisionChanged = onSessionRevisionChanged,
                            )
                        }

                        else -> {
                            createWalletForCurrentSession(
                                walletType = walletType,
                                reference = null,
                                requiredSessionRevision = pendingSessionRevision,
                                oidcRedirectAuthOwnership = oidcRedirectAuthOwnership,
                                onSessionRevisionChanged = onSessionRevisionChanged,
                            )
                        }
                    }
                CompleteAuthResult.WalletSelected(
                    wallet = selected.wallet,
                    wallets = if (ownedWallet == null) wallets + selected.wallet else wallets,
                    credential = completeAuth.credential,
                    claimableWallets = completeAuth.claimableWallets.filter { it.id != claimableWallet?.id },
                )
            }
        } catch (throwable: CancellationException) {
            if (oidcRedirectAuthOwnership == null) {
                clearSessionAfterFailure(requiredSessionRevision = pendingSessionRevision)
            }
            throw throwable
        } catch (throwable: Throwable) {
            if (oidcRedirectAuthOwnership == null) {
                clearSessionAfterFailure(requiredSessionRevision = pendingSessionRevision)
            }
            throw throwable
        }
    }

    private fun <T> withOptionalOidcRedirectAuthOwnership(
        pending: PendingOidcRedirectAuth?,
        block: () -> T,
    ): T =
        synchronized(runtime.lifecycleLock) {
            if (pending == null) {
                block()
            } else {
                withOidcRedirectAuthOwnership(pending, block)
            }
        }

    private suspend fun restorePendingOidcRedirectAuth(
        pending: PendingOidcRedirectAuth,
        requiredSessionRevision: Long,
    ): Long =
        withOidcRedirectAuthOwnership(pending) {
            walletSession.requireRevision(requiredSessionRevision)
            val currentSignerAddress = signer.existingCredentialId()
            check(currentSignerAddress != null && currentSignerAddress == pending.signerAddress) {
                "OIDC redirect auth signer mismatch"
            }
            check(pending.signerKeyType == signer.signingAlgorithm) {
                "OIDC redirect auth signer mismatch"
            }
            walletSession.restore(
                OMSWalletSessionSnapshot(
                    challenge = pending.challenge,
                    verifier = pending.verifier,
                    signerAddress = pending.signerAddress,
                    signerKeyType = pending.signerKeyType,
                ),
                requiredRevision = requiredSessionRevision,
            )
        }

    private fun persistCurrentSession(requiredSessionRevision: Long) {
        synchronized(runtime.lifecycleLock) {
            val snapshot = walletSession.requireSnapshot(requiredSessionRevision)
            clearLatestSessionExpiredEventLocked()
            try {
                sessionStore?.save(snapshot.copy(guestSigner = signer.usesGuest))
            } catch (throwable: Throwable) {
                throw OMSWalletStorageException(
                    message = "Failed to persist wallet session",
                    cause = throwable,
                )
            }
            scheduleSessionExpiryLocked(snapshot, requiredSessionRevision)
            publishSessionChangeLocked(SessionChange.Activation)
        }
    }

    /**
     * Signs [message] with the currently selected wallet on [network].
     */
    suspend fun signMessage(
        network: Network,
        message: String,
    ): String =
        runOMSWalletOperation(OMSWalletOperation.WalletSignMessage) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletSignMessage)
            activeSession.requireWalletType(WalletType.Ethereum)
            gateway.signMessage(
                walletId = activeSession.walletId,
                network = network,
                message = message,
                requiredSessionRevision = activeSession.revision,
            )
        }

    /** Signs [message] with the currently selected Solana wallet. */
    suspend fun signSolanaMessage(message: String): String =
        runOMSWalletOperation(OMSWalletOperation.WalletSignSolanaMessage) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletSignSolanaMessage)
            activeSession.requireWalletType(WalletType.Solana)
            gateway.signSolanaMessage(
                walletId = activeSession.walletId,
                message = message,
                requiredSessionRevision = activeSession.revision,
            )
        }

    /**
     * Signs EIP-712 [typedData] with the currently selected wallet on [network].
     * [typedData] is a JSON object, or a JSON string that holds one. It is sent as a string, so large
     * integers stay exact.
     */
    suspend fun signTypedData(
        network: Network,
        typedData: JsonElement,
    ): String =
        runOMSWalletOperation(OMSWalletOperation.WalletSignTypedData) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletSignTypedData)
            activeSession.requireWalletType(WalletType.Ethereum)
            gateway.signTypedData(
                walletId = activeSession.walletId,
                network = network,
                typedData = typedData,
                requiredSessionRevision = activeSession.revision,
            )
        }

    /**
     * Validates [signature] for [message] through the public wallet RPC.
     * Pass the `0x` [walletAddress] to verify any Ethereum wallet without a
     * session; when it is omitted, the active Ethereum wallet's address is used.
     */
    suspend fun isValidMessageSignature(
        network: Network,
        message: String,
        signature: String,
        walletAddress: String? = null,
    ): Boolean =
        runOMSWalletOperation(OMSWalletOperation.WalletIsValidMessageSignature) {
            gateway.isValidMessageSignature(
                walletAddress = verifierWalletAddress(walletAddress, WalletType.Ethereum, OMSWalletOperation.WalletIsValidMessageSignature),
                network = network,
                message = message,
                signature = signature,
            )
        }

    /**
     * Validates [signature] for a Solana [message] through the public wallet
     * RPC. Pass the base58 [walletAddress] to verify any Solana wallet without a
     * session; when it is omitted, the active Solana wallet's address is used.
     */
    suspend fun isValidSolanaMessageSignature(
        message: String,
        signature: String,
        walletAddress: String? = null,
    ): Boolean =
        runOMSWalletOperation(OMSWalletOperation.WalletIsValidSolanaMessageSignature) {
            gateway.isValidSolanaMessageSignature(
                walletAddress =
                    verifierWalletAddress(
                        walletAddress,
                        WalletType.Solana,
                        OMSWalletOperation.WalletIsValidSolanaMessageSignature,
                    ),
                message = message,
                signature = signature,
            )
        }

    /**
     * Validates [signature] for EIP-712 [typedData] through the public
     * wallet RPC. Pass the `0x` [walletAddress] to verify any Ethereum wallet
     * without a session; when it is omitted, the active Ethereum wallet's address
     * is used.
     */
    suspend fun isValidTypedDataSignature(
        network: Network,
        typedData: JsonElement,
        signature: String,
        walletAddress: String? = null,
    ): Boolean =
        runOMSWalletOperation(OMSWalletOperation.WalletIsValidTypedDataSignature) {
            gateway.isValidTypedDataSignature(
                walletAddress =
                    verifierWalletAddress(
                        walletAddress,
                        WalletType.Ethereum,
                        OMSWalletOperation.WalletIsValidTypedDataSignature,
                    ),
                network = network,
                typedData = typedData,
                signature = signature,
            )
        }

    /** Signs [message] with the currently selected Tron wallet. */
    suspend fun signTronMessage(message: String): String =
        runOMSWalletOperation(OMSWalletOperation.WalletSignTronMessage) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletSignTronMessage)
            activeSession.requireWalletType(WalletType.Tron)
            gateway.signTronMessage(
                walletId = activeSession.walletId,
                message = message,
                requiredSessionRevision = activeSession.revision,
            )
        }

    /**
     * Signs TIP-712 [typedData] with the currently selected Tron wallet. Address
     * values may be Base58Check (`T…`).
     */
    suspend fun signTronTypedData(typedData: JsonElement): String =
        runOMSWalletOperation(OMSWalletOperation.WalletSignTronTypedData) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletSignTronTypedData)
            activeSession.requireWalletType(WalletType.Tron)
            gateway.signTronTypedData(
                walletId = activeSession.walletId,
                typedData = typedData,
                requiredSessionRevision = activeSession.revision,
            )
        }

    /**
     * Validates a Tron [signature] for [message] through the public wallet
     * RPC. Pass the Base58Check [walletAddress] (`T…`) to verify any Tron wallet
     * without a session; when it is omitted, the active Tron wallet's address is
     * used.
     */
    suspend fun isValidTronMessageSignature(
        message: String,
        signature: String,
        walletAddress: String? = null,
    ): Boolean =
        runOMSWalletOperation(OMSWalletOperation.WalletIsValidTronMessageSignature) {
            gateway.isValidTronMessageSignature(
                walletAddress = verifierWalletAddress(walletAddress, WalletType.Tron, OMSWalletOperation.WalletIsValidTronMessageSignature),
                message = message,
                signature = signature,
            )
        }

    /**
     * Validates a Tron [signature] for TIP-712 [typedData] through the
     * public wallet RPC. Pass the Base58Check [walletAddress] (`T…`) to verify
     * any Tron wallet without a session; when it is omitted, the active Tron
     * wallet's address is used.
     */
    suspend fun isValidTronTypedDataSignature(
        typedData: JsonElement,
        signature: String,
        walletAddress: String? = null,
    ): Boolean =
        runOMSWalletOperation(OMSWalletOperation.WalletIsValidTronTypedDataSignature) {
            gateway.isValidTronTypedDataSignature(
                walletAddress =
                    verifierWalletAddress(
                        walletAddress,
                        WalletType.Tron,
                        OMSWalletOperation.WalletIsValidTronTypedDataSignature,
                    ),
                typedData = typedData,
                signature = signature,
            )
        }

    /**
     * Returns the address to verify against: [walletAddress] when provided (it
     * must not be blank), otherwise the active wallet's address.
     */
    private suspend fun verifierWalletAddress(
        walletAddress: String?,
        walletType: WalletType,
        operation: OMSWalletOperation,
    ): String {
        if (walletAddress != null) {
            require(walletAddress.isNotBlank()) { "walletAddress must not be empty" }
            if (walletType == WalletType.Ethereum) requireEvmWalletAddress(walletAddress)
            return walletAddress
        }
        return activeVerifierWalletAddress(walletType, operation)
    }

    /**
     * Returns the active wallet's address for signature verification. Requires an
     * active session (not a usable credential) and rejects a wallet of another
     * family before any request.
     */
    private suspend fun activeVerifierWalletAddress(
        walletType: WalletType,
        operation: OMSWalletOperation,
    ): String {
        val activeSession = requireActiveWalletSession(operation, requireCredential = false)
        activeSession.requireWalletType(walletType)
        return activeSession.walletAddress
    }

    /**
     * Sends a transaction from the currently selected wallet on [network].
     *
     * This overload sends [value] to [to] without calldata. [mode] defaults to
     * [TransactionMode.Relayer].
     *
     * Main error codes: [OMSWalletErrorCode.FeeOptionNotSelected] (nothing was sent),
     * [OMSWalletErrorCode.TransactionExecutionUnconfirmed] (check [getTransactionStatus], do not resend) and
     * [OMSWalletErrorCode.TransactionStatusLookupFailed].
     *
     * @return the transaction. One that failed on chain is returned with [TransactionStatus.Failed], not thrown.
     */
    suspend fun sendTransaction(
        network: Network,
        to: String,
        value: BigInteger,
        mode: TransactionMode = TransactionMode.Relayer,
        waitForStatus: Boolean = true,
        statusPolling: TransactionStatusPollingOptions? = null,
        selectFeeOption: FeeOptionSelector? = null,
    ): SendTransactionResponse =
        sendTransaction(
            network = network,
            request =
                SendTransactionRequest(
                    to = to,
                    value = value,
                    mode = mode,
                ),
            selectFeeOption = selectFeeOption,
            waitForStatus = waitForStatus,
            statusPolling = statusPolling,
        )

    /**
     * Sends a transaction from the currently selected wallet on [network].
     *
     * If the prepared transaction returns fee options, [selectFeeOption] is
     * called before execution. When no selector is provided, the first required
     * fee option is used, or no fee option when the transaction is sponsored.
     *
     * Main error codes: [OMSWalletErrorCode.FeeOptionNotSelected] (nothing was sent),
     * [OMSWalletErrorCode.TransactionExecutionUnconfirmed] (check [getTransactionStatus], do not resend) and
     * [OMSWalletErrorCode.TransactionStatusLookupFailed].
     *
     * @return the transaction. One that failed on chain is returned with [TransactionStatus.Failed], not thrown.
     */
    suspend fun sendTransaction(
        network: Network,
        request: SendTransactionRequest,
        waitForStatus: Boolean = true,
        statusPolling: TransactionStatusPollingOptions? = null,
        selectFeeOption: FeeOptionSelector? = null,
    ): SendTransactionResponse =
        runOMSWalletOperation(OMSWalletOperation.WalletSendTransaction) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletSendTransaction)
            activeSession.requireWalletType(WalletType.Ethereum)
            require(request.value.signum() >= 0) { "Transaction value must be non-negative" }
            requireValidAddressChecksum(request.to, "to")
            val prepared =
                gateway.prepareEthereumTransaction(
                    walletId = activeSession.walletId,
                    network = network,
                    request = request,
                    requiredSessionRevision = activeSession.revision,
                )
            executePreparedTransaction(
                enrichFeeOptions = { feeOptions -> enrichFeeOptionsWithBalances(network, activeSession.walletAddress, feeOptions) },
                prepared = prepared,
                requiredSessionRevision = activeSession.revision,
                selectFeeOption = selectFeeOption,
                waitForStatus = waitForStatus,
                statusPolling = statusPolling,
            )
        }

    /**
     * Sends a native SOL or SPL token transfer from the selected Solana wallet.
     *
     * Main error codes: [OMSWalletErrorCode.FeeOptionNotSelected] (nothing was sent),
     * [OMSWalletErrorCode.TransactionExecutionUnconfirmed] (check [getTransactionStatus], do not resend) and
     * [OMSWalletErrorCode.TransactionStatusLookupFailed].
     *
     * @return the transaction. One that failed on chain is returned with [TransactionStatus.Failed], not thrown.
     */
    suspend fun sendSolanaTransfer(
        network: SolanaNetwork,
        asset: String,
        to: String,
        amount: BigInteger,
        mode: TransactionMode = TransactionMode.Relayer,
        waitForStatus: Boolean = true,
        statusPolling: TransactionStatusPollingOptions? = null,
        selectFeeOption: FeeOptionSelector? = null,
    ): SendTransactionResponse =
        runOMSWalletOperation(OMSWalletOperation.WalletSendSolanaTransfer) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletSendSolanaTransfer)
            activeSession.requireWalletType(WalletType.Solana)
            require(amount.signum() >= 0) { "Transfer amount must be non-negative" }
            val prepared =
                gateway.prepareSolanaTransfer(
                    walletId = activeSession.walletId,
                    network = network,
                    asset = asset,
                    to = to,
                    amount = amount,
                    mode = mode,
                    requiredSessionRevision = activeSession.revision,
                )
            executePreparedTransaction(
                enrichFeeOptions = { feeOptions -> enrichSolanaFeeOptionsWithBalances(network, activeSession.walletAddress, feeOptions) },
                prepared = prepared,
                requiredSessionRevision = activeSession.revision,
                selectFeeOption = selectFeeOption,
                waitForStatus = waitForStatus,
                statusPolling = statusPolling,
            )
        }

    /**
     * Sends a Tron transaction from the selected Tron wallet. Tron wallets are
     * EOAs and always execute in native mode.
     *
     * [to] is a Base58Check address (`T…`) and [value] is in sun
     * (1 TRX = 1,000,000 sun). Omitting [data] sends a plain TRX transfer; any
     * [data] value, including `"0x"`, makes the transaction a contract call, and
     * `"0x"` calls the contract's payable fallback.
     *
     * [maxBurn] caps the TRX, in sun, the transaction may burn: its bandwidth, any account
     * activation and its whole `fee_limit`. The wallet service lowers a call's `fee_limit` to fit, refuses a cap
     * that cannot fit, and refuses Execute if current prices no longer fit it. The SDK sends nothing
     * unless the quote confirms a worst case within the cap.
     *
     * Main error codes: [OMSWalletErrorCode.FeeOptionNotSelected] (nothing was sent),
     * [OMSWalletErrorCode.TransactionExecutionUnconfirmed] (check [getTransactionStatus], do not resend) and
     * [OMSWalletErrorCode.TransactionStatusLookupFailed].
     *
     * @return the transaction. One that failed on chain is returned with [TransactionStatus.Failed], not thrown.
     */
    suspend fun sendTronTransaction(
        network: TronNetwork,
        to: String,
        value: BigInteger = BigInteger.ZERO,
        data: String? = null,
        waitForStatus: Boolean = true,
        statusPolling: TransactionStatusPollingOptions? = null,
        selectFeeOption: FeeOptionSelector? = null,
        maxBurn: BigInteger? = null,
    ): SendTransactionResponse =
        runOMSWalletOperation(OMSWalletOperation.WalletSendTronTransaction) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletSendTronTransaction)
            activeSession.requireWalletType(WalletType.Tron)
            require(value.signum() >= 0) { "Transaction value must be non-negative" }
            requireValidTronMaxBurn(maxBurn)
            val prepared =
                gateway.prepareTronTransaction(
                    walletId = activeSession.walletId,
                    network = network,
                    to = to,
                    value = value,
                    data = data,
                    maxBurn = maxBurn,
                    requiredSessionRevision = activeSession.revision,
                )
            prepared.requireTronMaxBurnFits(maxBurn)
            executePreparedTransaction(
                enrichFeeOptions = { feeOptions -> enrichTronFeeOptionsWithBalances(network, activeSession.walletAddress, feeOptions) },
                prepared = prepared,
                requiredSessionRevision = activeSession.revision,
                selectFeeOption = selectFeeOption,
                waitForStatus = waitForStatus,
                statusPolling = statusPolling,
            )
        }

    /**
     * Calls a state-changing Tron contract function from the selected Tron
     * wallet in native mode. The wallet service ABI-encodes [args];
     * address-typed arguments accept Base58Check (`T…`) addresses.
     *
     * [contractAddress] is a Base58Check address. [method] is the function name
     * only, such as `"transfer"`; the wallet service builds the signature from
     * the [args] types. [maxBurn] caps the TRX, in sun, the call may burn, as for
     * [sendTronTransaction].
     *
     * Main error codes: [OMSWalletErrorCode.FeeOptionNotSelected] (nothing was sent),
     * [OMSWalletErrorCode.TransactionExecutionUnconfirmed] (check [getTransactionStatus], do not resend) and
     * [OMSWalletErrorCode.TransactionStatusLookupFailed].
     *
     * @return the transaction. One that failed on chain is returned with [TransactionStatus.Failed], not thrown.
     */
    suspend fun callTronContract(
        network: TronNetwork,
        contractAddress: String,
        method: String,
        args: List<AbiArg>? = null,
        waitForStatus: Boolean = true,
        statusPolling: TransactionStatusPollingOptions? = null,
        selectFeeOption: FeeOptionSelector? = null,
        maxBurn: BigInteger? = null,
    ): SendTransactionResponse =
        runOMSWalletOperation(OMSWalletOperation.WalletCallTronContract) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletCallTronContract)
            activeSession.requireWalletType(WalletType.Tron)
            requireContractMethodName(method)
            requireValidTronMaxBurn(maxBurn)
            val prepared =
                gateway.prepareTronContractCall(
                    walletId = activeSession.walletId,
                    network = network,
                    contract = contractAddress,
                    method = method,
                    args = args,
                    maxBurn = maxBurn,
                    requiredSessionRevision = activeSession.revision,
                )
            prepared.requireTronMaxBurnFits(maxBurn)
            executePreparedTransaction(
                enrichFeeOptions = { feeOptions -> enrichTronFeeOptionsWithBalances(network, activeSession.walletAddress, feeOptions) },
                prepared = prepared,
                requiredSessionRevision = activeSession.revision,
                selectFeeOption = selectFeeOption,
                waitForStatus = waitForStatus,
                statusPolling = statusPolling,
            )
        }

    /**
     * Calls a state-changing smart contract function through the wallet service's
     * prepare/execute flow.
     *
     * [method] is the function name only, such as `"transfer"`; the wallet
     * service builds the signature from the [args] types.
     *
     * Main error codes: [OMSWalletErrorCode.FeeOptionNotSelected] (nothing was sent),
     * [OMSWalletErrorCode.TransactionExecutionUnconfirmed] (check [getTransactionStatus], do not resend) and
     * [OMSWalletErrorCode.TransactionStatusLookupFailed].
     *
     * @return the transaction. One that failed on chain is returned with [TransactionStatus.Failed], not thrown.
     */
    suspend fun callContract(
        network: Network,
        contractAddress: String,
        method: String,
        args: List<AbiArg>? = null,
        mode: TransactionMode = TransactionMode.Relayer,
        waitForStatus: Boolean = true,
        statusPolling: TransactionStatusPollingOptions? = null,
        selectFeeOption: FeeOptionSelector? = null,
    ): SendTransactionResponse =
        runOMSWalletOperation(OMSWalletOperation.WalletCallContract) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletCallContract)
            activeSession.requireWalletType(WalletType.Ethereum)
            requireContractMethodName(method)
            requireValidAddressChecksum(contractAddress, "contractAddress")
            args?.forEachIndexed { index, arg -> requireValidAbiAddressChecksums(arg.type, arg.value, "args[$index]") }
            val prepared =
                gateway.prepareEthereumContractCall(
                    walletId = activeSession.walletId,
                    network = network,
                    contract = contractAddress,
                    method = method,
                    args = args,
                    mode = mode,
                    requiredSessionRevision = activeSession.revision,
                )
            executePreparedTransaction(
                enrichFeeOptions = { feeOptions -> enrichFeeOptionsWithBalances(network, activeSession.walletAddress, feeOptions) },
                prepared = prepared,
                requiredSessionRevision = activeSession.revision,
                selectFeeOption = selectFeeOption,
                waitForStatus = waitForStatus,
                statusPolling = statusPolling,
            )
        }

    /**
     * Returns the current execution status for a prepared or submitted
     * transaction.
     */
    suspend fun getTransactionStatus(txnId: String): TransactionStatusResponse =
        runOMSWalletOperation(OMSWalletOperation.WalletGetTransactionStatus) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletGetTransactionStatus)
            gateway.transactionStatus(txnId, activeSession.revision)
        }

    /** Returns display metadata for a remote credential before the owner approves access. */
    suspend fun inspectRemoteCredential(credentialId: String): RemoteCredentialMetadata =
        runOMSWalletOperation(OMSWalletOperation.WalletInspectRemoteCredential) {
            require(credentialId.isNotBlank()) { "credentialId is required" }
            gateway.inspectRemoteCredential(projectId, credentialId)
        }

    /**
     * Authorizes owner-approved EVM smart-session grants for a remote credential. Omit [sessionId]
     * to create a session; pass an existing session ID to replace that session's grants and
     * requested expiry without changing its signer. The wallet service caps the effective expiry at the remote
     * credential's expiry.
     */
    suspend fun authorizeRemoteAccess(
        credentialId: String,
        network: Network,
        grants: List<SmartSessionGrant>,
        expiresAt: String,
        sessionId: String? = null,
    ): AuthorizedRemoteAccess =
        runOMSWalletOperation(OMSWalletOperation.WalletAuthorizeRemoteAccess) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletAuthorizeRemoteAccess)
            activeSession.requireWalletType(WalletType.Ethereum)
            require(grants.isNotEmpty()) { "At least one grant is required" }
            val result =
                gateway.authorizeRemoteAccess(
                    walletId = activeSession.walletId,
                    credentialId = credentialId,
                    network = network,
                    grants = grants,
                    expiresAt = expiresAt,
                    sessionId = sessionId,
                    requiredSessionRevision = activeSession.revision,
                )
            val current = requireActiveWalletSession(OMSWalletOperation.WalletAuthorizeRemoteAccess)
            check(current.walletId == activeSession.walletId && current.revision == activeSession.revision) {
                "Active wallet session changed"
            }
            result
        }

    /** Returns all access grants, following the service's cursors with the requested [pageSize]. */
    suspend fun listAccess(
        pageSize: UInt? = null,
        type: AccessGrantType? = null,
    ): List<AccessGrant> =
        runOMSWalletOperation(OMSWalletOperation.WalletListAccess) {
            val grants = mutableListOf<AccessGrant>()
            listAccessPages(pageSize = pageSize, type = type).collect { response ->
                grants += response.grants
            }
            grants
        }

    /**
     * Emits credential-access pages for the selected wallet until the wallet service stops
     * returning a cursor.
     */
    fun listAccessPages(
        pageSize: UInt? = null,
        type: AccessGrantType? = null,
    ): Flow<AccessGrantPage> =
        flow {
            val activeSession =
                runOMSWalletOperation(OMSWalletOperation.WalletListAccessPages) {
                    requireActiveWalletSession(OMSWalletOperation.WalletListAccessPages)
                }
            var cursor: String? = null
            do {
                val response =
                    runOMSWalletOperation(OMSWalletOperation.WalletListAccessPages) {
                        requestListAccessPage(
                            pageSize = pageSize,
                            cursor = cursor,
                            type = type,
                            activeSession = activeSession,
                        )
                    }
                emit(response)
                cursor = response.page?.cursor?.takeIf { it.isNotBlank() }
            } while (cursor != null)
        }

    /**
     * Returns one credential-access page for the selected wallet.
     */
    suspend fun listAccessPage(
        pageSize: UInt? = null,
        cursor: String? = null,
        type: AccessGrantType? = null,
    ): AccessGrantPage =
        runOMSWalletOperation(OMSWalletOperation.WalletListAccessPage) {
            requestListAccessPage(
                pageSize,
                cursor,
                type,
                requireActiveWalletSession(OMSWalletOperation.WalletListAccessPage),
            )
        }

    private suspend fun requestListAccessPage(
        pageSize: UInt?,
        cursor: String?,
        type: AccessGrantType?,
        activeSession: ActiveWalletSession,
    ): AccessGrantPage =
        gateway.listAccessPage(
            walletId = activeSession.walletId,
            page = accessPage(pageSize, cursor),
            type = type,
            requiredSessionRevision = activeSession.revision,
        )

    /** Returns one owner-visible smart-session and checks that it belongs to the active wallet. */
    suspend fun getRemoteAccessSession(sessionId: String): RemoteAccessSession =
        runOMSWalletOperation(OMSWalletOperation.WalletGetRemoteAccessSession) {
            require(sessionId.isNotBlank()) { "sessionId is required" }
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletGetRemoteAccessSession)
            val session = gateway.getRemoteAccessSession(sessionId, activeSession.revision)
            require(session.walletId == activeSession.walletId) {
                "Session does not belong to the active wallet"
            }
            session
        }

    /** Returns grant usage for an owner-visible smart session on [network]. */
    suspend fun getRemoteAccessSessionUsage(
        sessionId: String,
        network: Network,
    ): List<SmartSessionGrantUsage> =
        runOMSWalletOperation(OMSWalletOperation.WalletGetRemoteAccessSessionUsage) {
            require(sessionId.isNotBlank()) { "sessionId is required" }
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletGetRemoteAccessSessionUsage)
            gateway.getRemoteAccessSessionUsage(
                sessionId = sessionId,
                network = network,
                requiredSessionRevision = activeSession.revision,
            )
        }

    /**
     * Returns an ID token for the currently selected wallet.
     */
    suspend fun getIdToken(
        ttlSeconds: UInt? = null,
        customClaims: Map<String, JsonElement>? = null,
    ): String =
        runOMSWalletOperation(OMSWalletOperation.WalletGetIdToken) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletGetIdToken)
            gateway.getIdToken(
                walletId = activeSession.walletId,
                ttlSeconds = ttlSeconds,
                customClaims = customClaims,
                requiredSessionRevision = activeSession.revision,
            )
        }

    /**
     * Revokes one access grant from the selected wallet. Use [listAccess] or [listAccessPage] to
     * find the direct or remote grant. Omit [sessionId] for a direct grant; for a remote grant,
     * pass its session ID to revoke exactly that session.
     */
    suspend fun revokeAccess(
        credentialId: String,
        sessionId: String? = null,
    ): Unit =
        runOMSWalletOperation(OMSWalletOperation.WalletRevokeAccess) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletRevokeAccess)
            // A guest wallet's only direct binding is the guest key's own; revoking it loses the wallet.
            if (sessionId == null && synchronized(runtime.lifecycleLock) { walletSession.snapshot()?.auth } is OMSWalletGuestSessionAuth) {
                throw OMSWalletValidationException(
                    operation = OMSWalletOperation.WalletRevokeAccess,
                    message =
                        "A guest cannot revoke its own access: the guest wallet would be lost. " +
                            "Use signOut to keep it or deleteGuestAccount to discard it.",
                )
            }
            gateway.revokeAccess(
                walletId = activeSession.walletId,
                targetCredentialId = credentialId,
                sessionId = sessionId,
                requiredSessionRevision = activeSession.revision,
            )
        }

    private suspend fun requireActiveWalletSession(
        operation: OMSWalletOperation?,
        requireCredential: Boolean = true,
    ): ActiveWalletSession =
        refreshingLocalExpiry(operation) { expiry ->
            checkActiveWalletSession(operation, requireCredential, expiry)
        }

    private fun checkActiveWalletSession(
        operation: OMSWalletOperation?,
        requireCredential: Boolean,
        expiry: LocalExpiry,
    ): ActiveWalletSession {
        val activeSession =
            synchronized(runtime.lifecycleLock) {
                val snapshot =
                    walletSession.snapshot()
                        ?: throw OMSWalletSessionException(operation = operation)
                val revision = walletSession.revision()
                if (expiry != LocalExpiry.Confirmed && snapshot.isExpired(runtime.now())) {
                    if (expiry == LocalExpiry.Read) throw LocallyExpiredSession(revision)
                    expireSessionLocked(snapshot, revision)
                    return@synchronized null
                }
                val wallet =
                    snapshot.wallet
                        ?: throw OMSWalletSessionException(
                            operation = operation,
                            message = "No wallet selected. Call selectWallet or createAndSelectWallet on the pending selection.",
                        )
                if (requireCredential) {
                    requireActiveCredentialLocked(revision, snapshot)
                }
                ActiveWalletSession(wallet, revision)
            }
        return activeSession
            ?: throw OMSWalletSessionException(
                code = OMSWalletErrorCode.SessionExpired,
                operation = operation,
                message = "Wallet session expired",
            )
    }

    private suspend fun requireWalletSelectionOrActiveSession(requiredSessionRevision: Long? = null): Long =
        refreshingLocalExpiry(operation = null) { expiry ->
            checkWalletSelectionOrActiveSession(requiredSessionRevision, expiry)
        }

    private fun checkWalletSelectionOrActiveSession(
        requiredSessionRevision: Long?,
        expiry: LocalExpiry,
    ): Long {
        val revision =
            synchronized(runtime.lifecycleLock) {
                requiredSessionRevision?.let(walletSession::requireRevision)
                val snapshot = walletSession.requireSnapshot()
                val currentRevision = walletSession.revision()
                if (expiry != LocalExpiry.Confirmed && snapshot.isExpired(runtime.now())) {
                    if (expiry == LocalExpiry.Read) throw LocallyExpiredSession(currentRevision)
                    expireSessionLocked(snapshot, currentRevision)
                    return@synchronized null
                }
                if (snapshot.walletId.isNullOrBlank() && snapshot.expiresAt.isNullOrBlank()) {
                    throw OMSWalletSessionException()
                }
                requireActiveCredentialLocked(currentRevision, snapshot)
                currentRevision
            }
        return revision
            ?: throw OMSWalletSessionException(
                code = OMSWalletErrorCode.SessionExpired,
                message = "Wallet session expired",
            )
    }

    private fun requireActiveCredentialLocked(
        requiredSessionRevision: Long,
        snapshot: OMSWalletSessionSnapshot = walletSession.requireSnapshot(requiredSessionRevision),
    ) {
        val actualSignerAddress = signer.existingCredentialId()
        if (
            actualSignerAddress == null ||
            actualSignerAddress != snapshot.signerAddress ||
            snapshot.signerKeyType != signer.signingAlgorithm
        ) {
            endSessionWithMismatchedSignerLocked(snapshot, requiredSessionRevision, actualSignerAddress)
        }
    }

    /**
     * Ends a session whose signer no longer holds its key and throws. It ended on its own when its
     * stored record is still its own while the signer holds no key (an expiry or a rejection elsewhere
     * cleared the key) or its expiry passed: it ends as expired, keeping the record, and throws
     * `SessionExpired`. Otherwise another sign-in replaced its key: it is cleared and throws
     * `SessionMissing`.
     */
    private fun endSessionWithMismatchedSignerLocked(
        snapshot: OMSWalletSessionSnapshot?,
        requiredSessionRevision: Long,
        signerAddress: String?,
    ): Nothing {
        if (snapshot?.wallet != null && endedOnItsOwnLocked(snapshot, signerAddress)) {
            val now = runtime.now()
            val expiredAt = if (snapshot.isExpired(now)) null else OMSWalletIsoTimestamps.formatEpochMillis(now)
            if (expireSessionLocked(snapshot, requiredSessionRevision, expiredAt)) {
                throw OMSWalletSessionException(
                    code = OMSWalletErrorCode.SessionExpired,
                    message = "Wallet session expired",
                )
            }
        }
        clearSessionUnlocked(
            clearOidcRedirectAuth = true,
            operation = null,
            throwOnFailure = false,
            requiredSessionRevision = requiredSessionRevision,
        )
        throw OMSWalletSessionException()
    }

    private fun scheduleSessionExpiryLocked(
        snapshot: OMSWalletSessionSnapshot,
        requiredSessionRevision: Long,
    ) {
        walletSession.requireRevision(requiredSessionRevision)
        clearSessionExpiryTaskLocked()
        val expiresAt = snapshot.expiresAtEpochMillis() ?: return
        scheduleSessionExpiryTimerLocked(maxOf(0L, expiresAt - runtime.now()), requiredSessionRevision)
    }

    private fun scheduleSessionExpiryTimerLocked(
        delayMillis: Long,
        requiredSessionRevision: Long,
    ) {
        clearSessionExpiryTaskLocked()
        runtime.sessionExpiryTask =
            runtime.sessionExpiryScheduler.schedule(delayMillis) {
                runtime.sessionChangeDispatcher.dispatch {
                    onSessionExpiryTimer(requiredSessionRevision)
                }
            }
    }

    private fun clearSessionExpiryTaskLocked() {
        runtime.sessionExpiryTask.also { runtime.sessionExpiryTask = null }?.cancel()
    }

    /** Sign-in: the session's expiry was read by a request sent at [readAt], so both refresh clocks restart. */
    private fun markCredentialReadLocked(readAt: Long) {
        runtime.credentialReadAt = readAt
        runtime.credentialRefreshAttemptedAt = runtime.now()
    }

    /**
     * Restore: the stored expiry was read by an earlier process, which may have sent requests after
     * that read, so no read is recorded. No refresh is recorded either, so the first successful
     * signed request reads the expiry when the restore read has not.
     */
    private fun markSessionRestoredLocked() {
        runtime.credentialReadAt = null
        runtime.credentialRefreshAttemptedAt = null
    }

    /** Runs a session check; when it finds the session locally expired, refreshes the expiry first. */
    private suspend fun <T> refreshingLocalExpiry(
        operation: OMSWalletOperation?,
        check: (LocalExpiry) -> T,
    ): T {
        val locallyExpired =
            try {
                return check(LocalExpiry.Read)
            } catch (expired: LocallyExpiredSession) {
                expired
            }
        // Past its lifetime cap the session has ended, whatever WaaS would say.
        val capPassed =
            synchronized(runtime.lifecycleLock) {
                val snapshot = walletSession.snapshot()
                if (walletSession.revision() != locallyExpired.revision || snapshot?.hasPassedLifetimeCap(runtime.now()) != true) {
                    false
                } else {
                    expireSessionLocked(snapshot, locallyExpired.revision)
                    true
                }
            }
        if (capPassed) {
            if (guestSessionContinues(locallyExpired.revision)) return check(LocalExpiry.Confirmed)
            throw OMSWalletSessionException(
                code = OMSWalletErrorCode.SessionExpired,
                operation = operation,
                message = "Wallet session expired",
            )
        }
        when (val outcome = refreshSessionCredential(locallyExpired.revision, background = false)) {
            is CredentialRefreshOutcome.Unavailable -> {
                val cause = outcome.cause
                // The read never left this client (its deadline passed first): a request error.
                throw if (cause is SignedRequestNotSentException && operation != null) cause.toOMSWalletException(operation) else cause
            }

            CredentialRefreshOutcome.Ended -> {
                if (guestSessionContinues(locallyExpired.revision)) return check(LocalExpiry.Confirmed)
                throw OMSWalletSessionException(
                    code = OMSWalletErrorCode.SessionExpired,
                    operation = operation,
                    message = "Wallet session expired",
                )
            }

            CredentialRefreshOutcome.Refreshed -> {
                if (isGuestSession(locallyExpired.revision)) return check(LocalExpiry.Confirmed)
            }

            else -> {
                Unit
            }
        }
        return check(LocalExpiry.End)
    }

    private fun launchCredentialRefresh(
        requiredSessionRevision: Long,
        onOutcome: (CredentialRefreshOutcome) -> Unit = {},
    ) {
        try {
            runtime.credentialRefreshLauncher.launch {
                onOutcome(
                    refreshSessionCredential(requiredSessionRevision, background = true),
                )
            }
        } catch (_: Throwable) {
            // Background refresh is best effort; local expiry stays in effect.
        }
    }

    /**
     * Reads the session credential's current expiry from WaaS. Concurrent callers for the same
     * session share one request, and the result is applied only while that session is current.
     *
     * An awaited refresh is bounded like a signed request, from when its caller starts waiting:
     * for the credential's turn, for a refresh another caller started, and for GetCredential
     * itself. When the bound passes first, the outcome is [CredentialRefreshOutcome.Unavailable]
     * with a not-sent error, and the session is kept.
     */
    private suspend fun refreshSessionCredential(
        requiredSessionRevision: Long,
        background: Boolean,
        deadline: SignedRequestDeadline? = null,
    ): CredentialRefreshOutcome {
        val awaitedDeadline = if (background) null else deadline ?: SignedRequestDeadline(signedRequestTimeoutMillis)
        var owner = false
        val inFlight =
            synchronized(runtime.lifecycleLock) {
                if (
                    walletSession.revision() != requiredSessionRevision ||
                    walletSession.snapshot()?.expiresAt.isNullOrBlank()
                ) {
                    return CredentialRefreshOutcome.Stale
                }
                runtime.credentialRefresh?.takeIf { it.revision == requiredSessionRevision }
                    ?: CredentialRefreshInFlight(requiredSessionRevision, CompletableDeferred()).also {
                        runtime.credentialRefresh = it
                        owner = true
                    }
            }
        if (!owner) {
            val shared =
                if (awaitedDeadline == null) {
                    inFlight.result.await()
                } else {
                    awaitedDeadline.within { inFlight.result.await() }
                        ?: return CredentialRefreshOutcome.Unavailable(
                            SignedRequestNotSentException(
                                TimeoutException("Credential refresh timed out waiting for the refresh in flight"),
                            ),
                        )
                }
            // An awaited check must not settle for a background attempt that was skipped.
            return if (shared == CredentialRefreshOutcome.Busy && awaitedDeadline != null) {
                refreshSessionCredential(requiredSessionRevision, background = false, deadline = awaitedDeadline)
            } else {
                shared
            }
        }
        val outcome =
            try {
                val credentialId = signingCredentialId()
                val hasTurn =
                    if (awaitedDeadline == null) {
                        runtime.signedRequestGate.tryBeginRefresh(credentialId)
                    } else {
                        runtime.signedRequestGate.beginRefresh(credentialId, awaitedDeadline)
                        true
                    }
                if (!hasTurn) {
                    CredentialRefreshOutcome.Busy
                } else {
                    try {
                        if (awaitedDeadline == null) {
                            requestCredentialRefresh(requiredSessionRevision)
                        } else {
                            // GetCredential takes the remaining time of the same deadline.
                            withContext(awaitedDeadline) { requestCredentialRefresh(requiredSessionRevision) }
                        }
                    } finally {
                        runtime.signedRequestGate.endRefresh(credentialId)
                    }
                }
            } catch (throwable: Throwable) {
                CredentialRefreshOutcome.Unavailable(throwable)
            }
        synchronized(runtime.lifecycleLock) {
            if (runtime.credentialRefresh === inFlight) {
                runtime.credentialRefresh = null
            }
        }
        if (outcome is CredentialRefreshOutcome.Unavailable && outcome.cause is CancellationException) {
            // Only the owner was cancelled: waiters that need an answer retry, background ones skip.
            inFlight.result.complete(CredentialRefreshOutcome.Busy)
            throw outcome.cause
        }
        inFlight.result.complete(outcome)
        return outcome
    }

    private suspend fun requestCredentialRefresh(requiredSessionRevision: Long): CredentialRefreshOutcome {
        synchronized(runtime.lifecycleLock) {
            runtime.credentialRefreshAttemptedAt = runtime.now()
        }
        val expiresAt =
            try {
                gateway.getCredential(requiredSessionRevision).expiresAt
            } catch (throwable: CancellationException) {
                throw throwable
            } catch (throwable: WebRpcError) {
                if (throwable.errorKind == ErrorKind.UNAUTHORIZED) {
                    // GetCredential involves no wallet, so 7207 means WaaS revoked this credential: a guest
                    // signs in again with its key, and the session ends only if that fails.
                    endSessionRejectedByServer(requiredSessionRevision)
                    return CredentialRefreshOutcome.Ended
                }
                // A guest session outlives a KeyNotFound or KeyExpired: it is signing in again.
                if (throwable.errorKind in CREDENTIAL_ENDED && isGuestSession(requiredSessionRevision)) {
                    return CredentialRefreshOutcome.Ended
                }
                return CredentialRefreshOutcome.Unavailable(throwable)
            } catch (throwable: WebRpcTransportException) {
                return when (val cause = throwable.cause.let { (it as? SignedRequestNotSentException)?.cause ?: it }) {
                    is OMSWalletSessionException -> {
                        if (cause.code == OMSWalletErrorCode.SessionExpired) {
                            CredentialRefreshOutcome.Ended
                        } else {
                            CredentialRefreshOutcome.Stale
                        }
                    }

                    is SessionRevisionChangedException -> {
                        CredentialRefreshOutcome.Stale
                    }

                    else -> {
                        CredentialRefreshOutcome.Unavailable(throwable)
                    }
                }
            } catch (_: SessionRevisionChangedException) {
                return CredentialRefreshOutcome.Stale
            } catch (throwable: Throwable) {
                return CredentialRefreshOutcome.Unavailable(throwable)
            }
        return synchronized(runtime.lifecycleLock) {
            if (walletSession.revision() != requiredSessionRevision) {
                return@synchronized CredentialRefreshOutcome.Stale
            }
            if (OMSWalletIsoTimestamps.parseEpochMillis(expiresAt) == null) {
                return@synchronized CredentialRefreshOutcome.Unavailable(
                    OMSWalletResponseException(message = "Credential expiry response is invalid"),
                )
            }
            val updated =
                walletSession.updateExpiresAt(expiresAt, requiredSessionRevision)
                    ?: return@synchronized CredentialRefreshOutcome.Stale
            if (updated.wallet != null) {
                try {
                    sessionStore?.save(updated.copy(guestSigner = signer.usesGuest))
                } catch (_: Throwable) {
                    // The in-memory expiry is still current; the next refresh persists it again.
                }
            }
            runtime.credentialReadAt = runtime.now()
            scheduleSessionExpiryLocked(updated, requiredSessionRevision)
            publishSessionChangeLocked(SessionChange.ExpiryUpdated)
            CredentialRefreshOutcome.Refreshed
        }
    }

    /** Whether [credentialId] signs the current verified session; switching wallets keeps it. */
    private fun isCurrentSessionCredentialLocked(credentialId: String): Boolean {
        val snapshot = walletSession.snapshot() ?: return false
        return snapshot.signerAddress == credentialId && !snapshot.expiresAt.isNullOrBlank()
    }

    /**
     * Ends the session signed by [credentialId] when WaaS rejects it (7202 KeyNotFound, 7203
     * KeyExpired). Returns whether the session continues: a guest session signs in again instead.
     */
    private fun endSessionRejectedForCredential(credentialId: String): Boolean {
        val revision =
            synchronized(runtime.lifecycleLock) {
                if (!isCurrentSessionCredentialLocked(credentialId)) return false
                walletSession.revision()
            }
        endSessionRejectedByServer(revision)
        return synchronized(runtime.lifecycleLock) {
            walletSession.revision() == revision && walletSession.snapshot() != null
        }
    }

    /**
     * Ends the session when WaaS rejects its credential (7202 KeyNotFound, 7203 KeyExpired, or 7207
     * Unauthorized from GetCredential). A guest session signs in again with its key instead.
     */
    private fun endSessionRejectedByServer(requiredSessionRevision: Long) {
        synchronized(runtime.lifecycleLock) {
            if (walletSession.revision() != requiredSessionRevision) return
            val snapshot = walletSession.snapshot() ?: return
            if (!expireSessionLocked(snapshot, requiredSessionRevision)) {
                // Without a parseable expiry there is no expiry to report; still end the session.
                clearSessionUnlocked(
                    clearOidcRedirectAuth = true,
                    operation = null,
                    throwOnFailure = false,
                    requiredSessionRevision = requiredSessionRevision,
                )
            }
        }
    }

    /** After a successful authenticated call, refreshes the expiry in the background when due. */
    private fun refreshCredentialIfDue(requiredSessionRevision: Long) {
        val due =
            synchronized(runtime.lifecycleLock) {
                val attemptedAt = runtime.credentialRefreshAttemptedAt
                runtime.credentialRefresh == null &&
                    walletSession.revision() == requiredSessionRevision &&
                    (attemptedAt == null || runtime.now() - attemptedAt >= CREDENTIAL_REFRESH_INTERVAL_MILLIS)
            }
        if (due) {
            launchCredentialRefresh(requiredSessionRevision)
        }
    }

    /** A sign-out or new sign-in makes an earlier expiry old news, whether or not a change is published. */
    private fun clearLatestSessionExpiredEventLocked() {
        runtime.latestExpiredChange = null
    }

    /**
     * Expiry timer: at local expiry, ends a session whose lifetime cap has passed, or whose expiry
     * WaaS cannot extend (a pending wallet selection), and otherwise
     * reads its expiry once the app is in the foreground: WaaS may have extended it.
     */
    private fun onSessionExpiryTimer(requiredSessionRevision: Long) {
        synchronized(runtime.lifecycleLock) {
            if (walletSession.revision() != requiredSessionRevision) return
            val snapshot = walletSession.snapshot() ?: return
            val now = runtime.now()
            if (!snapshot.isExpired(now)) {
                scheduleSessionExpiryLocked(snapshot, requiredSessionRevision)
                return
            }
            if (snapshot.wallet == null || snapshot.hasPassedLifetimeCap(now)) {
                expireSessionLocked(snapshot, requiredSessionRevision)
                return
            }
        }
        readSessionExpiryInForeground(requiredSessionRevision)
    }

    /** Ends [snapshot]'s session as expired and returns whether it did (it needs a parseable expiry). */
    private fun expireSessionLocked(
        snapshot: OMSWalletSessionSnapshot,
        requiredSessionRevision: Long,
        expiredAt: String? = null,
        reauthenticateGuest: Boolean = true,
    ): Boolean {
        snapshot.toExpiredSession(expiredAt) ?: return false
        // A guest signs in again with its key instead: the session continues, unannounced.
        if (reauthenticateGuest && startGuestReauthLocked(snapshot, requiredSessionRevision)) return true
        if (!walletSession.clear(requiredSessionRevision)) {
            return false
        }
        clearSessionExpiryTaskLocked()
        cancelSessionReadLocked()
        runtime.sessionReadRevision = null
        runtime.sessionReadRetryDelayMillis = null
        try {
            oidcRedirectAuthStore?.clear()
        } catch (_: Throwable) {
            // The expiry is published even when redirect-state cleanup fails.
        }
        runtime.pendingEmailLink = null
        try {
            // Only this session's key: a newer sign-in may already have stored another.
            releaseSessionKeyLocked(snapshot.auth, endedOnItsOwn = true, credentialId = snapshot.signerAddress)
        } catch (_: Throwable) {
            // The expiry is published even when credential cleanup fails.
        }
        return recordSessionExpiredLocked(snapshot, expiredAt)
    }

    /** Publishes that [snapshot]'s session expired; false without a parseable expiry. */
    private fun recordSessionExpiredLocked(
        snapshot: OMSWalletSessionSnapshot,
        expiredAt: String? = null,
    ): Boolean {
        val expired = snapshot.toExpiredSession(expiredAt) ?: return false
        publishSessionChangeLocked(SessionChange.Expired(expired))
        return true
    }

    /**
     * Signs in as a guest, with no account: the wallet service identifies the guest by a key kept on this device
     * in its own Android Keystore slot, apart from the session key. The guest's wallet of
     * [walletType] is used again on later guest sign-ins on this device; a new one is created the
     * first time.
     *
     * The guest key signs in again by itself when the session's credential ends; the session
     * expires only if that fails. Signing out keeps the guest key and its wallets for the next guest sign-in;
     * [deleteGuestAccount] discards them. Link an account ([startEmailLink], [linkOidcIdToken],
     * [startOidcRedirectLink]) to keep the wallets beyond this device: the session switches to that
     * account.
     *
     * Fails with [OMSWalletErrorCode.GuestWalletUnreachable], like linking from a guest session, only when the
     * wallet service reports the guest wallet gone (7300) or no longer the guest's (7301). An account may own it
     * already, so offer account sign-in before [deleteGuestAccount], which starts a new guest. Any
     * other failure to reach it is the usual request error and keeps the guest key and record; retry
     * it. A stored guest record that cannot be read fails with [OMSWalletErrorCode.StorageError] before any wallet
     * is used or created.
     */
    suspend fun signInAsGuest(walletType: WalletType = WalletType.Ethereum): WalletActivationResult =
        runOMSWalletOperation(OMSWalletOperation.WalletSignInAsGuest) {
            val operation = OMSWalletOperation.WalletSignInAsGuest
            require(walletType != WalletType.UNKNOWN_DEFAULT) { "walletType must be a known wallet type" }
            if (signer.guest == null || guestAccountStore == null) {
                throw OMSWalletValidationException(
                    operation = operation,
                    message = "Guest sign-in needs a guest credential signer and guest account storage",
                )
            }
            var ownedSessionRevision =
                synchronized(runtime.lifecycleLock) {
                    runtime.initialized = true
                    checkNotNull(
                        clearSessionUnlocked(
                            clearOidcRedirectAuth = true,
                            operation = operation,
                            throwOnFailure = true,
                            requiredSessionRevision = null,
                        ),
                    ) { "Unable to start wallet auth" }.also { signer.usesGuest = true }
                }
            try {
                val record = loadGuestRecord(operation)
                val lifetimeSeconds = DEFAULT_SESSION_LIFETIME_SECONDS.toUInt()
                val commitment = gateway.commitDeviceVerifier(ownedSessionRevision)
                ownedSessionRevision =
                    synchronized(runtime.lifecycleLock) {
                        walletSession.replaceForPendingAuth(
                            challenge = commitment.challenge,
                            verifier = commitment.verifier,
                            signerAddress = checkNotNull(signer.existingCredentialId()),
                            signerKeyType = signer.signingAlgorithm,
                            requiredRevision = ownedSessionRevision,
                        )
                    }
                val sentAt = runtime.now()
                val auth = gateway.completeDeviceAuth(commitment.verifier, lifetimeSeconds, ownedSessionRevision)
                requireDeviceIdentity(auth)
                val signIn = SignInCompletion(auth, sentAt, lifetimeSeconds)
                ownedSessionRevision =
                    synchronized(runtime.lifecycleLock) {
                        val (_, revision) =
                            walletSession.markAuthVerified(
                                expiresAt = auth.credential.expiresAt,
                                auth = OMSWalletGuestSessionAuth,
                                walletType = walletType,
                                expiryBounds = signIn.expiryBounds(),
                                requiredRevision = ownedSessionRevision,
                            )
                        markCredentialReadLocked(readAt = sentAt)
                        scheduleSessionExpiryLocked(walletSession.requireSnapshot(revision), revision)
                        revision
                    }
                val storedWalletId = record?.walletIds?.get(walletType.wireValue)
                val wallet =
                    if (storedWalletId != null) {
                        // Never a new wallet in its place: the guest's funds are in this one.
                        try {
                            requestUseWallet(storedWalletId, ownedSessionRevision)
                        } catch (throwable: WebRpcError) {
                            // Only WaaS saying the wallet is gone or not the guest's; other failures stay request errors.
                            if (throwable.errorKind !in WALLET_NOT_REACHABLE) throw throwable
                            throw guestWalletUnreachable(operation, throwable)
                        }
                    } else {
                        val owned = walletsFromAuthResponse(auth, ownedSessionRevision).firstOrNull { it.type == walletType }
                        owned?.let { requestUseWallet(it.id, ownedSessionRevision) }
                            ?: requestCreateWallet(walletType, null, ownedSessionRevision)
                    }
                synchronized(runtime.lifecycleLock) {
                    walletSession.requireRevision(ownedSessionRevision)
                    saveGuestRecord(record, walletType, wallet.id, operation)
                    val selectedSessionRevision = walletSession.selectWallet(wallet, ownedSessionRevision)
                    persistSelectedWallet(wallet, selectedSessionRevision)
                }
            } catch (throwable: Throwable) {
                clearSessionAfterFailure(requiredSessionRevision = ownedSessionRevision)
                throw throwable
            }
        }

    /** The failure for a redirect callback that carries the provider's [error]. */
    private fun providerFailure(
        error: String,
        description: String?,
        operation: OMSWalletOperation,
    ): OMSWalletException =
        if (error == "access_denied" || error == "user_cancelled_authorize") {
            OMSWalletRequestException(
                code = OMSWalletErrorCode.SignInCancelled,
                operation = operation,
                retryable = false,
                message = "The sign-in was cancelled.",
            )
        } else {
            OMSWalletValidationException(
                operation = operation,
                message = description ?: "OIDC provider returned error: $error",
            )
        }

    /**
     * Discards the guest: ends a guest session, deletes the guest key and forgets the guest's
     * wallets, which nobody can reach afterwards unless an account was linked to them. After an
     * upgrade the guest key signs the linked account's session and is deleted when that session
     * ends instead.
     */
    suspend fun deleteGuestAccount(): Unit =
        runOMSWalletOperation(OMSWalletOperation.WalletDeleteGuestAccount) {
            val operation = OMSWalletOperation.WalletDeleteGuestAccount
            synchronized(runtime.lifecycleLock) {
                runtime.initialized = true
                val snapshot = walletSession.snapshot()
                if (snapshot?.auth is OMSWalletGuestSessionAuth || (signer.usesGuest && snapshot?.wallet == null)) {
                    clearSessionUnlocked(
                        clearOidcRedirectAuth = true,
                        operation = operation,
                        throwOnFailure = true,
                        requiredSessionRevision = null,
                    )
                }
                try {
                    if (!signer.usesGuest) signer.guest?.clear()
                    guestAccountStore?.clear()
                } catch (throwable: Throwable) {
                    throw OMSWalletStorageException(
                        operation = operation,
                        message = "Guest account cleanup failed",
                        cause = throwable,
                    )
                }
            }
        }

    /** The identities linked to the active wallet, the signed-in one marked [LinkedAccount.isCaller]. */
    suspend fun listAccounts(): List<LinkedAccount> =
        runOMSWalletOperation(OMSWalletOperation.WalletListAccounts) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletListAccounts)
            val accounts = mutableListOf<LinkedAccount>()
            var cursor: String? = null
            do {
                val (page, nextCursor) = gateway.listAccounts(activeSession.walletId, cursor, activeSession.revision)
                synchronized(runtime.lifecycleLock) { walletSession.requireRevision(activeSession.revision) }
                accounts += page
                cursor = nextCursor
            } while (cursor != null)
            accounts
        }

    /**
     * Sends a one-time code to [email] to link it to the active wallet; pass the code to
     * [completeEmailLink]. Linking needs a sign-in less than 10 minutes old: [OMSWalletErrorCode.StepUpRequired]
     * otherwise, after which the user signs in again. A guest signs in again by itself.
     */
    suspend fun startEmailLink(email: String): Unit =
        runOMSWalletOperation(OMSWalletOperation.WalletStartEmailLink) {
            val operation = OMSWalletOperation.WalletStartEmailLink
            val activeSession = requireActiveWalletSession(operation)
            synchronized(runtime.lifecycleLock) { runtime.pendingEmailLink = null }
            val walletIds = linkWalletIds(activeSession, operation)
            val response = gateway.commitEmailVerifier(email, activeSession.revision, AuthPurpose.Link)
            synchronized(runtime.lifecycleLock) {
                walletSession.requireRevision(activeSession.revision)
                runtime.pendingEmailLink =
                    PendingEmailLink(
                        email = email,
                        verifier = response.verifier,
                        challenge = response.challenge,
                        walletIds = walletIds,
                        sessionRevision = activeSession.revision,
                    )
            }
        }

    /**
     * Links the email [startEmailLink] sent [code] to. The signed-in identity stays signed in; a
     * guest session switches to the email account.
     */
    suspend fun completeEmailLink(code: String): Unit =
        runOMSWalletOperation(OMSWalletOperation.WalletCompleteEmailLink) {
            val operation = OMSWalletOperation.WalletCompleteEmailLink
            val attempt =
                synchronized(runtime.lifecycleLock) {
                    runtime.pendingEmailLink?.takeIf { it.sessionRevision == walletSession.revision() }
                } ?: throw OMSWalletSessionException(operation = operation, message = NO_PENDING_EMAIL_LINK)
            val activeSession = requireActiveWalletSession(operation)
            if (activeSession.revision != attempt.sessionRevision) {
                throw OMSWalletSessionException(operation = operation, message = NO_PENDING_EMAIL_LINK)
            }
            // The same hashed answer as email sign-in: WaaS checks sha256(challenge + code).
            val answer = WalletAuthChallenge.hashAnswer(challenge = attempt.challenge, code = code)
            try {
                linkAccount(
                    walletIds = attempt.walletIds,
                    proof = AccountLinkProof(IdentityType.Email, AuthMode.OTP, attempt.verifier, answer),
                    authOf = { OMSWalletEmailSessionAuth(email = it.email ?: attempt.email) },
                    activeSession = activeSession,
                    operation = operation,
                )
            } catch (throwable: Throwable) {
                // A used commitment or an unverifiable answer cannot be retried with this code; a
                // wrong code can.
                if (throwable !is CancellationException) {
                    val failure = throwable.toOMSWalletException(operation)
                    if (failure.code == OMSWalletErrorCode.AuthCommitmentConsumed || failure is OMSWalletAttestationException) {
                        synchronized(runtime.lifecycleLock) {
                            if (runtime.pendingEmailLink === attempt) runtime.pendingEmailLink = null
                        }
                    }
                }
                throw throwable
            }
            synchronized(runtime.lifecycleLock) {
                if (runtime.pendingEmailLink === attempt) runtime.pendingEmailLink = null
            }
        }

    /**
     * Links the identity of an app-provided OIDC ID token to the active wallet, like
     * [signInWithOidcIdToken] verifies it for sign-in. A guest session switches to that account.
     */
    suspend fun linkOidcIdToken(
        idToken: String,
        issuer: String,
        audience: String,
    ): Unit =
        runOMSWalletOperation(OMSWalletOperation.WalletLinkOidcIdToken) {
            val operation = OMSWalletOperation.WalletLinkOidcIdToken
            val activeSession = requireActiveWalletSession(operation)
            val walletIds = linkWalletIds(activeSession, operation)
            val commitment =
                gateway.commitOidcIdTokenVerifier(
                    idToken = idToken,
                    issuer = issuer,
                    audience = audience,
                    requiredSessionRevision = activeSession.revision,
                    purpose = AuthPurpose.Link,
                )
            linkAccount(
                walletIds = walletIds,
                proof = AccountLinkProof(IdentityType.OIDC, AuthMode.IDToken, commitment.verifier, idToken),
                authOf = { oidcIdTokenSessionAuth(issuer, null, null, it) },
                activeSession = activeSession,
                operation = operation,
            )
        }

    /**
     * Starts a redirect that links the provider account to the active wallet; pass the callback
     * URL to [handleOidcRedirectLinkCallback].
     *
     * This overload uses an OMS relay provider. [handleOidcRedirectCallback] ignores the callback.
     */
    suspend fun startOidcRedirectLink(
        provider: OmsRelayOidcProvider,
        omsRelayReturnUri: String,
        loginHint: String? = null,
    ): StartOidcRedirectAuthResult =
        runOMSWalletOperation(OMSWalletOperation.WalletStartOidcRedirectLink) {
            startOidcRedirectLink(resolveOidcRedirect(provider, omsRelayReturnUri), loginHint, emptyMap())
        }

    /**
     * Starts a redirect that links the provider account to the active wallet; pass the callback
     * URL to [handleOidcRedirectLinkCallback].
     *
     * This overload uses a caller-configured provider, such as [CustomOidcProviderConfig.xOAuth].
     */
    suspend fun startOidcRedirectLink(
        provider: CustomOidcProviderConfig,
        loginHint: String? = null,
        authorizeParams: Map<String, String> = emptyMap(),
    ): StartOidcRedirectAuthResult =
        runOMSWalletOperation(OMSWalletOperation.WalletStartOidcRedirectLink) {
            startOidcRedirectLink(resolveOidcRedirect(provider), loginHint, authorizeParams)
        }

    private suspend fun startOidcRedirectLink(
        redirect: ResolvedOidcRedirect,
        loginHint: String?,
        authorizeParams: Map<String, String>,
    ): StartOidcRedirectAuthResult {
        val operation = OMSWalletOperation.WalletStartOidcRedirectLink
        val redirectAuthStore =
            requireNotNull(oidcRedirectAuthStore) { "OIDC redirect link requires an OIDC redirect auth store" }
        val activeSession = requireActiveWalletSession(operation)
        val walletIds = linkWalletIds(activeSession, operation)
        val response =
            gateway.commitOidcRedirectVerifier(
                identityType = RedirectWaasTypes.identityType(redirect.identityType),
                issuer = redirect.issuer,
                clientId = redirect.clientId,
                redirectUri = redirect.uris.oauthRedirectUri,
                authMode = RedirectWaasTypes.authMode(redirect.authMode),
                requiredSessionRevision = activeSession.revision,
                purpose = AuthPurpose.Link,
            )
        val nonce = oidcNonceGenerator()
        val state = OidcRedirectAuth.encodeState(nonce = nonce, scope = projectId, redirectUri = redirect.uris.stateRedirectUri)
        val pending =
            synchronized(runtime.lifecycleLock) {
                walletSession.requireRevision(activeSession.revision)
                PendingOidcRedirectAuth(
                    verifier = response.verifier,
                    challenge = response.challenge,
                    nonce = nonce,
                    authMode = redirect.authMode,
                    identityType = redirect.identityType,
                    redirectUri = redirect.uris.expectedCallbackUri,
                    issuer = redirect.issuer,
                    provider = redirect.providerName ?: builtInOidcProviderForIssuer(redirect.issuer),
                    providerLabel = redirect.providerLabel ?: builtInOidcProviderLabelForIssuer(redirect.issuer),
                    projectId = projectId,
                    walletType = activeSession.wallet.type.wireValue,
                    walletSelection = null,
                    sessionLifetimeSeconds = null,
                    signerAddress = checkNotNull(signer.existingCredentialId()),
                    signerKeyType = signer.signingAlgorithm,
                    linkWalletIds = walletIds,
                )
            }
        try {
            saveNewPendingOidcRedirectAuth(redirectAuthStore, pending, activeSession.revision)
        } catch (throwable: SessionRevisionChangedException) {
            throw throwable
        } catch (throwable: Throwable) {
            throw OMSWalletStorageException(
                operation = operation,
                message = "OIDC redirect link state persistence failed",
                cause = throwable,
            )
        }
        return StartOidcRedirectAuthResult(
            authorizationUrl =
                OidcRedirectAuth.buildAuthorizationUrl(
                    authorizationUrl = redirect.authorizationUrl,
                    clientId = redirect.clientId,
                    scopes = redirect.scopes,
                    redirectUri = redirect.uris.oauthRedirectUri,
                    state = state,
                    challenge = response.challenge,
                    usePkce = redirect.authMode.usesPkce,
                    loginHint = loginHintForProvider(redirect.issuer, loginHint),
                    authorizeParams = redirect.providerAuthorizeParams + authorizeParams,
                ),
        )
    }

    /**
     * Completes a redirect [startOidcRedirectLink] started. Returns false when [callbackUrl] is not
     * that redirect's callback or that callback is already being handled. A guest session switches to
     * the linked account.
     */
    suspend fun handleOidcRedirectLinkCallback(callbackUrl: String?): Boolean =
        runOMSWalletOperation(OMSWalletOperation.WalletHandleOidcRedirectLinkCallback) {
            val operation = OMSWalletOperation.WalletHandleOidcRedirectLinkCallback
            if (callbackUrl.isNullOrBlank()) return@runOMSWalletOperation false
            val parsed = runCatching { OidcRedirectAuth.parseCallbackUrl(callbackUrl) }
            if (parsed.getOrNull()?.hasOidcResponse == false) return@runOMSWalletOperation false
            val redirectAuthStore = oidcRedirectAuthStore ?: return@runOMSWalletOperation false
            val pending = loadPendingOidcRedirectAuth(redirectAuthStore) ?: return@runOMSWalletOperation false
            val walletIds = pending.linkWalletIds ?: return@runOMSWalletOperation false
            val matchedUrl = if (parsed.isSuccess) callbackUrl else callbackUrl.substringBefore('?')
            if (!OidcRedirectAuth.matchesRedirectUri(matchedUrl, pending.redirectUri)) return@runOMSWalletOperation false
            val callback = parsed.getOrThrow()
            val state = callback.state ?: return@runOMSWalletOperation false
            if (runCatching { OidcRedirectAuth.validateState(state, pending) }.isFailure) return@runOMSWalletOperation false
            val consumed =
                try {
                    consumeOidcRedirectAuth(redirectAuthStore, pending)
                } catch (throwable: Throwable) {
                    throw OMSWalletStorageException(
                        operation = operation,
                        message = "OIDC redirect link state consumption failed",
                        cause = throwable,
                    )
                }
            if (!consumed) return@runOMSWalletOperation false
            try {
                callback.error?.let { error -> throw providerFailure(error, callback.errorDescription, operation) }
                val code = requireNotNull(callback.code) { "OIDC callback URL is missing code" }
                val activeSession = requireActiveWalletSession(operation)
                val signerAddress = synchronized(runtime.lifecycleLock) { signer.existingCredentialId() }
                if (activeSession.walletId !in walletIds || signerAddress != pending.signerAddress) {
                    throw OMSWalletSessionException(
                        operation = operation,
                        message = "The active session changed since the link started",
                    )
                }
                linkAccount(
                    walletIds = walletIds,
                    proof =
                        AccountLinkProof(
                            RedirectWaasTypes.identityType(pending.identityType),
                            RedirectWaasTypes.authMode(pending.authMode),
                            pending.verifier,
                            code,
                        ),
                    authOf = { oidcRedirectSessionAuth(pending, it) },
                    activeSession = activeSession,
                    operation = operation,
                )
                true
            } finally {
                clearPendingOidcRedirectAuthBestEffort(redirectAuthStore, pending)
            }
        }

    /**
     * Removes [identity]'s access to the active wallet. The signed-in identity cannot unlink itself,
     * and a guest cannot unlink anyone. Sessions of that identity already signed in keep their access
     * until they end; revoke them with [listAccess] and [revokeAccess].
     */
    suspend fun unlinkAccount(identity: OMSWalletIdentity): Unit =
        runOMSWalletOperation(OMSWalletOperation.WalletUnlinkAccount) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletUnlinkAccount)
            gateway.unlinkAccount(activeSession.walletId, identity, activeSession.revision)
        }

    private fun requireDeviceIdentity(auth: WalletAuthCompletion) {
        if (auth.identity.type != IdentityType.Device) {
            throw OMSWalletResponseException(message = "Guest sign-in returned a non-device identity")
        }
    }

    private fun loadGuestRecord(operation: OMSWalletOperation): GuestAccountRecord? {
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

    private fun saveGuestRecord(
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

    private fun guestWalletUnreachable(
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

    private fun isGuestSession(requiredSessionRevision: Long): Boolean =
        synchronized(runtime.lifecycleLock) {
            walletSession.revision() == requiredSessionRevision && walletSession.snapshot()?.auth is OMSWalletGuestSessionAuth
        }

    private fun isStillGuest(signInId: Long): Boolean =
        synchronized(runtime.lifecycleLock) {
            walletSession.signInId() == signInId && walletSession.snapshot()?.auth is OMSWalletGuestSessionAuth
        }

    private fun activeWalletIdOf(signInId: Long): String =
        synchronized(runtime.lifecycleLock) {
            walletSession.requireSignIn(signInId)
            checkNotNull(walletSession.snapshot()?.walletId) { "No wallet selected" }
        }

    /**
     * Runs [request] for the sign-in [signInId], again when a wallet switch kept it from being sent.
     * A sign-out or new sign-in fails it.
     */
    private suspend fun <T> onSignIn(
        signInId: Long,
        request: suspend (requiredSessionRevision: Long) -> T,
    ): T {
        while (true) {
            val revision =
                synchronized(runtime.lifecycleLock) {
                    walletSession.requireSignIn(signInId)
                    walletSession.revision()
                }
            try {
                return request(revision)
            } catch (throwable: Throwable) {
                if (!throwable.hasInChain<SessionRevisionChangedException>()) throw throwable
            }
        }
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
    private suspend fun refreshGuestSession(
        signInId: Long,
        linkOperation: OMSWalletOperation? = null,
    ): List<String> {
        val lifetimeSeconds = DEFAULT_SESSION_LIFETIME_SECONDS.toUInt()
        val commitment = onSignIn(signInId) { gateway.commitDeviceVerifier(it) }
        val sentAt = runtime.now()
        val auth = onSignIn(signInId) { gateway.completeDeviceAuth(commitment.verifier, lifetimeSeconds, it) }
        requireDeviceIdentity(auth)
        val bound = mutableListOf<String>()
        if (linkOperation != null) {
            val activeWalletId = activeWalletIdOf(signInId)
            for (walletId in onSignIn(signInId) { walletsFromAuthResponse(auth, it) }.map { it.id }.distinct()) {
                if (walletId == activeWalletId) continue
                try {
                    onSignIn(signInId) { requestUseWallet(walletId, it) }
                    bound += walletId
                } catch (throwable: WebRpcError) {
                    if (throwable.errorKind !in WALLET_NOT_REACHABLE) throw throwable
                }
            }
        }
        var walletId: String
        do {
            walletId = activeWalletIdOf(signInId)
            try {
                onSignIn(signInId) { requestUseWallet(walletId, it) }
            } catch (throwable: WebRpcError) {
                if (linkOperation == null || throwable.errorKind !in WALLET_NOT_REACHABLE) throw throwable
                throw guestWalletUnreachable(linkOperation, throwable)
            }
        } while (walletId != activeWalletIdOf(signInId))
        synchronized(runtime.lifecycleLock) {
            walletSession.requireSignIn(signInId)
            applyRenewedCredential(
                signIn = SignInCompletion(auth, sentAt, lifetimeSeconds),
                sessionAuth = OMSWalletGuestSessionAuth,
                requiredSessionRevision = walletSession.revision(),
                change = SessionChange.ExpiryUpdated,
            )
        }
        return (bound + walletId).distinct()
    }

    /**
     * Stores the credential a sign-in of the guest session's own key returned, keeping the revision.
     * The record is saved first, so a failed save leaves the session as it was. A null [change] leaves
     * publishing to the caller.
     */
    private fun applyRenewedCredential(
        signIn: SignInCompletion,
        sessionAuth: OMSWalletSessionAuth,
        requiredSessionRevision: Long,
        change: SessionChange?,
    ) {
        synchronized(runtime.lifecycleLock) {
            walletSession.requireRevision(requiredSessionRevision)
            val current = walletSession.requireSnapshot(requiredSessionRevision)
            if (current.auth !is OMSWalletGuestSessionAuth) throw SessionRevisionChangedException()
            val renewed =
                current.copy(
                    expiresAt = signIn.auth.credential.expiresAt,
                    auth = sessionAuth,
                    expiryBounds = signIn.expiryBounds(),
                )
            try {
                sessionStore?.save(renewed.copy(guestSigner = signer.usesGuest))
            } catch (throwable: Throwable) {
                throw OMSWalletStorageException(message = "Failed to persist wallet session", cause = throwable)
            }
            val updated =
                walletSession.replaceCredential(
                    expiresAt = signIn.auth.credential.expiresAt,
                    auth = sessionAuth,
                    expiryBounds = signIn.expiryBounds(),
                    requiredRevision = requiredSessionRevision,
                ) ?: throw SessionRevisionChangedException()
            markCredentialReadLocked(readAt = signIn.sentAt)
            clearLatestSessionExpiredEventLocked()
            scheduleSessionExpiryLocked(updated, requiredSessionRevision)
            change?.let(::publishSessionChangeLocked)
        }
    }

    /**
     * Keeps a guest session going past its credential's end by signing in again with the guest key,
     * in the background and once for everyone who needs it. Returns false when [snapshot] is not a
     * guest session its key can continue, so it ends as usual.
     */
    private fun startGuestReauthLocked(
        snapshot: OMSWalletSessionSnapshot,
        requiredSessionRevision: Long,
    ): Boolean {
        if (snapshot.auth !is OMSWalletGuestSessionAuth || !signer.usesGuest || snapshot.walletId == null) return false
        // A key that is gone would sign in as a new guest, who cannot reach this wallet.
        if (runCatching { signer.existingCredentialId() }.getOrNull() != snapshot.signerAddress) return false
        if (walletSession.revision() != requiredSessionRevision) return false
        val signInId = walletSession.signInId()
        if (runtime.guestReauth?.signInId == signInId) return true
        val reauth = GuestReauth(signInId)
        runtime.guestReauth = reauth
        try {
            runtime.credentialRefreshLauncher.launch {
                var continued = false
                try {
                    runtime.guestKeyMutex.withLock {
                        continued =
                            try {
                                // An upgrade that finished first leaves a fresh account session.
                                if (isStillGuest(signInId)) refreshGuestSession(signInId)
                                synchronized(runtime.lifecycleLock) { walletSession.signInId() == signInId }
                            } catch (_: Throwable) {
                                false
                            }
                        synchronized(runtime.lifecycleLock) {
                            if (runtime.guestReauth === reauth) runtime.guestReauth = null
                            if (!continued) endSessionAfterGuestReauthLocked(signInId)
                        }
                    }
                } finally {
                    reauth.continued.complete(continued)
                }
            }
        } catch (_: Throwable) {
            runtime.guestReauth = null
            reauth.continued.complete(false)
            return false
        }
        return true
    }

    /** Ends the session of [signInId] as expired, unless it is no longer the guest's. */
    private fun endSessionAfterGuestReauthLocked(signInId: Long) {
        if (!isStillGuest(signInId)) return
        val revision = walletSession.revision()
        val snapshot = walletSession.snapshot() ?: return
        if (!expireSessionLocked(snapshot, revision, reauthenticateGuest = false)) {
            clearSessionUnlocked(
                clearOidcRedirectAuth = false,
                operation = null,
                throwOnFailure = false,
                requiredSessionRevision = revision,
            )
        }
    }

    /** Waits for a guest re-auth in flight; true when the session of [requiredSessionRevision] continues. */
    private suspend fun guestSessionContinues(requiredSessionRevision: Long): Boolean {
        val reauth = synchronized(runtime.lifecycleLock) { runtime.guestReauth }
        if (reauth != null) return reauth.continued.await()
        // It may have finished already; a re-auth that failed ended the session.
        return synchronized(runtime.lifecycleLock) {
            walletSession.revision() == requiredSessionRevision && walletSession.snapshot() != null
        }
    }

    /**
     * The wallets a link adds the account to: the active wallet, or for a guest every wallet the
     * guest owns, after signing in again so the link passes WaaS's recent-sign-in (step-up) check.
     * An upgrade whose outcome is unknown is checked first: a guest sign-in would take the key back.
     */
    private suspend fun linkWalletIds(
        activeSession: ActiveWalletSession,
        operation: OMSWalletOperation,
    ): List<String> {
        val signInId =
            synchronized(runtime.lifecycleLock) {
                walletSession.requireRevision(activeSession.revision)
                walletSession.signInId()
            }
        if (!isStillGuest(signInId)) return listOf(activeSession.walletId)
        return runtime.guestKeyMutex.withLock {
            unsettledUpgradeOf(signInId)?.let { settleGuestUpgrade(it, operation) }
            if (isStillGuest(signInId)) refreshGuestSession(signInId, operation) else listOf(activeSession.walletId)
        }
    }

    /**
     * Links the verified account to [walletIds]. A guest's session switches to that account, which
     * replaces the guest on its wallets; the guest key keeps signing the session.
     */
    private suspend fun linkAccount(
        walletIds: List<String>,
        proof: AccountLinkProof,
        authOf: (WalletAuthCompletion) -> OMSWalletSessionAuth,
        activeSession: ActiveWalletSession,
        operation: OMSWalletOperation,
    ) {
        val signInId =
            synchronized(runtime.lifecycleLock) {
                walletSession.requireRevision(activeSession.revision)
                walletSession.signInId()
            }
        if (isStillGuest(signInId)) {
            val upgraded =
                runtime.guestKeyMutex.withLock {
                    val unsettled = unsettledUpgradeOf(signInId)
                    if (unsettled != null && settleGuestUpgrade(unsettled, operation)) {
                        return@withLock unsettled.verifier == proof.verifier
                    }
                    if (!isStillGuest(signInId)) return@withLock false
                    upgradeGuest(signInId, walletIds, proof, authOf, operation)
                    true
                }
            if (upgraded) return
        }
        onSignIn(signInId) { gateway.linkAccount(proof, walletIds, it) }
    }

    private fun unsettledUpgradeOf(signInId: Long): UnsettledGuestUpgrade? =
        runtime.unsettledGuestUpgrade?.takeIf { it.signInId == signInId }

    /** Moves the guest's wallets, session and key to the verified account. */
    private suspend fun upgradeGuest(
        signInId: Long,
        walletIds: List<String>,
        proof: AccountLinkProof,
        authOf: (WalletAuthCompletion) -> OMSWalletSessionAuth,
        operation: OMSWalletOperation,
    ) {
        val lifetimeSeconds = DEFAULT_SESSION_LIFETIME_SECONDS.toUInt()

        suspend fun linkAndSwitch(ids: List<String>) {
            val sentAt = runtime.now()
            val unsettled = UnsettledGuestUpgrade(signInId, proof.identityType, proof.verifier, sentAt, lifetimeSeconds, authOf)
            // Marked before it is sent: only a refusal or a stored account session settles it.
            runtime.unsettledGuestUpgrade = unsettled
            val auth =
                try {
                    onSignIn(signInId) { gateway.linkAndSwitchAccount(proof, ids, lifetimeSeconds, it) }
                } catch (throwable: CancellationException) {
                    throw throwable
                } catch (throwable: Throwable) {
                    if (!isUpgradeOutcomeUnknown(throwable)) {
                        runtime.unsettledGuestUpgrade = null
                        throw throwable
                    }
                    // An answer that failed attestation fails the call; the next attempt asks WaaS again.
                    if (throwable.toOMSWalletException(operation) is OMSWalletAttestationException) throw throwable
                    val finished =
                        try {
                            settleGuestUpgrade(unsettled, operation)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Throwable) {
                            false
                        }
                    if (finished) return
                    throw throwable
                }
            finishGuestUpgrade(signInId, SignInCompletion(auth, sentAt, lifetimeSeconds), authOf(auth), false, operation)
        }
        try {
            linkAndSwitch(walletIds)
        } catch (throwable: CancellationException) {
            throw throwable
        } catch (throwable: Throwable) {
            // A guest sign-in after the upgrade would take the key back from the account.
            if (!isStillGuest(signInId)) throw throwable
            // A guest sign-in since the link started leaves its wallets unbound (`Unauthorized`).
            val needsSignIn =
                (throwable as? WebRpcError)?.errorKind == ErrorKind.UNAUTHORIZED ||
                    throwable.toOMSWalletException(operation).code == OMSWalletErrorCode.StepUpRequired
            if (!needsSignIn) throw throwable
            linkAndSwitch(refreshGuestSession(signInId, operation))
        }
    }

    /**
     * Whether WaaS may have committed the upgrade that failed with [throwable]: no answer, a 5xx, an
     * answer not proven to be WaaS's, or a commitment an earlier attempt already used.
     */
    private fun isUpgradeOutcomeUnknown(throwable: Throwable): Boolean {
        if (throwable.hasInChain<SignedRequestNotSentException>() || throwable is SessionRevisionChangedException) return false
        if (throwable !is WebRpcError) return true
        return throwable.errorKind == ErrorKind.COMMITMENT_CONSUMED || throwable.code < 0 || throwable.status >= 500
    }

    /**
     * Asks WaaS whose key signs this session, after an upgrade whose answer was lost, and finishes the
     * upgrade if it is the account's. Returns whether it is. The requests are attested like the upgrade
     * itself: believing a false answer would end with the guest key deleted.
     */
    private suspend fun settleGuestUpgrade(
        unsettled: UnsettledGuestUpgrade,
        operation: OMSWalletOperation,
    ): Boolean {
        val signInId = unsettled.signInId
        val walletId = activeWalletIdOf(signInId)
        onSignIn(signInId) { gateway.useWallet(walletId, it, attested = true) }
        var caller: LinkedAccount? = null
        var cursor: String? = null
        do {
            val (accounts, nextCursor) = onSignIn(signInId) { gateway.listAccounts(walletId, cursor, it, attested = true) }
            caller = accounts.firstOrNull { it.isCaller }
            cursor = nextCursor
        } while (caller == null && cursor != null)
        if (caller?.identity?.type == IdentityType.Device.wireValue) {
            runtime.unsettledGuestUpgrade = null
            return false
        }
        if (caller == null || caller.identity.type != unsettled.identityType.wireValue) {
            throw OMSWalletResponseException(message = "ListAccounts response does not name the linked account")
        }
        val account = caller
        val auth = onSignIn(signInId) { gateway.signInOfCaller(account, it) }
        if (OMSWalletIsoTimestamps.parseEpochMillis(auth.credential.expiresAt) == null) {
            throw OMSWalletResponseException(message = "Credential expiry response is invalid")
        }
        finishGuestUpgrade(
            signInId = signInId,
            signIn = SignInCompletion(auth, unsettled.sentAt, unsettled.lifetimeSeconds),
            sessionAuth = unsettled.authOf(auth),
            walletBound = walletId == activeWalletIdOf(signInId),
            operation = operation,
        )
        return true
    }

    /**
     * Makes the session the account's: stores it, binds the wallet, then publishes the sign-in. WaaS
     * has switched the key, so a wallet that cannot be bound leaves the session the account's.
     */
    private suspend fun finishGuestUpgrade(
        signInId: Long,
        signIn: SignInCompletion,
        sessionAuth: OMSWalletSessionAuth,
        walletBound: Boolean,
        operation: OMSWalletOperation,
    ) {
        synchronized(runtime.lifecycleLock) {
            walletSession.requireSignIn(signInId)
            // Stored before the wallet is bound, so a process killed now does not restore a guest.
            applyRenewedCredential(signIn, sessionAuth, walletSession.revision(), change = null)
            runtime.unsettledGuestUpgrade = null
            runtime.pendingEmailLink = null
            try {
                guestAccountStore?.clear()
            } catch (_: Throwable) {
                // The upgrade stands; a stale guest record only points at wallets the key no longer reaches.
            }
        }
        try {
            // The switch leaves the session's wallet bindings dormant.
            if (!walletBound) bindWalletAfterUpgrade(signInId, operation)
        } finally {
            synchronized(runtime.lifecycleLock) {
                if (walletSession.signInId() == signInId) publishSessionChangeLocked(SessionChange.SignedIn)
            }
        }
    }

    private suspend fun bindWalletAfterUpgrade(
        signInId: Long,
        operation: OMSWalletOperation,
    ) {
        var resends = 0
        while (true) {
            val walletId = activeWalletIdOf(signInId)
            try {
                onSignIn(signInId) { requestUseWallet(walletId, it) }
                if (walletId == activeWalletIdOf(signInId)) return
            } catch (throwable: CancellationException) {
                throw throwable
            } catch (throwable: Throwable) {
                val backoffMillis = UPGRADE_BIND_BACKOFF_MILLIS.getOrNull(resends++)
                if (backoffMillis == null || throwable.toOMSWalletException(operation).retryable != true) throw throwable
                delay(backoffMillis)
            }
        }
    }

    private fun loginHintForProvider(
        issuer: String,
        loginHint: String?,
    ): String? = loginHint.takeIf { issuer == GOOGLE_ISSUER }

    private fun oidcIdTokenSessionAuth(
        issuer: String,
        provider: String?,
        providerLabel: String?,
        completeAuth: WalletAuthCompletion,
    ): OMSWalletOidcSessionAuth {
        val resolvedIssuer = completeAuth.identity.iss?.takeIf { it.isNotBlank() } ?: issuer
        return OMSWalletOidcSessionAuth(
            flow = OMSWalletOidcSessionAuthFlow.IdToken,
            issuer = resolvedIssuer,
            provider = provider ?: builtInOidcProviderForIssuer(resolvedIssuer),
            providerLabel = providerLabel ?: builtInOidcProviderLabelForIssuer(resolvedIssuer),
            email = completeAuth.email,
        )
    }

    private fun oidcRedirectSessionAuth(
        pending: PendingOidcRedirectAuth,
        completeAuth: WalletAuthCompletion,
    ): OMSWalletSessionAuth {
        val resolvedIssuer = completeAuth.identity.iss?.takeIf { it.isNotBlank() } ?: pending.issuer
        if (pending.identityType == OAuthIdentityType.OAuth2) {
            return OMSWalletOAuth2SessionAuth(
                issuer = resolvedIssuer,
                provider = pending.provider,
                providerLabel = pending.providerLabel,
                email = completeAuth.email,
            )
        }
        return OMSWalletOidcSessionAuth(
            flow = OMSWalletOidcSessionAuthFlow.Redirect,
            issuer = resolvedIssuer,
            provider = pending.provider ?: builtInOidcProviderForIssuer(resolvedIssuer),
            providerLabel = pending.providerLabel ?: builtInOidcProviderLabelForIssuer(resolvedIssuer),
            email = completeAuth.email,
        )
    }

    private fun builtInOidcProviderForIssuer(issuer: String): String? =
        when (issuer) {
            GOOGLE_ISSUER -> "google"
            APPLE_ISSUER -> "apple"
            else -> null
        }

    private fun derivedRelayRedirectUri(relayProvider: String): String =
        "${environment.walletApiUrl.trimEnd('/')}/auth/waas/callback/$relayProvider"

    private fun builtInOidcProviderLabelForIssuer(issuer: String): String? =
        when (issuer) {
            GOOGLE_ISSUER -> "Google"
            APPLE_ISSUER -> "Apple"
            else -> null
        }

    private fun requireWaasSessionLifetimeSeconds(sessionLifetimeSeconds: Long): UInt {
        require(sessionLifetimeSeconds in 1L..MAX_SESSION_LIFETIME_SECONDS) {
            "sessionLifetimeSeconds must be an integer between 1 and $MAX_SESSION_LIFETIME_SECONDS"
        }
        return sessionLifetimeSeconds.toUInt()
    }

    /**
     * Whether a session whose signer no longer holds its key ended on its own: its stored record is
     * still its own while the signer holds no key (an expiry or a rejection elsewhere cleared it), or
     * its expiry passed. Otherwise another sign-in replaced its key.
     */
    private fun endedOnItsOwnLocked(
        snapshot: OMSWalletSessionSnapshot,
        signerAddress: String?,
    ): Boolean {
        if (snapshot.isExpired(runtime.now())) return true
        if (signerAddress != null) return false
        val stored = runCatching { sessionStore?.load() }.getOrNull()
        return stored != null && stored.signerAddress == snapshot.signerAddress
    }

    private fun authorizeSignedRequest(
        requiredSessionRevision: Long,
        allowCredentialCreation: Boolean,
        endpoint: String,
        body: String,
    ): SignedRequestAuthorization =
        synchronized(runtime.lifecycleLock) {
            walletSession.requireRevision(requiredSessionRevision)
            val snapshot = walletSession.snapshot()
            val expectedSignerAddress = snapshot?.signerAddress
            val actualSignerAddress =
                if (allowCredentialCreation && snapshot == null) {
                    signer.credentialId()
                } else {
                    signer.existingCredentialId()
                }
            if (
                actualSignerAddress == null ||
                (!expectedSignerAddress.isNullOrBlank() && expectedSignerAddress != actualSignerAddress) ||
                (snapshot?.signerKeyType != null && snapshot.signerKeyType != signer.signingAlgorithm)
            ) {
                endSessionWithMismatchedSignerLocked(snapshot, requiredSessionRevision, actualSignerAddress)
            }
            // Sign-in requests run before WaaS has verified the credential.
            val usesSessionCredential = !snapshot?.expiresAt.isNullOrBlank()
            // The nonce is stored before it is used; a failed write is the device's storage, not the session.
            val nonce =
                try {
                    signer.nextNonce()
                } catch (throwable: Exception) {
                    throw OMSWalletStorageException(message = "Failed to persist the request nonce", cause = throwable)
                }
            val preimage =
                WalletRequestSigner.buildWalletRequestPreimage(
                    endpoint = endpoint,
                    nonce = nonce,
                    scope = projectId,
                    payload = body,
                    requestPathPrefix = WaasApi.basePath,
                )
            SignedRequestAuthorization(
                walletSignatureHeader =
                    WalletRequestSigner.buildWalletSignatureHeader(
                        signingAlgorithm = signer.signingAlgorithm,
                        scope = projectId,
                        credentialId = actualSignerAddress,
                        nonce = nonce,
                        signature = signer.sign(preimage),
                    ),
                usesSessionCredential = usesSessionCredential,
                credentialId = actualSignerAddress,
            )
        }

    /**
     * Executes [prepared]. [enrichFeeOptions] adds the wallet's balances to the
     * fee options; it is only called when the caller passes [selectFeeOption].
     */
    private suspend fun executePreparedTransaction(
        enrichFeeOptions: suspend (List<FeeOption>) -> List<FeeOptionWithBalance>,
        prepared: PreparedWalletTransaction,
        requiredSessionRevision: Long,
        selectFeeOption: FeeOptionSelector?,
        waitForStatus: Boolean,
        statusPolling: TransactionStatusPollingOptions?,
    ): SendTransactionResponse {
        if (waitForStatus) {
            requireValidTransactionStatusPollingOptions(
                statusPolling ?: defaultStatusPolling,
            )
        }
        val feeOption =
            when {
                prepared.sponsored -> {
                    selectFeeOption?.select(emptyList())
                    null
                }

                prepared.feeOptions.isEmpty() -> {
                    throw IllegalArgumentException(
                        "No fee options available for unsponsored transaction",
                    )
                }

                selectFeeOption == null -> {
                    prepared.feeOptions.defaultSelection()
                }

                else -> {
                    val options = enrichFeeOptions(prepared.feeOptions)
                    selectFeeOption.select(options) ?: throw OMSWalletTransactionException(
                        code = OMSWalletErrorCode.FeeOptionNotSelected,
                        retryable = false,
                        message =
                            if (selectFeeOption === FeeOptionSelector.firstAvailable) {
                                "No offered fee option is covered by the balance found for this wallet. Nothing was sent. " +
                                    "If the wallet has funds, try again."
                            } else {
                                "No fee option was selected. Nothing was sent."
                            },
                    )
                }
            }
        val executed = executeWithResends(prepared.txnId, feeOption, requiredSessionRevision)
        if (!waitForStatus) {
            return SendTransactionResponse(
                txnId = prepared.txnId,
                status = executed.status,
                txnHash = null,
                statusResolution = TransactionStatusResolution.NotRequested,
            )
        }
        val status =
            waitForTransactionStatus(
                txnId = prepared.txnId,
                fallbackStatus = executed.status,
                options = statusPolling ?: defaultStatusPolling,
                requiredSessionRevision = requiredSessionRevision,
            )
        return SendTransactionResponse(
            txnId = prepared.txnId,
            status = status.response.status,
            txnHash = status.response.txnHash,
            statusResolution = status.resolution,
        )
    }

    /**
     * Sends `Execute` for [txnId] and sends it again, with the same [txnId], while its outcome is
     * unknown: no WaaS answer (transport failure or timeout), TransactionBroadcastFailed (7311), or a
     * 5xx. WaaS never executes one [txnId] twice. A first answer that refuses the transaction before
     * submission, or TransactionSimulationFailed (7314), fails as a request error; any other end is
     * [OMSWalletErrorCode.TransactionExecutionUnconfirmed] with [txnId]. A resend runs only while the
     * session that sent the first request is still current.
     */
    private suspend fun executeWithResends(
        txnId: String,
        feeOption: FeeOptionSelection?,
        requiredSessionRevision: Long,
    ): ExecutedWalletTransaction {
        var lastUnconfirmed: OMSWalletException? = null
        for (attempt in 0..EXECUTE_RESEND_BACKOFF_MILLIS.size) {
            if (attempt > 0) {
                transactionStatusDelay(EXECUTE_RESEND_BACKOFF_MILLIS[attempt - 1])
                // A resend must not run under a session that ended, replaced, or switched the one that sent first.
                if (synchronized(runtime.lifecycleLock) { walletSession.revision() } != requiredSessionRevision) break
            }
            try {
                return gateway.execute(txnId, feeOption, requiredSessionRevision)
            } catch (throwable: CancellationException) {
                throw throwable
            } catch (throwable: Throwable) {
                val notSent = (throwable as? WebRpcTransportException)?.cause as? SignedRequestNotSentException
                val sdkError = (notSent?.let { it.cause ?: it } ?: throwable).toOMSWalletException(OMSWalletOperation.WalletExecute)
                if (attempt == 0) {
                    // The first request never left this client, so nothing was submitted.
                    if (notSent != null) throw sdkError
                    // WaaS rejected the session credential before running Execute.
                    if (sdkError.code == OMSWalletErrorCode.SessionExpired) throw sdkError
                    // WaaS refused Execute before submitting anything; on 7314 it closed the transaction as failed.
                    if (throwable is WebRpcError &&
                        (
                            throwable.errorKind == ErrorKind.TRANSACTION_SIMULATION_FAILED ||
                                throwable.errorKind in EXECUTE_REFUSED_BEFORE_SUBMISSION
                        )
                    ) {
                        throw sdkError
                    }
                }
                lastUnconfirmed = sdkError
                // Any other WaaS answer is final for this txnId, and after an earlier send it settles
                // only this request, since that send may still land.
                val waasAnswered = throwable is WebRpcError && throwable.code >= 0
                if (waasAnswered &&
                    (throwable as WebRpcError).errorKind != ErrorKind.TRANSACTION_BROADCAST_FAILED &&
                    (sdkError.status ?: 0) < 500
                ) {
                    break
                }
            }
        }
        val sdkError = checkNotNull(lastUnconfirmed)
        throw OMSWalletTransactionException(
            code = OMSWalletErrorCode.TransactionExecutionUnconfirmed,
            operation = OMSWalletOperation.WalletExecute,
            status = sdkError.status,
            txnId = txnId,
            retryable = false,
            upstreamError = sdkError.upstreamError,
            message = "Transaction execution failed before status could be confirmed",
            cause = sdkError,
        )
    }

    private fun accessPage(
        pageSize: UInt?,
        cursor: String?,
    ): Page? =
        if (pageSize == null && cursor == null) {
            null
        } else {
            Page(limit = pageSize, cursor = cursor)
        }

    /** Balances only describe the fee options, so a failed lookup leaves them without; cancellation still stops the send. */
    private suspend fun <T> balancesOrNull(lookup: suspend () -> T): T? =
        try {
            lookup()
        } catch (throwable: CancellationException) {
            throw throwable
        } catch (_: Throwable) {
            null
        }

    private suspend fun enrichFeeOptionsWithBalances(
        network: Network,
        walletAddress: String,
        feeOptions: List<FeeOption>,
    ): List<FeeOptionWithBalance> {
        val contractAddresses =
            feeOptions
                .mapNotNull { it.token.contractAddress?.normalizeAddress() }
                .distinct()
        val balances =
            balancesOrNull {
                indexerClient.getBalances(
                    networks = listOf(network),
                    contractAddresses = contractAddresses,
                    walletAddress = walletAddress,
                    includeMetadata = false,
                )
            }
        val nativeBalance =
            if (feeOptions.any { it.token.isNativeToken() }) {
                balances?.nativeBalances?.firstOrNull { balance ->
                    balance.chainId == network.id.toLong()
                }
            } else {
                null
            }
        val balancesByContract =
            contractAddresses.associateWith { contractAddress ->
                balances?.balances?.firstOrNull { balance ->
                    balance.contractAddress.normalizeAddress() == contractAddress
                }
            }

        return feeOptions.mapIndexed { index, feeOption ->
            val balance =
                if (feeOption.token.isNativeToken()) {
                    nativeBalance
                } else {
                    feeOption.token.contractAddress
                        ?.normalizeAddress()
                        ?.let { balancesByContract[it] }
                }
            val decimals = feeOption.token.balanceDecimals()
            FeeOptionWithBalance(
                feeOption = feeOption,
                selection = FeeOptionSelection(feeOption, index.toUInt()),
                balance = balance,
                available = balance?.balance?.formatTokenAmount(decimals),
                availableRaw = balance?.balance,
                decimals = decimals,
            )
        }
    }

    private suspend fun enrichSolanaFeeOptionsWithBalances(
        network: SolanaNetwork,
        walletAddress: String,
        feeOptions: List<FeeOption>,
    ): List<FeeOptionWithBalance> {
        val balances =
            balancesOrNull {
                indexerClient.getSolanaBalances(
                    walletAddress = walletAddress,
                    networks = listOf(network),
                    includeMetadata = false,
                    omitNativeBalances = !feeOptions.includesNativeToken(),
                    mintAddresses = feeOptions.gatewayTokenAddresses(),
                )
            }
        val nativeBalance =
            balances?.balances?.firstOrNull { balance ->
                balance is SolanaBalance.Native && balance.network == network
            }
        val balancesByMint =
            balances
                ?.balances
                ?.filterIsInstance<SolanaBalance.FungibleToken>()
                ?.filter { it.network == network }
                ?.associateBy { it.mintAddress }
                .orEmpty()
        return feeOptions.withGatewayBalances(nativeBalance, balancesByMint, { it.balance }, { it.decimals })
    }

    private suspend fun enrichTronFeeOptionsWithBalances(
        network: TronNetwork,
        walletAddress: String,
        feeOptions: List<FeeOption>,
    ): List<FeeOptionWithBalance> {
        val balances =
            balancesOrNull {
                indexerClient.getTronBalances(
                    walletAddress = walletAddress,
                    networks = listOf(network),
                    includeMetadata = false,
                    omitNativeBalances = !feeOptions.includesNativeToken(),
                    contractAddresses = feeOptions.gatewayTokenAddresses(),
                )
            }
        val nativeBalance =
            balances?.balances?.firstOrNull { balance ->
                balance is TronBalance.Native && balance.network == network
            }
        val balancesByContract =
            balances
                ?.balances
                ?.filterIsInstance<TronBalance.FungibleToken>()
                ?.filter { it.network == network }
                ?.associateBy { it.contractAddress }
                .orEmpty()
        return feeOptions.withGatewayBalances(nativeBalance, balancesByContract, { it.balance }, { it.decimals })
    }

    private fun List<FeeOption>.includesNativeToken(): Boolean = any { it.token.isNativeToken() }

    /** Distinct case-sensitive token addresses (Solana mints, Tron contracts) of the non-native fee options. */
    private fun List<FeeOption>.gatewayTokenAddresses(): List<String> =
        filterNot { it.token.isNativeToken() }
            .mapNotNull { it.token.contractAddress.normalizeCaseSensitiveAddress() }
            .distinct()

    /**
     * Pairs each fee option with its Solana or Tron gateway balance: [nativeBalance]
     * for the native token, otherwise the [balancesByAddress] entry for its
     * case-sensitive token address.
     */
    private fun <B : Any> List<FeeOption>.withGatewayBalances(
        nativeBalance: B?,
        balancesByAddress: Map<String, B>,
        rawBalance: (B) -> String,
        balanceDecimals: (B) -> Int,
    ): List<FeeOptionWithBalance> =
        mapIndexed { index, feeOption ->
            val balance =
                if (feeOption.token.isNativeToken()) {
                    nativeBalance
                } else {
                    feeOption.token.contractAddress
                        .normalizeCaseSensitiveAddress()
                        ?.let { balancesByAddress[it] }
                }
            val decimals = balance?.let(balanceDecimals) ?: feeOption.token.decimals?.toInt()
            val available = balance?.let(rawBalance)
            FeeOptionWithBalance(
                feeOption = feeOption,
                selection = FeeOptionSelection(feeOption, index.toUInt()),
                available = available?.formatTokenAmount(decimals),
                availableRaw = available,
                decimals = decimals,
            )
        }

    private fun String?.normalizeAddress(): String? =
        this
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.lowercase()

    private fun String?.normalizeCaseSensitiveAddress(): String? =
        this
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun FeeToken.isNativeToken(): Boolean =
        type.equals("native", ignoreCase = true) ||
            (contractAddress.isNullOrBlank() && tokenId.isNullOrBlank())

    private fun FeeToken.balanceDecimals(): Int? = decimals?.toInt() ?: if (isNativeToken()) 18 else null

    private fun String.formatTokenAmount(decimals: Int?): String =
        decimals?.let { scale ->
            runCatching { formatUnits(BigInteger(this), scale) }.getOrDefault(this)
        } ?: this

    private fun List<FeeOption>.defaultSelection(): FeeOptionSelection = FeeOptionSelection(first(), 0u)

    private suspend fun waitForTransactionStatus(
        txnId: String,
        fallbackStatus: TransactionStatus,
        options: TransactionStatusPollingOptions,
        requiredSessionRevision: Long,
    ): ResolvedTransactionStatus {
        val startNanos = monotonicNanos()
        var lastStatus = TransactionStatusResponse(status = fallbackStatus)
        var completedStatusPolls = 0

        do {
            lastStatus =
                try {
                    gateway.transactionStatus(txnId, requiredSessionRevision)
                } catch (throwable: CancellationException) {
                    throw throwable
                } catch (throwable: Throwable) {
                    val sdkError = throwable.toOMSWalletException(OMSWalletOperation.WalletTransactionStatus)
                    throw OMSWalletTransactionException(
                        operation = OMSWalletOperation.WalletTransactionStatus,
                        status = sdkError.status,
                        txnId = txnId,
                        retryable = true,
                        upstreamError = sdkError.upstreamError,
                        message = "Transaction was submitted, but status polling failed",
                        cause = sdkError,
                    )
                }
            completedStatusPolls += 1
            if (lastStatus.status == TransactionStatus.Executed ||
                lastStatus.status == TransactionStatus.Failed ||
                !lastStatus.txnHash.isNullOrBlank()
            ) {
                return ResolvedTransactionStatus(
                    response = lastStatus,
                    resolution = TransactionStatusResolution.Resolved,
                )
            }
            val remainingMillis = options.timeoutMs - TimeUnit.NANOSECONDS.toMillis(monotonicNanos() - startNanos)
            if (remainingMillis <= 0L) {
                return ResolvedTransactionStatus(
                    response = lastStatus,
                    resolution = TransactionStatusResolution.TimedOut,
                )
            }
            val nextDelayMillis =
                if (completedStatusPolls < options.fastPollCount) {
                    options.fastIntervalMs
                } else {
                    options.intervalMs
                }
            transactionStatusDelay(minOf(nextDelayMillis, remainingMillis))
        } while (true)
    }

    private fun requireValidTransactionStatusPollingOptions(options: TransactionStatusPollingOptions) {
        require(options.fastIntervalMs > 0L) {
            "fastIntervalMs must be greater than zero"
        }
        require(options.fastPollCount >= 0) {
            "fastPollCount must not be negative"
        }
        require(options.intervalMs > 0L) {
            "intervalMs must be greater than zero"
        }
        require(options.timeoutMs >= 0L) {
            "timeoutMs must not be negative"
        }
    }

    private data class ResolvedTransactionStatus(
        val response: TransactionStatusResponse,
        val resolution: TransactionStatusResolution,
    )
}

/**
 * Typed data is sent as a JSON string: the wallet API rounds integers above 2^53 in a JSON object.
 * A [JsonElement] keeps a number's digits, so its string form is exact.
 */
private fun typedDataJsonString(typedData: JsonElement): JsonElement =
    if (typedData is JsonPrimitive && typedData.isString) typedData else JsonPrimitive(typedData.toString())

private data class VerifierCommitment(
    val verifier: String,
    val challenge: String,
)

/** A verified account proof for LinkAccount or LinkAndSwitchAccount. */
private class AccountLinkProof(
    val identityType: IdentityType,
    val authMode: AuthMode,
    val verifier: String,
    val answer: String,
)

private data class WalletAuthCompletion(
    val wallets: List<Wallet>,
    val nextWalletsCursor: String?,
    val claimableWallets: List<Wallet>,
    val email: String?,
    val identity: Identity,
    val credential: WalletCredential,
)

private class GuestReauth(
    val signInId: Long,
) {
    val continued = CompletableDeferred<Boolean>()
}

/** A guest upgrade as it was sent, for finishing it when its answer is lost. */
private class UnsettledGuestUpgrade(
    val signInId: Long,
    val identityType: IdentityType,
    val verifier: String,
    val sentAt: Long,
    val lifetimeSeconds: UInt,
    val authOf: (WalletAuthCompletion) -> OMSWalletSessionAuth,
)

private inline fun <reified T : Throwable> Throwable.hasInChain(): Boolean = generateSequence(this) { it.cause }.any { it is T }

/** A CompleteAuth response with its request's send time and requested lifetime in seconds. */
private class SignInCompletion(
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

private data class WalletsPage(
    val wallets: List<Wallet>,
    val nextCursor: String?,
)

private data class PreparedWalletTransaction(
    val txnId: String,
    val sponsored: Boolean,
    val feeOptions: List<FeeOption>,
    /** The worst-case Tron burn WaaS fit the transaction under, in sun; present only when a cap was applied. */
    val maxBurn: String? = null,
) {
    /**
     * WaaS applied a requested cap only if the quote carries `maxBurn`; an enclave without the
     * feature ignores the request field. Nothing has been sent yet, so a quote that does not prove the
     * cap stops here.
     */
    fun requireTronMaxBurnFits(cap: BigInteger?) {
        if (cap == null) return
        val quoted =
            maxBurn?.takeIf { UNSIGNED_DECIMAL_PATTERN.matches(it) }?.let(::BigInteger)
                ?: throw OMSWalletResponseException(message = "WaaS did not confirm the maxBurn cap; nothing was sent")
        if (quoted > cap) {
            throw OMSWalletResponseException(
                message = "WaaS quoted a worst-case burn of $quoted sun, above the maxBurn cap of $cap; nothing was sent",
            )
        }
    }
}

/** Redirect auth types on the WaaS wire; an object, not top-level functions, so no public accessor exposes generated types. */
private object RedirectWaasTypes {
    fun identityType(type: OAuthIdentityType): IdentityType =
        when (type) {
            OAuthIdentityType.Oidc -> IdentityType.OIDC
            OAuthIdentityType.OAuth2 -> IdentityType.OAuth2
        }

    fun authMode(mode: OidcAuthMode): AuthMode =
        when (mode) {
            OidcAuthMode.AuthCode -> AuthMode.AuthCode
            OidcAuthMode.AuthCodePKCE -> AuthMode.AuthCodePKCE
        }
}

private val UNSIGNED_DECIMAL_PATTERN = Regex("^(0|[1-9][0-9]*)$")

private fun requireValidTronMaxBurn(maxBurn: BigInteger?) {
    require(maxBurn == null || maxBurn.signum() > 0) { "maxBurn must be positive, in sun" }
}

private data class ActiveWalletSession(
    val wallet: Wallet,
    val revision: Long,
) {
    val walletId: String get() = wallet.id

    val walletAddress: String get() = wallet.address

    /** Rejects the operation before any request when the stored wallet type differs. */
    fun requireWalletType(type: WalletType) {
        require(wallet.type == type) { "An active ${type.label} wallet is required" }
    }
}

private val WalletType.label: String
    get() =
        when (this) {
            WalletType.Ethereum -> "Ethereum"
            WalletType.Solana -> "Solana"
            WalletType.Tron -> "Tron"
            WalletType.UNKNOWN_DEFAULT -> wireValue
        }

// Mirrors the wallet service: it builds the signature from the arg types and accepts a bare name.
private val contractMethodNamePattern = Regex("^[a-zA-Z_][a-zA-Z0-9_]*$")

private fun requireContractMethodName(method: String) {
    require(contractMethodNamePattern.matches(method)) {
        "method must be a function name such as 'transfer', not a signature; got '$method'"
    }
}

private sealed interface WalletImportActivationContext {
    val revision: Long

    data class Active(
        val walletId: String,
        override val revision: Long,
    ) : WalletImportActivationContext

    data class Pending(
        val id: Long,
        val signerAddress: String,
        val signerKeyType: WalletSigningAlgorithm?,
        override val revision: Long,
    ) : WalletImportActivationContext
}

/** A session change listener; a registration of its own, so one listener can be added twice. */
private class SessionChangeRegistration(
    val listener: (OMSWalletSessionChangeEvent) -> Unit,
)

/**
 * What changed the session, for its change event. [Activation] (a wallet became active) is published
 * as a wallet change when a wallet was active before, and as a sign-in otherwise.
 */
private sealed interface SessionChange {
    data object Activation : SessionChange

    data object ExpiryUpdated : SessionChange

    /** The session switched to another identity with the same key: a guest upgraded by a link. */
    data object SignedIn : SessionChange

    data object SignedOut : SessionChange

    data class Expired(
        val expiredSession: OMSWalletExpiredSession,
    ) : SessionChange
}

/** A WaaS answer to a request signed with the session credential that needs a follow-up. */
private enum class SessionCredentialAnswer {
    /** Accepted: a due background expiry read may run. */
    Accepted,

    /** 7207 Unauthorized: a background expiry read tells a revoked credential from an access error. */
    Unauthorized,
}

private class SignedRequestAuthorization(
    val walletSignatureHeader: String,
    /** True when the request carries the authenticated wallet session's credential. */
    val usesSessionCredential: Boolean,
    /** The signing credential, which identifies the session across wallet switches. */
    val credentialId: String,
)

/** A signed request's HTTP response with the authorization it was sent with. */
private class SignedResponse(
    val authorization: SignedRequestAuthorization,
    val statusCode: Int,
    val body: String,
)

private data class ExecutedWalletTransaction(
    val status: TransactionStatus,
)

/** A provider's redirect configuration, for a sign-in or a link. */
private class ResolvedOidcRedirect(
    val issuer: String,
    val clientId: String,
    val authorizationUrl: String,
    val providerName: String?,
    val providerLabel: String?,
    val scopes: List<String>,
    val providerAuthorizeParams: Map<String, String>,
    val authMode: OidcAuthMode,
    val identityType: OAuthIdentityType,
    val uris: OidcRedirectUris,
)

private data class OidcRedirectUris(
    val oauthRedirectUri: String,
    val expectedCallbackUri: String,
    val stateRedirectUri: String?,
)

private class WaasWalletGateway(
    /** The scope's current publishable key, read for each request. */
    private val publishableKey: () -> String,
    private val environment: OMSWalletEnvironment,
    private val transport: OMSWalletHttpClient,
    private val authorizeSignedRequest: (
        requiredSessionRevision: Long,
        allowCredentialCreation: Boolean,
        endpoint: String,
        body: String,
    ) -> SignedRequestAuthorization,
    /** Returns whether the session continues after its credential was rejected. */
    private val onSessionCredentialRejected: (credentialId: String) -> Boolean,
    private val onSessionCredentialAccepted: (requiredSessionRevision: Long) -> Unit,
    private val onSessionCredentialUnauthorized: (requiredSessionRevision: Long) -> Unit,
    private val signedRequestGate: SignedRequestGate,
    private val signingCredentialId: () -> String,
    private val attestation: WaasAttestationCheck?,
    private val signedRequestTimeoutMillis: Long,
) {
    private val publicClient: WaasPublicClient =
        WaasPublicClient(
            baseUrl = environment.walletApiBaseUrl(),
            transport =
                LambdaWebRpcTransport { baseUrl, path, body, headers ->
                    val response =
                        transport.postJsonWithStatus(
                            baseUrl = baseUrl,
                            path = path,
                            body = body,
                            headers = headers,
                        )
                    WebRpcHttpResponse(
                        statusCode = response.statusCode,
                        body = response.body,
                    )
                },
            headers = { defaultPublicHeaders() },
        )

    suspend fun commitEmailVerifier(
        email: String,
        requiredSessionRevision: Long,
        purpose: AuthPurpose? = null,
    ): VerifierCommitment =
        signedClient(requiredSessionRevision, allowCredentialCreation = true, minimumAttestationVersion = 2)
            .commitVerifier(
                CommitVerifierRequest(
                    identityType = IdentityType.Email,
                    authMode = AuthMode.OTP,
                    metadata = emptyMap(),
                    handle = email,
                    purpose = purpose,
                ),
            ).toVerifierCommitment()

    suspend fun commitOidcIdTokenVerifier(
        idToken: String,
        issuer: String,
        audience: String,
        requiredSessionRevision: Long,
        purpose: AuthPurpose? = null,
    ): VerifierCommitment =
        signedClient(requiredSessionRevision, allowCredentialCreation = true, minimumAttestationVersion = 2)
            .commitVerifier(
                CommitVerifierRequest(
                    identityType = IdentityType.OIDC,
                    authMode = AuthMode.IDToken,
                    metadata =
                        mapOf(
                            "iss" to issuer,
                            "aud" to audience,
                            "exp" to OidcIdToken.expiresAtEpochSeconds(idToken).toString(),
                        ),
                    handle = OidcIdToken.handleHash(idToken),
                    purpose = purpose,
                ),
            ).toVerifierCommitment()

    suspend fun commitOidcRedirectVerifier(
        identityType: IdentityType,
        issuer: String,
        clientId: String,
        redirectUri: String,
        authMode: AuthMode,
        requiredSessionRevision: Long,
        purpose: AuthPurpose? = null,
    ): VerifierCommitment =
        signedClient(requiredSessionRevision, allowCredentialCreation = true, minimumAttestationVersion = 2)
            .commitVerifier(
                CommitVerifierRequest(
                    identityType = identityType,
                    authMode = authMode,
                    metadata =
                        mapOf(
                            "iss" to issuer,
                            "aud" to clientId,
                            "redirect_uri" to redirectUri,
                        ),
                    purpose = purpose,
                ),
            ).toVerifierCommitment()

    suspend fun completeEmailAuth(
        verifier: String,
        challenge: String,
        code: String,
        sessionLifetimeSeconds: UInt,
        requiredSessionRevision: Long,
    ): WalletAuthCompletion =
        signedClient(requiredSessionRevision, minimumAttestationVersion = 2)
            .completeAuth(
                CompleteAuthRequest(
                    identityType = IdentityType.Email,
                    authMode = AuthMode.OTP,
                    verifier = verifier,
                    answer =
                        WalletAuthChallenge.hashAnswer(
                            challenge = challenge,
                            code = code,
                        ),
                    lifetime = sessionLifetimeSeconds,
                ),
            ).toWalletAuthCompletion()

    suspend fun completeOidcIdTokenAuth(
        verifier: String,
        idToken: String,
        sessionLifetimeSeconds: UInt,
        requiredSessionRevision: Long,
    ): WalletAuthCompletion =
        signedClient(requiredSessionRevision, minimumAttestationVersion = 2)
            .completeAuth(
                CompleteAuthRequest(
                    identityType = IdentityType.OIDC,
                    authMode = AuthMode.IDToken,
                    verifier = verifier,
                    answer = idToken,
                    lifetime = sessionLifetimeSeconds,
                ),
            ).toWalletAuthCompletion()

    suspend fun completeOidcRedirectAuth(
        identityType: IdentityType,
        verifier: String,
        code: String,
        authMode: AuthMode,
        sessionLifetimeSeconds: UInt,
        requiredSessionRevision: Long,
    ): WalletAuthCompletion =
        signedClient(requiredSessionRevision, minimumAttestationVersion = 2)
            .completeAuth(
                CompleteAuthRequest(
                    identityType = identityType,
                    authMode = authMode,
                    verifier = verifier,
                    answer = code,
                    lifetime = sessionLifetimeSeconds,
                ),
            ).toWalletAuthCompletion()

    /** Guest sign-in: the device identity is the signing key itself, so there is nothing to prove. */
    suspend fun commitDeviceVerifier(requiredSessionRevision: Long): VerifierCommitment =
        signedClient(requiredSessionRevision, allowCredentialCreation = true, minimumAttestationVersion = 2)
            .commitVerifier(
                CommitVerifierRequest(
                    identityType = IdentityType.Device,
                    authMode = AuthMode.Device,
                    metadata = emptyMap(),
                ),
            ).toVerifierCommitment()

    suspend fun completeDeviceAuth(
        verifier: String,
        sessionLifetimeSeconds: UInt,
        requiredSessionRevision: Long,
    ): WalletAuthCompletion =
        signedClient(requiredSessionRevision, minimumAttestationVersion = 2)
            .completeAuth(
                CompleteAuthRequest(
                    identityType = IdentityType.Device,
                    authMode = AuthMode.Device,
                    verifier = verifier,
                    answer = "",
                    lifetime = sessionLifetimeSeconds,
                ),
            ).toWalletAuthCompletion()

    suspend fun linkAccount(
        link: AccountLinkProof,
        walletIds: List<String>,
        requiredSessionRevision: Long,
    ) {
        signedClient(requiredSessionRevision, minimumAttestationVersion = 2).linkAccount(
            LinkAccountRequest(
                walletIds = walletIds,
                identityType = link.identityType,
                authMode = link.authMode,
                verifier = link.verifier,
                answer = link.answer,
            ),
        )
    }

    suspend fun linkAndSwitchAccount(
        link: AccountLinkProof,
        walletIds: List<String>,
        sessionLifetimeSeconds: UInt,
        requiredSessionRevision: Long,
    ): WalletAuthCompletion =
        signedClient(requiredSessionRevision, minimumAttestationVersion = 2)
            .linkAndSwitchAccount(
                LinkAndSwitchAccountRequest(
                    walletIds = walletIds,
                    identityType = link.identityType,
                    authMode = link.authMode,
                    verifier = link.verifier,
                    answer = link.answer,
                    lifetime = sessionLifetimeSeconds,
                ),
            ).toWalletAuthCompletion()

    suspend fun unlinkAccount(
        walletId: String,
        identity: OMSWalletIdentity,
        requiredSessionRevision: Long,
    ) {
        val identityType = IdentityType.fromWireValue(identity.type)
        require(identityType != IdentityType.UNKNOWN_DEFAULT) { "identity.type is not a known identity type" }
        require(identity.subject.isNotBlank()) { "identity.subject must not be blank" }
        signedClient(requiredSessionRevision).unlinkAccount(
            UnlinkAccountRequest(
                walletId = walletId,
                identity = Identity(type = identityType, iss = identity.issuer, sub = identity.subject),
            ),
        )
    }

    suspend fun listAccounts(
        walletId: String,
        cursor: String?,
        requiredSessionRevision: Long,
        attested: Boolean = false,
    ): Pair<List<LinkedAccount>, String?> {
        val response =
            signedClient(requiredSessionRevision, minimumAttestationVersion = if (attested) 2 else null).listAccounts(
                ListAccountsRequest(walletId = walletId, page = cursor?.let { WaasPage(cursor = it) }),
            )
        return response.accounts.map { it.toModel() } to response.page?.cursor?.takeIf { it.isNotBlank() }
    }

    suspend fun useWallet(
        walletId: String,
        requiredSessionRevision: Long,
        attested: Boolean = false,
    ): Wallet =
        signedClient(requiredSessionRevision, minimumAttestationVersion = if (attested) 2 else null)
            .useWallet(
                UseWalletRequest(
                    walletId = walletId,
                ),
            ).wallet
            .toModel()

    suspend fun claimWallet(
        walletId: String,
        requiredSessionRevision: Long,
    ): Wallet =
        outcomeUnconfirmedOnPreconditionFailed("claimed") {
            signedClient(requiredSessionRevision).claimWallet(ClaimWalletRequest(walletId = walletId))
        }.wallet
            .toModel()

    suspend fun getWalletImportRecipientKey(
        cipherSuite: WalletImportCipherSuite,
        requiredSessionRevision: Long,
    ): WalletImportRecipientKey {
        val response =
            walletImportClient(requiredSessionRevision).getRecipientKey(
                GetRecipientKeyRequest(
                    purpose = TransportPurpose.WalletImport,
                    suite = cipherSuite.toWaas(),
                ),
            )
        if (response.keyId.isBlank() || response.publicKey.isBlank()) {
            throw OMSWalletResponseException(message = "Wallet import recipient-key response is incomplete")
        }
        WalletImportBase64.decodeCanonical(response.publicKey, "recipient publicKey")
        return WalletImportRecipientKey(response.keyId, cipherSuite, response.publicKey)
    }

    suspend fun importWallet(
        walletType: WalletType,
        keyMaterial: EncryptedWalletImportKeyMaterial,
        reference: String?,
        requiredSessionRevision: Long,
    ): Wallet {
        require(keyMaterial.keyId.isNotBlank()) { "keyMaterial.keyId is required" }
        WalletImportCrypto.validateReference(reference)
        WalletImportBase64.decodeCanonical(keyMaterial.encapsulatedKey, "keyMaterial.encapsulatedKey")
        WalletImportBase64.decodeCanonical(keyMaterial.ciphertext, "keyMaterial.ciphertext")
        val wallet =
            outcomeUnconfirmedOnPreconditionFailed("imported") {
                walletImportClient(requiredSessionRevision).importWallet(
                    ImportWalletRequest(
                        networkFamily = walletType.toNetworkFamily(),
                        format = KeyFormat.PrivateKey,
                        keyMaterial =
                            HPKEPayload(
                                keyId = keyMaterial.keyId,
                                suite = keyMaterial.cipherSuite.toWaas(),
                                encapsulatedKey = keyMaterial.encapsulatedKey,
                                ciphertext = keyMaterial.ciphertext,
                            ),
                        reference = reference,
                    ),
                )
            }.wallet
                .toModel()
        if (wallet.type != walletType) {
            throw OMSWalletResponseException(message = "Imported wallet network family does not match the request")
        }
        return wallet
    }

    suspend fun createWallet(
        walletType: WalletType,
        reference: String?,
        requiredSessionRevision: Long,
    ): Wallet =
        outcomeUnconfirmedOnPreconditionFailed("created") {
            signedClient(requiredSessionRevision).createWallet(
                CreateWalletRequest(
                    networkFamily = walletType.toNetworkFamily(),
                    reference = reference,
                ),
            )
        }.wallet
            .toModel()

    suspend fun listWallets(
        cursor: String?,
        requiredSessionRevision: Long,
    ): WalletsPage {
        val response =
            signedClient(requiredSessionRevision).listWallets(
                ListWalletsRequest(
                    page = cursor?.let { WaasPage(cursor = it) },
                ),
            )
        return WalletsPage(
            wallets = response.wallets.map { it.toModel() },
            nextCursor = response.page?.cursor?.takeIf { it.isNotBlank() },
        )
    }

    suspend fun signMessage(
        walletId: String,
        network: Network,
        message: String,
        requiredSessionRevision: Long,
    ): String =
        signedClient(requiredSessionRevision)
            .signMessage(
                SignMessageRequest(
                    walletId = walletId,
                    network = network.id.toString(),
                    message = message,
                ),
            ).signature

    suspend fun signSolanaMessage(
        walletId: String,
        message: String,
        requiredSessionRevision: Long,
    ): String =
        signedClient(requiredSessionRevision)
            .signMessage(
                SignMessageRequest(
                    walletId = walletId,
                    network = "",
                    message = message,
                ),
            ).signature

    suspend fun signTronMessage(
        walletId: String,
        message: String,
        requiredSessionRevision: Long,
    ): String =
        signedClient(requiredSessionRevision)
            .signMessage(
                SignMessageRequest(
                    walletId = walletId,
                    network = "",
                    message = message,
                ),
            ).signature

    suspend fun signTronTypedData(
        walletId: String,
        typedData: JsonElement,
        requiredSessionRevision: Long,
    ): String =
        signedClient(requiredSessionRevision)
            .signTypedData(
                SignTypedDataRequest(
                    walletId = walletId,
                    network = "",
                    typedData = typedDataJsonString(typedData),
                ),
            ).signature

    suspend fun signTypedData(
        walletId: String,
        network: Network,
        typedData: JsonElement,
        requiredSessionRevision: Long,
    ): String =
        signedClient(requiredSessionRevision)
            .signTypedData(
                SignTypedDataRequest(
                    walletId = walletId,
                    network = network.id.toString(),
                    typedData = typedDataJsonString(typedData),
                ),
            ).signature

    suspend fun isValidMessageSignature(
        walletAddress: String,
        network: Network,
        message: String,
        signature: String,
    ): Boolean =
        publicClient
            .isValidMessageSignature(
                IsValidMessageSignatureRequest(
                    network = network.id.toString(),
                    networkFamily = WaasNetworkFamily.EVM,
                    walletAddress = walletAddress,
                    message = message,
                    signature = signature,
                ),
            ).isValid

    suspend fun isValidSolanaMessageSignature(
        walletAddress: String,
        message: String,
        signature: String,
    ): Boolean =
        publicClient
            .isValidMessageSignature(
                IsValidMessageSignatureRequest(
                    networkFamily = WaasNetworkFamily.Solana,
                    walletAddress = walletAddress,
                    message = message,
                    signature = signature,
                ),
            ).isValid

    suspend fun isValidTypedDataSignature(
        walletAddress: String,
        network: Network,
        typedData: JsonElement,
        signature: String,
    ): Boolean =
        publicClient
            .isValidTypedDataSignature(
                IsValidTypedDataSignatureRequest(
                    network = network.id.toString(),
                    networkFamily = WaasNetworkFamily.EVM,
                    walletAddress = walletAddress,
                    typedData = typedDataJsonString(typedData),
                    signature = signature,
                ),
            ).isValid

    suspend fun isValidTronMessageSignature(
        walletAddress: String,
        message: String,
        signature: String,
    ): Boolean =
        publicClient
            .isValidMessageSignature(
                IsValidMessageSignatureRequest(
                    networkFamily = WaasNetworkFamily.Tron,
                    walletAddress = walletAddress,
                    message = message,
                    signature = signature,
                ),
            ).isValid

    suspend fun isValidTronTypedDataSignature(
        walletAddress: String,
        typedData: JsonElement,
        signature: String,
    ): Boolean =
        publicClient
            .isValidTypedDataSignature(
                IsValidTypedDataSignatureRequest(
                    networkFamily = WaasNetworkFamily.Tron,
                    walletAddress = walletAddress,
                    typedData = typedDataJsonString(typedData),
                    signature = signature,
                ),
            ).isValid

    suspend fun prepareEthereumTransaction(
        walletId: String,
        network: Network,
        request: SendTransactionRequest,
        requiredSessionRevision: Long,
    ): PreparedWalletTransaction =
        signedClient(requiredSessionRevision)
            .prepareEthereumTransaction(
                PrepareEthereumTransactionRequest(
                    walletId = walletId,
                    network = network.id.toString(),
                    to = request.to,
                    value = request.value.toString(),
                    data = request.data,
                    mode = request.mode.toWaas(),
                ),
            ).toPreparedWalletTransaction()

    suspend fun prepareEthereumContractCall(
        walletId: String,
        network: Network,
        contract: String,
        method: String,
        args: List<AbiArg>?,
        mode: TransactionMode,
        requiredSessionRevision: Long,
    ): PreparedWalletTransaction =
        signedClient(requiredSessionRevision)
            .prepareEthereumContractCall(
                PrepareEthereumContractCallRequest(
                    walletId = walletId,
                    network = network.id.toString(),
                    contract = contract,
                    method = method,
                    args = args?.map { it.toWaas() },
                    mode = mode.toWaas(),
                ),
            ).toPreparedWalletTransaction()

    suspend fun prepareSolanaTransfer(
        walletId: String,
        network: SolanaNetwork,
        asset: String,
        to: String,
        amount: BigInteger,
        mode: TransactionMode,
        requiredSessionRevision: Long,
    ): PreparedWalletTransaction =
        signedClient(requiredSessionRevision)
            .prepareSolanaTransfer(
                PrepareSolanaTransferRequest(
                    walletId = walletId,
                    network = network.wireValue,
                    asset = asset,
                    recipient = SolanaRecipient(address = to),
                    amount = amount.toString(),
                    mode = mode.toWaas(),
                ),
            ).toPreparedWalletTransaction()

    suspend fun prepareTronTransaction(
        walletId: String,
        network: TronNetwork,
        to: String,
        value: BigInteger,
        data: String?,
        maxBurn: BigInteger?,
        requiredSessionRevision: Long,
    ): PreparedWalletTransaction =
        signedClient(requiredSessionRevision)
            .prepareTronTransaction(
                // `data` is forwarded as given: null is omitted from the request (a TRX
                // transfer), while any value, even "0x", makes this a contract call.
                PrepareTronTransactionRequest(
                    network = network.wireValue,
                    walletId = walletId,
                    to = to,
                    value = value.toString(),
                    data = data,
                    mode = WaasTransactionMode.Native,
                    maxBurn = maxBurn?.toString(),
                ),
            ).toPreparedWalletTransaction()

    suspend fun prepareTronContractCall(
        walletId: String,
        network: TronNetwork,
        contract: String,
        method: String,
        args: List<AbiArg>?,
        maxBurn: BigInteger?,
        requiredSessionRevision: Long,
    ): PreparedWalletTransaction =
        signedClient(requiredSessionRevision)
            .prepareTronContractCall(
                PrepareTronContractCallRequest(
                    network = network.wireValue,
                    walletId = walletId,
                    contract = contract,
                    method = method,
                    args = args?.map { it.toWaas() },
                    mode = WaasTransactionMode.Native,
                    maxBurn = maxBurn?.toString(),
                ),
            ).toPreparedWalletTransaction()

    suspend fun execute(
        txnId: String,
        feeOption: FeeOptionSelection?,
        requiredSessionRevision: Long,
    ): ExecutedWalletTransaction =
        ExecutedWalletTransaction(
            status =
                signedClient(requiredSessionRevision)
                    .execute(
                        ExecuteRequest(
                            txnId = txnId,
                            feeOption = feeOption?.toWaas(),
                        ),
                    ).status
                    .toModel(),
        )

    suspend fun transactionStatus(
        txnId: String,
        requiredSessionRevision: Long,
    ): TransactionStatusResponse =
        signedClient(requiredSessionRevision)
            .transactionStatus(TransactionStatusRequest(txnId = txnId))
            .toModel()

    suspend fun inspectRemoteCredential(
        scope: String,
        credentialId: String,
    ): RemoteCredentialMetadata =
        publicClient
            .inspectCredential(
                InspectCredentialRequest(
                    scope = scope,
                    credentialId = credentialId,
                ),
            ).metadata
            .toModel()

    suspend fun authorizeRemoteAccess(
        walletId: String,
        credentialId: String,
        network: Network,
        grants: List<SmartSessionGrant>,
        expiresAt: String,
        sessionId: String?,
        requiredSessionRevision: Long,
    ): AuthorizedRemoteAccess {
        val response =
            signedClient(requiredSessionRevision)
                .authorizeRemoteAccess(
                    AuthorizeRemoteAccessRequest(
                        credentialId = credentialId,
                        walletId = walletId,
                        grants = Grants(entries = grants.mapIndexed { index, grant -> grant.toWaas(index) }),
                        expiry = expiresAt,
                        chainId = network.id.toString(),
                        sessionId = sessionId,
                    ),
                )
        return AuthorizedRemoteAccess(
            walletId = walletId,
            sessionId = response.sessionId,
            expiresAt = response.expiry,
        )
    }

    suspend fun listAccessPage(
        walletId: String,
        page: Page?,
        type: AccessGrantType?,
        requiredSessionRevision: Long,
    ): AccessGrantPage =
        signedClient(requiredSessionRevision)
            .listAccess(
                ListAccessRequest(
                    walletId = walletId,
                    page = page?.toWaas(),
                    type = type?.toWaas(),
                ),
            ).toModel()

    suspend fun getRemoteAccessSession(
        sessionId: String,
        requiredSessionRevision: Long,
    ): RemoteAccessSession =
        signedClient(requiredSessionRevision)
            .getSession(GetSessionRequest(sessionId = sessionId))
            .session
            .toModel()

    suspend fun getRemoteAccessSessionUsage(
        sessionId: String,
        network: Network,
        requiredSessionRevision: Long,
    ): List<SmartSessionGrantUsage> =
        signedClient(requiredSessionRevision)
            .getSessionUsage(
                GetSessionUsageRequest(
                    sessionId = sessionId,
                    network = network.id.toString(),
                ),
            ).entries
            .map { it.toModel() }

    suspend fun getIdToken(
        walletId: String,
        ttlSeconds: UInt?,
        customClaims: Map<String, JsonElement>?,
        requiredSessionRevision: Long,
    ): String =
        signedClient(requiredSessionRevision)
            .getIDToken(
                GetIDTokenRequest(
                    walletId = walletId,
                    ttlSeconds = ttlSeconds,
                    customClaims = customClaims,
                ),
            ).idToken

    suspend fun getCredential(requiredSessionRevision: Long): WaasCredentialInfo =
        signedClient(requiredSessionRevision).getCredential().credential

    /** The sign-in of [caller], with its credential read by an attested GetCredential. */
    suspend fun signInOfCaller(
        caller: LinkedAccount,
        requiredSessionRevision: Long,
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
                signedClient(requiredSessionRevision, minimumAttestationVersion = 2)
                    .getCredential()
                    .credential
                    .toWalletCredential(),
        )

    suspend fun revokeAccess(
        walletId: String,
        targetCredentialId: String,
        sessionId: String?,
        requiredSessionRevision: Long,
    ) {
        signedClient(requiredSessionRevision).revokeAccess(
            RevokeAccessRequest(
                targetCredentialId = targetCredentialId,
                walletId = walletId,
                sessionId = sessionId,
            ),
        )
    }

    /**
     * [minimumAttestationVersion] makes the call attested; sign-in requires user-data version 2,
     * which binds the signature header. A client without an attestation check refuses the call.
     */
    private fun signedClient(
        requiredSessionRevision: Long,
        allowCredentialCreation: Boolean = false,
        minimumAttestationVersion: Int? = null,
    ): WaasClient =
        WaasClient(
            baseUrl = environment.walletApiBaseUrl(),
            transport =
                if (minimumAttestationVersion != null) {
                    attestedSignedTransport(
                        requiredSessionRevision,
                        allowCredentialCreation,
                        attestation ?: throw OMSWalletAttestationException(
                            message = "WaaS attestation is not configured for this client",
                        ),
                        minimumAttestationVersion,
                    )
                } else {
                    signedTransport(requiredSessionRevision, allowCredentialCreation)
                },
        )

    private fun walletImportClient(requiredSessionRevision: Long): WaasClient =
        signedClient(requiredSessionRevision, minimumAttestationVersion = 2)

    private fun attestedSignedTransport(
        requiredSessionRevision: Long,
        allowCredentialCreation: Boolean,
        attestation: WaasAttestationCheck,
        minimumAttestationVersion: Int,
    ): LambdaWebRpcTransport =
        LambdaWebRpcTransport { baseUrl, path, body, headers ->
            val endpoint = resolveEndpoint(path)
            val requestPath = WaasApi.basePath + endpoint
            val deadline = SignedRequestDeadline.current() ?: SignedRequestDeadline(signedRequestTimeoutMillis)
            gatedSignedRequest(requiredSessionRevision, endpoint, deadline) {
                val signed =
                    resendingRejectedNonce(endpoint) {
                        val authorization =
                            beforeSend {
                                withContext(Dispatchers.IO) {
                                    authorizeSignedRequest(requiredSessionRevision, allowCredentialCreation, endpoint, body)
                                }
                            }
                        val timeoutMillis = deadline.remainingMillisBeforeSend()
                        val nonceBytes = ByteArray(18).also(SecureRandom()::nextBytes)
                        val nonce = WalletImportBase64.encode(nonceBytes)
                        val requestHeaders =
                            defaultSignedHeaders(headers, authorization.walletSignatureHeader).toMutableMap().apply {
                                put("X-Attestation-Nonce", nonce)
                            }
                        val response =
                            transport.postJsonWithStatus(
                                baseUrl = baseUrl,
                                path = requestPath,
                                body = body,
                                headers = requestHeaders,
                                timeoutMillis = timeoutMillis,
                            )
                        val document = response.headers["x-attestation-document"]
                        try {
                            attestation.verify(
                                document = document,
                                endorsementHeader = response.headers[AttestationEndorsement.HEADER],
                                path = requestPath,
                                signatureHeader = requestHeaders[OMSWalletEnvironment.walletSignatureHeaderName],
                                requestBody = body,
                                responseBody = response.body,
                                nonce = nonce,
                                minimumVersion = minimumAttestationVersion,
                            )
                        } catch (exception: OMSWalletAttestationException) {
                            if (document != null || response.statusCode in 200..299) throw exception
                            throw exception.withHttpStatus(response.statusCode)
                        }
                        SignedResponse(authorization, response.statusCode, response.body)
                    }
                val answer =
                    observeSessionCredentialResponse(
                        signed.authorization,
                        endpoint,
                        signed.statusCode,
                        signed.body,
                    )
                WebRpcHttpResponse(signed.statusCode, signed.body) to answer
            }
        }

    private fun signedTransport(
        requiredSessionRevision: Long,
        allowCredentialCreation: Boolean,
    ): LambdaWebRpcTransport =
        LambdaWebRpcTransport { baseUrl, path, body, headers ->
            val endpoint = resolveEndpoint(path)
            val deadline = SignedRequestDeadline.current() ?: SignedRequestDeadline(signedRequestTimeoutMillis)
            gatedSignedRequest(requiredSessionRevision, endpoint, deadline) {
                val signed =
                    resendingRejectedNonce(endpoint) {
                        val authorization =
                            beforeSend {
                                withContext(Dispatchers.IO) {
                                    authorizeSignedRequest(
                                        requiredSessionRevision,
                                        allowCredentialCreation,
                                        endpoint,
                                        body,
                                    )
                                }
                            }
                        val timeoutMillis = deadline.remainingMillisBeforeSend()
                        val response =
                            transport.postJsonWithStatus(
                                baseUrl = baseUrl,
                                path = WaasApi.basePath + endpoint,
                                body = body,
                                headers = defaultSignedHeaders(headers, authorization.walletSignatureHeader),
                                timeoutMillis = timeoutMillis,
                            )
                        SignedResponse(authorization, response.statusCode, response.body)
                    }
                val answer =
                    observeSessionCredentialResponse(
                        signed.authorization,
                        endpoint,
                        signed.statusCode,
                        signed.body,
                    )
                WebRpcHttpResponse(
                    statusCode = signed.statusCode,
                    body = signed.body,
                ) to answer
            }
        }

    /**
     * Sends a signed request, signing it again with a fresh nonce when WaaS answers 412, 7206
     * PreconditionFailed: its nonce was not above the last one (a concurrent request with a later
     * nonce reached WaaS first), or the account or wallet binding changed while it ran. Both end the
     * request before it takes effect, except on [NOT_RESENT_ON_PRECONDITION_FAILED], which are sent
     * once. After [REJECTED_NONCE_MAX_RETRIES] resends the last answer is returned as is.
     */
    private suspend fun resendingRejectedNonce(
        endpoint: String,
        send: suspend () -> SignedResponse,
    ): SignedResponse {
        if (endpoint in NOT_RESENT_ON_PRECONDITION_FAILED) return send()
        repeat(REJECTED_NONCE_MAX_RETRIES) { retry ->
            val response = send()
            if (!response.isRejectedNonce()) return response
            delay(REJECTED_NONCE_RESEND_BACKOFF_MILLIS shl retry)
        }
        return send()
    }

    private suspend fun <T> outcomeUnconfirmedOnPreconditionFailed(
        action: String,
        request: suspend () -> T,
    ): T =
        try {
            request()
        } catch (throwable: WebRpcError) {
            throw throwable.asWalletOutcomeUnconfirmed(action)
        }

    /** Runs a step before the HTTP call starts, reporting its failure as [SignedRequestNotSentException]. */
    private suspend fun <T> beforeSend(step: suspend () -> T): T =
        try {
            step()
        } catch (throwable: CancellationException) {
            throw throwable
        } catch (throwable: SignedRequestNotSentException) {
            throw throwable
        } catch (throwable: Throwable) {
            throw SignedRequestNotSentException(throwable)
        }

    private fun SignedResponse.isRejectedNonce(): Boolean =
        statusCode == 412 && decodeWebRpcError(statusCode, body).errorKind == ErrorKind.PRECONDITION_FAILED

    /**
     * Signs and sends one request through [signedRequestGate] (GetCredential is the refresh the
     * gate serializes, so it bypasses it), then reports an accepted or unauthorized session
     * credential once the request has left the gate so a background refresh can start.
     */
    private suspend fun gatedSignedRequest(
        requiredSessionRevision: Long,
        endpoint: String,
        deadline: SignedRequestDeadline,
        block: suspend () -> Pair<WebRpcHttpResponse, SessionCredentialAnswer?>,
    ): WebRpcHttpResponse {
        val (response, answer) =
            if (endpoint == WaasApi.GetCredential.path) {
                block()
            } else {
                signedRequestGate.request(signingCredentialId(), deadline, block)
            }
        when (answer) {
            SessionCredentialAnswer.Accepted -> onSessionCredentialAccepted(requiredSessionRevision)
            SessionCredentialAnswer.Unauthorized -> onSessionCredentialUnauthorized(requiredSessionRevision)
            null -> Unit
        }
        return response
    }

    /**
     * Reports how WaaS answered a request signed with the wallet session's credential, or null
     * when there is nothing to follow up. A 7202 KeyNotFound or 7203 KeyExpired rejection ends the
     * session and fails the request as expired.
     */
    private fun observeSessionCredentialResponse(
        authorization: SignedRequestAuthorization,
        endpoint: String,
        statusCode: Int,
        body: String,
    ): SessionCredentialAnswer? {
        if (!authorization.usesSessionCredential) return null
        val isCredentialRead = endpoint == WaasApi.GetCredential.path
        if (statusCode in 200..299) {
            return if (isCredentialRead) null else SessionCredentialAnswer.Accepted
        }
        val error = decodeWebRpcError(statusCode, body)
        if (error.errorKind == ErrorKind.KEY_NOT_FOUND || error.errorKind == ErrorKind.KEY_EXPIRED) {
            // A guest session signs in again in the background: this request fails as sent, the session stays.
            if (onSessionCredentialRejected(authorization.credentialId)) return null
            throw OMSWalletSessionException(
                code = OMSWalletErrorCode.SessionExpired,
                message = "Wallet session expired",
                cause = error,
            )
        }
        // 7207 means a revoked credential or only a wallet access error; a credential read tells which.
        return if (!isCredentialRead && error.errorKind == ErrorKind.UNAUTHORIZED) SessionCredentialAnswer.Unauthorized else null
    }

    private fun resolveEndpoint(path: String): String =
        when {
            path.startsWith(WaasApi.basePath) -> path.removePrefix(WaasApi.basePath)
            path.startsWith("/") -> path
            else -> "/$path"
        }

    private fun defaultSignedHeaders(
        headers: Map<String, String>,
        walletSignatureHeader: String,
    ): Map<String, String> =
        linkedMapOf(
            OMSWalletEnvironment.accessKeyHeaderName to publishableKey(),
            "Accept" to "application/json",
            "Webrpc" to waasWebrpcHeaderValue,
            OMSWalletEnvironment.walletSignatureHeaderName to
                walletSignatureHeader.removePrefix(OMSWalletEnvironment.walletSignatureHeaderPrefix),
        ).apply {
            putAll(headers)
        }

    private fun defaultPublicHeaders(): Map<String, String> =
        mapOf(
            OMSWalletEnvironment.accessKeyHeaderName to publishableKey(),
            "Accept" to "application/json",
            "Webrpc" to waasWebrpcHeaderValue,
        )

    private fun technology.polygon.omswallet.internal.generated.waas.CommitVerifierResponse.toVerifierCommitment(): VerifierCommitment =
        VerifierCommitment(
            verifier = verifier,
            challenge = challenge,
        )

    private fun CompleteAuthResponse.toWalletAuthCompletion(): WalletAuthCompletion =
        WalletAuthCompletion(
            wallets = wallets.map { it.toModel() },
            nextWalletsCursor = page?.cursor?.takeIf { it.isNotBlank() },
            claimableWallets = claimable.orEmpty().map { it.toModel() },
            email = email,
            identity = identity,
            credential = credential.toWalletCredential(),
        )

    private fun WalletType.toNetworkFamily(): WaasNetworkFamily =
        when (this) {
            WalletType.Ethereum -> WaasNetworkFamily.EVM
            WalletType.Solana -> WaasNetworkFamily.Solana
            WalletType.Tron -> WaasNetworkFamily.Tron
            WalletType.UNKNOWN_DEFAULT -> WaasNetworkFamily.UNKNOWN_DEFAULT
        }

    private fun WalletImportCipherSuite.toWaas(): Ciphersuite =
        when (this) {
            WalletImportCipherSuite.X25519Sha256Aes256Gcm -> Ciphersuite.X25519_SHA256_AES_256_GCM
            WalletImportCipherSuite.X25519Sha256ChaCha20Poly1305 -> Ciphersuite.X25519_SHA256_ChaCha20_Poly1305
            WalletImportCipherSuite.P256Sha256Aes256Gcm -> Ciphersuite.P256_SHA256_AES_256_GCM
            WalletImportCipherSuite.P256Sha256ChaCha20Poly1305 -> Ciphersuite.P256_SHA256_ChaCha20_Poly1305
            WalletImportCipherSuite.MlKem768X25519Sha256Aes256Gcm -> Ciphersuite.MLKEM768_X25519_SHA256_AES_256_GCM
            WalletImportCipherSuite.MlKem768X25519Sha256ChaCha20Poly1305 -> Ciphersuite.MLKEM768_X25519_SHA256_ChaCha20_Poly1305
        }

    private fun WaasWalletType.toModel(): WalletType =
        when (this) {
            WaasWalletType.Ethereum -> WalletType.Ethereum
            WaasWalletType.Solana -> WalletType.Solana
            WaasWalletType.Tron -> WalletType.Tron
            WaasWalletType.UNKNOWN_DEFAULT -> WalletType.UNKNOWN_DEFAULT
        }

    private fun WaasNetworkFamily.toWalletType(): WalletType =
        when (this) {
            WaasNetworkFamily.EVM -> WalletType.Ethereum

            WaasNetworkFamily.Solana -> WalletType.Solana

            WaasNetworkFamily.Tron -> WalletType.Tron

            WaasNetworkFamily.UNKNOWN_DEFAULT -> throw OMSWalletResponseException(
                message = "Wallet response has an invalid networkFamily",
            )
        }

    private fun WaasKeyOrigin.toModel(): WalletKeyOrigin =
        when (this) {
            WaasKeyOrigin.Enclave -> WalletKeyOrigin.Enclave

            WaasKeyOrigin.Imported -> WalletKeyOrigin.Imported

            WaasKeyOrigin.UNKNOWN_DEFAULT -> throw OMSWalletResponseException(
                message = "Wallet response has an invalid keyOrigin",
            )
        }

    private fun TransactionMode.toWaas(): WaasTransactionMode =
        when (this) {
            TransactionMode.Native -> WaasTransactionMode.Native
            TransactionMode.Relayer -> WaasTransactionMode.Relayer
            TransactionMode.UNKNOWN_DEFAULT -> WaasTransactionMode.UNKNOWN_DEFAULT
        }

    private fun WaasTransactionStatus.toModel(): TransactionStatus =
        when (this) {
            WaasTransactionStatus.Quoted -> TransactionStatus.Quoted
            WaasTransactionStatus.Pending -> TransactionStatus.Pending
            WaasTransactionStatus.Executed -> TransactionStatus.Executed
            WaasTransactionStatus.Failed -> TransactionStatus.Failed
            WaasTransactionStatus.UNKNOWN_DEFAULT -> TransactionStatus.UNKNOWN_DEFAULT
        }

    private fun WaasWallet.toModel(): Wallet {
        val type =
            networkFamily?.toWalletType() ?: throw OMSWalletResponseException(
                message = "Wallet response is missing networkFamily",
            )
        // Checks the shape only; EIP-55 checksum casing is not enforced.
        if (type == WalletType.Ethereum && !address.isEthereumHexAddress()) {
            throw OMSWalletResponseException(message = "Ethereum wallet response has an invalid address")
        }
        return Wallet(
            id = id,
            type = type,
            address = address,
            reference = reference,
            keyOrigin =
                keyOrigin?.toModel() ?: throw OMSWalletResponseException(
                    message = "Wallet response is missing keyOrigin",
                ),
        )
    }

    private fun WaasFeeToken.toModel(): FeeToken =
        FeeToken(
            network = network,
            name = name,
            symbol = symbol,
            type = type,
            decimals = decimals,
            logoUrl = logoUrl,
            contractAddress = contractAddress,
            tokenId = tokenId,
        )

    private fun WaasFeeOption.toModel(): FeeOption =
        FeeOption(
            token = token.toModel(),
            value = value,
            displayValue = displayValue,
        )

    private fun FeeOptionSelection.toWaas(): WaasFeeOptionSelection =
        WaasFeeOptionSelection(
            token = token,
            index = index,
        )

    private fun Page.toWaas(): WaasPage =
        WaasPage(
            limit = limit,
            cursor = cursor,
        )

    private fun AbiArg.toWaas(): WaasAbiArg =
        WaasAbiArg(
            type = type,
            value = value,
        )

    private fun WaasCredentialInfo.toWalletCredential(): WalletCredential =
        WalletCredential(
            credentialId = credentialId,
            expiresAt = expiresAt,
            isCaller = isCaller,
        )

    private fun WaasCredentialInfo.toModel(): AccessGrant =
        when (type) {
            WaasCredentialType.Direct -> {
                AccessGrant.Direct(toWalletCredential(), identity?.toModel())
            }

            WaasCredentialType.Remote -> {
                AccessGrant.Remote(
                    credential = toWalletCredential(),
                    sessionId =
                        sessionId?.takeIf(String::isNotBlank)
                            ?: throw OMSWalletResponseException(message = "Remote access credential is missing sessionId"),
                    metadata =
                        metadata?.toModel()
                            ?: throw OMSWalletResponseException(message = "Remote access credential is missing metadata"),
                    grants =
                        grants?.entries?.map { it.toModel() }
                            ?: throw OMSWalletResponseException(message = "Remote access credential is missing grants"),
                    identity = identity?.toModel(),
                )
            }

            WaasCredentialType.UNKNOWN_DEFAULT -> {
                throw OMSWalletResponseException(message = "Access response has an invalid credential type")
            }
        }

    private fun Account.toModel(): LinkedAccount =
        LinkedAccount(
            identity = identity.toModel(),
            walletId = walletId,
            email = email,
            linkedAt = linkedAt,
            isCaller = isCaller,
        )

    private fun Identity.toModel(): OMSWalletIdentity {
        if (type == IdentityType.UNKNOWN_DEFAULT || sub.isBlank()) {
            throw OMSWalletResponseException(message = "Identity is missing required fields")
        }
        return OMSWalletIdentity(type = type.wireValue, issuer = iss?.takeIf(String::isNotBlank), subject = sub)
    }

    private fun WaasListAccessResponse.toModel(): AccessGrantPage =
        AccessGrantPage(
            grants = credentials.map { it.toModel() },
            page =
                page?.let {
                    Page(
                        limit = it.limit,
                        cursor = it.cursor,
                    )
                },
        )

    private fun AccessGrantType.toWaas(): WaasCredentialType =
        when (this) {
            AccessGrantType.Direct -> WaasCredentialType.Direct
            AccessGrantType.Remote -> WaasCredentialType.Remote
        }

    private fun WaasCredentialMetadata.toModel(): RemoteCredentialMetadata =
        RemoteCredentialMetadata(
            appUrl = appUrl,
            appName = appName,
            appLogoUrl = appLogoUrl,
            custom = custom,
        )

    private fun SmartSessionGrant.toWaas(index: Int): Grant =
        when (this) {
            is SmartSessionGrant.NativeTransfer -> {
                to?.forEachIndexed { recipient, address ->
                    require(address.isEthereumHexAddress()) { "Invalid native transfer recipient" }
                    requireValidAddressChecksum(address, "grants[$index].to[$recipient]")
                }
                require(limit.signum() >= 0) { "Native transfer limit must be non-negative" }
                Grant(
                    kind = GrantKind.NativeTransfer,
                    nativeTransfer = NativeTransferGrant(to = to, limit = limit.toString()),
                )
            }

            is SmartSessionGrant.Erc20Transfer -> {
                require(token.isEthereumHexAddress()) { "Invalid ERC-20 token address" }
                require(to?.isEthereumHexAddress() != false) { "Invalid ERC-20 recipient" }
                requireValidAddressChecksum(token, "grants[$index].token")
                to?.let { requireValidAddressChecksum(it, "grants[$index].to") }
                require(limit.signum() >= 0) { "ERC-20 transfer limit must be non-negative" }
                Grant(
                    kind = GrantKind.ERC20Transfer,
                    erc20transfer =
                        ERC20TransferGrant(
                            token = token,
                            to = to,
                            limit = limit.toString(),
                            cumulative = cumulative,
                        ),
                )
            }

            is SmartSessionGrant.ContractCall -> {
                require(to.isEthereumHexAddress()) { "Invalid contract address" }
                requireValidAddressChecksum(to, "grants[$index].to")
                params?.forEachIndexed { paramIndex, param ->
                    if (param.type == "address") {
                        requireValidAddressChecksum(param.value, "grants[$index].params[$paramIndex].value")
                    }
                }
                Grant(
                    kind = GrantKind.ContractCall,
                    contractCall =
                        ContractCallGrant(
                            to = to,
                            signature = signature,
                            params =
                                params?.map {
                                    ParamConstraint(
                                        name = it.name,
                                        type = it.type,
                                        operation = it.operation.toWaas(),
                                        value = it.value,
                                        cumulative = it.cumulative,
                                    )
                                },
                        ),
                )
            }

            is SmartSessionGrant.TypedDataSign -> {
                Grant(
                    kind = GrantKind.TypedDataSign,
                    typedDataSign =
                        TypedDataSignGrant(
                            domain =
                                TypedDataDomainPin(
                                    name = domain.name,
                                    version = domain.version,
                                    chainId = domain.chainId.toString(),
                                    verifyingContract = domain.verifyingContract,
                                    salt = domain.salt,
                                ),
                            types = types,
                            primaryType = primaryType,
                            fields =
                                fields?.map {
                                    WaasTypedDataFieldConstraint(
                                        path = it.path,
                                        operation = it.operation.toWaas(),
                                        value = it.value,
                                        cumulative = it.cumulative,
                                    )
                                },
                            maxUses = maxUses,
                            window = window?.let { UsageWindow(start = it.start, duration = it.durationSeconds, maxUses = it.maxUses) },
                        ),
                )
            }

            SmartSessionGrant.Unknown -> {
                throw IllegalArgumentException("A grant of a kind this SDK version does not know cannot be authorized")
            }
        }

    private fun SmartSessionRuleOperation.toWaas(): RuleOperation =
        when (this) {
            SmartSessionRuleOperation.Equal -> RuleOperation.Equal
            SmartSessionRuleOperation.NotEqual -> RuleOperation.NotEqual
            SmartSessionRuleOperation.Gte -> RuleOperation.Gte
            SmartSessionRuleOperation.Lte -> RuleOperation.Lte
        }

    private fun RuleOperation.toModel(): SmartSessionRuleOperation =
        when (this) {
            RuleOperation.Equal -> SmartSessionRuleOperation.Equal
            RuleOperation.NotEqual -> SmartSessionRuleOperation.NotEqual
            RuleOperation.Gte -> SmartSessionRuleOperation.Gte
            RuleOperation.Lte -> SmartSessionRuleOperation.Lte
            RuleOperation.UNKNOWN_DEFAULT -> throw OMSWalletResponseException(message = "Session contains an invalid constraint operation")
        }

    /**
     * Reads a grant WaaS returned. Shape only: WaaS validated it when it was authorized. A kind this
     * SDK does not know is [SmartSessionGrant.Unknown], so one new grant does not make a whole
     * session unreadable.
     */
    private fun Grant.toModel(): SmartSessionGrant =
        when (kind) {
            GrantKind.NativeTransfer -> {
                val entry =
                    nativeTransfer
                        ?: throw OMSWalletResponseException(message = "Session contains an invalid native transfer grant")
                entry.to?.forEach { requireResponseAddress(it, "native transfer recipient") }
                SmartSessionGrant.NativeTransfer(
                    to = entry.to,
                    limit = entry.limit.toUnsignedBigInteger("native transfer limit"),
                )
            }

            GrantKind.ERC20Transfer -> {
                val entry =
                    erc20transfer
                        ?: throw OMSWalletResponseException(message = "Session contains an invalid ERC-20 transfer grant")
                requireResponseAddress(entry.token, "ERC-20 token")
                entry.to?.let { requireResponseAddress(it, "ERC-20 recipient") }
                SmartSessionGrant.Erc20Transfer(
                    token = entry.token,
                    to = entry.to,
                    limit = entry.limit.toUnsignedBigInteger("ERC-20 transfer limit"),
                    cumulative = entry.cumulative,
                )
            }

            GrantKind.ContractCall -> {
                val entry =
                    contractCall
                        ?: throw OMSWalletResponseException(message = "Session contains an invalid contract call grant")
                requireResponseAddress(entry.to, "contract")
                SmartSessionGrant.ContractCall(
                    to = entry.to,
                    signature = entry.signature,
                    params =
                        entry.params?.map {
                            ContractCallParamConstraint(
                                name = it.name,
                                type = it.type,
                                operation = it.operation.toModel(),
                                value = it.value,
                                cumulative = it.cumulative,
                            )
                        },
                )
            }

            GrantKind.TypedDataSign -> {
                val entry =
                    typedDataSign
                        ?: throw OMSWalletResponseException(message = "Session contains an invalid typed-data grant")
                val chainId = entry.domain.chainId.toLongOrNull()
                if (chainId == null || chainId <= 0 || chainId.toString() != entry.domain.chainId) {
                    throw OMSWalletResponseException(message = "Session contains an invalid typed-data chain ID")
                }
                entry.domain.verifyingContract?.let { requireResponseAddress(it, "typed-data verifying contract") }
                if (entry.domain.salt?.matches(HEX32_PATTERN) == false) {
                    throw OMSWalletResponseException(message = "Session contains an invalid typed-data salt")
                }
                if (entry.types !is JsonObject) {
                    throw OMSWalletResponseException(message = "Session contains invalid typed-data types")
                }
                SmartSessionGrant.TypedDataSign(
                    domain =
                        technology.polygon.omswallet.models.TypedDataDomainPin(
                            name = entry.domain.name,
                            version = entry.domain.version,
                            chainId = chainId,
                            verifyingContract = entry.domain.verifyingContract,
                            salt = entry.domain.salt,
                        ),
                    types = entry.types,
                    primaryType = entry.primaryType,
                    fields =
                        entry.fields?.map {
                            TypedDataFieldConstraint(
                                path = it.path,
                                operation = it.operation.toModel(),
                                value = it.value,
                                cumulative = it.cumulative,
                            )
                        },
                    maxUses = entry.maxUses,
                    window =
                        entry.window?.let {
                            SmartSessionUsageWindow(start = it.start, durationSeconds = it.duration, maxUses = it.maxUses)
                        },
                )
            }

            GrantKind.UNKNOWN_DEFAULT -> {
                SmartSessionGrant.Unknown
            }
        }

    private fun WaasSessionInfo.toModel(): RemoteAccessSession {
        val parsedChainId = chainId.toIntOrNull()
        if (parsedChainId == null || parsedChainId <= 0 || parsedChainId.toString() != chainId) {
            throw OMSWalletResponseException(message = "Session contains an invalid chain ID")
        }
        requireResponseAddress(signerAddress, "signer address")
        if (sessionId.isBlank() || walletId.isBlank() || expiresAt.isBlank()) {
            throw OMSWalletResponseException(message = "Session response is missing required fields")
        }
        return RemoteAccessSession(
            sessionId = sessionId,
            walletId = walletId,
            signerAddress = signerAddress,
            grants = grants.entries.map { it.toModel() },
            chainId = parsedChainId,
            expiresAt = expiresAt,
        )
    }

    private fun WaasGrantUsage.toModel(): SmartSessionGrantUsage =
        SmartSessionGrantUsage(
            grant = grant.toModel(),
            used = used?.toUnsignedBigInteger("grant usage"),
            uses = uses,
            window =
                window?.let {
                    SmartSessionWindowUsage(
                        index = it.index,
                        uses = it.uses,
                        used = it.used?.toUnsignedBigInteger("grant usage window"),
                    )
                },
        )

    private fun String.toUnsignedBigInteger(field: String): BigInteger {
        val parsed = toBigIntegerOrNull()
        if (parsed == null || parsed.signum() < 0 || parsed.toString() != this) {
            throw OMSWalletResponseException(message = "Session contains an invalid $field")
        }
        return parsed
    }

    private fun requireResponseAddress(
        value: String,
        field: String,
    ) {
        if (!value.isEthereumHexAddress()) {
            throw OMSWalletResponseException(message = "Session contains an invalid $field")
        }
    }

    private fun WaasTransactionStatusResponse.toModel(): TransactionStatusResponse =
        TransactionStatusResponse(
            status = status.toModel(),
            txnHash = txnHash,
        )

    private fun PrepareResponse.toPreparedWalletTransaction(): PreparedWalletTransaction =
        PreparedWalletTransaction(
            txnId = txnId,
            sponsored = sponsored,
            feeOptions = feeOptions.map { it.toModel() },
            maxBurn = maxBurn,
        )

    companion object {
        // Mirrors the generated TypeScript/Swift WebrpcHeaderValue; the Kotlin target emits no
        // header constant, so the generator versions come from the WaasWalletClient.kt header.
        private const val waasWebrpcHeaderValue =
            "webrpc@v0.47.0;kotlin@v0.47.0;waas@$WEBRPC_SCHEMA_VERSION"
    }
}

private fun String.toWalletType(): WalletType = WalletType.entries.firstOrNull { it.wireValue == this } ?: WalletType.UNKNOWN_DEFAULT

/** Shape-only `0x` + 40 hex check; EIP-55 checksum casing is not enforced. */
@JvmSynthetic
internal fun String.isEthereumHexAddress(): Boolean = length == 42 && startsWith("0x") && drop(2).all { it.digitToIntOrNull(16) != null }

@JvmSynthetic
internal fun requireEvmWalletAddress(walletAddress: String) {
    require(walletAddress.isEthereumHexAddress()) { "walletAddress is not a valid EVM address: $walletAddress" }
}

/**
 * Throws if [value] is a mixed-case EVM address whose casing is not its EIP-55 checksum. All other
 * strings pass, including single-case addresses and strings that are not addresses.
 */
@JvmSynthetic
internal fun requireValidAddressChecksum(
    value: String,
    field: String,
) {
    val digits = if (value.startsWith("0x") || value.startsWith("0X")) value.substring(2) else value
    if (digits.length != 40 || !digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return
    if (digits.none { it in 'a'..'f' } || digits.none { it in 'A'..'F' }) return

    val lowercase = digits.lowercase()
    val keccak = KeccakDigest(256)
    keccak.update(lowercase.toByteArray(Charsets.US_ASCII), 0, lowercase.length)
    val hash = ByteArray(keccak.digestSize).also { keccak.doFinal(it, 0) }
    val checksummed =
        lowercase
            .mapIndexed { index, digit ->
                val nibble = (hash[index / 2].toInt() shr if (index % 2 == 0) 4 else 0) and 0x0f
                if (nibble >= 8) digit.uppercaseChar() else digit
            }.joinToString("")
    require(digits == checksummed) {
        "$field is not a valid address: the checksum of $value does not match. Copy the address again from its source."
    }
}

/** Applies [requireValidAddressChecksum] to every address in a contract call argument. */
private fun requireValidAbiAddressChecksums(
    type: String,
    value: JsonElement,
    field: String,
) {
    when {
        type == "tuple" -> {
            (value as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach { child ->
                val childType = (child["type"] as? JsonPrimitive)?.content ?: return@forEach
                requireValidAbiAddressChecksums(childType, child["value"] ?: return@forEach, field)
            }
        }

        type == "tuple[]" -> {
            (value as? JsonArray)?.forEach { requireValidAbiAddressChecksums("tuple", it, field) }
        }

        type == "address" || type.startsWith("address[") -> {
            if (value is JsonArray) {
                value.forEach { requireValidAbiAddressChecksums(type, it, field) }
            } else if (value is JsonPrimitive && value.isString) {
                // WaaS also reads an address array from a string that holds a JSON array.
                val array =
                    value.content
                        .takeIf { type != "address" && it.trimStart().startsWith("[") }
                        ?.let { runCatching { OMSWalletJson.json.parseToJsonElement(it) }.getOrNull() as? JsonArray }
                if (array != null) {
                    requireValidAbiAddressChecksums(type, array, field)
                } else {
                    requireValidAddressChecksum(value.content, field)
                }
            }
        }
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

private object BackgroundCredentialRefreshLauncher : CredentialRefreshLauncher {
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

private object TimerSessionExpiryScheduler : SessionExpiryScheduler {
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
private object AndroidMainThreadSessionChangeDispatcher : SessionChangeDispatcher {
    override fun dispatch(action: () -> Unit) {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        val posted = mainLooper != null && runCatching { Handler(mainLooper).post(action) }.getOrDefault(false)
        if (!posted) {
            action()
        }
    }
}

private fun OMSWalletSessionSnapshot.isExpired(referenceTime: Long): Boolean {
    val expiresAt = expiresAtEpochMillis() ?: return false
    return expiresAt <= referenceTime
}

/** Whether the session's lifetime cap has passed: it has ended, whatever WaaS would say. */
private fun OMSWalletSessionSnapshot.hasPassedLifetimeCap(now: Long): Boolean = expiryBounds?.let { now >= it.ceilingEpochMillis } == true

private fun OMSWalletSessionSnapshot.expiresAtEpochMillis(): Long? = expiresAt?.let(OMSWalletIsoTimestamps::parseEpochMillis)

/** Public session metadata for an active wallet session; null while signed out or pending. */
private fun OMSWalletSessionSnapshot.toPublicSession(): OMSWalletSession? {
    if (wallet == null) return null
    val expiresAt = expiresAt?.takeIf(String::isNotBlank) ?: return null
    val auth = auth ?: return null
    return OMSWalletSession(expiresAt = expiresAt, auth = auth)
}

/**
 * The expired session, ended at [expiredAt] or else its expiry; [OMSWalletExpiredSession.wallet] is
 * null when a manual wallet selection was pending. Null without a parseable expiry.
 */
private fun OMSWalletSessionSnapshot.toExpiredSession(expiredAt: String? = null): OMSWalletExpiredSession? {
    expiresAtEpochMillis() ?: return null
    val expiresAt = expiresAt ?: return null
    val auth = auth ?: return null
    return OMSWalletExpiredSession(
        wallet = wallet,
        session = OMSWalletSession(expiresAt = expiresAt, auth = auth),
        expiredAt = expiredAt ?: expiresAt,
    )
}

private const val CREDENTIAL_REFRESH_INTERVAL_MILLIS: Long = 6 * 60 * 60 * 1000L
private const val CREDENTIAL_RETRY_INITIAL_DELAY_MILLIS: Long = 60_000L
private const val CREDENTIAL_RETRY_MAX_DELAY_MILLIS: Long = 15 * 60_000L

/** WaaS's answers to UseWallet for a wallet that is gone or in another scope (7300) or not the caller's (7301). */
private val WALLET_NOT_REACHABLE = setOf(ErrorKind.WALLET_NOT_FOUND, ErrorKind.ACCOUNT_NOT_FOUND)

private val CREDENTIAL_ENDED = setOf(ErrorKind.KEY_NOT_FOUND, ErrorKind.KEY_EXPIRED)

private const val NO_PENDING_EMAIL_SIGN_IN: String = "No email sign-in in progress. Call startEmailAuth first."

private const val NO_PENDING_EMAIL_LINK: String = "No email link in progress. Call startEmailLink first."

/** Waits before each resend of the `UseWallet` that ends a guest upgrade. */
private val UPGRADE_BIND_BACKOFF_MILLIS = listOf(500L, 1_500L)

/**
 * WaaS codes with which an Execute is refused before anything is submitted, on every network: the
 * credential middleware's refusals (7201, 7205, 7206, 7207), and InvalidRequest (7200),
 * TransactionNotFound (7308), InvalidFeeOption (7310), GuardRejected (7315) and GuardUnavailable
 * (7316), which WaaS raises only before it claims the transaction as pending. After the claim WaaS
 * answers only TransactionBroadcastFailed (7311) or, for EVM, TransactionSimulationFailed (7314).
 * TransactionExpired (7309) is left out: WaaS also returns it for a transaction an earlier Execute
 * already claimed.
 */
private val EXECUTE_REFUSED_BEFORE_SUBMISSION =
    setOf(
        // A guest session's rejected credential (other sessions end with OMS_SESSION_EXPIRED first).
        ErrorKind.KEY_NOT_FOUND,
        ErrorKind.KEY_EXPIRED,
        ErrorKind.INVALID_REQUEST,
        ErrorKind.INVALID_SIGNATURE,
        ErrorKind.USAGE_LIMIT_EXCEEDED,
        ErrorKind.PRECONDITION_FAILED,
        ErrorKind.UNAUTHORIZED,
        ErrorKind.TRANSACTION_NOT_FOUND,
        ErrorKind.INVALID_FEE_OPTION,
        ErrorKind.GUARD_REJECTED,
        ErrorKind.GUARD_UNAVAILABLE,
    )

/** Waits before each resend of an unconfirmed Execute; all fit well inside WaaS's 30-minute resend window. */
private val EXECUTE_RESEND_BACKOFF_MILLIS = longArrayOf(1_000L, 2_000L, 4_000L)

/** One deadline per signed request, covering its gate wait, signing, nonce resends, and HTTP calls. */
private const val SIGNED_REQUEST_TIMEOUT_MILLIS: Long = 30_000L

/** How many times a signed request is re-signed after WaaS answers 412, 7206 PreconditionFailed. */
private const val REJECTED_NONCE_MAX_RETRIES: Int = 2

/** Milliseconds before the first 7206 resend; each later one waits twice as long. */
private const val REJECTED_NONCE_RESEND_BACKOFF_MILLIS: Long = 100L

/**
 * Methods whose 7206 can follow a committed effect: WaaS stores the new wallet before it grants the
 * caller access, and that grant can fail with 7206. Resending would create a second wallet, or report
 * an imported key as already imported.
 */
private val NOT_RESENT_ON_PRECONDITION_FAILED =
    setOf(WaasApi.CreateWallet.path, WaasApi.ClaimWallet.path, WaasApi.ImportWallet.path)

private val HEX32_PATTERN = Regex("^0x[0-9a-fA-F]{64}$")

private const val GOOGLE_ISSUER: String = "https://accounts.google.com"
private const val APPLE_ISSUER: String = "https://appleid.apple.com"
