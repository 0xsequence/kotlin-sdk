package technology.polygon.omswallet

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import technology.polygon.omswallet.network.OMSWalletEnvironment
import technology.polygon.omswallet.session.OMSWalletSessionSnapshot
import technology.polygon.omswallet.session.OMSWalletSessionStateMachine
import technology.polygon.omswallet.storage.OMSWalletSessionMetadataStore
import technology.polygon.omswallet.storage.StorageNames
import technology.polygon.omswallet.wallet.AcceptingAttestationCheck
import technology.polygon.omswallet.wallet.EndorsementConfig
import technology.polygon.omswallet.wallet.TEST_CREDENTIAL_ID
import technology.polygon.omswallet.wallet.TEST_SESSION_EXPIRES_AT
import technology.polygon.omswallet.wallet.TrackingCredentialSigner
import technology.polygon.omswallet.wallet.WalletSigningAlgorithm
import technology.polygon.omswallet.wallet.enqueueJson
import technology.polygon.omswallet.wallet.environment
import technology.polygon.omswallet.wallet.testEnvironment
import technology.polygon.omswallet.wallet.testWallet

class OMSWalletTest {
    @Test
    fun parsePublishableKeyDerivesProjectAndServiceUrls() {
        val cases =
            listOf(
                Triple("pk_dev_sdbx_project_key", "https://sandbox-api.dev.polygon-dev.technology", setOf("0".repeat(96))),
                Triple("pk_dev_live_project_key", "https://api.dev.polygon-dev.technology", setOf("0".repeat(96))),
                Triple(
                    "pk_stg_sdbx_project_key",
                    "https://sandbox-api.stg.polygon-dev.technology",
                    setOf("982d091f57a360e79219dfdd5fcb469318766702127cc546eee8bd7b5e275c99ab12ebc3dba91d01e8de6bc862761485"),
                ),
                Triple(
                    "pk_stg_live_project_key",
                    "https://api.stg.polygon-dev.technology",
                    setOf("982d091f57a360e79219dfdd5fcb469318766702127cc546eee8bd7b5e275c99ab12ebc3dba91d01e8de6bc862761485"),
                ),
                Triple(
                    "pk_sdbx_project_key",
                    "https://sandbox-api.polygon.technology",
                    setOf("c2f51e0dfe9032b98e6d8ce242aeafde599bb10b3814a1b399c50c30700cd09632da5f9f097f2c4626f8a1a2f66905a9"),
                ),
                Triple(
                    "pk_live_project_key",
                    "https://api.polygon.technology",
                    setOf("c2f51e0dfe9032b98e6d8ce242aeafde599bb10b3814a1b399c50c30700cd09632da5f9f097f2c4626f8a1a2f66905a9"),
                ),
            )

        cases.forEach { (publishableKey, apiUrl, walletImportPcr0s) ->
            assertEquals(
                PublishableKey(
                    projectId = "prj_project",
                    environment =
                        OMSWalletEnvironment(
                            walletApiUrl = apiUrl,
                            indexerGatewayUrl = "$apiUrl/v1/IndexerGateway/",
                            solanaIndexerGatewayUrl = "$apiUrl/v1/SolanaIndexerGateway/",
                            tronIndexerGatewayUrl = "$apiUrl/v1/TronIndexerGateway/",
                        ),
                    walletImportTrustedPcr0s = walletImportPcr0s,
                ),
                parsePublishableKey(publishableKey).copy(endorsement = null),
            )
        }
        // Endorsement thresholds and release suffixes are constants; no trusted third party keys ship yet.
        listOf("pk_dev_sdbx_project_key", "pk_dev_live_project_key").forEach { key ->
            assertEquals(null, parsePublishableKey(key).endorsement)
        }
        listOf("pk_stg_sdbx_project_key", "pk_stg_live_project_key").forEach { key ->
            assertEquals(EndorsementConfig(emptyList(), threshold = 1, releaseSuffix = "+next"), parsePublishableKey(key).endorsement)
        }
        listOf("pk_sdbx_project_key", "pk_live_project_key").forEach { key ->
            assertEquals(EndorsementConfig(emptyList(), threshold = 2, releaseSuffix = ""), parsePublishableKey(key).endorsement)
        }
    }

    @Test
    fun constructorDerivesProjectIdFromPublishableKey() =
        runBlocking {
            MockWebServer().use { server ->
                server.start()
                server.enqueueJson(
                    """{"metadata":{"appUrl":"https://app.example","appName":"Example","appLogoUrl":"https://app.example/logo.png","custom":{}}}""",
                )
                val sdk =
                    OMSWallet.createForTesting(
                        OMSWalletParts(
                            attestationCheck = AcceptingAttestationCheck,
                            publishableKey = "pk_live_project_key",
                            environment =
                                server.environment(),
                        ),
                    )

                sdk.wallet.inspectRemoteCredential("remote-credential")

                assertEquals(
                    """{"scope":"prj_project","credentialId":"remote-credential"}""",
                    requireNotNull(server.takeRequest().body).utf8(),
                )
            }
        }

    @Test
    fun constructorRejectsInvalidPublishableKeys() {
        val expected = "Invalid publishableKey: expected pk_sdbx_... or pk_live_... from the OMS Dashboard."
        val secret = "Invalid publishableKey: got a secret key. Secret keys belong on a server only."
        val cases =
            listOf(
                "" to expected,
                "   " to expected,
                " pk_sdbx_project_key" to expected,
                "pk_sdbx_project_key\n" to expected,
                "pk_sdbx_pro ject_key" to expected,
                "pk_test_sdbx_project_key" to expected,
                "pk_sdbx_project" to expected,
                "sk_live_project_key" to secret,
                " sk_live_project_key\n" to secret,
            )

        cases.forEach { (publishableKey, message) ->
            val error =
                runCatching {
                    OMSWallet.createForTesting(
                        OMSWalletParts(publishableKey = publishableKey),
                    )
                }.exceptionOrNull()

            assertTrue(error is OMSWalletValidationException)
            assertEquals(publishableKey, message, error?.message)
        }
    }

    @Test
    fun constructorRestoresPersistedSessionAutomatically() {
        val snapshot =
            OMSWalletSessionSnapshot(
                wallet = testWallet("wallet-main", "0xwallet"),
                signerAddress = TEST_CREDENTIAL_ID,
                signerKeyType = WalletSigningAlgorithm.ECDSA_P256_SHA256,
                expiresAt = "2099-01-01T00:00:00Z",
                auth = OMSWalletEmailSessionAuth(email = "user@example.com"),
            )
        val sdk =
            OMSWallet.createForTesting(
                OMSWalletParts(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment = testEnvironment(),
                    walletSession = OMSWalletSessionStateMachine(),
                    sessionStore = StubSessionMetadataStore(snapshot),
                    credentialSigner = TrackingCredentialSigner(),
                ),
            )

        assertEquals("0xwallet", sdk.wallet.activeWallet?.address)
        assertEquals("2099-01-01T00:00:00Z", sdk.wallet.session?.expiresAt)
        assertEquals(OMSWalletEmailSessionAuth(email = "user@example.com"), sdk.wallet.session?.auth)
    }

    @Test
    fun signOutClearsWalletSessionAndStore() {
        val store =
            MutableSessionMetadataStore(
                OMSWalletSessionSnapshot(
                    wallet = testWallet("wallet-main", "0xwallet"),
                    expiresAt = TEST_SESSION_EXPIRES_AT,
                    signerAddress = TEST_CREDENTIAL_ID,
                    signerKeyType = WalletSigningAlgorithm.ECDSA_P256_SHA256,
                    auth = OMSWalletEmailSessionAuth(email = "user@example.com"),
                ),
            )
        val sdk =
            OMSWallet.createForTesting(
                OMSWalletParts(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment = testEnvironment(),
                    walletSession = OMSWalletSessionStateMachine(),
                    sessionStore = store,
                    credentialSigner = TrackingCredentialSigner(),
                ),
            )

        sdk.wallet.signOut()

        assertNull(sdk.wallet.activeWallet)
        assertNull(sdk.wallet.session)
        assertNull(sdk.wallet.snapshotSession())
        assertNull(sdk.wallet.signerAddress)
        assertNull(store.snapshot)
        assertEquals(1, store.clearCalls)
    }

    @Test
    fun exposesSupportedNetworks() {
        assertEquals(16, OMSWalletNetworks.supportedNetworks.size)
        assertEquals(Network.MAINNET, OMSWalletNetworks.findById(1))
        assertEquals(Network.MAINNET, OMSWalletNetworks.findByName("mainnet"))
        assertEquals(Network.POLYGON, OMSWalletNetworks.findById(137))
        assertEquals(Network.AMOY, OMSWalletNetworks.findById(80_002))
        assertEquals(Network.BASE, OMSWalletNetworks.findByName("base"))
        assertEquals("POL", Network.POLYGON.nativeTokenSymbol)
        assertEquals("https://amoy.polygonscan.com", Network.AMOY.explorerUrl)
        assertEquals(
            listOf(
                "Ethereum",
                "Sepolia",
                "Polygon",
                "Polygon Amoy",
                "Arbitrum",
                "Arbitrum Sepolia",
                "Optimism",
                "Optimism Sepolia",
                "Base",
                "Base Sepolia",
                "BSC",
                "BSC Testnet",
                "Arbitrum Nova",
                "Avalanche",
                "Avalanche Testnet",
                "Katana",
            ),
            OMSWalletNetworks.supportedNetworks.map { it.displayName },
        )
        assertNull(OMSWalletNetworks.findById(999_999))
    }

    @Test
    fun scopedAndroidStorageDiffersAcrossConfigs() {
        val defaultEnvironment = testEnvironment()
        val differentIndexerEnvironment =
            OMSWalletEnvironment(
                walletApiUrl = defaultEnvironment.walletApiUrl,
                indexerGatewayUrl = "https://indexer-2.example.com/v1/IndexerGateway/",
            )
        val projectId = "test-project-id"
        val otherProjectId = "other-project-id"
        val differentWalletEnvironment =
            OMSWalletEnvironment(
                walletApiUrl = "https://wallet-2.example.com/v1/Waas",
                indexerGatewayUrl = defaultEnvironment.indexerGatewayUrl,
            )

        assertScopedAndroidStorageIdsDiffer(
            scopedAndroidStorageIds(projectId, defaultEnvironment),
            scopedAndroidStorageIds(projectId, differentWalletEnvironment),
        )
        assertScopedAndroidStorageIdsDiffer(
            scopedAndroidStorageIds(projectId, defaultEnvironment),
            scopedAndroidStorageIds(otherProjectId, defaultEnvironment),
        )
        assertEquals(
            scopedAndroidStorageIds(projectId, defaultEnvironment),
            scopedAndroidStorageIds(projectId, differentIndexerEnvironment),
        )
    }

    @Test
    fun scopedAndroidStorageTreatsEquivalentWalletOriginsAsSameScope() {
        val withoutTrailingSlash =
            OMSWalletEnvironment(
                walletApiUrl = "https://wallet.example.com/v1/Waas",
                indexerGatewayUrl = "https://indexer.example.com/v1/IndexerGateway/",
            )
        val withTrailingSlash =
            OMSWalletEnvironment(
                walletApiUrl = "https://wallet.example.com/v1/Waas/",
                indexerGatewayUrl = "https://indexer.example.com/v1/IndexerGateway/",
            )
        val withDifferentPath =
            OMSWalletEnvironment(
                walletApiUrl = "https://wallet.example.com/custom/wallet",
                indexerGatewayUrl = "https://indexer.example.com/v1/IndexerGateway/",
            )
        val withQuery =
            OMSWalletEnvironment(
                walletApiUrl = "https://wallet.example.com/v1/Waas?foo=bar",
                indexerGatewayUrl = "https://indexer.example.com/v1/IndexerGateway/",
            )
        val projectId = "test-project-id"

        assertEquals(
            scopedAndroidStorageIds(projectId, withoutTrailingSlash),
            scopedAndroidStorageIds(projectId, withTrailingSlash),
        )
        assertEquals(
            scopedAndroidStorageIds(projectId, withoutTrailingSlash),
            scopedAndroidStorageIds(projectId, withDifferentPath),
        )
        assertEquals(
            scopedAndroidStorageIds(projectId, withoutTrailingSlash),
            scopedAndroidStorageIds(projectId, withQuery),
        )
    }

    private fun scopedAndroidStorageIds(
        projectId: String,
        environment: OMSWalletEnvironment,
    ): ScopedAndroidStorageIds {
        val names = StorageNames(projectId, environment)
        return ScopedAndroidStorageIds(
            sessionFileName = names.sessionFile,
            credentialKeyAlias = names.credentialKeyAlias,
            credentialNonceStoreName = names.credentialNonceStore,
            oidcRedirectAuthFileName = names.oidcRedirectAuthFile,
        )
    }

    private fun assertScopedAndroidStorageIdsDiffer(
        first: ScopedAndroidStorageIds,
        second: ScopedAndroidStorageIds,
    ) {
        assertNotEquals(first.sessionFileName, second.sessionFileName)
        assertNotEquals(first.credentialKeyAlias, second.credentialKeyAlias)
        assertNotEquals(first.credentialNonceStoreName, second.credentialNonceStoreName)
        assertNotEquals(first.oidcRedirectAuthFileName, second.oidcRedirectAuthFileName)
    }

    private data class ScopedAndroidStorageIds(
        val sessionFileName: String,
        val credentialKeyAlias: String,
        val credentialNonceStoreName: String,
        val oidcRedirectAuthFileName: String,
    )

    private class StubSessionMetadataStore(
        private val snapshot: OMSWalletSessionSnapshot?,
    ) : OMSWalletSessionMetadataStore {
        override fun load(): OMSWalletSessionSnapshot? = snapshot

        override fun save(snapshot: OMSWalletSessionSnapshot) = Unit

        override fun clear() = Unit
    }

    private class MutableSessionMetadataStore(
        var snapshot: OMSWalletSessionSnapshot?,
    ) : OMSWalletSessionMetadataStore {
        var clearCalls = 0

        override fun load(): OMSWalletSessionSnapshot? = snapshot

        override fun save(snapshot: OMSWalletSessionSnapshot) {
            this.snapshot = snapshot
        }

        override fun clear() {
            clearCalls += 1
            snapshot = null
        }
    }
}
