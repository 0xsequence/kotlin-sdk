package technology.polygon.omswallet.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement
import technology.polygon.omswallet.Network
import technology.polygon.omswallet.OMSWalletAttestationException
import technology.polygon.omswallet.OMSWalletAttestationPolicy
import technology.polygon.omswallet.OMSWalletEmailSessionAuth
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletGuestSessionAuth
import technology.polygon.omswallet.OMSWalletOperation
import technology.polygon.omswallet.OMSWalletSession
import technology.polygon.omswallet.OMSWalletSessionChangeEvent
import technology.polygon.omswallet.OMSWalletSessionException
import technology.polygon.omswallet.OMSWalletStorageException
import technology.polygon.omswallet.OMSWalletValidationException
import technology.polygon.omswallet.SolanaNetwork
import technology.polygon.omswallet.TronNetwork
import technology.polygon.omswallet.auth.ResolvedOidcRedirect
import technology.polygon.omswallet.auth.WALLET_NOT_REACHABLE
import technology.polygon.omswallet.auth.answeredRedirect
import technology.polygon.omswallet.auth.authorizationCode
import technology.polygon.omswallet.auth.beginSignIn
import technology.polygon.omswallet.auth.commitSignInLocked
import technology.polygon.omswallet.auth.commitVerifier
import technology.polygon.omswallet.auth.completeAuth
import technology.polygon.omswallet.auth.completeDeviceAuth
import technology.polygon.omswallet.auth.completeWalletAuth
import technology.polygon.omswallet.auth.emailProof
import technology.polygon.omswallet.auth.endFailedSignIn
import technology.polygon.omswallet.auth.endingSignInOnFailure
import technology.polygon.omswallet.auth.guestWalletUnreachable
import technology.polygon.omswallet.auth.idTokenProof
import technology.polygon.omswallet.auth.linkAccount
import technology.polygon.omswallet.auth.linkWalletIds
import technology.polygon.omswallet.auth.listAccountsPage
import technology.polygon.omswallet.auth.loadGuestRecord
import technology.polygon.omswallet.auth.oidcIdTokenSessionAuth
import technology.polygon.omswallet.auth.oidcRedirectSessionAuth
import technology.polygon.omswallet.auth.redirectProof
import technology.polygon.omswallet.auth.requireWaasSessionLifetimeSeconds
import technology.polygon.omswallet.auth.resolveOidcRedirect
import technology.polygon.omswallet.auth.saveGuestRecord
import technology.polygon.omswallet.auth.startRedirect
import technology.polygon.omswallet.auth.takeOidcRedirectAuth
import technology.polygon.omswallet.auth.toWalletType
import technology.polygon.omswallet.auth.verifySignIn
import technology.polygon.omswallet.indexer.IndexerClient
import technology.polygon.omswallet.internal.generated.waas.AuthPurpose
import technology.polygon.omswallet.internal.generated.waas.AuthorizeRemoteAccessRequest
import technology.polygon.omswallet.internal.generated.waas.GetIDTokenRequest
import technology.polygon.omswallet.internal.generated.waas.GetSessionRequest
import technology.polygon.omswallet.internal.generated.waas.GetSessionUsageRequest
import technology.polygon.omswallet.internal.generated.waas.Grants
import technology.polygon.omswallet.internal.generated.waas.Identity
import technology.polygon.omswallet.internal.generated.waas.IdentityType
import technology.polygon.omswallet.internal.generated.waas.InspectCredentialRequest
import technology.polygon.omswallet.internal.generated.waas.IsValidMessageSignatureRequest
import technology.polygon.omswallet.internal.generated.waas.IsValidTypedDataSignatureRequest
import technology.polygon.omswallet.internal.generated.waas.ListAccessRequest
import technology.polygon.omswallet.internal.generated.waas.PrepareEthereumContractCallRequest
import technology.polygon.omswallet.internal.generated.waas.PrepareEthereumTransactionRequest
import technology.polygon.omswallet.internal.generated.waas.PrepareSolanaTransferRequest
import technology.polygon.omswallet.internal.generated.waas.PrepareTronContractCallRequest
import technology.polygon.omswallet.internal.generated.waas.PrepareTronTransactionRequest
import technology.polygon.omswallet.internal.generated.waas.RevokeAccessRequest
import technology.polygon.omswallet.internal.generated.waas.SignMessageRequest
import technology.polygon.omswallet.internal.generated.waas.SignTypedDataRequest
import technology.polygon.omswallet.internal.generated.waas.SolanaRecipient
import technology.polygon.omswallet.internal.generated.waas.UnlinkAccountRequest
import technology.polygon.omswallet.internal.generated.waas.WebRpcError
import technology.polygon.omswallet.models.AbiArg
import technology.polygon.omswallet.models.AccessGrant
import technology.polygon.omswallet.models.AccessGrantPage
import technology.polygon.omswallet.models.AccessGrantType
import technology.polygon.omswallet.models.AuthorizedRemoteAccess
import technology.polygon.omswallet.models.EncryptedWalletImportKeyMaterial
import technology.polygon.omswallet.models.FeeOptionSelector
import technology.polygon.omswallet.models.LinkedAccount
import technology.polygon.omswallet.models.OMSWalletIdentity
import technology.polygon.omswallet.models.Page
import technology.polygon.omswallet.models.RemoteAccessSession
import technology.polygon.omswallet.models.RemoteCredentialMetadata
import technology.polygon.omswallet.models.SendTransactionRequest
import technology.polygon.omswallet.models.SendTransactionResponse
import technology.polygon.omswallet.models.SmartSessionGrant
import technology.polygon.omswallet.models.SmartSessionGrantUsage
import technology.polygon.omswallet.models.TransactionMode
import technology.polygon.omswallet.models.TransactionStatusPollingOptions
import technology.polygon.omswallet.models.TransactionStatusResponse
import technology.polygon.omswallet.models.Wallet
import technology.polygon.omswallet.models.WalletImportCipherSuite
import technology.polygon.omswallet.models.WalletImportPrivateKey
import technology.polygon.omswallet.models.WalletImportRecipientKey
import technology.polygon.omswallet.models.WalletType
import technology.polygon.omswallet.network.OMSWalletEnvironment
import technology.polygon.omswallet.network.OMSWalletHttpClient
import technology.polygon.omswallet.runOMSWalletOperation
import technology.polygon.omswallet.session.KeySlot
import technology.polygon.omswallet.session.Login
import technology.polygon.omswallet.session.OMSWalletSessionSnapshot
import technology.polygon.omswallet.session.PendingEmailLink
import technology.polygon.omswallet.session.PendingEmailSignIn
import technology.polygon.omswallet.session.SessionHolder
import technology.polygon.omswallet.session.SessionState
import technology.polygon.omswallet.session.authorizeSignedRequest
import technology.polygon.omswallet.session.endSessionLocked
import technology.polygon.omswallet.session.endSessionRejectedForCredential
import technology.polygon.omswallet.session.markCredentialReadLocked
import technology.polygon.omswallet.session.refreshCredentialIfDue
import technology.polygon.omswallet.session.refreshRejectedCredential
import technology.polygon.omswallet.session.requireActiveWalletSession
import technology.polygon.omswallet.session.requireWalletSelectionOrActiveSession
import technology.polygon.omswallet.session.requireWalletType
import technology.polygon.omswallet.session.scheduleSessionExpiryLocked
import technology.polygon.omswallet.session.signingCredentialId
import technology.polygon.omswallet.session.toPublicSession
import technology.polygon.omswallet.session.walletAddress
import technology.polygon.omswallet.session.walletId
import technology.polygon.omswallet.storage.OMSWalletSessionMetadataStore
import technology.polygon.omswallet.toOMSWalletException
import technology.polygon.omswallet.waas.WaasTransport
import technology.polygon.omswallet.waas.deviceCommitRequest
import technology.polygon.omswallet.waas.emailCommitRequest
import technology.polygon.omswallet.waas.oidcIdTokenCommitRequest
import technology.polygon.omswallet.waas.toModel
import technology.polygon.omswallet.waas.toPreparedWalletTransaction
import technology.polygon.omswallet.waas.toWaas
import technology.polygon.omswallet.waas.typedDataJsonString
import technology.polygon.omswallet.wallet.WalletClient.Companion.DEFAULT_SESSION_LIFETIME_SECONDS
import technology.polygon.omswallet.wallet.WalletClient.Companion.MAX_SESSION_LIFETIME_SECONDS
import java.math.BigInteger
import technology.polygon.omswallet.internal.generated.waas.NetworkFamily as WaasNetworkFamily
import technology.polygon.omswallet.internal.generated.waas.TransactionMode as WaasTransactionMode

class WalletClient private constructor(
    internal val projectId: String,
    internal val environment: OMSWalletEnvironment,
    private val transport: OMSWalletHttpClient,
    internal val runtime: WalletScopeRuntime,
    internal val oidcNonceGenerator: () -> String,
    internal val defaultStatusPolling: TransactionStatusPollingOptions,
    internal val transactionStatusDelay: suspend (Long) -> Unit,
    internal val monotonicNanos: () -> Long,
    private val attestation: WaasAttestationCheck?,
    internal val foregroundRunner: ForegroundRunner,
    internal val signedRequestTimeoutMillis: Long,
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
                    holder =
                        SessionHolder(
                            sessionStore = sessionStore,
                            oidcRedirectAuthStore = oidcRedirectAuthStore,
                            sessionKey = credentialSigner ?: MissingCredentialSigner,
                            guestKey = guestCredentialSigner,
                            dispatcher = sessionChangeDispatcher,
                        ),
                    oidcRedirectAuthStore = oidcRedirectAuthStore,
                    guestKey = guestCredentialSigner,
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

    internal val holder: SessionHolder = runtime.holder
    internal val oidcRedirectAuthStore: OidcRedirectAuthStore? = runtime.oidcRedirectAuthStore
    internal val guestAccountStore: GuestAccountStore? = runtime.guestAccountStore
    internal val waas: WaasTransport =
        WaasTransport(
            publishableKey = { runtime.publishableKey },
            environment = environment,
            transport = transport,
            authorizeSignedRequest = ::authorizeSignedRequest,
            onSessionCredentialRejected = ::endSessionRejectedForCredential,
            onSessionCredentialAccepted = ::refreshCredentialIfDue,
            onSessionCredentialUnauthorized = ::refreshRejectedCredential,
            keyQueue = runtime.keyQueue,
            signingCredentialId = ::signingCredentialId,
            attestation = attestation,
            signedRequestTimeoutMillis = signedRequestTimeoutMillis,
        )
    internal val indexerClient: IndexerClient =
        IndexerClient.create(
            publishableKey = { runtime.publishableKey },
            environment = environment,
            transport = transport,
        )

    /** The newest publishable key of this client's session scope, which every client of it sends. */
    internal val currentPublishableKey: String
        get() = runtime.publishableKey

    internal val hasPendingSignIn: Boolean
        get() = holder.locked { holder.state.snapshot()?.let { it.walletAddress.isNullOrBlank() } ?: false }

    /**
     * The active wallet, or null until auth completes or a session is restored,
     * while a manual wallet selection is pending, and after sign-out or session
     * expiry. Same shape as [listWallets] entries;
     * branch on [Wallet.type] before using [Wallet.address] with family-specific
     * code.
     */
    val activeWallet: Wallet?
        get() = holder.locked { (holder.state as? SessionState.Active)?.wallet }

    /**
     * Expiry and auth metadata for the active wallet session. Non-null exactly
     * when [activeWallet] is.
     *
     * Pending email OTP, OIDC redirect, and manual wallet-selection state are
     * intentionally not exposed here.
     */
    val session: OMSWalletSession?
        get() = holder.locked { holder.state.snapshot()?.toPublicSession() }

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
    fun onSessionChange(listener: (OMSWalletSessionChangeEvent) -> Unit): () -> Unit = holder.onSessionChange(listener)

    internal val signerAddress: String?
        get() = holder.locked { holder.state.snapshot()?.signerAddress }

    /**
     * Installs [snapshot] as the current session with its expiry read just now, as after sign-in.
     * Unlike [restorePersistedSession], it does not treat the expiry as possibly stale.
     */
    internal fun restoreSession(snapshot: OMSWalletSessionSnapshot) {
        holder.locked {
            runtime.initialized = true
            holder.forgetExpiry()
            val login = Login(slotOf(snapshot)).apply { restoreFrom(snapshot) }
            val active = holder.install(SessionState.Active(login, requireNotNull(snapshot.wallet)))
            holder.markPublished()
            markCredentialReadLocked(login, readAt = runtime.now())
            scheduleSessionExpiryLocked(active)
        }
    }

    internal fun snapshotSession(): OMSWalletSessionSnapshot? = holder.locked { holder.state.snapshot() }

    /**
     * Ends the wallet session and deletes its key. Sign in again to use a wallet.
     *
     * Main error codes: [OMSWalletErrorCode.StorageError] (the session is still cleared in memory).
     */
    fun signOut() {
        holder.locked {
            runtime.initialized = true
            endSessionLocked(OMSWalletOperation.WalletSignOut)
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
            val signingIn = beginSignIn(KeySlot.Session)
            endingSignInOnFailure(signingIn.login) {
                val response = commitVerifier(signingIn, emailCommitRequest(email))
                holder.locked {
                    commitSignInLocked(signingIn, response.challenge, response.verifier)
                    signingIn.email = PendingEmailSignIn(email, validatedSessionLifetimeSeconds)
                }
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
            val lifetimeSeconds = requireWaasSessionLifetimeSeconds(sessionLifetimeSeconds)
            val signingIn = beginSignIn(KeySlot.Session)
            endingSignInOnFailure(signingIn.login) {
                val commitment = commitVerifier(signingIn, oidcIdTokenCommitRequest(idToken, issuer, audience))
                holder.locked { commitSignInLocked(signingIn, commitment.challenge, commitment.verifier) }
                val signIn = completeAuth(signingIn, idTokenProof(commitment.verifier, idToken), lifetimeSeconds)
                completeWalletAuth(
                    signIn = signIn,
                    walletType = walletType,
                    walletSelection = walletSelection,
                    sessionAuth = oidcIdTokenSessionAuth(issuer, provider, providerLabel, signIn.auth),
                    signingIn = signingIn,
                )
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
                holder.locked {
                    holder.state.login
                        ?.grant
                        ?.auth
                        ?.email
                }
            val requestedSessionLifetimeSeconds =
                sessionLifetimeSeconds?.also {
                    requireWaasSessionLifetimeSeconds(it)
                }
            val signingIn = beginSignIn(KeySlot.Session)
            endingSignInOnFailure(signingIn.login) {
                val started =
                    startRedirect(
                        store = redirectAuthStore,
                        redirect = redirect,
                        owner = signingIn,
                        walletType = walletType,
                        walletSelection = walletSelection,
                        sessionLifetimeSeconds = requestedSessionLifetimeSeconds,
                        linkWalletIds = null,
                        loginHint = loginHint ?: previousSessionEmail,
                        authorizeParams = authorizeParams,
                    )
                // Whatever replaced this sign-in meanwhile also deleted the record.
                holder.locked { holder.requireCurrent(signingIn) }
                started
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
            val (redirectAuthStore, pending, callback) =
                answeredRedirect(callbackUrl, link = false) { return@runOMSWalletOperation it }
            val signingIn =
                try {
                    holder.locked {
                        if (takeOidcRedirectAuth(redirectAuthStore, pending)) {
                            holder.install(SessionState.SigningIn(Login(KeySlot.Session)))
                        } else {
                            null
                        }
                    }
                } catch (throwable: Throwable) {
                    throw OMSWalletStorageException(
                        operation = OMSWalletOperation.WalletHandleOidcRedirectCallback,
                        message = "OIDC redirect auth state consumption failed",
                        cause = throwable,
                    )
                } ?: return@runOMSWalletOperation OidcRedirectAuthResult.NoPendingAuth
            val login = signingIn.login

            try {
                val code = authorizationCode(callback, OMSWalletOperation.WalletHandleOidcRedirectCallback)
                holder.locked {
                    val key = holder.key(login.slot)
                    val keyId = key.existingCredentialId()
                    check(keyId != null && keyId == pending.signerAddress && pending.signerKeyType == key.signingAlgorithm) {
                        "OIDC redirect auth signer mismatch"
                    }
                    commitSignInLocked(signingIn, pending.challenge, pending.verifier)
                }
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

                val signIn = completeAuth(signingIn, redirectProof(pending, code), validatedSessionLifetimeSeconds)
                OidcRedirectAuthResult.Completed(
                    result =
                        completeWalletAuth(
                            signIn = signIn,
                            walletType = pending.walletType.toWalletType(),
                            walletSelection = resolvedWalletSelection,
                            sessionAuth = oidcRedirectSessionAuth(pending = pending, completeAuth = signIn.auth),
                            signingIn = signingIn,
                        ),
                )
            } catch (throwable: Throwable) {
                endFailedSignIn(login)
                if (throwable is CancellationException) throw throwable
                throw throwable.toOMSWalletException(OMSWalletOperation.WalletHandleOidcRedirectCallback)
            }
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
            val (signingIn, pendingSignIn) =
                holder.locked {
                    val signingIn = holder.state as? SessionState.SigningIn
                    signingIn?.email?.let { signingIn to it }
                } ?: throw OMSWalletSessionException(
                    operation = OMSWalletOperation.WalletCompleteEmailAuth,
                    message = NO_PENDING_EMAIL_SIGN_IN,
                )
            val commitment = checkNotNull(signingIn.commitment)
            val proof = emailProof(commitment.verifier, commitment.challenge, code)
            val signIn =
                try {
                    completeAuth(signingIn, proof, pendingSignIn.sessionLifetimeSeconds)
                } catch (throwable: Throwable) {
                    // An unverifiable CompleteAuth response means the answer may already have been
                    // used, so a retry must restart sign-in rather than resubmit this verifier. The
                    // generated client wraps transport failures, so classify through the SDK mapping.
                    // A wrong code keeps the attempt for another try.
                    if (throwable !is CancellationException &&
                        throwable.toOMSWalletException(OMSWalletOperation.WalletCompleteEmailAuth) is OMSWalletAttestationException
                    ) {
                        holder.locked {
                            if (signingIn.email === pendingSignIn) signingIn.email = null
                        }
                    }
                    throw throwable
                }
            completeWalletAuth(
                signIn = signIn,
                walletType = walletType,
                walletSelection = walletSelection,
                sessionAuth = OMSWalletEmailSessionAuth(email = signIn.auth.email ?: pendingSignIn.email),
                signingIn = signingIn,
            )
        }

    /**
     * Selects an existing wallet by its wallet id.
     */
    suspend fun useWallet(walletId: String): WalletActivationResult =
        runOMSWalletOperation(OMSWalletOperation.WalletUseWallet) {
            val called = requireWalletSelectionOrActiveSession()
            activateForSession(called) { requestUseWallet(walletId, called) }
        }

    /**
     * Claims a preallocated wallet offered in [CompleteAuthResult.WalletSelected.claimableWallets] or
     * [PendingWalletSelection.claimableWallets] and selects it, like [useWallet]. Claiming links the
     * wallet to the signed-in identity, so it is listed with the owned wallets afterwards. During a
     * pending manual selection, prefer [PendingWalletSelection.claimAndSelectWallet].
     */
    suspend fun claimWallet(walletId: String): WalletActivationResult =
        runOMSWalletOperation(OMSWalletOperation.WalletClaimWallet) {
            val called = requireWalletSelectionOrActiveSession()
            activateForSession(called) { requestClaimWallet(walletId, called) }
        }

    /**
     * Creates and selects a new wallet for the authenticated user.
     */
    suspend fun createWallet(
        walletType: WalletType = WalletType.Ethereum,
        reference: String? = null,
    ): WalletActivationResult =
        runOMSWalletOperation(OMSWalletOperation.WalletCreateWallet) {
            val called = requireWalletSelectionOrActiveSession()
            activateForSession(called) { requestCreateWallet(walletType, reference, called) }
        }

    /** Imports and activates an Ethereum, Solana, or Tron private key through the attested import transport. */
    suspend fun importWallet(
        privateKey: WalletImportPrivateKey,
        reference: String? = null,
    ): WalletActivationResult =
        runOMSWalletOperation(OMSWalletOperation.WalletImportWallet) {
            val owner = walletImportOwner(privateKey.walletType)
            WalletImportCrypto.validateReference(reference)
            val plaintext = WalletImportCrypto.plaintext(privateKey)
            try {
                val recipient =
                    requestImportRecipientKey(
                        WalletImportCipherSuite.MlKem768X25519Sha256Aes256Gcm,
                        owner,
                    )
                val sealed =
                    WalletImportCrypto.sealXWingAes256Gcm(
                        WalletImportBase64.decodeCanonical(recipient.publicKey, "recipient publicKey"),
                        plaintext,
                    )
                val wallet =
                    requestImportWallet(
                        walletType = privateKey.walletType,
                        keyMaterial =
                            EncryptedWalletImportKeyMaterial(
                                keyId = recipient.keyId,
                                cipherSuite = recipient.cipherSuite,
                                encapsulatedKey = WalletImportBase64.encode(sealed.first),
                                ciphertext = WalletImportBase64.encode(sealed.second),
                            ),
                        reference = reference,
                        owner = owner,
                    )
                activate(owner, wallet)
            } finally {
                plaintext.fill(0)
            }
        }

    /** Fetches an attested recipient key for caller-managed wallet-import encryption. */
    suspend fun getWalletImportRecipientKey(cipherSuite: WalletImportCipherSuite): WalletImportRecipientKey =
        runOMSWalletOperation(OMSWalletOperation.WalletGetImportRecipientKey) {
            val called = requireWalletSelectionOrActiveSession()
            requestImportRecipientKey(cipherSuite, called).also {
                requireWalletSelectionOrActiveSession(called)
            }
        }

    /** Imports and activates caller-encrypted private-key material. */
    suspend fun importEncryptedWallet(
        walletType: WalletType,
        keyMaterial: EncryptedWalletImportKeyMaterial,
        reference: String? = null,
    ): WalletActivationResult =
        runOMSWalletOperation(OMSWalletOperation.WalletImportEncryptedWallet) {
            val owner = walletImportOwner(walletType)
            WalletImportCrypto.validateReference(reference)
            val wallet = requestImportWallet(walletType, keyMaterial, reference, owner)
            activate(owner, wallet)
        }

    /**
     * Lists all wallets available to the authenticated credential.
     */
    suspend fun listWallets(): List<Wallet> =
        runOMSWalletOperation(OMSWalletOperation.WalletListWallets) {
            val called = requireWalletSelectionOrActiveSession()
            val wallets = mutableListOf<Wallet>()
            var cursor: String? = null
            do {
                val response =
                    listWalletsPage(cursor, called)
                wallets += response.wallets
                cursor = response.nextCursor
            } while (cursor != null)
            wallets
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
            waas
                .signed(activeSession)
                .signMessage(
                    SignMessageRequest(
                        walletId = activeSession.walletId,
                        network = network.id.toString(),
                        message = message,
                    ),
                ).signature
        }

    /** Signs [message] with the currently selected Solana wallet. */
    suspend fun signSolanaMessage(message: String): String =
        runOMSWalletOperation(OMSWalletOperation.WalletSignSolanaMessage) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletSignSolanaMessage)
            activeSession.requireWalletType(WalletType.Solana)
            waas
                .signed(activeSession)
                .signMessage(
                    SignMessageRequest(
                        walletId = activeSession.walletId,
                        network = "",
                        message = message,
                    ),
                ).signature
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
            waas
                .signed(activeSession)
                .signTypedData(
                    SignTypedDataRequest(
                        walletId = activeSession.walletId,
                        network = network.id.toString(),
                        typedData = typedDataJsonString(typedData),
                    ),
                ).signature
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
            waas.public
                .isValidMessageSignature(
                    IsValidMessageSignatureRequest(
                        network = network.id.toString(),
                        networkFamily = WaasNetworkFamily.EVM,
                        walletAddress =
                            verifierWalletAddress(
                                walletAddress,
                                WalletType.Ethereum,
                                OMSWalletOperation.WalletIsValidMessageSignature,
                            ),
                        message = message,
                        signature = signature,
                    ),
                ).isValid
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
            waas.public
                .isValidMessageSignature(
                    IsValidMessageSignatureRequest(
                        networkFamily = WaasNetworkFamily.Solana,
                        walletAddress =
                            verifierWalletAddress(
                                walletAddress,
                                WalletType.Solana,
                                OMSWalletOperation.WalletIsValidSolanaMessageSignature,
                            ),
                        message = message,
                        signature = signature,
                    ),
                ).isValid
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
            waas.public
                .isValidTypedDataSignature(
                    IsValidTypedDataSignatureRequest(
                        network = network.id.toString(),
                        networkFamily = WaasNetworkFamily.EVM,
                        walletAddress =
                            verifierWalletAddress(
                                walletAddress,
                                WalletType.Ethereum,
                                OMSWalletOperation.WalletIsValidTypedDataSignature,
                            ),
                        typedData = typedDataJsonString(typedData),
                        signature = signature,
                    ),
                ).isValid
        }

    /** Signs [message] with the currently selected Tron wallet. */
    suspend fun signTronMessage(message: String): String =
        runOMSWalletOperation(OMSWalletOperation.WalletSignTronMessage) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletSignTronMessage)
            activeSession.requireWalletType(WalletType.Tron)
            waas
                .signed(activeSession)
                .signMessage(
                    SignMessageRequest(
                        walletId = activeSession.walletId,
                        network = "",
                        message = message,
                    ),
                ).signature
        }

    /**
     * Signs TIP-712 [typedData] with the currently selected Tron wallet. Address
     * values may be Base58Check (`T…`).
     */
    suspend fun signTronTypedData(typedData: JsonElement): String =
        runOMSWalletOperation(OMSWalletOperation.WalletSignTronTypedData) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletSignTronTypedData)
            activeSession.requireWalletType(WalletType.Tron)
            waas
                .signed(activeSession)
                .signTypedData(
                    SignTypedDataRequest(
                        walletId = activeSession.walletId,
                        network = "",
                        typedData = typedDataJsonString(typedData),
                    ),
                ).signature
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
            waas.public
                .isValidMessageSignature(
                    IsValidMessageSignatureRequest(
                        networkFamily = WaasNetworkFamily.Tron,
                        walletAddress =
                            verifierWalletAddress(
                                walletAddress,
                                WalletType.Tron,
                                OMSWalletOperation.WalletIsValidTronMessageSignature,
                            ),
                        message = message,
                        signature = signature,
                    ),
                ).isValid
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
            waas.public
                .isValidTypedDataSignature(
                    IsValidTypedDataSignatureRequest(
                        networkFamily = WaasNetworkFamily.Tron,
                        walletAddress =
                            verifierWalletAddress(
                                walletAddress,
                                WalletType.Tron,
                                OMSWalletOperation.WalletIsValidTronTypedDataSignature,
                            ),
                        typedData = typedDataJsonString(typedData),
                        signature = signature,
                    ),
                ).isValid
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
                waas
                    .signed(activeSession)
                    .prepareEthereumTransaction(
                        PrepareEthereumTransactionRequest(
                            walletId = activeSession.walletId,
                            network = network.id.toString(),
                            to = request.to,
                            value = request.value.toString(),
                            data = request.data,
                            mode = request.mode.toWaas(),
                        ),
                    ).toPreparedWalletTransaction()
            executePreparedTransaction(
                enrichFeeOptions = { feeOptions -> enrichFeeOptionsWithBalances(network, activeSession.walletAddress, feeOptions) },
                prepared = prepared,
                owner = activeSession,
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
                waas
                    .signed(activeSession)
                    .prepareSolanaTransfer(
                        PrepareSolanaTransferRequest(
                            walletId = activeSession.walletId,
                            network = network.wireValue,
                            asset = asset,
                            recipient = SolanaRecipient(address = to),
                            amount = amount.toString(),
                            mode = mode.toWaas(),
                        ),
                    ).toPreparedWalletTransaction()
            executePreparedTransaction(
                enrichFeeOptions = { feeOptions -> enrichSolanaFeeOptionsWithBalances(network, activeSession.walletAddress, feeOptions) },
                prepared = prepared,
                owner = activeSession,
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
                waas
                    .signed(activeSession)
                    .prepareTronTransaction(
                        PrepareTronTransactionRequest(
                            // `data` is forwarded as given: null is omitted from the request (a TRX
                            // transfer), while any value, even "0x", makes this a contract call.
                            network = network.wireValue,
                            walletId = activeSession.walletId,
                            to = to,
                            value = value.toString(),
                            data = data,
                            mode = WaasTransactionMode.Native,
                            maxBurn = maxBurn?.toString(),
                        ),
                    ).toPreparedWalletTransaction()
            prepared.requireTronMaxBurnFits(maxBurn)
            executePreparedTransaction(
                enrichFeeOptions = { feeOptions -> enrichTronFeeOptionsWithBalances(network, activeSession.walletAddress, feeOptions) },
                prepared = prepared,
                owner = activeSession,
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
                waas
                    .signed(activeSession)
                    .prepareTronContractCall(
                        PrepareTronContractCallRequest(
                            network = network.wireValue,
                            walletId = activeSession.walletId,
                            contract = contractAddress,
                            method = method,
                            args = args?.map { it.toWaas() },
                            mode = WaasTransactionMode.Native,
                            maxBurn = maxBurn?.toString(),
                        ),
                    ).toPreparedWalletTransaction()
            prepared.requireTronMaxBurnFits(maxBurn)
            executePreparedTransaction(
                enrichFeeOptions = { feeOptions -> enrichTronFeeOptionsWithBalances(network, activeSession.walletAddress, feeOptions) },
                prepared = prepared,
                owner = activeSession,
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
                waas
                    .signed(activeSession)
                    .prepareEthereumContractCall(
                        PrepareEthereumContractCallRequest(
                            walletId = activeSession.walletId,
                            network = network.id.toString(),
                            contract = contractAddress,
                            method = method,
                            args = args?.map { it.toWaas() },
                            mode = mode.toWaas(),
                        ),
                    ).toPreparedWalletTransaction()
            executePreparedTransaction(
                enrichFeeOptions = { feeOptions -> enrichFeeOptionsWithBalances(network, activeSession.walletAddress, feeOptions) },
                prepared = prepared,
                owner = activeSession,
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
            requestTransactionStatus(txnId, activeSession)
        }

    /** Returns display metadata for a remote credential before the owner approves access. */
    suspend fun inspectRemoteCredential(credentialId: String): RemoteCredentialMetadata =
        runOMSWalletOperation(OMSWalletOperation.WalletInspectRemoteCredential) {
            require(credentialId.isNotBlank()) { "credentialId is required" }
            waas.public
                .inspectCredential(InspectCredentialRequest(scope = projectId, credentialId = credentialId))
                .metadata
                .toModel()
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
            val response =
                waas
                    .signed(activeSession)
                    .authorizeRemoteAccess(
                        AuthorizeRemoteAccessRequest(
                            credentialId = credentialId,
                            walletId = activeSession.walletId,
                            grants = Grants(entries = grants.mapIndexed { index, grant -> grant.toWaas(index) }),
                            expiry = expiresAt,
                            chainId = network.id.toString(),
                            sessionId = sessionId,
                        ),
                    )
            val result =
                AuthorizedRemoteAccess(
                    walletId = activeSession.walletId,
                    sessionId = response.sessionId,
                    expiresAt = response.expiry,
                )
            val current = requireActiveWalletSession(OMSWalletOperation.WalletAuthorizeRemoteAccess)
            check(current === activeSession) {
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
        activeSession: SessionState.Active,
    ): AccessGrantPage =
        waas
            .signed(activeSession)
            .listAccess(
                ListAccessRequest(
                    walletId = activeSession.walletId,
                    page = accessPage(pageSize, cursor)?.toWaas(),
                    type = type?.toWaas(),
                ),
            ).toModel()

    /** Returns one owner-visible smart-session and checks that it belongs to the active wallet. */
    suspend fun getRemoteAccessSession(sessionId: String): RemoteAccessSession =
        runOMSWalletOperation(OMSWalletOperation.WalletGetRemoteAccessSession) {
            require(sessionId.isNotBlank()) { "sessionId is required" }
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletGetRemoteAccessSession)
            val session =
                waas
                    .signed(activeSession)
                    .getSession(GetSessionRequest(sessionId = sessionId))
                    .session
                    .toModel()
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
            waas
                .signed(activeSession)
                .getSessionUsage(GetSessionUsageRequest(sessionId = sessionId, network = network.id.toString()))
                .entries
                .map { it.toModel() }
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
            waas
                .signed(activeSession)
                .getIDToken(
                    GetIDTokenRequest(
                        walletId = activeSession.walletId,
                        ttlSeconds = ttlSeconds,
                        customClaims = customClaims,
                    ),
                ).idToken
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
            if (sessionId == null &&
                holder.locked {
                    holder.state.login
                        ?.grant
                        ?.auth
                } is OMSWalletGuestSessionAuth
            ) {
                throw OMSWalletValidationException(
                    operation = OMSWalletOperation.WalletRevokeAccess,
                    message =
                        "A guest cannot revoke its own access: the guest wallet would be lost. " +
                            "Use signOut to keep it or deleteGuestAccount to discard it.",
                )
            }
            waas
                .signed(activeSession)
                .revokeAccess(
                    RevokeAccessRequest(
                        targetCredentialId = credentialId,
                        walletId = activeSession.walletId,
                        sessionId = sessionId,
                    ),
                )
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
            if (runtime.guestKey == null || guestAccountStore == null) {
                throw OMSWalletValidationException(
                    operation = operation,
                    message = "Guest sign-in needs a guest credential signer and guest account storage",
                )
            }
            val signingIn = beginSignIn(KeySlot.Guest, operation)
            endingSignInOnFailure(signingIn.login) {
                val record = loadGuestRecord(operation)
                val commitment = commitVerifier(signingIn, deviceCommitRequest())
                holder.locked { commitSignInLocked(signingIn, commitment.challenge, commitment.verifier) }
                val signIn = completeDeviceAuth(signingIn, commitment.verifier)
                val auth = signIn.auth
                val choosing = verifySignIn(signingIn, signIn, OMSWalletGuestSessionAuth, walletType)
                val storedWalletId = record?.walletIds?.get(walletType.wireValue)
                val wallet =
                    if (storedWalletId != null) {
                        // Never a new wallet in its place: the guest's funds are in this one.
                        try {
                            requestUseWallet(storedWalletId, choosing)
                        } catch (throwable: WebRpcError) {
                            // Only WaaS saying the wallet is gone or not the guest's; other failures stay request errors.
                            if (throwable.errorKind !in WALLET_NOT_REACHABLE) throw throwable
                            throw guestWalletUnreachable(operation, throwable)
                        }
                    } else {
                        val owned = walletsFromAuthResponse(auth, choosing).firstOrNull { it.type == walletType }
                        owned?.let { requestUseWallet(it.id, choosing) }
                            ?: requestCreateWallet(walletType, null, choosing)
                    }
                holder.locked {
                    holder.requireCurrent(choosing)
                    saveGuestRecord(record, walletType, wallet.id, operation)
                    persistSelectedWallet(choosing.login, wallet)
                }
            }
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
            holder.locked {
                runtime.initialized = true
                val state = holder.state
                val login = state.login
                if (login?.grant?.auth is OMSWalletGuestSessionAuth ||
                    (login?.slot == KeySlot.Guest && state !is SessionState.Active)
                ) {
                    endSessionLocked(operation)
                }
                try {
                    if (holder.state.login?.slot != KeySlot.Guest) runtime.guestKey?.clear()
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
                val (page, nextCursor) = listAccountsPage(waas.signed(activeSession), activeSession.walletId, cursor)
                holder.locked { holder.requireCurrent(activeSession) }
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
            holder.locked { activeSession.emailLink = null }
            val walletIds = linkWalletIds(activeSession, operation)
            val response = commitVerifier(activeSession, emailCommitRequest(email, AuthPurpose.Link))
            holder.locked {
                holder.requireCurrent(activeSession)
                activeSession.emailLink =
                    PendingEmailLink(
                        email = email,
                        verifier = response.verifier,
                        challenge = response.challenge,
                        walletIds = walletIds,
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
            val (linking, attempt) =
                holder.locked {
                    val linking = holder.state as? SessionState.Active
                    linking?.emailLink?.let { linking to it }
                } ?: throw OMSWalletSessionException(operation = operation, message = NO_PENDING_EMAIL_LINK)
            val activeSession = requireActiveWalletSession(operation)
            if (activeSession !== linking) {
                throw OMSWalletSessionException(operation = operation, message = NO_PENDING_EMAIL_LINK)
            }
            val proof = emailProof(attempt.verifier, attempt.challenge, code)
            try {
                linkAccount(
                    walletIds = attempt.walletIds,
                    proof = proof,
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
                        holder.locked {
                            if (activeSession.emailLink === attempt) activeSession.emailLink = null
                        }
                    }
                }
                throw throwable
            }
            holder.locked {
                if (activeSession.emailLink === attempt) activeSession.emailLink = null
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
                commitVerifier(
                    activeSession,
                    oidcIdTokenCommitRequest(idToken, issuer, audience, AuthPurpose.Link),
                )
            linkAccount(
                walletIds = walletIds,
                proof = idTokenProof(commitment.verifier, idToken),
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
        return startRedirect(
            store = redirectAuthStore,
            redirect = redirect,
            owner = activeSession,
            walletType = activeSession.wallet.type,
            walletSelection = null,
            sessionLifetimeSeconds = null,
            linkWalletIds = linkWalletIds(activeSession, operation),
            loginHint = loginHint,
            authorizeParams = authorizeParams,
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
            val (redirectAuthStore, pending, callback) =
                answeredRedirect(callbackUrl, link = true) { return@runOMSWalletOperation false }
            val walletIds = checkNotNull(pending.linkWalletIds)
            val taken =
                try {
                    takeOidcRedirectAuth(redirectAuthStore, pending)
                } catch (throwable: Throwable) {
                    throw OMSWalletStorageException(
                        operation = operation,
                        message = "OIDC redirect link state consumption failed",
                        cause = throwable,
                    )
                }
            if (!taken) return@runOMSWalletOperation false
            val code = authorizationCode(callback, operation)
            val activeSession = requireActiveWalletSession(operation)
            val signerAddress = holder.locked { holder.key(activeSession.login.slot).existingCredentialId() }
            if (activeSession.walletId !in walletIds || signerAddress != pending.signerAddress) {
                throw OMSWalletSessionException(
                    operation = operation,
                    message = "The active session changed since the link started",
                )
            }
            linkAccount(
                walletIds = walletIds,
                proof = redirectProof(pending, code),
                authOf = { oidcRedirectSessionAuth(pending, it) },
                activeSession = activeSession,
                operation = operation,
            )
            true
        }

    /**
     * Removes [identity]'s access to the active wallet. The signed-in identity cannot unlink itself,
     * and a guest cannot unlink anyone. Sessions of that identity already signed in keep their access
     * until they end; revoke them with [listAccess] and [revokeAccess].
     */
    suspend fun unlinkAccount(identity: OMSWalletIdentity): Unit =
        runOMSWalletOperation(OMSWalletOperation.WalletUnlinkAccount) {
            val activeSession = requireActiveWalletSession(OMSWalletOperation.WalletUnlinkAccount)
            val identityType = IdentityType.fromWireValue(identity.type)
            require(identityType != IdentityType.UNKNOWN_DEFAULT) { "identity.type is not a known identity type" }
            require(identity.subject.isNotBlank()) { "identity.subject must not be blank" }
            waas.signed(activeSession).unlinkAccount(
                UnlinkAccountRequest(
                    walletId = activeSession.walletId,
                    identity = Identity(type = identityType, iss = identity.issuer, sub = identity.subject),
                ),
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
}

private const val NO_PENDING_EMAIL_SIGN_IN: String = "No email sign-in in progress. Call startEmailAuth first."

private const val NO_PENDING_EMAIL_LINK: String = "No email link in progress. Call startEmailLink first."

/** One deadline per signed request, covering its turn, signing, nonce resends, and HTTP calls. */
private const val SIGNED_REQUEST_TIMEOUT_MILLIS: Long = 30_000L
