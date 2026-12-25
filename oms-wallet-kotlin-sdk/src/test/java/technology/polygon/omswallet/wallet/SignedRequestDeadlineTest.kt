package technology.polygon.omswallet.wallet

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import technology.polygon.omswallet.Network
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletRequestException
import technology.polygon.omswallet.OMSWalletStorageException
import technology.polygon.omswallet.OMSWalletTransactionException
import technology.polygon.omswallet.models.SendTransactionRequest
import technology.polygon.omswallet.models.WalletType
import technology.polygon.omswallet.network.OMSWalletHttpClient
import technology.polygon.omswallet.session.OMSWalletSessionSnapshot
import java.math.BigInteger
import java.security.KeyStoreException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SignedRequestDeadlineTest {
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
    fun executeThatFailsToSignIsAStorageErrorNotAnUnconfirmedExecution() =
        runBlocking {
            server.enqueueJson(SPONSORED_PREPARE)
            // Prepare signs once; the Execute signature fails before its request is sent.
            val client = walletClient(SigningAtCallSigner { call -> if (call == 2) throw KeyStoreException("keystore unavailable") })

            val error = runCatching { client.sendTransaction(Network.POLYGON, TRANSFER) }.exceptionOrNull()

            assertTrue("got $error", error is OMSWalletStorageException)
            assertEquals(OMSWalletErrorCode.StorageError, (error as OMSWalletStorageException).code)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun signatureFinishedAfterTheDeadlineIsNeverSent() =
        runBlocking {
            server.enqueueJson(SPONSORED_PREPARE)
            val client =
                walletClient(
                    SigningAtCallSigner { call -> if (call == 2) Thread.sleep(TIMEOUT_MILLIS + 300) },
                    signedRequestTimeoutMillis = TIMEOUT_MILLIS,
                )

            val error = runCatching { client.sendTransaction(Network.POLYGON, TRANSFER) }.exceptionOrNull()

            assertTrue("got $error", error is OMSWalletRequestException)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun executeThatOutlivesTheDeadlineAfterSendingStaysUnconfirmed() =
        runBlocking {
            server.enqueueJson(SPONSORED_PREPARE)
            // No answer to the Execute or to any of its three resends.
            repeat(4) {
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(200)
                        .body("""{"status":"pending"}""")
                        .headersDelay(TIMEOUT_MILLIS + 2_000, TimeUnit.MILLISECONDS)
                        .build(),
                )
            }
            val client = walletClient(SigningAtCallSigner { }, signedRequestTimeoutMillis = TIMEOUT_MILLIS)
            val startedAt = System.nanoTime()

            val error = runCatching { client.sendTransaction(Network.POLYGON, TRANSFER) }.exceptionOrNull()

            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertTrue("got $error", error is OMSWalletTransactionException)
            error as OMSWalletTransactionException
            assertEquals(OMSWalletErrorCode.TransactionExecutionUnconfirmed, error.code)
            assertEquals("txn-deadline", error.txnId)
            // Each send is bounded by the deadline; the backoff between resends is not waited here.
            assertTrue("took $elapsedMillis ms", elapsedMillis < 4 * TIMEOUT_MILLIS + 1_500)
            assertEquals(5, server.requestCount)
        }

    @Test
    fun appClientsShorterCallTimeoutStillAppliesToSignedRequests() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body("""{"signature":"0xsigned"}""")
                    .headersDelay(2_000, TimeUnit.MILLISECONDS)
                    .build(),
            )
            val client =
                WalletClient
                    .create(
                        attestationCheck = AcceptingAttestationCheck,
                        publishableKey = "test-publishable-key",
                        projectId = "test-project-id",
                        environment = server.environment(),
                        transport = OMSWalletHttpClient(OkHttpClient.Builder().callTimeout(300, TimeUnit.MILLISECONDS).build()),
                        sessionStore =
                            InMemorySessionStore(
                                OMSWalletSessionSnapshot(
                                    wallet = testWallet("wallet-main", "0x9999999999999999999999999999999999999999", WalletType.Ethereum),
                                    expiresAt = TEST_SESSION_EXPIRES_AT,
                                    signerAddress = TEST_CREDENTIAL_ID,
                                    signerKeyType = WalletSigningAlgorithm.ECDSA_P256_SHA256,
                                    auth = emailSessionAuth(),
                                ),
                            ),
                        credentialSigner = TrackingCredentialSigner(nonceValue = NONCE),
                        credentialRefreshLauncher = IgnoringCredentialRefreshLauncher,
                    ).also { assertTrue(it.restorePersistedSession()) }
            val startedAt = System.nanoTime()

            val error = runCatching { client.signMessage(network = Network.AMOY, message = "hello") }.exceptionOrNull()

            // The app's 300 ms call timeout ends the call, not the SDK's 30-second deadline.
            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertTrue("got $error", error is OMSWalletRequestException)
            assertEquals(OMSWalletErrorCode.RequestFailed, (error as OMSWalletRequestException).code)
            assertTrue("took $elapsedMillis ms", elapsedMillis < 1_500)
        }

    @Test
    fun cancellingACallCancelsItsHttpRequest() =
        runBlocking {
            server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
            val cancelled = CountDownLatch(1)
            val app =
                OkHttpClient
                    .Builder()
                    .eventListener(
                        object : EventListener() {
                            override fun canceled(call: Call) = cancelled.countDown()
                        },
                    ).build()
            val client = walletClient(SigningAtCallSigner { }, transport = OMSWalletHttpClient(app))
            val signing = launch(Dispatchers.IO) { client.signMessage(network = Network.AMOY, message = "hello") }
            requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))

            signing.cancel()

            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) { signing.join() }
        }

    private fun walletClient(
        signer: CredentialSigner,
        signedRequestTimeoutMillis: Long = 30_000L,
        transport: OMSWalletHttpClient = OMSWalletHttpClient(),
    ): WalletClient =
        restoredTestWalletClient(
            environment = server.environment(),
            wallet = testWallet("wallet-main", "0x9999999999999999999999999999999999999999", WalletType.Ethereum),
            nonceValue = NONCE,
            credentialSigner = signer,
            signedRequestTimeoutMillis = signedRequestTimeoutMillis,
            transport = transport,
        )

    /** Runs [onSign] with the 1-based number of each signature before signing. */
    private class SigningAtCallSigner(
        private val onSign: (call: Int) -> Unit,
    ) : TrackingCredentialSigner(nonceValue = NONCE) {
        private var calls = 0

        override fun sign(preimage: String): String {
            calls += 1
            onSign(calls)
            return super.sign(preimage)
        }
    }

    private companion object {
        const val NONCE: String = "1710000400"
        const val TIMEOUT_MILLIS: Long = 300L
        const val SPONSORED_PREPARE: String =
            """{"txnId":"txn-deadline","status":"quoted","feeOptions":[],"sponsored":true,"expiresAt":"2099-01-01T00:00:00Z"}"""
        val TRANSFER = SendTransactionRequest(to = "0x1111111111111111111111111111111111111111", value = BigInteger.ZERO)
    }
}
