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
import technology.polygon.omswallet.storage.StorageNames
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

/** What an [OMSWallet] is built from; a null seam takes [WalletClient]'s own default. */
internal class OMSWalletParts(
    val publishableKey: String,
    val projectId: String = parsePublishableKey(publishableKey).projectId,
    val environment: OMSWalletEnvironment = parsePublishableKey(publishableKey).environment,
    val okHttpClient: OkHttpClient = OkHttpClient(),
    val walletSession: OMSWalletSessionStateMachine? = null,
    val sessionStore: OMSWalletSessionMetadataStore? = null,
    val oidcRedirectAuthStore: OidcRedirectAuthStore? = null,
    val credentialSigner: CredentialSigner? = null,
    val guestCredentialSigner: CredentialSigner? = null,
    val guestAccountStore: GuestAccountStore? = null,
    val projectScopeKey: String? = null,
    val attestationCheck: WaasAttestationCheck? = null,
    val foregroundRunner: ForegroundRunner = ImmediateForegroundRunner,
)

/**
 * Main entry point for OMS Wallet.
 *
 * Wallet auth, session lifecycle, signing, and transaction methods live on
 * [wallet]; sign in first, for example with [WalletClient.startEmailAuth] or [WalletClient.signInAsGuest]. Indexer methods live on [indexer].
 */
class OMSWallet private constructor(
    parts: OMSWalletParts,
) {
    private val transport = OMSWalletHttpClient(parts.okHttpClient)

    val wallet: WalletClient =
        WalletClient.create(
            publishableKey = parts.publishableKey,
            projectId = parts.projectId,
            environment = parts.environment,
            transport = transport,
            walletSession = parts.walletSession,
            sessionStore = parts.sessionStore,
            oidcRedirectAuthStore = parts.oidcRedirectAuthStore,
            credentialSigner = parts.credentialSigner,
            guestCredentialSigner = parts.guestCredentialSigner,
            guestAccountStore = parts.guestAccountStore,
            projectScopeKey = parts.projectScopeKey,
            attestationCheck = parts.attestationCheck,
            foregroundRunner = parts.foregroundRunner,
        )

    val indexer: IndexerClient =
        IndexerClient.create(
            publishableKey = { wallet.currentPublishableKey },
            environment = parts.environment,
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
    ) : this(androidParts(context.applicationContext, publishableKey, okHttpClient, attestationPolicy))

    companion object {
        private fun androidParts(
            context: Context,
            publishableKey: String,
            okHttpClient: OkHttpClient,
            attestationPolicy: OMSWalletAttestationPolicy,
        ): OMSWalletParts {
            val key = parsePublishableKey(publishableKey)
            val names = StorageNames(key)
            return OMSWalletParts(
                publishableKey = publishableKey,
                projectId = key.projectId,
                environment = key.environment,
                okHttpClient = okHttpClient,
                sessionStore = AndroidSessionMetadataStore(context = context, fileName = names.sessionFile),
                oidcRedirectAuthStore = AndroidOidcRedirectAuthStore(context = context, fileName = names.oidcRedirectAuthFile),
                credentialSigner =
                    AndroidKeystoreP256CredentialSigner(
                        context = context,
                        alias = names.credentialKeyAlias,
                        nonceStoreName = names.credentialNonceStore,
                    ),
                guestCredentialSigner =
                    AndroidKeystoreP256CredentialSigner(
                        context = context,
                        alias = names.guestCredentialKeyAlias,
                        nonceStoreName = names.guestCredentialNonceStore,
                    ),
                guestAccountStore = AndroidGuestAccountStore(context = context, fileName = names.guestAccountFile),
                projectScopeKey = names.scope,
                attestationCheck = attestationCheckFor(key, attestationPolicy),
                foregroundRunner = AndroidForegroundRunner(),
            )
        }

        @JvmSynthetic
        internal fun createForTesting(parts: OMSWalletParts): OMSWallet = OMSWallet(parts)

        /**
         * The attestation check sign-in and wallet import share for [key]'s environment.
         * A council policy needs as many shipped trusted third parties as the environment's
         * threshold; with fewer it is refused here rather than at the first sign-in.
         */
        @JvmSynthetic
        internal fun attestationCheckFor(
            key: PublishableKey,
            policy: OMSWalletAttestationPolicy,
        ): WaasAttestationCheck {
            val endorsement = key.endorsement
            if (policy != OMSWalletAttestationPolicy.Pinned && (endorsement == null || endorsement.ttps.size < endorsement.threshold)) {
                throw OMSWalletValidationException(
                    message =
                        "attestationPolicy $policy needs trusted third parties this SDK version does not ship for this environment.",
                )
            }
            return EnclaveAttestationCheck(key.walletImportTrustedPcr0s, policy, endorsement)
        }
    }
}
