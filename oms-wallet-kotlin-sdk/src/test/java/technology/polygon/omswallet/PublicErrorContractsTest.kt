package technology.polygon.omswallet

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import technology.polygon.omswallet.indexer.IndexerClient
import technology.polygon.omswallet.models.AbiArg
import technology.polygon.omswallet.models.OMSWalletIdentity
import technology.polygon.omswallet.models.SendTransactionRequest
import technology.polygon.omswallet.models.WalletImportCipherSuite
import technology.polygon.omswallet.network.OMSWalletHttpClient
import technology.polygon.omswallet.session.OMSWalletSessionSnapshot
import technology.polygon.omswallet.wallet.AcceptingAttestationCheck
import technology.polygon.omswallet.wallet.CompleteAuthResult
import technology.polygon.omswallet.wallet.CredentialSigner
import technology.polygon.omswallet.wallet.CustomOidcProviderConfig
import technology.polygon.omswallet.wallet.EnclaveAttestationCheck
import technology.polygon.omswallet.wallet.IgnoringCredentialRefreshLauncher
import technology.polygon.omswallet.wallet.InMemoryOidcRedirectAuthStore
import technology.polygon.omswallet.wallet.InMemorySessionStore
import technology.polygon.omswallet.wallet.OidcRedirectAuthResult
import technology.polygon.omswallet.wallet.OidcRedirectAuthStore
import technology.polygon.omswallet.wallet.PendingOidcRedirectAuth
import technology.polygon.omswallet.wallet.StartOidcRedirectAuthResult
import technology.polygon.omswallet.wallet.TEST_CREDENTIAL_ID
import technology.polygon.omswallet.wallet.TEST_SESSION_EXPIRES_AT
import technology.polygon.omswallet.wallet.TrackingCredentialSigner
import technology.polygon.omswallet.wallet.WalletClient
import technology.polygon.omswallet.wallet.WalletSelectionBehavior
import technology.polygon.omswallet.wallet.WalletSigningAlgorithm
import technology.polygon.omswallet.wallet.activeSessionSnapshot
import technology.polygon.omswallet.wallet.completeAuthResponseBody
import technology.polygon.omswallet.wallet.enqueueJson
import technology.polygon.omswallet.wallet.environment
import technology.polygon.omswallet.wallet.restorePersistedSession
import technology.polygon.omswallet.wallet.testWallet
import technology.polygon.omswallet.wallet.walletFixture
import java.io.IOException
import java.math.BigInteger
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PublicErrorContractsTest {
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
    fun snapshotsWaasTransportFailuresWithUpstreamDetails() =
        runBlocking {
            val client = createOmsClient(okHttpClient = failingOkHttpClient("request failed"))

            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_REQUEST_FAILED",
                    operation = "wallet.startEmailAuth",
                    message = "WebRPC request failed",
                    retryable = true,
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "WebrpcRequestFailed",
                            code = "-1",
                            message = "WebRPC request failed",
                        ),
                ),
                publicError {
                    client.wallet.startEmailAuth("user@example.com")
                },
            )
        }

    @Test
    fun preservesWalletImportAttestationFailuresAcrossWebRpc() =
        runBlocking {
            server.enqueueJson("{}")
            val client =
                createOmsClientWithSession(
                    walletImportTrustedPcr0s = setOf("a".repeat(96)),
                )

            assertEquals(
                error(
                    name = "OMSWalletAttestationException",
                    code = "OMS_ATTESTATION_VERIFICATION_FAILED",
                    operation = "wallet.getWalletImportRecipientKey",
                    message = "WaaS response is missing its attestation document",
                    retryable = false,
                ),
                publicError {
                    client.wallet.getWalletImportRecipientKey(WalletImportCipherSuite.P256Sha256Aes256Gcm)
                },
            )
        }

    @Test
    fun aServerThatIsDownIsARequestFailureNotAnAttestationFailure() =
        runBlocking {
            val hint =
                "Check the publishable key in the OMS Dashboard. It must have no allowed origins, because this SDK sends no origin."
            // Without a document the body is not WaaS's: its error code is neither mapped nor shown.
            val body = """{"error":"AccountNotFound","code":7301,"msg":"unproven","status":404}"""

            suspend fun failureOf(
                status: Int,
                call: suspend (OMSWallet) -> Any?,
            ): SerializedError {
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(status)
                        .body(body)
                        .build(),
                )
                val client = createOmsClientWithSession(walletImportTrustedPcr0s = setOf("a".repeat(96)))
                return publicError { call(client) }
            }

            fun requestFailure(
                operation: String,
                status: Int,
                retryable: Boolean,
            ) = error(
                name = "OMSWalletRequestException",
                code = "OMS_REQUEST_FAILED",
                operation = operation,
                message =
                    "The request to the wallet service failed (HTTP $status)." +
                        if (status == 401 || status == 403) " $hint" else "",
                status = status,
                retryable = retryable,
            )

            for ((status, retryable) in listOf(401 to false, 403 to false, 429 to true, 502 to true)) {
                assertEquals(
                    requestFailure("wallet.listWallets", status, retryable),
                    failureOf(status) { it.wallet.listWallets() },
                )
            }
            assertEquals(
                requestFailure("wallet.startEmailAuth", 502, retryable = true),
                failureOf(502) { it.wallet.startEmailAuth("user@example.com") },
            )
            assertEquals(
                requestFailure("wallet.createWallet", 401, retryable = false),
                failureOf(401) { it.wallet.createWallet() },
            )

            val lostCreate = failureOf(502) { it.wallet.createWallet() }
            assertEquals("OMS_WALLET_OUTCOME_UNCONFIRMED", lostCreate.code)
            assertEquals(502, lostCreate.status)
            assertEquals(false, lostCreate.retryable)

            // An answer that claims success has to prove it is WaaS's.
            for (call in listOf<suspend (OMSWallet) -> Any?>({ it.wallet.listWallets() }, { it.wallet.createWallet() })) {
                assertEquals("OMS_ATTESTATION_VERIFICATION_FAILED", failureOf(200, call).code)
            }
        }

    @Test
    fun snapshotsWaasDomainErrorsWithUpstreamDetails() =
        runBlocking {
            server.enqueueJson("""{"verifier":"verifier-1","loginHint":"user@example.com","challenge":"challenge-1"}""")
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(400)
                    .body(
                        """
                        {
                          "error": "CommitmentConsumed",
                          "code": 7008,
                          "msg": "The authentication commitment has already been used",
                          "cause": "commitment was completed at 2026-01-01T00:00:00Z",
                          "status": 400
                        }
                        """.trimIndent(),
                    ).build(),
            )

            val client = createOmsClient()
            client.wallet.startEmailAuth("user@example.com")

            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_AUTH_COMMITMENT_CONSUMED",
                    operation = "wallet.completeEmailAuth",
                    message = "The authentication commitment has already been used: commitment was completed at 2026-01-01T00:00:00Z",
                    status = 400,
                    retryable = false,
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "CommitmentConsumed",
                            code = "7008",
                            message = "The authentication commitment has already been used",
                            status = 400,
                            cause = "commitment was completed at 2026-01-01T00:00:00Z",
                        ),
                ),
                publicError {
                    client.wallet.completeEmailAuth("123456")
                },
            )
        }

    @Test
    fun snapshotsWaasHttpResponsesWithUpstreamDetails() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(502)
                    .body("<html>Bad Gateway</html>")
                    .build(),
            )

            val client = createOmsClient()

            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_HTTP_ERROR",
                    operation = "wallet.startEmailAuth",
                    message = "Unreadable response from the wallet service (HTTP 502). If this repeats, check the publishable key.",
                    status = 502,
                    retryable = true,
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "WebrpcBadResponse",
                            code = "-5",
                            message = "bad response",
                            status = 502,
                        ),
                ),
                publicError {
                    client.wallet.startEmailAuth("user@example.com")
                },
            )

            server.enqueue(
                MockResponse
                    .Builder()
                    .code(500)
                    .body("""{"error":"WebrpcServerPanic","code":-6,"msg":"server panic","status":500}""")
                    .build(),
            )

            val serverPanicClient = createOmsClient()

            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_HTTP_ERROR",
                    operation = "wallet.startEmailAuth",
                    message = "server panic",
                    status = 500,
                    retryable = true,
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "WebrpcServerPanic",
                            code = "-6",
                            message = "server panic",
                            status = 500,
                        ),
                ),
                publicError {
                    serverPanicClient.wallet.startEmailAuth("user@example.com")
                },
            )

            // The generated client reports WebrpcRequestFailed with status 400; the SDK drops that status.
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(400)
                    .body("""{"error":"WebrpcRequestFailed","code":-1,"msg":"request failed","status":400}""")
                    .build(),
            )

            val requestFailedClient = createOmsClient()

            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_REQUEST_FAILED",
                    operation = "wallet.startEmailAuth",
                    message = "request failed",
                    retryable = true,
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "WebrpcRequestFailed",
                            code = "-1",
                            message = "request failed",
                        ),
                ),
                publicError {
                    requestFailedClient.wallet.startEmailAuth("user@example.com")
                },
            )
        }

    @Test
    fun waasErrorMessagesCarryTheReasonAndTheUnauthorizedHint() =
        runBlocking {
            val hint =
                "Check the publishable key in the OMS Dashboard. It must have no allowed origins, because this SDK sends no origin."
            val cases =
                listOf(
                    Triple(
                        400,
                        """{"error":"InvalidRequest","code":7200,"msg":"The request was invalid","cause":"invalid to address: 0x12"}""",
                        "The request was invalid: invalid to address: 0x12",
                    ),
                    Triple(401, """{"error":"AccessError","code":7007,"msg":"Access error"}""", "Access error. $hint"),
                    Triple(401, """{"msg":"InvalidCredentials"}""", "InvalidCredentials. $hint"),
                    Triple(401, "<html>denied</html>", "bad response. $hint"),
                    Triple(401, """{"error":"Unauthorized","code":7207,"msg":"Unauthorized"}""", "Unauthorized"),
                    Triple(
                        401,
                        """{"error":"StepUpRequired","code":7209,"msg":"Re-authentication required"}""",
                        "Re-authentication required",
                    ),
                    Triple(
                        503,
                        """{"message":"no healthy upstream"}""",
                        "Unreadable response from the wallet service (HTTP 503). If this repeats, check the publishable key.",
                    ),
                )

            cases.forEach { (status, body, message) ->
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(status)
                        .body(body)
                        .build(),
                )

                assertEquals(body, message, publicError { createOmsClient().wallet.startEmailAuth("user@example.com") }.message)
            }
        }

    @Test
    fun emailCodeRefusalsHaveTheirOwnCodes() =
        runBlocking {
            val cases =
                listOf(
                    Triple(7003, "OMS_CODE_INCORRECT", "The code is incorrect. Check it and try again."),
                    Triple(7004, "OMS_CODE_EXPIRED", "This code can no longer be used. Call startEmailAuth to send a new one."),
                    Triple(7005, "OMS_CODE_EXPIRED", "This code can no longer be used. Call startEmailAuth to send a new one."),
                )

            cases.forEach { (waasCode, code, message) ->
                server.enqueueJson("""{"verifier":"verifier-1","loginHint":"user@example.com","challenge":"challenge-1"}""")
                val refusal =
                    MockResponse
                        .Builder()
                        .code(400)
                        .body("""{"error":"Refused","code":$waasCode,"msg":"refused","status":400}""")
                        .build()
                server.enqueue(refusal)
                server.enqueue(refusal)
                val client = createOmsClient()
                client.wallet.startEmailAuth("user@example.com")

                // The pending sign-in stays, so a second code still reaches the service.
                repeat(2) {
                    val failure = publicError { client.wallet.completeEmailAuth("123456") }

                    assertEquals(code, failure.code)
                    assertEquals(message, failure.message)
                    assertEquals(false, failure.retryable)
                    assertEquals(waasCode.toString(), failure.upstreamError?.code)
                }
            }
        }

    @Test
    fun snapshotsEmailAuthCompletionLocalStateErrors() =
        runBlocking {
            val client = createOmsClient()

            assertEquals(
                error(
                    name = "OMSWalletSessionException",
                    code = "OMS_SESSION_MISSING",
                    operation = "wallet.completeEmailAuth",
                    message = "No email sign-in in progress. Call startEmailAuth first.",
                ),
                publicError {
                    client.wallet.completeEmailAuth("123456")
                },
            )
            assertEquals(
                error(
                    name = "OMSWalletSessionException",
                    code = "OMS_SESSION_MISSING",
                    operation = "wallet.completeEmailLink",
                    message = "No email link in progress. Call startEmailLink first.",
                ),
                publicError {
                    client.wallet.completeEmailLink("123456")
                },
            )
        }

    @Test
    fun snapshotsEmailAuthStartLocalValidationErrors() =
        runBlocking {
            val client = createOmsClient()

            assertEquals(
                error(
                    name = "OMSWalletValidationException",
                    code = "OMS_VALIDATION_ERROR",
                    operation = "wallet.startEmailAuth",
                    message = "sessionLifetimeSeconds must be an integer between 1 and 15552000",
                ),
                publicError {
                    client.wallet.startEmailAuth(
                        email = "user@example.com",
                        sessionLifetimeSeconds = 0L,
                    )
                },
            )
        }

    @Test
    fun snapshotsPendingWalletSelectionLocalStateErrors() =
        runBlocking {
            val errors = mutableListOf<LabeledError>()

            server.enqueueJson("""{"verifier":"verifier-unavailable","loginHint":"user@example.com","challenge":"challenge"}""")
            server.enqueueJson(completeAuthResponseBody(listOf(walletFixture("wallet-1", "0x1111111111111111111111111111111111111111"))))
            val unavailableClient = createOmsClient()
            unavailableClient.wallet.startEmailAuth("user@example.com")
            val unavailableSelection =
                (
                    unavailableClient.wallet.completeEmailAuth(
                        code = "123456",
                        walletSelection = WalletSelectionBehavior.Manual,
                    ) as CompleteAuthResult.WalletSelection
                ).pendingSelection
            errors +=
                labeled(
                    "wallet.pendingWalletSelection.selectWallet.unavailable",
                    publicError {
                        unavailableSelection.selectWallet("wallet-missing")
                    },
                )
            errors +=
                labeled(
                    "wallet.pendingWalletSelection.claimAndSelectWallet.unavailable",
                    publicError {
                        // An owned wallet id is not one of the claimable options.
                        unavailableSelection.claimAndSelectWallet("wallet-1")
                    },
                )

            server.enqueueJson("""{"verifier":"old-verifier","loginHint":"old@example.com","challenge":"old-challenge"}""")
            server.enqueueJson(
                completeAuthResponseBody(
                    wallets = listOf(walletFixture("wallet-old", "0x2222222222222222222222222222222222222222")),
                    claimable = listOf(walletFixture("wallet-old-claimable", "0x2222222222222222222222222222222222222223")),
                ),
            )
            server.enqueueJson("""{"verifier":"new-verifier","loginHint":"new@example.com","challenge":"new-challenge"}""")
            server.enqueueJson(completeAuthResponseBody(listOf(walletFixture("wallet-new", "0x3333333333333333333333333333333333333333"))))
            val staleClient = createOmsClient()
            staleClient.wallet.startEmailAuth("old@example.com")
            val staleSelection =
                (
                    staleClient.wallet.completeEmailAuth(
                        code = "111111",
                        walletSelection = WalletSelectionBehavior.Manual,
                    ) as CompleteAuthResult.WalletSelection
                ).pendingSelection
            staleClient.wallet.startEmailAuth("new@example.com")
            staleClient.wallet.completeEmailAuth(
                code = "222222",
                walletSelection = WalletSelectionBehavior.Manual,
            )
            errors +=
                labeled(
                    "wallet.pendingWalletSelection.selectWallet.stale",
                    publicError {
                        staleSelection.selectWallet("wallet-old")
                    },
                )
            errors +=
                labeled(
                    "wallet.pendingWalletSelection.createAndSelectWallet.stale",
                    publicError {
                        staleSelection.createAndSelectWallet("stale")
                    },
                )
            errors +=
                labeled(
                    "wallet.pendingWalletSelection.claimAndSelectWallet.stale",
                    publicError {
                        staleSelection.claimAndSelectWallet("wallet-old-claimable")
                    },
                )

            server.enqueueJson("""{"verifier":"in-flight-verifier","loginHint":"user@example.com","challenge":"challenge"}""")
            server.enqueueJson(completeAuthResponseBody(emptyList()))
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(
                        """{"wallet":{"id":"wallet-created","type":"ethereum","networkFamily":"evm","keyOrigin":"enclave","address":"0x4444444444444444444444444444444444444444"}}""",
                    ).bodyDelay(300, TimeUnit.MILLISECONDS)
                    .build(),
            )
            val inFlightClient = createOmsClient()
            inFlightClient.wallet.startEmailAuth("user@example.com")
            val inFlightSelection =
                (
                    inFlightClient.wallet.completeEmailAuth(
                        code = "333333",
                        walletSelection = WalletSelectionBehavior.Manual,
                    ) as CompleteAuthResult.WalletSelection
                ).pendingSelection
            val firstSelection =
                async {
                    inFlightSelection.createAndSelectWallet("fresh")
                }
            yield()
            errors +=
                labeled(
                    "wallet.pendingWalletSelection.selectWallet.inFlight",
                    publicError {
                        inFlightSelection.selectWallet("wallet-created")
                    },
                )
            errors +=
                labeled(
                    "wallet.pendingWalletSelection.createAndSelectWallet.inFlight",
                    publicError {
                        inFlightSelection.createAndSelectWallet("duplicate")
                    },
                )
            errors +=
                labeled(
                    "wallet.pendingWalletSelection.claimAndSelectWallet.inFlight",
                    publicError {
                        inFlightSelection.claimAndSelectWallet("wallet-created")
                    },
                )
            firstSelection.await()

            assertEquals(
                listOf(
                    labeled(
                        "wallet.pendingWalletSelection.selectWallet.unavailable",
                        error(
                            name = "OMSWalletSelectionException",
                            code = "OMS_WALLET_SELECTION_UNAVAILABLE",
                            operation = "wallet.pendingWalletSelection.selectWallet",
                            message = "Selected wallet is not one of the available options",
                        ),
                    ),
                    labeled(
                        "wallet.pendingWalletSelection.claimAndSelectWallet.unavailable",
                        error(
                            name = "OMSWalletSelectionException",
                            code = "OMS_WALLET_SELECTION_UNAVAILABLE",
                            operation = "wallet.pendingWalletSelection.claimAndSelectWallet",
                            message = "Selected wallet is not one of the available options",
                        ),
                    ),
                    labeled(
                        "wallet.pendingWalletSelection.selectWallet.stale",
                        error(
                            name = "OMSWalletSelectionException",
                            code = "OMS_WALLET_SELECTION_STALE",
                            operation = "wallet.pendingWalletSelection.selectWallet",
                            message = "Pending wallet selection is no longer active",
                        ),
                    ),
                    labeled(
                        "wallet.pendingWalletSelection.createAndSelectWallet.stale",
                        error(
                            name = "OMSWalletSelectionException",
                            code = "OMS_WALLET_SELECTION_STALE",
                            operation = "wallet.pendingWalletSelection.createAndSelectWallet",
                            message = "Pending wallet selection is no longer active",
                        ),
                    ),
                    labeled(
                        "wallet.pendingWalletSelection.claimAndSelectWallet.stale",
                        error(
                            name = "OMSWalletSelectionException",
                            code = "OMS_WALLET_SELECTION_STALE",
                            operation = "wallet.pendingWalletSelection.claimAndSelectWallet",
                            message = "Pending wallet selection is no longer active",
                        ),
                    ),
                    labeled(
                        "wallet.pendingWalletSelection.selectWallet.inFlight",
                        error(
                            name = "OMSWalletSelectionException",
                            code = "OMS_WALLET_SELECTION_IN_FLIGHT",
                            operation = "wallet.pendingWalletSelection.selectWallet",
                            message = "Pending wallet selection already has an action in flight",
                        ),
                    ),
                    labeled(
                        "wallet.pendingWalletSelection.createAndSelectWallet.inFlight",
                        error(
                            name = "OMSWalletSelectionException",
                            code = "OMS_WALLET_SELECTION_IN_FLIGHT",
                            operation = "wallet.pendingWalletSelection.createAndSelectWallet",
                            message = "Pending wallet selection already has an action in flight",
                        ),
                    ),
                    labeled(
                        "wallet.pendingWalletSelection.claimAndSelectWallet.inFlight",
                        error(
                            name = "OMSWalletSelectionException",
                            code = "OMS_WALLET_SELECTION_IN_FLIGHT",
                            operation = "wallet.pendingWalletSelection.claimAndSelectWallet",
                            message = "Pending wallet selection already has an action in flight",
                        ),
                    ),
                ),
                errors,
            )
        }

    @Test
    fun snapshotsMissingSessionContractsForProtectedWalletMethods() =
        runBlocking {
            val client = createOmsClient()

            assertEquals(
                listOf(
                    missingSession("wallet.listWallets"),
                    missingSession("wallet.useWallet"),
                    missingSession("wallet.claimWallet"),
                    missingSession("wallet.createWallet"),
                    missingSession("wallet.getIdToken"),
                    missingSession("wallet.signMessage"),
                    missingSession("wallet.signTypedData"),
                    missingSession("wallet.sendTransaction"),
                    missingSession("wallet.callContract"),
                    missingSession("wallet.getTransactionStatus"),
                    missingSession("wallet.listAccess"),
                    missingSession("wallet.listAccessPages"),
                    missingSession("wallet.revokeAccess"),
                ),
                publicErrors(
                    "wallet.listWallets" to {
                        client.wallet.listWallets()
                    },
                    "wallet.useWallet" to {
                        client.wallet.useWallet("wallet-1")
                    },
                    "wallet.claimWallet" to {
                        client.wallet.claimWallet("wallet-1")
                    },
                    "wallet.createWallet" to {
                        client.wallet.createWallet()
                    },
                    "wallet.getIdToken" to {
                        client.wallet.getIdToken()
                    },
                    "wallet.signMessage" to {
                        client.wallet.signMessage(Network.POLYGON, "hello")
                    },
                    "wallet.signTypedData" to {
                        client.wallet.signTypedData(
                            network = Network.POLYGON,
                            typedData =
                                buildJsonObject {
                                    put("contents", "hello")
                                },
                        )
                    },
                    "wallet.sendTransaction" to {
                        client.wallet.sendTransaction(
                            network = Network.POLYGON,
                            to = "0x1111111111111111111111111111111111111111",
                            value = BigInteger.ZERO,
                        )
                    },
                    "wallet.callContract" to {
                        client.wallet.callContract(
                            network = Network.POLYGON,
                            contractAddress = "0x2222222222222222222222222222222222222222",
                            method = "transfer",
                            args =
                                listOf(
                                    AbiArg("address", JsonPrimitive("0x3333333333333333333333333333333333333333")),
                                    AbiArg("uint256", JsonPrimitive("1")),
                                ),
                        )
                    },
                    "wallet.getTransactionStatus" to {
                        client.wallet.getTransactionStatus("txn-1")
                    },
                    "wallet.listAccess" to {
                        client.wallet.listAccess()
                    },
                    "wallet.listAccessPages" to {
                        client.wallet.listAccessPages().toList()
                    },
                    "wallet.revokeAccess" to {
                        client.wallet.revokeAccess("credential-1")
                    },
                ),
            )
        }

    @Test
    fun snapshotsOidcLocalErrorContractsWithoutUpstreamDetails() =
        runBlocking {
            val missingStoreClient = createOmsClient(oidcRedirectAuthStore = null)
            val providerErrorClient = createOmsClient()
            val invalidLifetimeClient = createOmsClient()
            val signerMismatchSigner = MutableCredentialSigner()
            val signerMismatchClient = createOmsClient(credentialSigner = signerMismatchSigner)
            val storageFailureClient =
                createOmsClient(
                    oidcRedirectAuthStore =
                        ThrowingOidcRedirectAuthStore(
                            IOException("OIDC redirect state save failed"),
                        ),
                )

            server.enqueueJson("""{"verifier":"verifier-oidc","loginHint":"user@example.com","challenge":"pkce-challenge"}""")
            val providerErrorStart =
                providerErrorClient.wallet.startOidcRedirectAuth(
                    provider = testOidcProvider(),
                )
            val providerFailure =
                publicError {
                    providerErrorClient.wallet.handleOidcRedirectCallback(
                        callbackUrl =
                            "omsclientkotlindemo://auth/callback" +
                                "?error=access_denied&error_description=User%20cancelled&state=${providerErrorStart.state}",
                    )
                }

            server.enqueueJson("""{"verifier":"verifier-oidc","loginHint":"user@example.com","challenge":"pkce-challenge"}""")
            val invalidLifetimeStart =
                invalidLifetimeClient.wallet.startOidcRedirectAuth(
                    provider = testOidcProvider(),
                )
            val invalidLifetimeFailure =
                publicError {
                    invalidLifetimeClient.wallet.handleOidcRedirectCallback(
                        callbackUrl = "omsclientkotlindemo://auth/callback?code=auth-code&state=${invalidLifetimeStart.state}",
                        sessionLifetimeSeconds = 0L,
                    )
                }

            server.enqueueJson("""{"verifier":"verifier-oidc","loginHint":"user@example.com","challenge":"pkce-challenge"}""")
            val signerMismatchStart =
                signerMismatchClient.wallet.startOidcRedirectAuth(
                    provider = testOidcProvider(),
                )
            signerMismatchSigner.credentialIdValue = "0x04" + "99".repeat(64)
            val signerMismatchFailure =
                publicError {
                    signerMismatchClient.wallet.handleOidcRedirectCallback(
                        callbackUrl =
                            "omsclientkotlindemo://auth/callback" +
                                "?code=auth-code&state=${signerMismatchStart.state}",
                    )
                }

            server.enqueueJson("""{"verifier":"verifier-oidc","loginHint":"user@example.com","challenge":"pkce-challenge"}""")
            val storageFailure =
                publicError {
                    storageFailureClient.wallet.startOidcRedirectAuth(
                        provider = testOidcProvider(),
                    )
                }

            assertEquals(
                listOf(
                    labeled(
                        "wallet.startOidcRedirectAuth.missingRedirectStorage",
                        error(
                            name = "OMSWalletValidationException",
                            code = "OMS_VALIDATION_ERROR",
                            operation = "wallet.startOidcRedirectAuth",
                            message = "OIDC redirect auth requires an OIDC redirect auth store",
                        ),
                    ),
                    labeled(
                        "wallet.startOidcRedirectAuth.redirectStorageWriteFailure",
                        error(
                            name = "OMSWalletStorageException",
                            code = "OMS_STORAGE_ERROR",
                            operation = "wallet.startOidcRedirectAuth",
                            message = "OIDC redirect auth state persistence failed",
                        ),
                    ),
                    labeled(
                        "wallet.handleOidcRedirectCallback.providerError",
                        error(
                            name = "OMSWalletRequestException",
                            code = "OMS_SIGN_IN_CANCELLED",
                            operation = "wallet.handleOidcRedirectCallback",
                            message = "The sign-in was cancelled.",
                            retryable = false,
                        ),
                    ),
                    labeled(
                        "wallet.handleOidcRedirectCallback.invalidLifetime",
                        error(
                            name = "OMSWalletValidationException",
                            code = "OMS_VALIDATION_ERROR",
                            operation = "wallet.handleOidcRedirectCallback",
                            message = "sessionLifetimeSeconds must be an integer between 1 and 15552000",
                        ),
                    ),
                    labeled(
                        "wallet.handleOidcRedirectCallback.signerMismatch",
                        error(
                            name = "OMSWalletSessionException",
                            code = "OMS_SESSION_MISSING",
                            operation = "wallet.handleOidcRedirectCallback",
                            message = "OIDC redirect auth signer mismatch",
                        ),
                    ),
                ),
                listOf(
                    labeled(
                        "wallet.startOidcRedirectAuth.missingRedirectStorage",
                        publicError {
                            missingStoreClient.wallet.startOidcRedirectAuth(
                                provider = testOidcProvider(),
                            )
                        },
                    ),
                    labeled("wallet.startOidcRedirectAuth.redirectStorageWriteFailure", storageFailure),
                    labeled("wallet.handleOidcRedirectCallback.providerError", providerFailure),
                    labeled("wallet.handleOidcRedirectCallback.invalidLifetime", invalidLifetimeFailure),
                    labeled("wallet.handleOidcRedirectCallback.signerMismatch", signerMismatchFailure),
                ),
            )
        }

    @Test
    fun snapshotsSdkLocalErrorsWithoutUpstreamDetails() =
        runBlocking {
            val client = createOmsClientWithSession()

            assertEquals(
                error(
                    name = "OMSWalletValidationException",
                    code = "OMS_VALIDATION_ERROR",
                    operation = "wallet.sendTransaction",
                    message = "Transaction value must be non-negative",
                ),
                publicError {
                    client.wallet.sendTransaction(
                        network = Network.POLYGON,
                        to = "0x1111111111111111111111111111111111111111",
                        value = BigInteger.ONE.negate(),
                    )
                },
            )
        }

    @Test
    fun snapshotsSignatureValidationBackendFailuresWithUpstreamDetails() =
        runBlocking {
            val client = createOmsClientWithSession(okHttpClient = failingOkHttpClient("request failed"))

            assertEquals(
                listOf(
                    labeled(
                        "wallet.isValidMessageSignature",
                        error(
                            name = "OMSWalletRequestException",
                            code = "OMS_REQUEST_FAILED",
                            operation = "wallet.isValidMessageSignature",
                            message = "WebRPC request failed",
                            retryable = true,
                            upstreamError =
                                upstream(
                                    service = "Waas",
                                    name = "WebrpcRequestFailed",
                                    code = "-1",
                                    message = "WebRPC request failed",
                                ),
                        ),
                    ),
                    labeled(
                        "wallet.isValidTypedDataSignature",
                        error(
                            name = "OMSWalletRequestException",
                            code = "OMS_REQUEST_FAILED",
                            operation = "wallet.isValidTypedDataSignature",
                            message = "WebRPC request failed",
                            retryable = true,
                            upstreamError =
                                upstream(
                                    service = "Waas",
                                    name = "WebrpcRequestFailed",
                                    code = "-1",
                                    message = "WebRPC request failed",
                                ),
                        ),
                    ),
                    labeled(
                        "wallet.isValidSolanaMessageSignature",
                        error(
                            name = "OMSWalletRequestException",
                            code = "OMS_REQUEST_FAILED",
                            operation = "wallet.isValidSolanaMessageSignature",
                            message = "WebRPC request failed",
                            retryable = true,
                            upstreamError =
                                upstream(
                                    service = "Waas",
                                    name = "WebrpcRequestFailed",
                                    code = "-1",
                                    message = "WebRPC request failed",
                                ),
                        ),
                    ),
                ),
                publicErrors(
                    "wallet.isValidMessageSignature" to {
                        client.wallet.isValidMessageSignature(
                            network = Network.POLYGON,
                            message = "hello",
                            signature = "0xmessage",
                        )
                    },
                    "wallet.isValidTypedDataSignature" to {
                        client.wallet.isValidTypedDataSignature(
                            network = Network.POLYGON,
                            typedData =
                                buildJsonObject {
                                    put("contents", "hello")
                                },
                            signature = "0xtyped",
                        )
                    },
                    "wallet.isValidSolanaMessageSignature" to {
                        client.wallet.isValidSolanaMessageSignature(
                            message = "hello",
                            signature = "solana-signature",
                            walletAddress = "4Nd1mYQbqjVU2aR7cJNPyqW9XjHnBYvWQd7ZxYxvT6uP",
                        )
                    },
                ),
            )
        }

    @Test
    fun snapshotsDirectTransactionStatusBackendErrorsWithUpstreamDetails() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(404)
                    .body("""{"error":"TransactionNotFound","code":7308,"msg":"Transaction not found","status":404}""")
                    .build(),
            )

            val client = createRestoredWalletClient()

            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_REQUEST_FAILED",
                    operation = "wallet.getTransactionStatus",
                    message = "Transaction not found",
                    status = 404,
                    retryable = false,
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "TransactionNotFound",
                            code = "7308",
                            message = "Transaction not found",
                            status = 404,
                        ),
                ),
                publicError {
                    client.getTransactionStatus("txn-missing")
                },
            )
        }

    @Test
    fun snapshotsClaimWalletAccountNotFoundAsRequestErrorWithUpstreamDetails() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(404)
                    .body("""{"error":"AccountNotFound","code":7301,"msg":"Account not found","status":404}""")
                    .build(),
            )

            val client = createRestoredWalletClient()

            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_REQUEST_FAILED",
                    operation = "wallet.claimWallet",
                    message = "Account not found",
                    status = 404,
                    retryable = false,
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "AccountNotFound",
                            code = "7301",
                            message = "Account not found",
                            status = 404,
                        ),
                ),
                publicError {
                    client.claimWallet("wallet-claimed-elsewhere")
                },
            )
        }

    @Test
    fun snapshotsAddressAlreadyImportedBackendErrorAsStableCode() =
        runBlocking {
            // Wallet import responses require enclave attestation, so this uses another signed
            // WaaS call; the WebRPC error mapping does not depend on the operation.
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(409)
                    .body("""{"error":"AddressAlreadyImported","code":7313,"msg":"Address already imported","status":409}""")
                    .build(),
            )

            val client = createRestoredWalletClient()

            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_WALLET_ADDRESS_ALREADY_IMPORTED",
                    operation = "wallet.useWallet",
                    message = "Address already imported",
                    status = 409,
                    retryable = false,
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "AddressAlreadyImported",
                            code = "7313",
                            message = "Address already imported",
                            status = 409,
                        ),
                ),
                publicError {
                    client.useWallet("wallet-imported")
                },
            )
        }

    @Test
    fun addressAlreadyImportedReportsStatus409WhateverStatusWaasAnswersWith() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(400)
                    .body("""{"error":"AddressAlreadyImported","code":7313,"msg":"Address already imported","status":400}""")
                    .build(),
            )
            val client = createRestoredWalletClient()

            val failure = publicError { client.useWallet("wallet-imported") }

            assertEquals("OMS_WALLET_ADDRESS_ALREADY_IMPORTED", failure.code)
            assertEquals(409, failure.status)
            assertEquals(false, failure.retryable)
        }

    @Test
    fun snapshotsTransactionLocalValidationErrorsWithoutUpstreamDetails() =
        runBlocking {
            server.enqueueJson(prepareTransactionResponse(txnId = "txn-no-fee-options", feeOptions = "[]", sponsored = false))

            val client = createRestoredWalletClient()

            assertEquals(
                error(
                    name = "OMSWalletValidationException",
                    code = "OMS_VALIDATION_ERROR",
                    operation = "wallet.sendTransaction",
                    message = "No fee options available for unsponsored transaction",
                ),
                publicError {
                    client.sendTransaction(
                        network = Network.POLYGON,
                        request =
                        transferRequest,
                    )
                },
            )
        }

    @Test
    fun snapshotsTransactionExecuteFailuresAsUnconfirmedWrites() =
        runBlocking {
            server.enqueueJson(prepareTransactionResponse(txnId = "txn-execute", feeOptions = "[]", sponsored = true))
            // The Execute and its three resends with the same txnId.
            repeat(4) {
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(502)
                        .body("<html>Bad Gateway</html>")
                        .build(),
                )
            }

            val client = createRestoredWalletClient()

            assertEquals(
                error(
                    name = "OMSWalletTransactionException",
                    code = "OMS_TRANSACTION_EXECUTION_UNCONFIRMED",
                    operation = "wallet.execute",
                    message = "Transaction execution failed before status could be confirmed",
                    status = 502,
                    retryable = false,
                    txnId = "txn-execute",
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "WebrpcBadResponse",
                            code = "-5",
                            message = "bad response",
                            status = 502,
                        ),
                ),
                publicError {
                    client.sendTransaction(
                        network = Network.POLYGON,
                        request =
                        transferRequest,
                    )
                },
            )
        }

    @Test
    fun snapshotsStaleNonceExecuteAsRequestFailure() =
        runBlocking {
            server.enqueueJson(prepareTransactionResponse(txnId = "txn-stale-nonce", feeOptions = "[]", sponsored = true))
            repeat(3) {
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(412)
                        .body(
                            """{"error":"PreconditionFailed","code":7206,""" +
                                """"msg":"Precondition failed; try again with a higher nonce value","status":412}""",
                        ).build(),
                )
            }

            val client = createRestoredWalletClient()

            // WaaS rejects a stale nonce or a concurrent account change before running Execute, so a
            // still-rejected Execute was never submitted, and trying again may succeed.
            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_REQUEST_FAILED",
                    operation = "wallet.sendTransaction",
                    message = "Precondition failed; try again with a higher nonce value",
                    status = 412,
                    retryable = true,
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "PreconditionFailed",
                            code = "7206",
                            message = "Precondition failed; try again with a higher nonce value",
                            status = 412,
                        ),
                ),
                publicError {
                    client.sendTransaction(
                        network = Network.POLYGON,
                        request =
                        transferRequest,
                    )
                },
            )
            assertEquals(4, server.requestCount)
        }

    @Test
    fun snapshotsExecuteRefusedBeforeSubmissionAsRequestFailure() =
        runBlocking {
            // WaaS raises these before Execute submits anything: it refuses the signature (7201) or the
            // usage (7205) before running the method, and 7207 comes only from checks before submission.
            for ((status, name, code) in listOf(
                Triple(400, "InvalidSignature", 7201),
                Triple(429, "UsageLimitExceeded", 7205),
                Triple(401, "Unauthorized", 7207),
            )) {
                server.enqueueJson(prepareTransactionResponse(txnId = "txn-refused-$code", feeOptions = "[]", sponsored = true))
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(status)
                        .body("""{"error":"$name","code":$code,"msg":"refused","status":$status}""")
                        .build(),
                )
                val client = createRestoredWalletClient()

                assertEquals(
                    error(
                        name = "OMSWalletRequestException",
                        code = "OMS_REQUEST_FAILED",
                        operation = "wallet.sendTransaction",
                        message = "refused",
                        status = status,
                        retryable = false,
                        upstreamError =
                            upstream(
                                service = "Waas",
                                name = name,
                                code = code.toString(),
                                message = "refused",
                                status = status,
                            ),
                    ),
                    publicError {
                        client.sendTransaction(
                            network = Network.POLYGON,
                            request = transferRequest,
                        )
                    },
                )
            }
        }

    @Test
    fun snapshotsSimulationRevertedExecuteAsRequestFailure() =
        runBlocking {
            server.enqueueJson(prepareTransactionResponse(txnId = "txn-reverts", feeOptions = "[]", sponsored = true))
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(400)
                    .body(
                        """{"error":"TransactionSimulationFailed","code":7314,""" +
                            """"msg":"Transaction simulation failed; the call would revert on-chain","status":400}""",
                    ).build(),
            )

            val client = createRestoredWalletClient()

            // WaaS closed the transaction as failed without dispatching it, so this is not an unconfirmed write.
            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_REQUEST_FAILED",
                    operation = "wallet.sendTransaction",
                    message = "Transaction simulation failed; the call would revert on-chain",
                    status = 400,
                    retryable = false,
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "TransactionSimulationFailed",
                            code = "7314",
                            message = "Transaction simulation failed; the call would revert on-chain",
                            status = 400,
                        ),
                ),
                publicError {
                    client.sendTransaction(
                        network = Network.POLYGON,
                        request =
                        transferRequest,
                    )
                },
            )
        }

    @Test
    fun snapshotsServerRejectedSessionCredentialAsSessionExpired() =
        runBlocking {
            val keyExpired = """{"error":"KeyExpired","code":7203,"msg":"key expired","status":400}"""
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(400)
                    .body(keyExpired)
                    .build(),
            )
            server.enqueueJson(prepareTransactionResponse(txnId = "txn-expired", feeOptions = "[]", sponsored = true))
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(400)
                    .body(keyExpired)
                    .build(),
            )

            assertEquals(
                listOf(
                    labeled("wallet.signMessage", sessionExpired("wallet.signMessage")),
                    // Rejected before Execute ran, so this is not an unconfirmed write.
                    labeled("wallet.sendTransaction", sessionExpired("wallet.sendTransaction")),
                ),
                publicErrors(
                    "wallet.signMessage" to {
                        createRestoredWalletClient().signMessage(network = Network.POLYGON, message = "hello")
                    },
                    "wallet.sendTransaction" to {
                        createRestoredWalletClient().sendTransaction(
                            network = Network.POLYGON,
                            request =
                            transferRequest,
                        )
                    },
                ),
            )
        }

    @Test
    fun snapshotsTransactionStatusPollingFailuresWithTxnAndUpstreamDetails() =
        runBlocking {
            server.enqueueJson(prepareTransactionResponse(txnId = "txn-status", feeOptions = "[]", sponsored = true))
            server.enqueueJson("""{"status":"pending"}""")
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(404)
                    .body("""{"error":"TransactionNotFound","code":7308,"msg":"Transaction not found","status":404}""")
                    .build(),
            )

            val client = createRestoredWalletClient()

            assertEquals(
                error(
                    name = "OMSWalletTransactionException",
                    code = "OMS_TRANSACTION_STATUS_LOOKUP_FAILED",
                    operation = "wallet.transactionStatus",
                    message = "Transaction was submitted, but status polling failed",
                    status = 404,
                    retryable = true,
                    txnId = "txn-status",
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "TransactionNotFound",
                            code = "7308",
                            message = "Transaction not found",
                            status = 404,
                        ),
                ),
                publicError {
                    client.sendTransaction(
                        network = Network.POLYGON,
                        request =
                        transferRequest,
                    )
                },
            )
        }

    @Test
    fun snapshotsTransactionStatusPollingTransportFailuresWithTxnAndUpstreamDetails() =
        runBlocking {
            server.enqueueJson(prepareTransactionResponse(txnId = "txn-transport", feeOptions = "[]", sponsored = true))
            server.enqueueJson("""{"status":"pending"}""")

            val client = createRestoredWalletClient(okHttpClient = failingOnRequestOkHttpClient(3, "request failed"))

            assertEquals(
                error(
                    name = "OMSWalletTransactionException",
                    code = "OMS_TRANSACTION_STATUS_LOOKUP_FAILED",
                    operation = "wallet.transactionStatus",
                    message = "Transaction was submitted, but status polling failed",
                    retryable = true,
                    txnId = "txn-transport",
                    upstreamError =
                        upstream(
                            service = "Waas",
                            name = "WebrpcRequestFailed",
                            code = "-1",
                            message = "WebRPC request failed",
                        ),
                ),
                publicError {
                    client.sendTransaction(
                        network = Network.POLYGON,
                        request =
                        transferRequest,
                    )
                },
            )
        }

    @Test
    fun snapshotsAccessBackendErrorsWithUpstreamDetails() =
        runBlocking {
            repeat(3) {
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(401)
                        .body("""{"error":"Unauthorized","code":7207,"msg":"Unauthorized","status":401}""")
                        .build(),
                )
            }

            val client = createRestoredWalletClient()
            val expected =
                listOf(
                    "wallet.listAccess",
                    "wallet.listAccessPages",
                    "wallet.revokeAccess",
                ).map { operation ->
                    labeled(
                        operation,
                        error(
                            name = "OMSWalletRequestException",
                            code = "OMS_REQUEST_FAILED",
                            operation = operation,
                            message = "Unauthorized",
                            status = 401,
                            retryable = false,
                            upstreamError =
                                upstream(
                                    service = "Waas",
                                    name = "Unauthorized",
                                    code = "7207",
                                    message = "Unauthorized",
                                    status = 401,
                                ),
                        ),
                    )
                }

            assertEquals(
                expected,
                publicErrors(
                    "wallet.listAccess" to {
                        client.listAccess()
                    },
                    "wallet.listAccessPages" to {
                        client.listAccessPages().toList()
                    },
                    "wallet.revokeAccess" to {
                        client.revokeAccess("credential-1")
                    },
                ),
            )
        }

    @Test
    fun snapshotsStepUpAndGuardErrorsWithUpstreamDetails() =
        runBlocking {
            val cases =
                listOf(
                    Triple("StepUpRequired", 7209, 401),
                    Triple("GuardRejected", 7315, 403),
                    Triple("GuardUnavailable", 7316, 503),
                )
            cases.forEach { (name, code, status) ->
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(status)
                        .body("""{"error":"$name","code":$code,"msg":"$name","status":$status}""")
                        .build(),
                )
            }

            val client = createRestoredWalletClient()
            val expected =
                listOf(
                    Triple("wallet.unlinkAccount", "OMS_STEP_UP_REQUIRED", false),
                    Triple("wallet.signMessage", "OMS_GUARD_REJECTED", false),
                    Triple("wallet.signMessage", "OMS_GUARD_UNAVAILABLE", true),
                ).zip(cases) { (operation, publicCode, retryable), (name, code, status) ->
                    error(
                        name = "OMSWalletRequestException",
                        code = publicCode,
                        operation = operation,
                        message = name,
                        status = status,
                        retryable = retryable,
                        upstreamError = upstream(service = "Waas", name = name, code = code.toString(), message = name, status = status),
                    )
                }

            assertEquals(
                expected,
                listOf(
                    publicError { client.unlinkAccount(OMSWalletIdentity(type = "email", subject = "other@example.com")) },
                    publicError { client.signMessage(network = Network.AMOY, message = "hello") },
                    publicError { client.signMessage(network = Network.AMOY, message = "hello") },
                ),
            )
        }

    @Test
    fun snapshotsIndexerBackendErrorsWithUpstreamDetails() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(503)
                    .body(
                        """{"error":"Unavailable","code":"INDEXER_UNAVAILABLE","message":"Indexer is unavailable","cause":"upstream node timed out"}""",
                    ).build(),
            )

            val client = createIndexerClient()

            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_HTTP_ERROR",
                    operation = "indexer.getBalances",
                    message = "Indexer is unavailable: upstream node timed out",
                    status = 503,
                    retryable = true,
                    upstreamError =
                        upstream(
                            service = "Indexer",
                            name = "Unavailable",
                            code = "INDEXER_UNAVAILABLE",
                            message = "Indexer is unavailable",
                            status = 503,
                            cause = "upstream node timed out",
                        ),
                ),
                publicError {
                    client.getBalances(
                        networks = listOf(Network.POLYGON),
                        walletAddress = "0x9999999999999999999999999999999999999999",
                        includeMetadata = false,
                    )
                },
            )
        }

    @Test
    fun snapshotsIndexerNonJsonHttpErrorsWithoutRawUpstreamBodies() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(502)
                    .body("<html>Bad Gateway</html>")
                    .build(),
            )

            val client = createIndexerClient()
            val failure =
                publicError {
                    client.getBalances(
                        networks = listOf(Network.POLYGON),
                        walletAddress = "0x9999999999999999999999999999999999999999",
                        includeMetadata = false,
                    )
                }

            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_HTTP_ERROR",
                    operation = "indexer.getBalances",
                    message = "Unreadable response from the wallet service (HTTP 502). If this repeats, check the publishable key.",
                    status = 502,
                    retryable = true,
                    upstreamError =
                        upstream(
                            service = "Indexer",
                            message = "Unreadable response from the wallet service (HTTP 502). If this repeats, check the publishable key.",
                            status = 502,
                        ),
                ),
                failure,
            )
        }

    @Test
    fun snapshotsIndexerTransportFailuresWithUpstreamDetails() =
        runBlocking {
            val client =
                createIndexerClient(
                    transport = OMSWalletHttpClient(failingOkHttpClient("fetch failed")),
                )

            assertEquals(
                error(
                    name = "OMSWalletRequestException",
                    code = "OMS_REQUEST_FAILED",
                    operation = "indexer.getBalances",
                    message = "fetch failed",
                    retryable = true,
                    upstreamError =
                        upstream(
                            service = "Indexer",
                            name = "IOException",
                            message = "fetch failed",
                        ),
                ),
                publicError {
                    client.getBalances(
                        networks = listOf(Network.POLYGON),
                        walletAddress = "0x9999999999999999999999999999999999999999",
                        includeMetadata = false,
                    )
                },
            )
        }

    @Test
    fun snapshotsIndexerMalformedResponseErrorsWithUpstreamDetails() =
        runBlocking {
            server.enqueueJson("not-json")

            val client = createIndexerClient()

            assertEquals(
                error(
                    name = "OMSWalletResponseException",
                    code = "OMS_INVALID_RESPONSE",
                    operation = "indexer.getBalances",
                    message = "Invalid JSON response from indexer.getBalances",
                    status = 200,
                    upstreamError =
                        upstream(
                            service = "Indexer",
                            message = "Invalid JSON response from indexer.getBalances",
                            status = 200,
                        ),
                ),
                publicError {
                    client.getBalances(
                        networks = listOf(Network.POLYGON),
                        walletAddress = "0x9999999999999999999999999999999999999999",
                        includeMetadata = false,
                    )
                },
            )
        }

    @Test
    fun snapshotsExportedErrorHelperAndSubclassFields() {
        val upstreamError =
            OMSWalletUpstreamError(
                service = OMSWalletUpstreamService.Waas,
                name = "WebrpcBadResponse",
                code = "-5",
                message = "bad response",
                status = 502,
            )

        val error =
            OMSWalletRequestException(
                code = OMSWalletErrorCode.HttpError,
                operation = OMSWalletOperation.WalletStartEmailAuth,
                status = 502,
                retryable = true,
                upstreamError = upstreamError,
                message = "bad gateway",
            )

        assertEquals(
            error(
                name = "OMSWalletRequestException",
                code = "OMS_HTTP_ERROR",
                operation = "wallet.startEmailAuth",
                message = "bad gateway",
                status = 502,
                retryable = true,
                upstreamError =
                    upstream(
                        service = "Waas",
                        name = "WebrpcBadResponse",
                        code = "-5",
                        message = "bad response",
                        status = 502,
                    ),
            ),
            error.serializePublicFields(),
        )
    }

    private fun createOmsClient(
        okHttpClient: OkHttpClient = OkHttpClient(),
        oidcRedirectAuthStore: OidcRedirectAuthStore? = InMemoryOidcRedirectAuthStore(),
        credentialSigner: CredentialSigner = TrackingCredentialSigner(),
        walletImportTrustedPcr0s: Set<String>? = null,
    ): OMSWallet =
        OMSWallet.createForTesting(
            OMSWalletParts(
                publishableKey = "test-publishable-key",
                projectId = "test-project-id",
                environment = server.environment(),
                okHttpClient = okHttpClient,
                sessionStore = InMemorySessionStore(),
                oidcRedirectAuthStore = oidcRedirectAuthStore,
                credentialSigner = credentialSigner,
                // Pinned measurements exercise the real verifier; without them the mock server sends no documents.
                attestationCheck = walletImportTrustedPcr0s?.let(::EnclaveAttestationCheck) ?: AcceptingAttestationCheck,
            ),
        )

    private fun createOmsClientWithSession(
        okHttpClient: OkHttpClient = OkHttpClient(),
        walletImportTrustedPcr0s: Set<String>? = null,
    ): OMSWallet =
        createOmsClient(okHttpClient = okHttpClient, walletImportTrustedPcr0s = walletImportTrustedPcr0s).also { client ->
            client.wallet.restoreSession(activeSessionSnapshot())
        }

    private fun createRestoredWalletClient(okHttpClient: OkHttpClient = OkHttpClient()): WalletClient {
        val client =
            WalletClient.create(
                attestationCheck = AcceptingAttestationCheck,
                publishableKey = "test-publishable-key",
                projectId = "test-project-id",
                environment = server.environment(),
                transport = OMSWalletHttpClient(okHttpClient),
                sessionStore =
                    InMemorySessionStore(
                        OMSWalletSessionSnapshot(
                            wallet = testWallet("wallet-main", "0x9999999999999999999999999999999999999999"),
                            expiresAt = TEST_SESSION_EXPIRES_AT,
                            signerAddress = TEST_CREDENTIAL_ID,
                            signerKeyType = WalletSigningAlgorithm.ECDSA_P256_SHA256,
                            auth = OMSWalletEmailSessionAuth(email = "user@example.com"),
                        ),
                    ),
                credentialSigner = TrackingCredentialSigner(),
                transactionStatusDelay = {},
                credentialRefreshLauncher = IgnoringCredentialRefreshLauncher,
            )
        assertTrue(client.restorePersistedSession())
        return client
    }

    private fun createIndexerClient(transport: OMSWalletHttpClient = OMSWalletHttpClient()): IndexerClient =
        IndexerClient.create(
            publishableKey = { "test-publishable-key" },
            environment = server.environment(),
            transport = transport,
        )

    private fun testOidcProvider(): CustomOidcProviderConfig =
        CustomOidcProviderConfig(
            issuer = "https://issuer.example",
            clientId = "client-id",
            authorizationUrl = "https://issuer.example/oauth/authorize",
            providerRedirectUri = "omsclientkotlindemo://auth/callback",
        )

    private fun failingOkHttpClient(message: String): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor(
                Interceptor {
                    throw IOException(message)
                },
            ).build()

    private fun failingOnRequestOkHttpClient(
        requestNumber: Int,
        message: String,
    ): OkHttpClient {
        val requestCount = AtomicInteger()
        return OkHttpClient
            .Builder()
            .addInterceptor(
                Interceptor { chain ->
                    if (requestCount.incrementAndGet() == requestNumber) {
                        throw IOException(message)
                    }
                    chain.proceed(chain.request())
                },
            ).build()
    }

    private fun prepareTransactionResponse(
        txnId: String,
        feeOptions: String,
        sponsored: Boolean,
    ): String =
        """
        {
          "txnId": "$txnId",
          "status": "quoted",
          "feeOptions": $feeOptions,
          "sponsored": $sponsored,
          "expiresAt": "2099-01-01T00:00:00Z"
        }
        """.trimIndent()

    private suspend fun publicErrors(vararg cases: Pair<String, suspend () -> Any?>): List<LabeledError> =
        cases.map { (label, action) ->
            labeled(label, publicError(action))
        }

    private suspend fun publicError(action: suspend () -> Any?): SerializedError {
        try {
            action()
        } catch (throwable: Throwable) {
            return throwable.serializePublicFields()
        }

        error("Expected public API call to fail")
    }

    private val StartOidcRedirectAuthResult.state: String
        get() = requireNotNull(authorizationUrl.toHttpUrl().queryParameter("state"))

    private fun missingSession(
        operation: String,
        message: String = "No active wallet session. Sign in first with startEmailAuth or signInAsGuest.",
    ): LabeledError =
        labeled(
            operation,
            error(
                name = "OMSWalletSessionException",
                code = "OMS_SESSION_MISSING",
                operation = operation,
                message = message,
            ),
        )

    private fun sessionExpired(operation: String): SerializedError =
        error(
            name = "OMSWalletSessionException",
            code = "OMS_SESSION_EXPIRED",
            operation = operation,
            message = "Wallet session expired",
        )

    private fun Throwable.serializePublicFields(): SerializedError {
        val sdkError = this as? OMSWalletException
        return SerializedError(
            name = javaClass.simpleName,
            code = sdkError?.code?.id,
            operation = sdkError?.operation?.id,
            message = message,
            status = sdkError?.status,
            retryable = sdkError?.retryable,
            txnId = sdkError?.txnId,
            upstreamError = sdkError?.upstreamError?.serializePublicFields(),
        )
    }

    private fun OMSWalletUpstreamError.serializePublicFields(): SerializedUpstreamError =
        SerializedUpstreamError(
            service = service.name,
            name = name,
            code = code,
            message = message,
            status = status,
            cause = cause,
        )

    private fun labeled(
        label: String,
        error: SerializedError,
    ): LabeledError = LabeledError(label = label, error = error)

    private fun error(
        name: String,
        code: String?,
        operation: String?,
        message: String?,
        status: Int? = null,
        retryable: Boolean? = null,
        txnId: String? = null,
        upstreamError: SerializedUpstreamError? = null,
    ): SerializedError =
        SerializedError(
            name = name,
            code = code,
            operation = operation,
            message = message,
            status = status,
            retryable = retryable,
            txnId = txnId,
            upstreamError = upstreamError,
        )

    private fun upstream(
        service: String,
        name: String? = null,
        code: String? = null,
        message: String? = null,
        status: Int? = null,
        cause: String? = null,
    ): SerializedUpstreamError =
        SerializedUpstreamError(
            service = service,
            name = name,
            code = code,
            message = message,
            status = status,
            cause = cause,
        )

    private data class LabeledError(
        val label: String,
        val error: SerializedError,
    )

    private class MutableCredentialSigner(
        var credentialIdValue: String = TEST_CREDENTIAL_ID,
    ) : CredentialSigner {
        override val signingAlgorithm: WalletSigningAlgorithm = WalletSigningAlgorithm.ECDSA_P256_SHA256

        override fun credentialId(): String = credentialIdValue

        override fun existingCredentialId(): String? = credentialIdValue.takeIf { hasCredential() }

        override fun nextNonce(): String = "1710000999"

        override fun sign(preimage: String): String = "0x" + "22".repeat(64)

        override fun hasCredential(): Boolean = true

        override fun clear() = Unit
    }

    private val transferRequest = SendTransactionRequest(to = "0x1111111111111111111111111111111111111111", value = BigInteger.ZERO)

    private data class SerializedError(
        val name: String?,
        val code: String?,
        val operation: String?,
        val message: String?,
        val status: Int?,
        val retryable: Boolean?,
        val txnId: String?,
        val upstreamError: SerializedUpstreamError?,
    )

    private data class SerializedUpstreamError(
        val service: String?,
        val name: String?,
        val code: String?,
        val message: String?,
        val status: Int?,
        val cause: String?,
    )

    private class ThrowingOidcRedirectAuthStore(
        private val saveFailure: Throwable,
    ) : OidcRedirectAuthStore {
        override fun load(): PendingOidcRedirectAuth? = null

        override fun save(pending: PendingOidcRedirectAuth): Unit = throw saveFailure

        override fun clear() = Unit
    }
}
