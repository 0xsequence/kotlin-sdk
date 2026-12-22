package technology.polygon.omswallet

import android.content.Context
import okhttp3.OkHttpClient
import technology.polygon.omswallet.indexer.IndexerClient
import technology.polygon.omswallet.network.OMSWalletEnvironment
import technology.polygon.omswallet.network.OMSWalletHttpClient
import technology.polygon.omswallet.session.OMSWalletSessionStateMachine
import technology.polygon.omswallet.storage.AndroidGuestAccountStore
import technology.polygon.omswallet.storage.AndroidOidcRedirectAuthStore
import technology.polygon.omswallet.storage.AndroidSessionMetadataStore
import technology.polygon.omswallet.storage.OMSWalletSessionMetadataStore
import technology.polygon.omswallet.wallet.AndroidForegroundRunner
import technology.polygon.omswallet.wallet.AndroidKeystoreP256CredentialSigner
import technology.polygon.omswallet.wallet.CredentialSigner
import technology.polygon.omswallet.wallet.EnclaveAttestationCheck
import technology.polygon.omswallet.wallet.ForegroundRunner
import technology.polygon.omswallet.wallet.GuestAccountStore
import technology.polygon.omswallet.wallet.ImmediateForegroundRunner
import technology.polygon.omswallet.wallet.OidcRedirectAuthStore
import technology.polygon.omswallet.wallet.WaasAttestationCheck
import technology.polygon.omswallet.wallet.WalletClient
import java.net.URI
import java.security.MessageDigest

/**
 * Main entry point for OMS Wallet.
 *
 * Wallet auth, session lifecycle, signing, and transaction methods live on
 * [wallet]; sign in first, for example with [WalletClient.startEmailAuth] or [WalletClient.signInAsGuest]. Indexer methods live on [indexer].
 */
class OMSWallet private constructor(
    publishableKey: String,
    projectId: String?,
    environment: OMSWalletEnvironment?,
    okHttpClient: OkHttpClient,
    walletSession: OMSWalletSessionStateMachine?,
    sessionStore: OMSWalletSessionMetadataStore?,
    oidcRedirectAuthStore: OidcRedirectAuthStore?,
    credentialSigner: CredentialSigner?,
    guestCredentialSigner: CredentialSigner?,
    guestAccountStore: GuestAccountStore?,
    projectScopeKey: String?,
    walletImportTrustedPcr0s: Set<String>?,
    attestationCheck: WaasAttestationCheck?,
    foregroundRunner: ForegroundRunner,
) {
    private val resolvedProjectId: String = projectId ?: parsePublishableKey(publishableKey).projectId
    private val resolvedEnvironment: OMSWalletEnvironment =
        environment
            ?: OMSWalletEnvironment.fromPublishableKey(publishableKey)
    private val transport = OMSWalletHttpClient(okHttpClient)

    val wallet: WalletClient =
        WalletClient.create(
            publishableKey = publishableKey,
            projectId = resolvedProjectId,
            environment = resolvedEnvironment,
            transport = transport,
            walletSession = walletSession,
            sessionStore = sessionStore,
            oidcRedirectAuthStore = oidcRedirectAuthStore,
            credentialSigner = credentialSigner,
            guestCredentialSigner = guestCredentialSigner,
            guestAccountStore = guestAccountStore,
            projectScopeKey = projectScopeKey,
            walletImportTrustedPcr0s = walletImportTrustedPcr0s,
            attestationCheck = attestationCheck,
            foregroundRunner = foregroundRunner,
        )

    val indexer: IndexerClient =
        IndexerClient.create(
            publishableKey = { wallet.currentPublishableKey },
            environment = resolvedEnvironment,
            transport = transport,
        )

    init {
        wallet.restorePersistedSession()
    }

    /**
     * Creates an Android-backed client with separate session metadata storage
     * and Android Keystore request signing.
     *
     * The metadata store can restore completed wallet/session state, but it
     * cannot authorize wallet API requests. Request authorization uses a
     * separate non-extractable Android Keystore P-256 credential.
     *
     * [attestationPolicy] selects what must accept the enclave's measurement (PCR0) during sign-in
     * and wallet import; see [OMSWalletAttestationPolicy]. This SDK version ships no trusted third
     * party keys, so [OMSWalletAttestationPolicy.Council] and [OMSWalletAttestationPolicy.Both]
     * throw [OMSWalletValidationException] in every environment; they never fall back to
     * [OMSWalletAttestationPolicy.Pinned].
     *
     * @throws OMSWalletValidationException when [publishableKey] is invalid or the environment has
     * too few trusted third parties for [attestationPolicy].
     */
    constructor(
        context: Context,
        publishableKey: String,
        okHttpClient: OkHttpClient = OkHttpClient(),
        attestationPolicy: OMSWalletAttestationPolicy = OMSWalletAttestationPolicy.Pinned,
    ) : this(
        publishableKey = publishableKey,
        projectId = projectIdFromPublishableKey(publishableKey),
        environment = environmentFromPublishableKey(publishableKey),
        okHttpClient = okHttpClient,
        walletSession = null,
        sessionStore =
            AndroidSessionMetadataStore(
                context = context.applicationContext,
                fileName = scopedSessionFileName(publishableKey),
            ),
        oidcRedirectAuthStore =
            AndroidOidcRedirectAuthStore(
                context = context.applicationContext,
                fileName = scopedOidcRedirectAuthFileName(publishableKey),
            ),
        credentialSigner =
            AndroidKeystoreP256CredentialSigner(
                context = context.applicationContext,
                alias = scopedCredentialKeyAlias(publishableKey),
                nonceStoreName = scopedCredentialNonceStoreName(publishableKey),
            ),
        // The guest key has its own alias and nonces: signing in or out never replaces it.
        guestCredentialSigner =
            AndroidKeystoreP256CredentialSigner(
                context = context.applicationContext,
                alias = scopedCredentialKeyAlias(publishableKey) + GUEST_KEY_SUFFIX,
                nonceStoreName = scopedCredentialNonceStoreName(publishableKey) + GUEST_KEY_SUFFIX,
            ),
        guestAccountStore =
            AndroidGuestAccountStore(
                context = context.applicationContext,
                fileName = scopedGuestAccountFileName(publishableKey),
            ),
        projectScopeKey = scopedSessionSuffix(publishableKey),
        walletImportTrustedPcr0s = null,
        attestationCheck = attestationCheckFor(publishableKey, attestationPolicy),
        foregroundRunner = AndroidForegroundRunner(),
    )

    companion object {
        @JvmSynthetic
        internal fun createForTesting(
            publishableKey: String,
            projectId: String? = null,
            environment: OMSWalletEnvironment? = null,
            okHttpClient: OkHttpClient = OkHttpClient(),
            walletSession: OMSWalletSessionStateMachine = OMSWalletSessionStateMachine(),
            sessionStore: OMSWalletSessionMetadataStore? = null,
            oidcRedirectAuthStore: OidcRedirectAuthStore? = null,
            credentialSigner: CredentialSigner? = null,
            guestCredentialSigner: CredentialSigner? = null,
            guestAccountStore: GuestAccountStore? = null,
            projectScopeKey: String? = null,
            walletImportTrustedPcr0s: Set<String>? = null,
            attestationCheck: WaasAttestationCheck? = null,
            attestationPolicy: OMSWalletAttestationPolicy? = null,
            foregroundRunner: ForegroundRunner = ImmediateForegroundRunner,
        ): OMSWallet =
            OMSWallet(
                publishableKey = publishableKey,
                projectId = projectId,
                environment = environment,
                okHttpClient = okHttpClient,
                walletSession = walletSession,
                sessionStore = sessionStore,
                oidcRedirectAuthStore = oidcRedirectAuthStore,
                credentialSigner = credentialSigner,
                guestCredentialSigner = guestCredentialSigner,
                guestAccountStore = guestAccountStore,
                projectScopeKey = projectScopeKey,
                walletImportTrustedPcr0s = walletImportTrustedPcr0s,
                attestationCheck = attestationCheck ?: attestationPolicy?.let { attestationCheckFor(publishableKey, it) },
                foregroundRunner = foregroundRunner,
            )

        /**
         * The attestation check sign-in and wallet import share for [publishableKey]'s environment.
         * A council policy needs as many shipped trusted third parties as the environment's
         * threshold; with fewer it is refused here rather than at the first sign-in.
         */
        @JvmSynthetic
        internal fun attestationCheckFor(
            publishableKey: String,
            policy: OMSWalletAttestationPolicy,
        ): WaasAttestationCheck {
            val parsed = parsePublishableKey(publishableKey)
            val endorsement = parsed.endorsement
            if (policy != OMSWalletAttestationPolicy.Pinned && (endorsement == null || endorsement.ttps.size < endorsement.threshold)) {
                throw OMSWalletValidationException(
                    message =
                        "attestationPolicy $policy needs trusted third parties this SDK version does not ship for this environment.",
                )
            }
            return EnclaveAttestationCheck(parsed.walletImportTrustedPcr0s, policy, endorsement)
        }

        private fun projectIdFromPublishableKey(publishableKey: String): String = parsePublishableKey(publishableKey).projectId

        private fun environmentFromPublishableKey(publishableKey: String): OMSWalletEnvironment =
            OMSWalletEnvironment.fromPublishableKey(publishableKey)

        private fun scopedSessionFileName(publishableKey: String): String =
            scopedSessionFileName(projectIdFromPublishableKey(publishableKey), environmentFromPublishableKey(publishableKey))

        private fun scopedCredentialKeyAlias(publishableKey: String): String =
            scopedCredentialKeyAlias(projectIdFromPublishableKey(publishableKey), environmentFromPublishableKey(publishableKey))

        private fun scopedCredentialNonceStoreName(publishableKey: String): String =
            scopedCredentialNonceStoreName(projectIdFromPublishableKey(publishableKey), environmentFromPublishableKey(publishableKey))

        private const val GUEST_KEY_SUFFIX = "-guest"

        private fun scopedGuestAccountFileName(publishableKey: String): String =
            "oms-wallet-guest-${scopedSessionSuffix(
                projectIdFromPublishableKey(publishableKey),
                environmentFromPublishableKey(publishableKey),
            )}.json"

        private fun scopedOidcRedirectAuthFileName(publishableKey: String): String =
            scopedOidcRedirectAuthFileName(projectIdFromPublishableKey(publishableKey), environmentFromPublishableKey(publishableKey))

        /** The scope of [publishableKey]'s session: its wallet API origin and project, not the key itself. */
        @JvmSynthetic
        internal fun scopedSessionSuffix(publishableKey: String): String =
            scopedSessionSuffix(projectIdFromPublishableKey(publishableKey), environmentFromPublishableKey(publishableKey))

        internal fun scopedSessionFileName(
            projectId: String,
            environment: OMSWalletEnvironment,
        ): String = "oms-wallet-session-${scopedSessionSuffix(projectId, environment)}.json"

        internal fun scopedCredentialKeyAlias(
            projectId: String,
            environment: OMSWalletEnvironment,
        ): String = "oms-wallet-credential-${scopedSessionSuffix(projectId, environment)}"

        internal fun scopedCredentialNonceStoreName(
            projectId: String,
            environment: OMSWalletEnvironment,
        ): String = "oms-wallet-credential-nonces-${scopedSessionSuffix(projectId, environment)}"

        internal fun scopedOidcRedirectAuthFileName(
            projectId: String,
            environment: OMSWalletEnvironment,
        ): String = "oms-wallet-oidc-redirect-auth-${scopedSessionSuffix(projectId, environment)}.json"

        private fun scopedSessionSuffix(
            projectId: String,
            environment: OMSWalletEnvironment,
        ): String {
            val source =
                buildString {
                    append(normalizedWalletApiOrigin(environment.walletApiUrl))
                    append('\u0000')
                    append(projectId)
                }
            return MessageDigest
                .getInstance("SHA-256")
                .digest(source.toByteArray(Charsets.UTF_8))
                .joinToString(separator = "") { "%02x".format(it) }
        }

        private fun normalizedWalletApiOrigin(walletApiUrl: String): String {
            val uri = URI(walletApiUrl)
            return URI(
                uri.scheme?.lowercase(),
                uri.userInfo,
                uri.host?.lowercase(),
                uri.port,
                null,
                null,
                null,
            ).toString()
        }
    }
}
