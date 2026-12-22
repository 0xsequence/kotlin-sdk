package technology.polygon.omswallet.wallet

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import technology.polygon.omswallet.Network
import technology.polygon.omswallet.internal.generated.waas.SignTypedDataRequest
import technology.polygon.omswallet.internal.generated.waas.WaasApi
import technology.polygon.omswallet.network.OMSWalletEnvironment
import technology.polygon.omswallet.network.OMSWalletHttpClient
import technology.polygon.omswallet.session.OMSWalletSessionSnapshot

class WalletSigningTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun signMessageUsesCredentialSignerForRestoredSession() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body("""{"signature":"0xsigned"}""")
                    .build(),
            )

            val signer = TrackingCredentialSigner(nonceValue = "1710000108")
            val store =
                InMemorySessionStore(
                    snapshot =
                        OMSWalletSessionSnapshot(
                            wallet = testWallet("wallet-main", "0xwallet"),
                            expiresAt = TEST_SESSION_EXPIRES_AT,
                            signerAddress = TEST_CREDENTIAL_ID,
                            signerKeyType = WalletSigningAlgorithm.ECDSA_P256_SHA256,
                            auth = emailSessionAuth(),
                        ),
                )
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        OMSWalletEnvironment(
                            walletApiUrl = server.url("/v1/Waas/").toString(),
                            indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                        ),
                    transport = OMSWalletHttpClient(),
                    sessionStore = store,
                    credentialSigner = signer,
                    credentialRefreshLauncher = IgnoringCredentialRefreshLauncher,
                )

            assertTrue(client.restorePersistedSession())
            assertEquals(0, signer.signCalls)

            val result =
                client.signMessage(
                    network = Network.AMOY,
                    message = "hello",
                )

            val request = requireNotNull(server.takeRequest())

            assertEquals("0xsigned", result)
            assertEquals("/v1/Waas/SignMessage", request.target)
            assertEquals(
                """{"network":"80002","walletId":"wallet-main","message":"hello"}""",
                requireNotNull(request.body).utf8(),
            )
            assertEquals("test-publishable-key", request.headers[OMSWalletEnvironment.accessKeyHeaderName])
            assertEquals(
                expectedWalletSignatureHeader(nonce = "1710000108").removePrefix(OMSWalletEnvironment.walletSignatureHeaderPrefix),
                request.headers[OMSWalletEnvironment.walletSignatureHeaderName],
            )
            assertEquals(1, server.requestCount)
            assertEquals(1, signer.signCalls)
            assertEquals(0, store.saveCalls)
        }

    @Test
    fun signTypedDataUsesGeneratedWaasRequest() =
        runBlocking {
            repeat(2) {
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(200)
                        .body("""{"signature":"0xtyped"}""")
                        .build(),
                )
            }

            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        OMSWalletEnvironment(
                            walletApiUrl = server.url("/v1/Waas/").toString(),
                            indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                        ),
                    transport = OMSWalletHttpClient(),
                    sessionStore =
                        InMemorySessionStore(
                            snapshot =
                                OMSWalletSessionSnapshot(
                                    wallet = testWallet("wallet-main", "0xwallet"),
                                    expiresAt = TEST_SESSION_EXPIRES_AT,
                                    signerAddress = TEST_CREDENTIAL_ID,
                                    signerKeyType = WalletSigningAlgorithm.ECDSA_P256_SHA256,
                                    auth = emailSessionAuth(),
                                ),
                        ),
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000109"),
                    credentialRefreshLauncher = IgnoringCredentialRefreshLauncher,
                )
            assertTrue(client.restorePersistedSession())

            val typedDataJson = """{"contents":"hello","amount":9007199254740993,"max":${"9".repeat(40)}}"""
            val typedData = Json.parseToJsonElement(typedDataJson)
            val result =
                client.signTypedData(
                    network = Network.AMOY,
                    typedData = typedData,
                )
            val request = requireNotNull(server.takeRequest())

            assertEquals("0xtyped", result)
            assertEquals("/v1/Waas/SignTypedData", request.target)
            assertEquals(
                WaasApi.SignTypedData.encodeRequest(
                    SignTypedDataRequest(
                        walletId = "wallet-main",
                        network = "80002",
                        typedData = JsonPrimitive(typedDataJson),
                    ),
                ),
                requireNotNull(request.body).utf8(),
            )

            // A caller's JSON string is sent as it is, not encoded again.
            client.signTypedData(network = Network.AMOY, typedData = JsonPrimitive(typedDataJson))
            assertEquals(
                requireNotNull(request.body).utf8(),
                requireNotNull(requireNotNull(server.takeRequest()).body).utf8(),
            )
            assertEquals("test-publishable-key", request.headers[OMSWalletEnvironment.accessKeyHeaderName])
            assertNotNull(request.headers[OMSWalletEnvironment.walletSignatureHeaderName])
        }
}
