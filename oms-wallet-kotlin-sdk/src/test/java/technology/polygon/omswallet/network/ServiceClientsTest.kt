package technology.polygon.omswallet.network

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import technology.polygon.omswallet.Network
import technology.polygon.omswallet.OMSWallet
import technology.polygon.omswallet.OMSWalletEmailSessionAuth
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletException
import technology.polygon.omswallet.OMSWalletOperation
import technology.polygon.omswallet.OMSWalletUpstreamService
import technology.polygon.omswallet.SolanaNetwork
import technology.polygon.omswallet.TronNetwork
import technology.polygon.omswallet.indexer.IndexerClient
import technology.polygon.omswallet.models.BalancesResult
import technology.polygon.omswallet.models.IndexerNetworkError
import technology.polygon.omswallet.models.SolanaBalance
import technology.polygon.omswallet.models.SolanaNetworkError
import technology.polygon.omswallet.models.SolanaTokenProgram
import technology.polygon.omswallet.models.SolanaVerificationSource
import technology.polygon.omswallet.models.SolanaVerificationStatus
import technology.polygon.omswallet.models.SortBy
import technology.polygon.omswallet.models.SortOrder
import technology.polygon.omswallet.models.TokenBalancesPage
import technology.polygon.omswallet.models.TokenBalancesPageRequest
import technology.polygon.omswallet.models.Transaction
import technology.polygon.omswallet.models.TronBalance
import technology.polygon.omswallet.models.TronTokenStandard
import technology.polygon.omswallet.models.TronVerificationStatus
import technology.polygon.omswallet.session.OMSWalletSessionSnapshot
import technology.polygon.omswallet.wallet.AcceptingAttestationCheck
import technology.polygon.omswallet.wallet.TEST_SESSION_EXPIRES_AT
import technology.polygon.omswallet.wallet.enqueueJson
import technology.polygon.omswallet.wallet.testEnvironment
import technology.polygon.omswallet.wallet.testWallet
import java.util.concurrent.TimeUnit

class ServiceClientsTest {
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
    fun indexerRequestsBoundTheWholeCall() =
        runBlocking {
            server.enqueue(MockResponse.Builder().code(500).build())
            var callTimeoutNanos = -1L
            val okHttpClient =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        callTimeoutNanos = chain.call().timeout().timeoutNanos()
                        chain.proceed(chain.request())
                    }.build()
            val environment = testEnvironment(indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString())
            val client = IndexerClient.create("test-publishable-key", environment, OMSWalletHttpClient(okHttpClient))

            runCatching { client.getTronBalances(walletAddress = "TWallet", networks = listOf(TronNetwork.Nile)) }

            assertEquals(TimeUnit.SECONDS.toNanos(30), callTimeoutNanos)
        }

    @Test
    fun getBalancesRequestsIndexerGatewayAndFlattensGroupedResults() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(
                        """
                        {
                          "page": {"page": 1, "pageSize": 25, "more": false},
                          "nativeBalances": [
                            {
                              "chainId": 137,
                              "results": [
                                {
                                  "accountAddress": "0x5555555555555555555555555555555555555555",
                                  "chainId": 137,
                                  "name": "Polygon",
                                  "symbol": "POL",
                                  "balance": "1000000000000000000",
                                  "balanceUSD": "0.20",
                                  "priceUSD": "0.20"
                                }
                              ]
                            }
                          ],
                          "balances": [
                            {
                              "chainId": 137,
                              "results": [
                                {
                                  "contractType": "ERC20",
                                  "contractAddress": "0xcontract",
                                  "accountAddress": "0x5555555555555555555555555555555555555555",
                                  "tokenID": "0",
                                  "balance": "141799",
                                  "balanceUSD": "0.141799",
                                  "priceUSD": "1",
                                  "blockHash": "0xblock",
                                  "blockNumber": 123,
                                  "chainId": 137,
                                  "contractInfo": {
                                    "chainId": 137,
                                    "address": "0xcontract",
                                    "source": "metadata",
                                    "name": "USDC",
                                    "type": "ERC20",
                                    "symbol": "USDC",
                                    "decimals": 6,
                                    "deployed": true,
                                    "bytecodeHash": "0xbytecode",
                                    "extensions": {},
                                    "updatedAt": "2026-01-01T00:00:00Z",
                                    "status": "available"
                                  }
                                }
                              ]
                            }
                          ]
                        }
                        """.trimIndent(),
                    ).build(),
            )

            val environment =
                OMSWalletEnvironment(
                    walletApiUrl = server.url("/v1/Waas/").toString(),
                    indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                )
            val client = IndexerClient.create("test-publishable-key", environment, OMSWalletHttpClient())

            val response =
                client.getBalances(
                    networks = listOf(Network.POLYGON),
                    contractAddresses = listOf("0xcontract"),
                    walletAddress = "0x5555555555555555555555555555555555555555",
                    includeMetadata = true,
                    page = TokenBalancesPageRequest(page = 1, pageSize = 25),
                )
            val request = requireNotNull(server.takeRequest())

            assertEquals("/v1/IndexerGateway/GetTokenBalancesDetails", request.target)
            assertEquals("test-publishable-key", request.headers["Api-Key"])
            assertEquals("application/json", request.headers["Accept"])
            assertEquals(null, request.headers["Origin"])
            assertEquals(
                "webrpc@v0.31.2;gen-typescript@v0.23.1;sequence-indexer@v0.4.0",
                request.headers["Webrpc"],
            )
            assertEquals(null, request.headers["X-Access-Key"])
            assertEquals(
                "{\"chainIds\":[137],\"filter\":{\"accountAddresses\":[\"0x5555555555555555555555555555555555555555\"],\"contractWhitelist\":[\"0xcontract\"],\"omitNativeBalances\":false},\"omitMetadata\":false,\"page\":{\"page\":1,\"pageSize\":25}}",
                requireNotNull(request.body).utf8(),
            )
            assertEquals(1, response.page?.page)
            assertEquals(25, response.page?.pageSize)
            assertEquals(false, response.page?.more)
            assertEquals(1, response.nativeBalances.size)
            val nativeBalance = response.nativeBalances.single()
            assertEquals("NATIVE", nativeBalance.contractType)
            assertEquals("Polygon", nativeBalance.name)
            assertEquals("POL", nativeBalance.symbol)
            assertEquals("1000000000000000000", nativeBalance.balance)
            assertEquals("0.20", nativeBalance.balanceUSD)
            assertEquals(1, response.balances.size)
            val balance = response.balances.single()
            assertEquals("0", balance.tokenId)
            assertEquals("141799", balance.balance)
            assertEquals("USDC", balance.contractInfo?.symbol)
            assertEquals(6, balance.contractInfo?.decimals)
        }

    @Test
    fun getSolanaBalancesUsesSolanaGatewayAndDecodesAssets() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(
                        """{"balances":[{"network":"solana:mainnet","accountAddress":"solana-wallet","assetType":"native","name":"Solana","symbol":"SOL","decimals":9,"balance":"1","formattedBalance":"0.000000001","verificationStatus":"unknown","verificationSource":"none"},{"network":"solana:mainnet","accountAddress":"solana-wallet","assetType":"fungible-token","tokenProgram":"spl-token","mintAddress":"usdc-mint","name":"USD Coin","symbol":"USDC","decimals":6,"balance":"10","formattedBalance":"0.00001","verificationStatus":"verified","verificationSource":"jupiter"}],"errors":[{"network":"solana:devnet","reason":"RPC unavailable"}]}""",
                    ).build(),
            )
            val environment =
                OMSWalletEnvironment(
                    walletApiUrl = server.url("/v1/Waas/").toString(),
                    indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                    solanaIndexerGatewayUrl = server.url("/v1/SolanaIndexerGateway/").toString(),
                )
            val client = IndexerClient.create("test-publishable-key", environment, OMSWalletHttpClient())

            val result =
                client.getSolanaBalances(
                    walletAddress = "solana-wallet",
                    includeMetadata = false,
                    omitNativeBalances = false,
                    mintAddresses = listOf("usdc-mint"),
                    excludedMintAddresses = listOf("spam-mint"),
                )
            val request = requireNotNull(server.takeRequest())

            assertEquals("/v1/SolanaIndexerGateway/GetTokenBalancesDetails", request.target)
            assertEquals(
                "webrpc@v0.31.2;gen-kotlin@v0.3.2;solana-indexer-gateway@v1",
                request.headers["Webrpc"],
            )
            assertEquals("test-publishable-key", request.headers["Api-Key"])
            assertEquals(
                "{\"networks\":[\"solana:mainnet\",\"solana:devnet\"],\"filter\":{\"accountAddresses\":[\"solana-wallet\"]," +
                    "\"omitNativeBalances\":false,\"contractWhitelist\":[\"usdc-mint\"]," +
                    "\"contractBlacklist\":[\"spam-mint\"]},\"omitMetadata\":true}",
                requireNotNull(request.body).utf8(),
            )
            assertEquals(200, result.status)
            assertEquals(
                listOf(
                    SolanaBalance.Native(
                        network = SolanaNetwork.Mainnet,
                        accountAddress = "solana-wallet",
                        name = "Solana",
                        symbol = "SOL",
                        decimals = 9,
                        balance = "1",
                        formattedBalance = "0.000000001",
                        imageUrl = null,
                        metadataUri = null,
                        verificationStatus = SolanaVerificationStatus.Unknown,
                        verificationSource = SolanaVerificationSource.None,
                        priceUSD = null,
                        balanceUSD = null,
                    ),
                    SolanaBalance.FungibleToken(
                        network = SolanaNetwork.Mainnet,
                        accountAddress = "solana-wallet",
                        tokenProgram = SolanaTokenProgram.SplToken,
                        mintAddress = "usdc-mint",
                        name = "USD Coin",
                        symbol = "USDC",
                        decimals = 6,
                        balance = "10",
                        formattedBalance = "0.00001",
                        imageUrl = null,
                        metadataUri = null,
                        verificationStatus = SolanaVerificationStatus.Verified,
                        verificationSource = SolanaVerificationSource.Jupiter,
                        priceUSD = null,
                        balanceUSD = null,
                    ),
                ),
                result.balances,
            )
            assertEquals(listOf(SolanaNetworkError(SolanaNetwork.Devnet, "RPC unavailable")), result.errors)
        }

    @Test
    fun getTronBalancesUsesTronGatewayAndDecodesAssets() =
        runBlocking {
            // Mirrors the live dev gateway response, including the extra coverage fields.
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(
                        """
                        {
                          "balances": [
                            {"network":"tron:nile","accountAddress":"$TRON_WALLET","assetType":"fungible-token","contractAddress":"$TRON_NILE_USDT","tokenStandard":"trc20","name":"Tether USD","symbol":"USDT","decimals":6,"balance":"999000000","formattedBalance":"999","imageUrl":null,"metadataUri":"","verificationStatus":"unknown","verificationSource":"none","priceUSD":null,"balanceUSD":null},
                            {"network":"tron:nile","accountAddress":"$TRON_WALLET","assetType":"native","contractAddress":null,"tokenStandard":null,"name":"Tron","symbol":"TRX","decimals":6,"balance":"983121000","formattedBalance":"983.121","imageUrl":"https://example.com/trx.png","verificationStatus":"verified","verificationSource":"tronscan","priceUSD":"0.25","balanceUSD":"245.78"}
                          ],
                          "errors": [{"network":"tron:mainnet","reason":"gateway unavailable"}],
                          "coverage": {"network":"tron:nile","tokenSymbols":["USDT"],"nativeIncluded":true},
                          "coverages": [{"network":"tron:nile","tokenSymbols":["USDT"],"nativeIncluded":true}]
                        }
                        """.trimIndent(),
                    ).build(),
            )
            val client = IndexerClient.create("test-publishable-key", tronEnvironment(), OMSWalletHttpClient())

            val result =
                client.getTronBalances(
                    walletAddress = TRON_WALLET,
                    networks = listOf(TronNetwork.Nile),
                    includeMetadata = false,
                    omitNativeBalances = false,
                    contractAddresses = listOf(TRON_NILE_USDT),
                    excludedContractAddresses = listOf("TSpamToken"),
                )
            val request = requireNotNull(server.takeRequest())

            assertEquals("/v1/TronIndexerGateway/GetTokenBalancesDetails", request.target)
            assertEquals("test-publishable-key", request.headers["Api-Key"])
            assertEquals("webrpc@v0.31.2;gen-kotlin@v0.3.2;tron-indexer-gateway@v1", request.headers["Webrpc"])
            assertEquals(
                "{\"networks\":[\"tron:nile\"],\"filter\":{\"accountAddresses\":[\"$TRON_WALLET\"]," +
                    "\"omitNativeBalances\":false,\"contractWhitelist\":[\"$TRON_NILE_USDT\"]," +
                    "\"contractBlacklist\":[\"TSpamToken\"]},\"omitMetadata\":true}",
                requireNotNull(request.body).utf8(),
            )
            assertEquals(200, result.status)
            assertEquals(
                TronBalance.FungibleToken(
                    network = TronNetwork.Nile,
                    accountAddress = TRON_WALLET,
                    tokenStandard = TronTokenStandard.Trc20,
                    contractAddress = TRON_NILE_USDT,
                    name = "Tether USD",
                    symbol = "USDT",
                    decimals = 6,
                    balance = "999000000",
                    formattedBalance = "999",
                    imageUrl = null,
                    metadataUri = null,
                    verificationStatus = TronVerificationStatus.Unknown,
                    verificationSource = "none",
                    priceUSD = null,
                    balanceUSD = null,
                ),
                result.balances[0],
            )
            assertEquals(
                TronBalance.Native(
                    network = TronNetwork.Nile,
                    accountAddress = TRON_WALLET,
                    name = "Tron",
                    symbol = "TRX",
                    decimals = 6,
                    balance = "983121000",
                    formattedBalance = "983.121",
                    imageUrl = "https://example.com/trx.png",
                    metadataUri = null,
                    verificationStatus = TronVerificationStatus.Verified,
                    verificationSource = "tronscan",
                    priceUSD = "0.25",
                    balanceUSD = "245.78",
                ),
                result.balances[1],
            )
            assertEquals(TronNetwork.Mainnet, result.errors.single().network)
            assertEquals("gateway unavailable", result.errors.single().reason)
        }

    @Test
    fun getTronBalancesDefaultsToMainnetAndNile() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body("""{"balances":[],"errors":[]}""")
                    .build(),
            )
            val client = IndexerClient.create("test-publishable-key", tronEnvironment(), OMSWalletHttpClient())

            val result = client.getTronBalances(walletAddress = TRON_WALLET)
            val request = requireNotNull(server.takeRequest())

            assertEquals(
                "{\"networks\":[\"tron:mainnet\",\"tron:nile\"],\"filter\":{\"accountAddresses\":[\"$TRON_WALLET\"]}," +
                    "\"omitMetadata\":false}",
                requireNotNull(request.body).utf8(),
            )
            assertTrue(result.balances.isEmpty())
            assertTrue(result.errors.isEmpty())
        }

    @Test
    fun getTronBalancesRejectsUnsupportedNetworks() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(
                        """{"balances":[{"network":"tron:shasta","accountAddress":"$TRON_WALLET","assetType":"native","name":"Tron","symbol":"TRX","decimals":6,"balance":"1","formattedBalance":"0.000001","verificationStatus":"unknown","verificationSource":"none"}],"errors":[]}""",
                    ).build(),
            )
            val client = IndexerClient.create("test-publishable-key", tronEnvironment(), OMSWalletHttpClient())

            val error = runCatching { client.getTronBalances(walletAddress = TRON_WALLET) }.exceptionOrNull()

            assertTrue(error is OMSWalletException)
            error as OMSWalletException
            assertEquals(OMSWalletErrorCode.InvalidResponse, error.code)
            assertEquals(OMSWalletOperation.IndexerGetTronBalances, error.operation)
        }

    @Test
    fun getTronBalancesSurfacesGatewayErrorsWithUpstreamDetails() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(503)
                    .body("""{"error":"Unavailable","code":1000,"msg":"tron gateway down"}""")
                    .build(),
            )
            val client = IndexerClient.create("test-publishable-key", tronEnvironment(), OMSWalletHttpClient())

            val error = runCatching { client.getTronBalances(walletAddress = TRON_WALLET) }.exceptionOrNull()

            assertTrue(error is OMSWalletException)
            error as OMSWalletException
            assertEquals(OMSWalletErrorCode.HttpError, error.code)
            assertEquals(OMSWalletOperation.IndexerGetTronBalances, error.operation)
            assertEquals(503, error.status)
            assertEquals(true, error.retryable)
            assertEquals(OMSWalletUpstreamService.Indexer, error.upstreamError?.service)
            assertEquals("indexer", error.upstreamError?.service?.wireValue)
            assertEquals("tron gateway down", error.upstreamError?.message)
        }

    private fun tronEnvironment(): OMSWalletEnvironment =
        OMSWalletEnvironment(
            walletApiUrl = server.url("/v1/Waas/").toString(),
            indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
            tronIndexerGatewayUrl = server.url("/v1/TronIndexerGateway/").toString(),
        )

    @Test
    fun balancesAndHistoryRejectAMalformedEvmAddressBeforeAnyRequest() =
        runBlocking {
            val environment =
                OMSWalletEnvironment(
                    walletApiUrl = server.url("/v1/Waas/").toString(),
                    indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                )
            val client = IndexerClient.create("test-publishable-key", environment, OMSWalletHttpClient())

            listOf("", "0x12", "vitalik.eth", "0X" + "1".repeat(40), " 0x" + "1".repeat(40)).forEach { address ->
                listOf<suspend () -> Any>(
                    { client.getBalances(walletAddress = address) },
                    { client.getTransactionHistory(walletAddress = address) },
                ).forEach { read ->
                    val failure = runCatching { read() }.exceptionOrNull() as OMSWalletException

                    assertEquals(OMSWalletErrorCode.ValidationError, failure.code)
                    assertEquals("walletAddress is not a valid EVM address: $address", failure.message)
                }
            }
            assertEquals(0, server.requestCount)
        }

    @Test
    fun balancesAndHistoryReportNetworksThatFailedToAnswer() =
        runBlocking {
            server.enqueueJson(
                """
                {
                  "page": {"page": 0, "pageSize": 40, "more": false},
                  "nativeBalances": [
                    {"chainId": 137, "results": [
                      {"accountAddress": "0x5555555555555555555555555555555555555555", "chainId": 137, "name": "Polygon", "symbol": "POL", "balance": "5"},
                      {"chainId": 137, "errorReason": "native unavailable"}
                    ]},
                    {"chainId": 8453, "errorReason": "network unavailable", "results": null}
                  ],
                  "balances": [
                    {"chainId": 8453, "errorReason": "network unavailable"},
                    {"chainId": 42161, "errorReason": "partial", "results": [
                      {"contractType": "ERC20", "contractAddress": "0xtoken", "accountAddress": "0x5555555555555555555555555555555555555555",
                       "tokenID": "0", "balance": "7", "blockHash": "0xblock", "blockNumber": 1, "chainId": 42161}
                    ]},
                    {"chainId": 10, "errorReason": "", "results": []}
                  ]
                }
                """.trimIndent(),
            )
            server.enqueueJson(
                """
                {
                  "page": {"page": 0, "pageSize": 40, "more": false},
                  "transactions": [{"chainId": 8453, "errorReason": "network unavailable", "results": []}]
                }
                """.trimIndent(),
            )
            val environment = testEnvironment(indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString())
            val client = IndexerClient.create("test-publishable-key", environment, OMSWalletHttpClient())

            val balances = client.getBalances(walletAddress = "0x5555555555555555555555555555555555555555")
            val history = client.getTransactionHistory(walletAddress = "0x5555555555555555555555555555555555555555")

            assertEquals(listOf("5"), balances.nativeBalances.map { it.balance })
            assertEquals(listOf("7"), balances.balances.map { it.balance })
            assertEquals(
                listOf(
                    IndexerNetworkError(137, "native unavailable"),
                    IndexerNetworkError(8453, "network unavailable"),
                    IndexerNetworkError(42161, "partial"),
                ),
                balances.errors,
            )
            assertEquals(emptyList<Transaction>(), history.transactions)
            assertEquals(listOf(IndexerNetworkError(8453, "network unavailable")), history.errors)
        }

    @Test
    fun getBalancesDefaultsToMainnetsWhenNetworksAreOmitted() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body("""{"page":{"page":0,"pageSize":40,"more":false},"nativeBalances":[],"balances":[]}""")
                    .build(),
            )

            val environment =
                OMSWalletEnvironment(
                    walletApiUrl = server.url("/v1/Waas/").toString(),
                    indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                )
            val client = IndexerClient.create("test-publishable-key", environment, OMSWalletHttpClient())

            val response =
                client.getBalances(
                    walletAddress = "0x5555555555555555555555555555555555555555",
                )
            val request = requireNotNull(server.takeRequest())

            assertEquals(
                "{\"networkType\":\"MAINNETS\",\"filter\":{\"accountAddresses\":[\"0x5555555555555555555555555555555555555555\"],\"omitNativeBalances\":false},\"omitMetadata\":false,\"page\":{\"page\":0,\"pageSize\":40}}",
                requireNotNull(request.body).utf8(),
            )
            assertTrue(response.nativeBalances.isEmpty())
            assertTrue(response.balances.isEmpty())
        }

    @Test
    fun getBalancesSendsCursorPagingAndDecodesReturnedCursor() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(
                        """{"page":{"page":0,"column":"balance","before":null,"after":{"id":42},"sort":[{"column":"balance","order":"DESC"}],"pageSize":10,"more":true},"nativeBalances":[],"balances":[]}""",
                    ).build(),
            )
            val environment =
                OMSWalletEnvironment(
                    walletApiUrl = server.url("/v1/Waas/").toString(),
                    indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                )
            val client = IndexerClient.create("test-publishable-key", environment, OMSWalletHttpClient())

            val response: BalancesResult =
                client.getBalances(
                    walletAddress = "0x5555555555555555555555555555555555555555",
                    page =
                        TokenBalancesPageRequest(
                            pageSize = 10,
                            column = "balance",
                            after = JsonPrimitive("cursor-1"),
                            sort = listOf(SortBy(column = "balance", order = SortOrder.DESC)),
                        ),
                )
            val request = requireNotNull(server.takeRequest())

            assertEquals(
                "{\"networkType\":\"MAINNETS\",\"filter\":{\"accountAddresses\":[\"0x5555555555555555555555555555555555555555\"],\"omitNativeBalances\":false},\"omitMetadata\":false,\"page\":{\"page\":0,\"pageSize\":10,\"column\":\"balance\",\"after\":\"cursor-1\",\"sort\":[{\"column\":\"balance\",\"order\":\"DESC\"}]}}",
                requireNotNull(request.body).utf8(),
            )
            assertEquals(
                TokenBalancesPage(
                    page = 0,
                    pageSize = 10,
                    more = true,
                    column = "balance",
                    before = null,
                    after = buildJsonObject { put("id", 42) },
                    sort = listOf(SortBy(column = "balance", order = SortOrder.DESC)),
                ),
                response.page,
            )
        }

    @Test
    fun getBalancesRejectsUnknownSortOrder() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(
                        """{"page":{"page":0,"sort":[{"column":"balance","order":"SIDEWAYS"}],"pageSize":10,"more":false},"nativeBalances":[],"balances":[]}""",
                    ).build(),
            )
            val environment =
                OMSWalletEnvironment(
                    walletApiUrl = server.url("/v1/Waas/").toString(),
                    indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                )
            val client = IndexerClient.create("test-publishable-key", environment, OMSWalletHttpClient())

            val error =
                runCatching {
                    client.getBalances(walletAddress = "0x5555555555555555555555555555555555555555")
                }.exceptionOrNull() as? OMSWalletException

            requireNotNull(error)
            assertEquals(OMSWalletErrorCode.InvalidResponse, error.code)
            assertEquals(OMSWalletOperation.IndexerGetBalances, error.operation)
        }

    @Test
    fun getBalancesRejectsMissingRequiredContractBalanceFields() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(
                        """{"page":{"page":0,"pageSize":40,"more":false},"nativeBalances":[],"balances":[{"chainId":137,"results":[{"contractType":"ERC20","contractAddress":"0xtoken","accountAddress":"0x5555555555555555555555555555555555555555","tokenID":"0","balance":"1","blockNumber":1,"chainId":137}]}]}""",
                    ).build(),
            )
            val client =
                IndexerClient.create(
                    "test-publishable-key",
                    OMSWalletEnvironment(
                        walletApiUrl = server.url("/v1/Waas/").toString(),
                        indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                    ),
                    OMSWalletHttpClient(),
                )

            val error =
                runCatching { client.getBalances(walletAddress = "0x5555555555555555555555555555555555555555") }
                    .exceptionOrNull()

            assertTrue(error is OMSWalletException)
            assertEquals(OMSWalletErrorCode.InvalidResponse, (error as OMSWalletException).code)
            assertEquals(OMSWalletOperation.IndexerGetBalances, error.operation)
        }

    @Test
    fun getBalancesRejectsWrongJsonTypeForRequiredString() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(
                        """{"page":{"page":0,"pageSize":40,"more":false},"nativeBalances":[],"balances":[{"chainId":137,"results":[{"contractType":"ERC20","contractAddress":"0xtoken","accountAddress":123,"tokenID":"0","balance":"1","blockHash":"0xblock","blockNumber":1,"chainId":137}]}]}""",
                    ).build(),
            )
            val client =
                IndexerClient.create(
                    "test-publishable-key",
                    OMSWalletEnvironment(
                        walletApiUrl = server.url("/v1/Waas/").toString(),
                        indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                    ),
                    OMSWalletHttpClient(),
                )

            val error = runCatching { client.getBalances(walletAddress = "0x5555555555555555555555555555555555555555") }.exceptionOrNull()

            assertTrue(error is OMSWalletException)
            assertEquals(OMSWalletErrorCode.InvalidResponse, (error as OMSWalletException).code)
            assertEquals(OMSWalletOperation.IndexerGetBalances, error.operation)
        }

    @Test
    fun getTransactionHistoryRejectsMissingTransfers() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(
                        """{"transactions":[{"chainId":137,"results":[{"txnHash":"0xtxn","blockNumber":1,"blockHash":"0xblock","chainId":137,"timestamp":"2026-01-01T00:00:00Z"}]}]}""",
                    ).build(),
            )
            val client =
                IndexerClient.create(
                    "test-publishable-key",
                    OMSWalletEnvironment(
                        walletApiUrl = server.url("/v1/Waas/").toString(),
                        indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                    ),
                    OMSWalletHttpClient(),
                )

            val error =
                runCatching {
                    client.getTransactionHistory(
                        walletAddress = "0x5555555555555555555555555555555555555555",
                    )
                }.exceptionOrNull()

            assertTrue(error is OMSWalletException)
            assertEquals(OMSWalletErrorCode.InvalidResponse, (error as OMSWalletException).code)
            assertEquals(OMSWalletOperation.IndexerGetTransactionHistory, error.operation)
        }

    @Test
    fun getTransactionHistoryRejectsWrongTopLevelContainerType() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body("""{"transactions":{}}""")
                    .build(),
            )
            val client =
                IndexerClient.create(
                    "test-publishable-key",
                    OMSWalletEnvironment(
                        walletApiUrl = server.url("/v1/Waas/").toString(),
                        indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                    ),
                    OMSWalletHttpClient(),
                )

            val error =
                runCatching {
                    client.getTransactionHistory(
                        walletAddress = "0x5555555555555555555555555555555555555555",
                    )
                }.exceptionOrNull()

            assertTrue(error is OMSWalletException)
            assertEquals(OMSWalletErrorCode.InvalidResponse, (error as OMSWalletException).code)
            assertEquals(OMSWalletOperation.IndexerGetTransactionHistory, error.operation)
        }

    @Test
    fun getTransactionHistoryRejectsWrongOptionalArrayType() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(
                        """{"transactions":[{"chainId":137,"results":[{"txnHash":"0xtxn","blockNumber":1,"blockHash":"0xblock","chainId":137,"timestamp":"2026-01-01T00:00:00Z","transfers":[{"transferType":"SEND","contractAddress":"0xtoken","contractType":"ERC20","from":"0x5555555555555555555555555555555555555555","to":"0xrecipient","amounts":["1"],"pricesUSD":{},"logIndex":0}]}]}]}""",
                    ).build(),
            )
            val client =
                IndexerClient.create(
                    "test-publishable-key",
                    OMSWalletEnvironment(
                        walletApiUrl = server.url("/v1/Waas/").toString(),
                        indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                    ),
                    OMSWalletHttpClient(),
                )

            val error =
                runCatching {
                    client.getTransactionHistory(
                        walletAddress = "0x5555555555555555555555555555555555555555",
                    )
                }.exceptionOrNull()

            assertTrue(error is OMSWalletException)
            assertEquals(OMSWalletErrorCode.InvalidResponse, (error as OMSWalletException).code)
            assertEquals(OMSWalletOperation.IndexerGetTransactionHistory, error.operation)
        }

    @Test
    fun getTransactionHistoryRequestsIndexerGatewayAndMapsWireFields() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(
                        """
                        {
                          "page": {"page": 0, "pageSize": 1, "more": true},
                          "transactions": [
                            {
                              "chainId": 1,
                              "results": [
                                {
                                  "txnHash": "0xabc0000000000000000000000000000000000000",
                                  "blockNumber": 123,
                                  "blockHash": "0xdef0000000000000000000000000000000000000",
                                  "chainId": 1,
                                  "metaTxnID": "meta-1",
                                  "transfers": [
                                    {
                                      "transferType": "RECEIVE",
                                      "contractAddress": "0x0000000000000000000000000000000000000000",
                                      "contractType": "NATIVE",
                                      "from": "0xfrom",
                                      "to": "0x5555555555555555555555555555555555555555",
                                      "tokenIds": ["0"],
                                      "amounts": ["1"],
                                      "logIndex": 0
                                    }
                                  ],
                                  "timestamp": "2026-06-17T00:00:00Z"
                                }
                              ]
                            }
                          ]
                        }
                        """.trimIndent(),
                    ).build(),
            )

            val environment =
                OMSWalletEnvironment(
                    walletApiUrl = server.url("/v1/Waas/").toString(),
                    indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                )
            val client = IndexerClient.create("test-publishable-key", environment, OMSWalletHttpClient())

            val response =
                client.getTransactionHistory(
                    networks = listOf(Network.MAINNET),
                    walletAddress = "0x5555555555555555555555555555555555555555",
                    includeMetadata = true,
                    page = TokenBalancesPageRequest(page = 0, pageSize = 1),
                )
            val request = requireNotNull(server.takeRequest())

            assertEquals("/v1/IndexerGateway/GetTransactionHistory", request.target)
            assertEquals(
                "{\"chainIds\":[1],\"filter\":{\"accountAddresses\":[\"0x5555555555555555555555555555555555555555\"]},\"includeMetadata\":true,\"page\":{\"page\":0,\"pageSize\":1}}",
                requireNotNull(request.body).utf8(),
            )
            assertEquals(0, response.page?.page)
            assertEquals(true, response.page?.more)
            val transaction = response.transactions.single()
            assertEquals("0xabc0000000000000000000000000000000000000", transaction.txnHash)
            assertEquals("meta-1", transaction.metaTxnId)
            assertEquals(listOf("0"), transaction.transfers.single().tokenIds)
        }

    @Test
    fun generatedWalletPublicErrorMessageDoesNotIncludeRawBody() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(400)
                    .body("""{"detail":"sensitive backend context"}""")
                    .build(),
            )

            val client =
                OMSWallet.createForTesting(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        OMSWalletEnvironment(
                            walletApiUrl = server.url("/v1/Waas/").toString(),
                            indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                        ),
                )
            client.wallet.restoreSession(
                OMSWalletSessionSnapshot(
                    wallet = testWallet("wallet-id", "0x5555555555555555555555555555555555555555"),
                    expiresAt = TEST_SESSION_EXPIRES_AT,
                    auth = OMSWalletEmailSessionAuth(email = "user@example.com"),
                ),
            )

            val failure =
                runCatching {
                    client.wallet.isValidMessageSignature(
                        network = Network.AMOY,
                        message = "hello",
                        signature = "0xsig",
                    )
                }.exceptionOrNull() as? OMSWalletException

            requireNotNull(failure)
            assertEquals(OMSWalletErrorCode.InvalidResponse, failure.code)
            assertEquals(OMSWalletOperation.WalletIsValidMessageSignature, failure.operation)
            assertEquals("endpoint error", failure.message)
            assertEquals(400, failure.status)
            assertEquals(OMSWalletUpstreamService.Waas, failure.upstreamError?.service)
            assertEquals("waas", failure.upstreamError?.service?.wireValue)
            assertEquals("WebrpcEndpoint", failure.upstreamError?.name)
            assertEquals("-999", failure.upstreamError?.code)
            assertEquals("endpoint error", failure.upstreamError?.message)
            assertEquals(400, failure.upstreamError?.status)
        }

    @Test
    fun generatedWalletPublicUnknownBackendErrorCodeIsRequestFailed() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(409)
                    .body("""{"error":"NewBackendError","code":7999,"msg":"Backend rollout error","status":409}""")
                    .build(),
            )

            val client =
                OMSWallet.createForTesting(
                    attestationCheck = AcceptingAttestationCheck,
                    publishableKey = "test-publishable-key",
                    projectId = "test-project-id",
                    environment =
                        OMSWalletEnvironment(
                            walletApiUrl = server.url("/v1/Waas/").toString(),
                            indexerGatewayUrl = server.url("/v1/IndexerGateway/").toString(),
                        ),
                )
            client.wallet.restoreSession(
                OMSWalletSessionSnapshot(
                    wallet = testWallet("wallet-id", "0x5555555555555555555555555555555555555555"),
                    expiresAt = TEST_SESSION_EXPIRES_AT,
                    auth = OMSWalletEmailSessionAuth(email = "user@example.com"),
                ),
            )

            val failure =
                runCatching {
                    client.wallet.isValidMessageSignature(
                        network = Network.AMOY,
                        message = "hello",
                        signature = "0xsig",
                    )
                }.exceptionOrNull() as? OMSWalletException

            requireNotNull(failure)
            assertEquals(OMSWalletErrorCode.RequestFailed, failure.code)
            assertEquals(OMSWalletOperation.WalletIsValidMessageSignature, failure.operation)
            assertEquals("Backend rollout error", failure.message)
            assertEquals(409, failure.status)
            assertEquals(false, failure.retryable)
            assertEquals(OMSWalletUpstreamService.Waas, failure.upstreamError?.service)
            assertEquals("NewBackendError", failure.upstreamError?.name)
            assertEquals("7999", failure.upstreamError?.code)
            assertEquals("Backend rollout error", failure.upstreamError?.message)
            assertEquals(409, failure.upstreamError?.status)
        }
}

private const val TRON_WALLET: String = "TW39NT9SCCv7aomYYXgh4wcUWag4XtVe2H"
private const val TRON_NILE_USDT: String = "TXYZopYRdj2D9XRtbG411XZZ3kM5VkAeBf"
