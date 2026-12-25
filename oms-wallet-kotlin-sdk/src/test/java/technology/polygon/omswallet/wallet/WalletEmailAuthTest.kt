package technology.polygon.omswallet.wallet

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import technology.polygon.omswallet.OMSWalletAttestationException
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletException
import technology.polygon.omswallet.OMSWalletOperation
import technology.polygon.omswallet.OMSWalletSessionException
import technology.polygon.omswallet.OMSWalletUpstreamService
import technology.polygon.omswallet.OMSWalletValidationException
import technology.polygon.omswallet.internal.generated.waas.AuthMode
import technology.polygon.omswallet.internal.generated.waas.CommitVerifierRequest
import technology.polygon.omswallet.internal.generated.waas.CompleteAuthRequest
import technology.polygon.omswallet.internal.generated.waas.CreateWalletRequest
import technology.polygon.omswallet.internal.generated.waas.IdentityType
import technology.polygon.omswallet.internal.generated.waas.ListWalletsRequest
import technology.polygon.omswallet.internal.generated.waas.Page
import technology.polygon.omswallet.internal.generated.waas.UseWalletRequest
import technology.polygon.omswallet.internal.generated.waas.WaasApi
import technology.polygon.omswallet.internal.generated.waas.Wallet
import technology.polygon.omswallet.internal.generated.waas.WalletType
import technology.polygon.omswallet.internal.generated.waas.WebRpcTransportException
import technology.polygon.omswallet.models.FeeOptionSelection
import technology.polygon.omswallet.models.SendTransactionRequest
import technology.polygon.omswallet.models.TransactionMode
import technology.polygon.omswallet.network.OMSWalletEnvironment
import technology.polygon.omswallet.session.OMSWalletSessionSnapshot
import technology.polygon.omswallet.storage.OMSWalletSessionMetadataStore
import technology.polygon.omswallet.toOMSWalletException
import java.math.BigInteger
import java.security.MessageDigest

class WalletEmailAuthTest {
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
    fun startEmailAuthSendsCanonicalSignedRequestAndKeepsPendingSessionInMemory() =
        runBlocking {
            server.enqueueEmailAuthStart()

            val environment =
                server.environment()
            val store = InMemorySessionStore()
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment = environment,
                    sessionStore = store,
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000100"),
                )

            client.startEmailAuth("user@example.com")
            val request = requireNotNull(server.takeRequest())

            val expectedPayload =
                WaasApi.CommitVerifier.encodeRequest(
                    CommitVerifierRequest(
                        identityType = IdentityType.Email,
                        authMode = AuthMode.OTP,
                        metadata = emptyMap(),
                        handle = "user@example.com",
                    ),
                )
            val expectedWalletSignatureHeader = expectedWalletSignatureHeader(nonce = "1710000100")

            assertEquals("/v1/Waas/CommitVerifier", request.target)
            assertEquals("POST", request.method)
            assertEquals(expectedPayload, requireNotNull(request.body).utf8())
            assertEquals("test-publishable-key", request.headers[OMSWalletEnvironment.accessKeyHeaderName])
            assertEquals(null, request.headers["Origin"])
            assertEquals("application/json", request.headers["Accept"])
            assertEquals(
                expectedWalletSignatureHeader.removePrefix(OMSWalletEnvironment.walletSignatureHeaderPrefix),
                request.headers[OMSWalletEnvironment.walletSignatureHeaderName],
            )
            val session = client.snapshotSession()
            assertNotNull(session)
            assertEquals("challenge", session?.challenge)
            assertEquals("verifier-123", session?.verifier)
            assertEquals(
                TEST_CREDENTIAL_ID,
                session?.signerAddress,
            )
            assertEquals(WalletSigningAlgorithm.ECDSA_P256_SHA256, session?.signerKeyType)
            assertNull(store.snapshot)
            assertEquals(0, store.saveCalls)
            assertTrue(client.hasPendingSignIn)
            assertNull(client.activeWallet)
            assertNull(client.session)
        }

    @Test
    fun startEmailAuthClearsPendingOidcRedirectAuth() =
        runBlocking {
            server.enqueueEmailAuthStart()

            val redirectStore = InMemoryOidcRedirectAuthStore(pendingOidcRedirectAuthFixture())
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = InMemorySessionStore(),
                    oidcRedirectAuthStore = redirectStore,
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000100"),
                )

            client.startEmailAuth("user@example.com")
            val request = requireNotNull(server.takeRequest())
            val session = client.snapshotSession()

            assertEquals("/v1/Waas/CommitVerifier", request.target)
            assertEquals("verifier-123", session?.verifier)
            assertNull(redirectStore.pending)
            assertEquals(1, redirectStore.clearCalls)
        }

    @Test
    fun startEmailAuthReplacesActiveWalletSessionWithPendingAuth() =
        runBlocking {
            server.enqueueEmailAuthStart()

            val activeSession = activeSessionSnapshot()
            val store = InMemorySessionStore(activeSession)
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = store,
                    credentialSigner = TrackingCredentialSigner(),
                )
            client.restoreSession(activeSession)

            client.startEmailAuth("user@example.com")
            val request = requireNotNull(server.takeRequest())

            val session = client.snapshotSession()
            assertEquals("/v1/Waas/CommitVerifier", request.target)
            assertEquals("challenge", session?.challenge)
            assertEquals("verifier-123", session?.verifier)
            assertNull(session?.walletId)
            assertNull(session?.walletAddress)
            assertNull(store.snapshot)
        }

    @Test
    fun startEmailAuthUsesWebCryptoCredentialSignerWalletSignatureHeader() =
        runBlocking {
            server.enqueueEmailAuthStart()

            val environment =
                server.environment()
            val signer = TrackingCredentialSigner(nonceValue = "42")
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment = environment,
                    sessionStore = InMemorySessionStore(),
                    credentialSigner = signer,
                )

            client.startEmailAuth("user@example.com")
            val request = requireNotNull(server.takeRequest())

            assertEquals("/v1/Waas/CommitVerifier", request.target)
            assertEquals(
                "alg=\"ecdsa-p256-sha256\", scope=\"test-project-id\"," +
                    " cred=\"${signer.credentialIdValue}\", nonce=42, sig=\"${signer.signatureValue}\"",
                request.headers[OMSWalletEnvironment.walletSignatureHeaderName],
            )
            assertEquals(WalletSigningAlgorithm.ECDSA_P256_SHA256, client.snapshotSession()?.signerKeyType)
            assertEquals(1, signer.signCalls)
        }

    @Test
    fun startEmailAuthUsesGeneratedWalletRouteEvenWhenEnvironmentPathDiffers() =
        runBlocking {
            server.enqueueEmailAuthStart()

            val environment =
                OMSWalletEnvironment(
                    walletApiUrl = server.url("/custom/wallet/").toString(),
                    indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                )
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment = environment,
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000105"),
                )

            client.startEmailAuth("user@example.com")
            val request = requireNotNull(server.takeRequest())
            val expectedPayload =
                WaasApi.CommitVerifier.encodeRequest(
                    CommitVerifierRequest(
                        identityType = IdentityType.Email,
                        authMode = AuthMode.OTP,
                        metadata = emptyMap(),
                        handle = "user@example.com",
                    ),
                )
            val expectedWalletSignatureHeader = expectedWalletSignatureHeader(nonce = "1710000105")

            assertEquals("/v1/Waas/CommitVerifier", request.target)
            assertEquals(
                expectedWalletSignatureHeader.removePrefix(OMSWalletEnvironment.walletSignatureHeaderPrefix),
                request.headers[OMSWalletEnvironment.walletSignatureHeaderName],
            )
        }

    @Test
    fun startEmailAuthClearsStateWhenCommitVerifierFails() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(500)
                    .body("""{"error":"InternalError","code":5000,"msg":"commit verifier failed","status":500}""")
                    .build(),
            )

            val signer = TrackingCredentialSigner(nonceValue = "1710000106")
            val store = InMemorySessionStore()
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = store,
                    credentialSigner = signer,
                )

            val failure =
                runCatching {
                    client.startEmailAuth("user@example.com")
                }.exceptionOrNull()

            val request = requireNotNull(server.takeRequest())
            assertNotNull(failure)
            assertEquals("/v1/Waas/CommitVerifier", request.target)
            assertNull(client.snapshotSession())
            assertFalse(client.hasPendingSignIn)
            assertNull(client.signerAddress)
            assertNull(client.activeWallet)
            assertNull(store.snapshot)
            assertEquals(0, store.saveCalls)
            assertFalse(signer.hasCredential())
        }

    @Test
    fun completeEmailAuthUsesStoredSessionAndParsesWallets() =
        runBlocking {
            server.enqueueEmailAuthStart()
            server.enqueueJson(
                completeAuthResponseBody(
                    identity =
                        identityFixture(
                            type = IdentityType.Email,
                            iss = "issuer-123",
                            sub = "sub-123",
                        ),
                    email = null,
                    wallets = listOf(walletFixture("wallet-abc", "0xabc0000000000000000000000000000000000000", "demo")),
                ),
            )
            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-abc",
                    address = "0xabc0000000000000000000000000000000000000",
                    reference = "demo",
                ),
            )

            val environment =
                server.environment()
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment = environment,
                    sessionStore = InMemorySessionStore(),
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000101"),
                )
            client.startEmailAuth("user@example.com")
            assertEquals("/v1/Waas/CommitVerifier", requireNotNull(server.takeRequest()).target)

            val response = client.completeEmailAuth("123456") as CompleteAuthResult.WalletSelected
            val request = requireNotNull(server.takeRequest())
            val useWalletRequest = requireNotNull(server.takeRequest())

            val expectedPayload =
                WaasApi.CompleteAuth.encodeRequest(
                    CompleteAuthRequest(
                        identityType = IdentityType.Email,
                        authMode = AuthMode.OTP,
                        verifier = "verifier-123",
                        answer =
                            WalletAuthChallenge.hashAnswer(
                                challenge = "challenge",
                                code = "123456",
                            ),
                        lifetime = 15_552_000u,
                    ),
                )
            val expectedWalletSignatureHeader = expectedWalletSignatureHeader(nonce = "1710000101")

            assertEquals("/v1/Waas/CompleteAuth", request.target)
            assertEquals(expectedPayload, requireNotNull(request.body).utf8())
            assertEquals(
                expectedWalletSignatureHeader.removePrefix(OMSWalletEnvironment.walletSignatureHeaderPrefix),
                request.headers[OMSWalletEnvironment.walletSignatureHeaderName],
            )
            assertEquals("/v1/Waas/UseWallet", useWalletRequest.target)
            assertEquals("""{"walletId":"wallet-abc"}""", requireNotNull(useWalletRequest.body).utf8())
            assertEquals("wallet-abc", response.wallet.id)
            assertEquals("0xabc0000000000000000000000000000000000000", response.wallet.address)
            assertEquals("0xabc0000000000000000000000000000000000000", client.activeWallet?.address)
            assertFalse(client.hasPendingSignIn)
            assertEmailSessionAuth(client.snapshotSession()?.auth)
            assertEquals(1, response.wallets.size)
            assertEquals(technology.polygon.omswallet.models.WalletType.Ethereum, response.wallets.single().type)
            assertEquals("0xabc0000000000000000000000000000000000000", response.wallets.single().address)
        }

    @Test
    fun completeEmailAuthBindsSessionToLocalSignerAcrossProtectedCallsAndRestore() =
        runBlocking {
            val wallet = walletFixture("wallet-local-signer", "0xabc0000000000000000000000000000000000000", "demo")
            val store = InMemorySessionStore()
            val signer = TrackingCredentialSigner(nonceValue = "1710000199")
            val environment =
                server.environment()
            server.enqueueEmailAuthStart()
            server.enqueueJson(completeAuthResponseBody(wallets = listOf(wallet)))
            server.enqueueJson(walletResponseBody(walletId = wallet.id, address = wallet.address, reference = wallet.reference))
            repeat(2) {
                server.enqueueJson(listWalletsResponseBody(wallets = listOf(wallet)))
            }

            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment = environment,
                    sessionStore = store,
                    credentialSigner = signer,
                )
            client.startEmailAuth("user@example.com")
            assertEquals("/v1/Waas/CommitVerifier", requireNotNull(server.takeRequest()).target)

            client.completeEmailAuth("123456")
            val activeWallets = client.listWallets()

            val restoredClient =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment = environment,
                    sessionStore = store,
                    credentialSigner = signer,
                    credentialRefreshLauncher = IgnoringCredentialRefreshLauncher,
                )
            assertTrue(restoredClient.restorePersistedSession())
            val restoredWallets = restoredClient.listWallets()

            assertEquals(listOf(wallet.id), activeWallets.map { it.id })
            assertEquals(wallet.address, restoredClient.activeWallet?.address)
            assertEquals(listOf(wallet.id), restoredWallets.map { it.id })
            assertEquals("/v1/Waas/CompleteAuth", requireNotNull(server.takeRequest()).target)
            assertEquals("/v1/Waas/UseWallet", requireNotNull(server.takeRequest()).target)
            assertEquals("/v1/Waas/ListWallets", requireNotNull(server.takeRequest()).target)
            assertEquals("/v1/Waas/ListWallets", requireNotNull(server.takeRequest()).target)
        }

    @Test
    fun startEmailAuthPersistsRequestedSessionLifetimeForCompletion() =
        runBlocking {
            server.enqueueEmailAuthStart()
            server.enqueueJson(
                completeAuthResponseBody(
                    wallets = listOf(walletFixture("wallet-abc", "0xabc0000000000000000000000000000000000000", "demo")),
                ),
            )
            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-abc",
                    address = "0xabc0000000000000000000000000000000000000",
                    reference = "demo",
                ),
            )

            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = InMemorySessionStore(),
                    credentialSigner = TrackingCredentialSigner(),
                )

            // The 180-day cap itself is a valid request.
            client.startEmailAuth(
                email = "user@example.com",
                sessionLifetimeSeconds = WalletClient.MAX_SESSION_LIFETIME_SECONDS,
            )
            assertEquals("/v1/Waas/CommitVerifier", requireNotNull(server.takeRequest()).target)
            client.completeEmailAuth(code = "123456")
            val request = requireNotNull(server.takeRequest())

            assertEquals(
                WaasApi.CompleteAuth.encodeRequest(
                    CompleteAuthRequest(
                        identityType = IdentityType.Email,
                        authMode = AuthMode.OTP,
                        verifier = "verifier-123",
                        answer =
                            WalletAuthChallenge.hashAnswer(
                                challenge = "challenge",
                                code = "123456",
                            ),
                        lifetime = 15_552_000u,
                    ),
                ),
                requireNotNull(request.body).utf8(),
            )
        }

    @Test
    fun startEmailAuthRejectsAttestationThatDoesNotBindTheSignatureHeader() =
        runBlocking {
            val pcr0 = ByteArray(48) { 0xaa.toByte() }
            val responseBody = """{"verifier":"verifier-123","loginHint":"user@example.com","challenge":"challenge"}"""
            // A v1 enclave attests only the bodies, so a relayed signature header would go unnoticed.
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val preimage = "POST ${request.target}\n${requireNotNull(request.body).utf8()}\n$responseBody"
                        val hash = WalletImportBase64.encode(MessageDigest.getInstance("SHA-256").digest(preimage.toByteArray()))
                        return MockResponse
                            .Builder()
                            .code(200)
                            .addHeader(
                                "X-Attestation-Document",
                                syntheticAttestationDocument(
                                    timestamp = System.currentTimeMillis(),
                                    pcr0 = pcr0,
                                    nonce = requireNotNull(request.headers["X-Attestation-Nonce"]),
                                    userData = "Sequence/1:$hash",
                                ),
                            ).body(responseBody)
                            .build()
                    }
                }
            val client =
                WalletClient.create(
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = InMemorySessionStore(),
                    credentialSigner = TrackingCredentialSigner(),
                    walletImportTrustedPcr0s = setOf(pcr0.joinToString("") { "%02x".format(it) }),
                )

            val error =
                assertThrows(OMSWalletAttestationException::class.java) {
                    runBlocking { client.startEmailAuth("user@example.com") }
                }

            assertEquals(OMSWalletErrorCode.AttestationVerificationFailed, error.code)
            assertTrue(requireNotNull(error.message).contains("user-data version 1 is older than the required version 2"))
            assertEquals(1, server.requestCount)
            assertNull(client.snapshotSession())
            assertThrows(OMSWalletSessionException::class.java) {
                runBlocking { client.completeEmailAuth("123456") }
            }
            assertEquals(1, server.requestCount)
        }

    @Test
    fun startEmailAuthSaysTheDeviceClockMayBeWrongWhenTheAttestationIsOld() =
        runBlocking {
            val pcr0 = ByteArray(48) { 0xaa.toByte() }
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse
                            .Builder()
                            .code(200)
                            .addHeader(
                                "X-Attestation-Document",
                                syntheticAttestationDocument(
                                    timestamp = System.currentTimeMillis() - 10 * 60 * 1_000,
                                    pcr0 = pcr0,
                                    nonce = requireNotNull(request.headers["X-Attestation-Nonce"]),
                                    userData = "Sequence/2:hash",
                                ),
                            ).body("{}")
                            .build()
                }
            val client =
                WalletClient.create(
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment = server.environment(),
                    sessionStore = InMemorySessionStore(),
                    credentialSigner = TrackingCredentialSigner(),
                    walletImportTrustedPcr0s = setOf(pcr0.joinToString("") { "%02x".format(it) }),
                )

            val error =
                assertThrows(OMSWalletAttestationException::class.java) {
                    runBlocking { client.startEmailAuth("user@example.com") }
                }

            assertEquals(OMSWalletErrorCode.AttestationVerificationFailed, error.code)
            val message = requireNotNull(error.message)
            assertTrue(message, message.contains("The device clock may be wrong: it is 60"))
        }

    @Test
    fun completeEmailAuthRecognizesAttestationFailureWrappedByGeneratedClient() {
        // completeEmailAuth clears the pending attempt only for attestation failures. The generated
        // client wraps transport exceptions, so the classification must see through that wrapper.
        val wrapped =
            WebRpcTransportException(
                "WebRPC request failed",
                OMSWalletAttestationException(message = "WaaS response is missing its attestation document"),
            )
        assertTrue(
            wrapped.toOMSWalletException(OMSWalletOperation.WalletCompleteEmailAuth) is OMSWalletAttestationException,
        )
        // Other transport failures, such as a dropped connection, keep the attempt.
        val dropped = WebRpcTransportException("WebRPC request failed", java.io.IOException("connection reset"))
        assertFalse(
            dropped.toOMSWalletException(OMSWalletOperation.WalletCompleteEmailAuth) is OMSWalletAttestationException,
        )
    }

    @Test
    fun startEmailAuthRejectsInvalidSessionLifetimeBeforeSendingCode() =
        runBlocking {
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = InMemorySessionStore(),
                    credentialSigner = TrackingCredentialSigner(),
                )
            val error =
                runCatching {
                    client.startEmailAuth(
                        email = "user@example.com",
                        sessionLifetimeSeconds = 0L,
                    )
                }.exceptionOrNull()

            // The public error fields are pinned in PublicErrorContractsTest; this covers local state.
            assertTrue(error is OMSWalletValidationException)
            assertEquals(0, server.requestCount)
            assertNull(client.snapshotSession())
        }

    @Test
    fun completeEmailAuthLoadsRemainingWalletPagesBeforeCreatingWallet() =
        runBlocking {
            server.enqueueEmailAuthStart()
            server.enqueueJson(
                completeAuthResponseBody(
                    wallets =
                        listOf(
                            walletFixture(
                                walletId = "wallet-other",
                                address = "0xother",
                                type = WalletType.Solana,
                            ),
                        ),
                    page = Page(cursor = "cursor-2"),
                ),
            )
            server.enqueueJson(
                listWalletsResponseBody(
                    wallets = listOf(walletFixture("wallet-later", "0x1a7e000000000000000000000000000000000000", "later")),
                ),
            )
            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-later",
                    address = "0x1a7e000000000000000000000000000000000000",
                    reference = "later",
                ),
            )

            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = InMemorySessionStore(),
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000110"),
                )
            client.startEmailAuth("user@example.com")

            val resolved = (client.completeEmailAuth("123456") as CompleteAuthResult.WalletSelected).wallet
            val commitRequest = requireNotNull(server.takeRequest())
            val completeAuthRequest = requireNotNull(server.takeRequest())
            val listWalletsRequest = requireNotNull(server.takeRequest())
            val useWalletRequest = requireNotNull(server.takeRequest())

            assertEquals("/v1/Waas/CommitVerifier", commitRequest.target)
            assertEquals("/v1/Waas/CompleteAuth", completeAuthRequest.target)
            assertEquals("/v1/Waas/ListWallets", listWalletsRequest.target)
            assertEquals(
                WaasApi.ListWallets.encodeRequest(
                    ListWalletsRequest(
                        page = Page(cursor = "cursor-2"),
                    ),
                ),
                requireNotNull(listWalletsRequest.body).utf8(),
            )
            assertEquals("/v1/Waas/UseWallet", useWalletRequest.target)
            assertEquals(
                WaasApi.UseWallet.encodeRequest(
                    UseWalletRequest(
                        walletId = "wallet-later",
                    ),
                ),
                requireNotNull(useWalletRequest.body).utf8(),
            )
            assertEquals("wallet-later", resolved.id)
            assertEquals("0x1a7e000000000000000000000000000000000000", resolved.address)
            assertEquals(4, server.requestCount)
        }

    @Test
    fun completeEmailAuthCanReturnWalletSelectionWithoutSelectingWallet() =
        runBlocking {
            server.enqueueEmailAuthStart()
            server.enqueueJson(
                completeAuthResponseBody(
                    wallets = listOf(walletFixture("wallet-aaa", "0xaaa0000000000000000000000000000000000000", "first")),
                    page = Page(cursor = "cursor-2"),
                ),
            )
            server.enqueueJson(
                listWalletsResponseBody(
                    wallets = listOf(walletFixture("wallet-bbb", "0xbbb0000000000000000000000000000000000000", "second")),
                ),
            )

            val store = InMemorySessionStore()
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = store,
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000110"),
                )
            client.startEmailAuth("user@example.com")

            val result =
                client.completeEmailAuth(
                    code = "123456",
                    walletSelection = WalletSelectionBehavior.Manual,
                )

            requireNotNull(server.takeRequest())
            val completeAuthRequest = requireNotNull(server.takeRequest())
            val listWalletsRequest = requireNotNull(server.takeRequest())
            assertEquals("/v1/Waas/CompleteAuth", completeAuthRequest.target)
            assertTrue(result is CompleteAuthResult.WalletSelection)
            val selection = result as CompleteAuthResult.WalletSelection
            assertEquals(technology.polygon.omswallet.models.WalletType.Ethereum, selection.pendingSelection.walletType)
            assertEquals(listOf("wallet-aaa", "wallet-bbb"), selection.pendingSelection.wallets.map { it.id })
            assertEquals("credential-123", selection.pendingSelection.credential.credentialId)
            assertNull(result.wallet)
            assertEquals(selection.pendingSelection.credential, result.credential)
            assertEquals("/v1/Waas/ListWallets", listWalletsRequest.target)
            assertNull(client.activeWallet)
            assertTrue(client.hasPendingSignIn)
            assertEquals(3, server.requestCount)
            assertNull(store.snapshot)

            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-bbb",
                    address = "0xbbb0000000000000000000000000000000000000",
                    reference = "second",
                ),
            )

            val selected = selection.pendingSelection.selectWallet("wallet-bbb")
            val useWalletRequest = requireNotNull(server.takeRequest())

            assertEquals("/v1/Waas/UseWallet", useWalletRequest.target)
            assertEquals("""{"walletId":"wallet-bbb"}""", requireNotNull(useWalletRequest.body).utf8())
            assertEquals("wallet-bbb", selected.wallet.id)
            assertEquals("0xbbb0000000000000000000000000000000000000", selected.wallet.address)
            assertEquals("0xbbb0000000000000000000000000000000000000", client.activeWallet?.address)
            assertEquals("wallet-bbb", store.snapshot?.walletId)
            assertEquals("0xbbb0000000000000000000000000000000000000", store.snapshot?.walletAddress)
            assertEquals("2099-01-01T00:00:00Z", store.snapshot?.expiresAt)
            assertEmailSessionAuth(store.snapshot?.auth)
        }

    @Test
    fun pendingWalletSelectionCreatesRequestedWalletTypeWhenNoMatchingWalletExists() =
        runBlocking {
            server.enqueueEmailAuthStart()
            server.enqueueJson(
                completeAuthResponseBody(
                    wallets =
                        listOf(
                            walletFixture(
                                walletId = "wallet-other",
                                address = "0xother",
                                reference = "other",
                                type = WalletType.Solana,
                            ),
                        ),
                ),
            )

            val store = InMemorySessionStore()
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = store,
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000110"),
                )
            client.startEmailAuth("user@example.com")

            val result =
                client.completeEmailAuth(
                    code = "123456",
                    walletSelection = WalletSelectionBehavior.Manual,
                )
            assertTrue(result is CompleteAuthResult.WalletSelection)
            val selection = result as CompleteAuthResult.WalletSelection
            assertTrue(selection.pendingSelection.wallets.isEmpty())

            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-new",
                    address = "0x4e00000000000000000000000000000000000000",
                    reference = "fresh",
                ),
            )

            val selected = selection.pendingSelection.createAndSelectWallet(reference = "fresh")
            requireNotNull(server.takeRequest())
            requireNotNull(server.takeRequest())
            val createWalletRequest = requireNotNull(server.takeRequest())

            assertEquals("/v1/Waas/CreateWallet", createWalletRequest.target)
            assertEquals(
                WaasApi.CreateWallet.encodeRequest(
                    CreateWalletRequest(
                        networkFamily = technology.polygon.omswallet.internal.generated.waas.NetworkFamily.EVM,
                        reference = "fresh",
                    ),
                ),
                requireNotNull(createWalletRequest.body).utf8(),
            )
            assertEquals("wallet-new", selected.wallet.id)
            assertEquals("0x4e00000000000000000000000000000000000000", selected.wallet.address)
            assertEquals("wallet-new", store.snapshot?.walletId)
            assertEquals("0x4e00000000000000000000000000000000000000", store.snapshot?.walletAddress)
        }

    @Test
    fun stalePendingWalletSelectionFromEarlierManualAuthCannotSelectOrCreateForNewManualAuth() =
        runBlocking {
            server.enqueueJson("""{"verifier":"old-verifier","loginHint":"old@example.com","challenge":"old-challenge"}""")
            server.enqueueJson(
                completeAuthResponseBody(
                    email = "old@example.com",
                    wallets = listOf(walletFixture("wallet-old", "0x01d0000000000000000000000000000000000000", "old")),
                ),
            )
            server.enqueueJson("""{"verifier":"new-verifier","loginHint":"new@example.com","challenge":"new-challenge"}""")
            server.enqueueJson(
                completeAuthResponseBody(
                    email = "new@example.com",
                    wallets = listOf(walletFixture("wallet-new", "0x4e00000000000000000000000000000000000000", "new")),
                ),
            )
            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-old",
                    address = "0x01d0000000000000000000000000000000000000",
                    reference = "old",
                ),
            )
            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-stale",
                    address = "0x57a1e00000000000000000000000000000000000",
                    reference = "stale",
                ),
            )

            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = InMemorySessionStore(),
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000110"),
                )
            client.startEmailAuth("old@example.com")
            val oldResult =
                client.completeEmailAuth(
                    code = "111111",
                    walletSelection = WalletSelectionBehavior.Manual,
                )
            val oldPendingSelection = (oldResult as CompleteAuthResult.WalletSelection).pendingSelection
            client.startEmailAuth("new@example.com")
            val newResult =
                client.completeEmailAuth(
                    code = "222222",
                    walletSelection = WalletSelectionBehavior.Manual,
                )
            assertTrue(newResult is CompleteAuthResult.WalletSelection)
            val requestCountBeforeStaleSelection = server.requestCount

            val selectFailure =
                runCatching {
                    oldPendingSelection.selectWallet("wallet-old")
                }.exceptionOrNull()
            val createFailure =
                runCatching {
                    oldPendingSelection.createAndSelectWallet(reference = "stale")
                }.exceptionOrNull()

            assertEquals("Pending wallet selection is no longer active", selectFailure?.message)
            assertEquals("Pending wallet selection is no longer active", createFailure?.message)
            assertEquals(requestCountBeforeStaleSelection, server.requestCount)
            assertNull(client.activeWallet)
            assertTrue(client.hasPendingSignIn)
        }

    @Test
    fun pendingWalletSelectionCannotBeReusedAfterSuccessfulSelection() =
        runBlocking {
            server.enqueueEmailAuthStart()
            server.enqueueJson(
                completeAuthResponseBody(
                    wallets = listOf(walletFixture("wallet-bbb", "0xbbb0000000000000000000000000000000000000", "second")),
                ),
            )
            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-bbb",
                    address = "0xbbb0000000000000000000000000000000000000",
                    reference = "second",
                ),
            )
            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-bbb",
                    address = "0xbbb0000000000000000000000000000000000000",
                    reference = "second",
                ),
            )

            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = InMemorySessionStore(),
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000110"),
                )
            client.startEmailAuth("user@example.com")
            val result =
                client.completeEmailAuth(
                    code = "123456",
                    walletSelection = WalletSelectionBehavior.Manual,
                )
            val pendingSelection = (result as CompleteAuthResult.WalletSelection).pendingSelection

            val selected = pendingSelection.selectWallet("wallet-bbb")
            val requestCountAfterSelection = server.requestCount
            val reuseFailure =
                runCatching {
                    pendingSelection.selectWallet("wallet-bbb")
                }.exceptionOrNull()

            assertEquals("wallet-bbb", selected.wallet.id)
            assertEquals("0xbbb0000000000000000000000000000000000000", client.activeWallet?.address)
            assertEquals("Pending wallet selection is no longer active", reuseFailure?.message)
            assertEquals(requestCountAfterSelection, server.requestCount)
        }

    @Test
    fun stalePendingWalletSelectionCannotCreateAfterNewAutomaticAuthSelectsWallet() =
        runBlocking {
            server.enqueueJson("""{"verifier":"old-verifier","loginHint":"old@example.com","challenge":"old-challenge"}""")
            server.enqueueJson(
                completeAuthResponseBody(
                    email = "old@example.com",
                    wallets = listOf(walletFixture("wallet-old", "0x01d0000000000000000000000000000000000000", "old")),
                ),
            )
            server.enqueueJson("""{"verifier":"new-verifier","loginHint":"new@example.com","challenge":"new-challenge"}""")
            server.enqueueJson(
                completeAuthResponseBody(
                    email = "new@example.com",
                    wallets = listOf(walletFixture("wallet-new", "0x4e00000000000000000000000000000000000000", "new")),
                ),
            )
            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-new",
                    address = "0x4e00000000000000000000000000000000000000",
                    reference = "new",
                ),
            )
            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-stale",
                    address = "0x57a1e00000000000000000000000000000000000",
                    reference = "stale",
                ),
            )

            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = InMemorySessionStore(),
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000110"),
                )
            client.startEmailAuth("old@example.com")
            val oldResult =
                client.completeEmailAuth(
                    code = "111111",
                    walletSelection = WalletSelectionBehavior.Manual,
                )
            val oldPendingSelection = (oldResult as CompleteAuthResult.WalletSelection).pendingSelection
            client.startEmailAuth("new@example.com")
            client.completeEmailAuth(code = "222222")
            val requestCountBeforeStaleSelection = server.requestCount

            val createFailure =
                runCatching {
                    oldPendingSelection.createAndSelectWallet(reference = "stale")
                }.exceptionOrNull()

            assertEquals("0x4e00000000000000000000000000000000000000", client.activeWallet?.address)
            assertEquals("Pending wallet selection is no longer active", createFailure?.message)
            assertEquals(requestCountBeforeStaleSelection, server.requestCount)
        }

    @Test
    fun completeEmailAuthKeepsPendingStateWhenCompleteAuthFailsAndAllowsRetry() =
        runBlocking {
            server.enqueueEmailAuthStart()
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(401)
                    .body("""{"error":"Unauthorized","code":4001,"msg":"invalid code","status":401}""")
                    .build(),
            )
            server.enqueueJson(
                completeAuthResponseBody(
                    identity =
                        identityFixture(
                            type = IdentityType.Email,
                            iss = "issuer-123",
                            sub = "sub-123",
                        ),
                    email = "user@example.com",
                    wallets = listOf(walletFixture("wallet-def", "0xdef0000000000000000000000000000000000000", "picked")),
                ),
            )
            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-def",
                    address = "0xdef0000000000000000000000000000000000000",
                    reference = "picked",
                ),
            )

            val store = InMemorySessionStore()
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = store,
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000110"),
                )
            client.startEmailAuth("user@example.com")

            val firstFailure =
                runCatching {
                    client.completeEmailAuth("000000")
                }.exceptionOrNull()
            val afterFailure = client.snapshotSession()

            requireNotNull(server.takeRequest())
            requireNotNull(server.takeRequest())
            assertNotNull(firstFailure)
            assertTrue(firstFailure is OMSWalletException)
            firstFailure as OMSWalletException
            assertEquals(OMSWalletErrorCode.RequestFailed, firstFailure.code)
            assertEquals(OMSWalletOperation.WalletCompleteEmailAuth, firstFailure.operation)
            assertEquals(401, firstFailure.status)
            assertEquals(false, firstFailure.retryable)
            assertEquals(OMSWalletUpstreamService.Waas, firstFailure.upstreamError?.service)
            assertEquals("Unauthorized", firstFailure.upstreamError?.name)
            assertEquals("4001", firstFailure.upstreamError?.code)
            assertEquals("invalid code", firstFailure.upstreamError?.message)
            assertEquals(401, firstFailure.upstreamError?.status)
            assertTrue(client.hasPendingSignIn)
            assertEquals("challenge", afterFailure?.challenge)
            assertEquals("verifier-123", afterFailure?.verifier)
            assertEquals(
                TEST_CREDENTIAL_ID,
                client.signerAddress,
            )
            assertNull(client.activeWallet)
            assertNull(store.snapshot)
            assertEquals(0, store.saveCalls)

            val wallet = (client.completeEmailAuth("123456") as CompleteAuthResult.WalletSelected).wallet

            requireNotNull(server.takeRequest())
            requireNotNull(server.takeRequest())
            assertEquals("0xdef0000000000000000000000000000000000000", wallet.address)
            assertEquals("0xdef0000000000000000000000000000000000000", client.activeWallet?.address)
            assertFalse(client.hasPendingSignIn)
            assertEquals("wallet-def", store.snapshot?.walletId)
            assertEquals("0xdef0000000000000000000000000000000000000", store.snapshot?.walletAddress)
            assertEquals("2099-01-01T00:00:00Z", store.snapshot?.expiresAt)
            assertEmailSessionAuth(store.snapshot?.auth)
            assertEquals(1, store.saveCalls)
        }

    @Test
    fun completeEmailAuthSelectsFirstMatchingWalletWhenMultipleWalletsExist() =
        runBlocking {
            server.enqueueEmailAuthStart()
            server.enqueueJson(
                completeAuthResponseBody(
                    identity =
                        identityFixture(
                            type = IdentityType.Email,
                            iss = "issuer-123",
                            sub = "sub-123",
                        ),
                    email = "user@example.com",
                    wallets =
                        listOf(
                            walletFixture("wallet-aaa", "0xaaa0000000000000000000000000000000000000", "first"),
                            walletFixture("wallet-bbb", "0xbbb0000000000000000000000000000000000000", "second"),
                        ),
                ),
            )
            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-aaa",
                    address = "0xaaa0000000000000000000000000000000000000",
                    reference = "first",
                ),
            )

            val environment =
                server.environment()
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment = environment,
                    sessionStore = InMemorySessionStore(),
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000111"),
                )
            client.startEmailAuth("user@example.com")
            assertEquals("/v1/Waas/CommitVerifier", requireNotNull(server.takeRequest()).target)

            val result = client.completeEmailAuth("123456")
            val completeAuthRequest = requireNotNull(server.takeRequest())
            val useWalletRequest = requireNotNull(server.takeRequest())

            assertEquals("/v1/Waas/CompleteAuth", completeAuthRequest.target)
            assertEquals("/v1/Waas/UseWallet", useWalletRequest.target)
            assertEquals(
                WaasApi.UseWallet.encodeRequest(
                    UseWalletRequest(
                        walletId = "wallet-aaa",
                    ),
                ),
                requireNotNull(useWalletRequest.body).utf8(),
            )
            assertTrue(result is CompleteAuthResult.WalletSelected)
            val selected = result as CompleteAuthResult.WalletSelected
            assertEquals("wallet-aaa", selected.wallet.id)
            assertEquals("0xaaa0000000000000000000000000000000000000", selected.wallet.address)
            assertFalse(client.hasPendingSignIn)
            assertEquals(
                TEST_CREDENTIAL_ID,
                client.signerAddress,
            )
            assertEquals("0xaaa0000000000000000000000000000000000000", client.activeWallet?.address)
        }

    @Test
    fun completeEmailAuthClearsSessionWhenWalletActivationFails() =
        runBlocking {
            data class FailingStep(
                val wallets: List<Wallet>,
                val failingTarget: String,
                val failureBody: String,
            )
            listOf(
                FailingStep(
                    wallets = listOf(walletFixture("wallet-def", "0xdef0000000000000000000000000000000000000", "picked")),
                    failingTarget = "/v1/Waas/UseWallet",
                    failureBody = """{"error":"InternalError","code":5000,"msg":"use wallet failed","status":500}""",
                ),
                FailingStep(
                    wallets = emptyList(),
                    failingTarget = "/v1/Waas/CreateWallet",
                    failureBody = """{"error":"InternalError","code":5001,"msg":"create wallet failed","status":500}""",
                ),
            ).forEach { step ->
                server.enqueueEmailAuthStart()
                server.enqueueJson(
                    completeAuthResponseBody(
                        identity =
                            identityFixture(
                                type = IdentityType.Email,
                                iss = "issuer-123",
                                sub = "sub-123",
                            ),
                        email = "user@example.com",
                        wallets = step.wallets,
                    ),
                )
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(500)
                        .body(step.failureBody)
                        .build(),
                )

                val store = InMemorySessionStore()
                val client =
                    WalletClient.create(
                        attestationCheck = AcceptingAttestationCheck,
                        publishableKey = "test-publishable-key",
                        projectId = "test-project-id",
                        environment =
                            server.environment(),
                        sessionStore = store,
                        credentialSigner = TrackingCredentialSigner(nonceValue = "1710000114"),
                    )
                client.startEmailAuth("user@example.com")

                val failure =
                    runCatching {
                        client.completeEmailAuth("123456")
                    }.exceptionOrNull()

                requireNotNull(server.takeRequest())
                requireNotNull(server.takeRequest())
                assertEquals(step.failingTarget, requireNotNull(server.takeRequest()).target)
                assertNotNull(failure)
                assertNull(client.snapshotSession())
                assertFalse(client.hasPendingSignIn)
                assertNull(client.signerAddress)
                assertNull(client.activeWallet)
                assertNull(store.snapshot)
            }
        }

    @Test
    fun completeEmailAuthClearsSessionWhenPersistFails() =
        runBlocking {
            server.enqueueEmailAuthStart()
            server.enqueueJson(
                completeAuthResponseBody(
                    identity =
                        identityFixture(
                            type = IdentityType.Email,
                            iss = "issuer-123",
                            sub = "sub-123",
                        ),
                    email = "user@example.com",
                    wallets = listOf(walletFixture("wallet-def", "0xdef0000000000000000000000000000000000000", "picked")),
                ),
            )
            server.enqueueJson(
                walletResponseBody(
                    walletId = "wallet-def",
                    address = "0xdef0000000000000000000000000000000000000",
                    reference = "picked",
                ),
            )

            val store = FailingSaveSessionStore()
            val client =
                WalletClient.create(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        server.environment(),
                    sessionStore = store,
                    credentialSigner = TrackingCredentialSigner(nonceValue = "1710000116"),
                )
            client.startEmailAuth("user@example.com")

            val failure =
                runCatching {
                    client.completeEmailAuth("123456")
                }.exceptionOrNull()

            requireNotNull(server.takeRequest())
            requireNotNull(server.takeRequest())
            requireNotNull(server.takeRequest())
            val storageFailure = failure as OMSWalletException
            assertEquals(OMSWalletErrorCode.StorageError, storageFailure.code)
            assertEquals("Failed to persist wallet session", storageFailure.message)
            assertNull(client.snapshotSession())
            assertFalse(client.hasPendingSignIn)
            assertNull(client.signerAddress)
            assertNull(client.activeWallet)
            assertTrue(store.clearCalls > 0)
        }
}
