package technology.polygon.omswallet.indexer

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import technology.polygon.omswallet.Network
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletOperation
import technology.polygon.omswallet.OMSWalletRequestException
import technology.polygon.omswallet.OMSWalletResponseException
import technology.polygon.omswallet.OMSWalletUpstreamError
import technology.polygon.omswallet.OMSWalletUpstreamService
import technology.polygon.omswallet.OMSWalletValidationException
import technology.polygon.omswallet.SolanaNetwork
import technology.polygon.omswallet.TronNetwork
import technology.polygon.omswallet.models.BalancesResult
import technology.polygon.omswallet.models.ContractTokenBalance
import technology.polygon.omswallet.models.ContractVerificationStatus
import technology.polygon.omswallet.models.IndexerNetworkError
import technology.polygon.omswallet.models.IndexerNetworkType
import technology.polygon.omswallet.models.MetadataOptions
import technology.polygon.omswallet.models.NativeTokenBalance
import technology.polygon.omswallet.models.SolanaBalance
import technology.polygon.omswallet.models.SolanaBalancesResult
import technology.polygon.omswallet.models.SolanaNetworkError
import technology.polygon.omswallet.models.SolanaTokenProgram
import technology.polygon.omswallet.models.SolanaVerificationSource
import technology.polygon.omswallet.models.SolanaVerificationStatus
import technology.polygon.omswallet.models.SortBy
import technology.polygon.omswallet.models.SortOrder
import technology.polygon.omswallet.models.TokenBalance
import technology.polygon.omswallet.models.TokenBalancesPage
import technology.polygon.omswallet.models.TokenBalancesPageRequest
import technology.polygon.omswallet.models.TokenContractInfo
import technology.polygon.omswallet.models.TokenMetadata
import technology.polygon.omswallet.models.TokenMetadataAsset
import technology.polygon.omswallet.models.Transaction
import technology.polygon.omswallet.models.TransactionHistoryResult
import technology.polygon.omswallet.models.TransactionTransfer
import technology.polygon.omswallet.models.TronBalance
import technology.polygon.omswallet.models.TronBalancesResult
import technology.polygon.omswallet.models.TronNetworkError
import technology.polygon.omswallet.models.TronTokenStandard
import technology.polygon.omswallet.models.TronVerificationStatus
import technology.polygon.omswallet.network.OMSWalletEnvironment
import technology.polygon.omswallet.network.OMSWalletHttpClient
import technology.polygon.omswallet.network.OMSWalletHttpResponse
import technology.polygon.omswallet.network.OMSWalletJson
import technology.polygon.omswallet.network.objectOrNull
import technology.polygon.omswallet.network.parseJsonObject
import technology.polygon.omswallet.network.string
import technology.polygon.omswallet.unreadableResponseMessage
import technology.polygon.omswallet.wallet.requireEvmWalletAddress
import technology.polygon.omswallet.withUnauthorizedHint

class IndexerClient private constructor(
    /** The publishable key, read for each request: the session scope's newest key. */
    private val publishableKey: () -> String,
    private val environment: OMSWalletEnvironment,
    private val transport: OMSWalletHttpClient,
) {
    /**
     * Gets token and native balances for the `0x` [walletAddress].
     *
     * Networks that fail to answer are listed in the result's `errors`. Main error codes:
     * [OMSWalletErrorCode.ValidationError], [OMSWalletErrorCode.HttpError],
     * [OMSWalletErrorCode.RequestFailed].
     */
    suspend fun getBalances(
        walletAddress: String,
        networks: List<Network> = emptyList(),
        networkType: IndexerNetworkType = IndexerNetworkType.MAINNETS,
        contractAddresses: List<String> = emptyList(),
        includeMetadata: Boolean = true,
        omitPrices: Boolean? = null,
        tokenIds: List<String> = emptyList(),
        contractStatus: ContractVerificationStatus? = null,
        page: TokenBalancesPageRequest = TokenBalancesPageRequest(),
    ): BalancesResult {
        val operation = OMSWalletOperation.IndexerGetBalances
        requireWalletAddress(walletAddress, operation)
        val response =
            postIndexerGatewayJson(
                operation = operation,
                path = "/GetTokenBalancesDetails",
                body =
                    buildJsonObject {
                        if (networks.isNotEmpty()) {
                            putJsonArray("chainIds") {
                                networks.forEach { network -> add(network.id) }
                            }
                        } else {
                            put("networkType", networkType.wireValue)
                        }
                        putJsonObject("filter") {
                            putJsonArray("accountAddresses") {
                                add(walletAddress)
                            }
                            putStringArrayIfNotEmpty("contractWhitelist", contractAddresses)
                            contractStatus?.let { put("contractStatus", it.wireValue) }
                            put("omitNativeBalances", false)
                            omitPrices?.let { put("omitPrices", it) }
                            putStringArrayIfNotEmpty("tokenIDs", tokenIds)
                        }
                        put("omitMetadata", includeMetadata == false)
                        putPage(page)
                    }.toString(),
            )

        return decodeIndexerResponse(response, operation) { root ->
            val errors = LinkedHashSet<IndexerNetworkError>()
            val nativeBalances =
                flattenGatewayResults(root.requiredObjectArray("nativeBalances"), errors, rowsReportErrors = true)
                    .map { it.toNativeTokenBalance() }
            val balances = flattenGatewayResults(root.requiredObjectArray("balances"), errors).map { it.toTokenBalance() }
            BalancesResult(
                status = response.statusCode,
                page = root.objectOrNull("page")?.toTokenBalancesPage(),
                balances = balances,
                nativeBalances = nativeBalances,
                errors = errors.toList(),
            )
        }
    }

    /**
     * Gets transaction history for [walletAddress].
     */
    suspend fun getTransactionHistory(
        walletAddress: String,
        networks: List<Network> = emptyList(),
        networkType: IndexerNetworkType = IndexerNetworkType.MAINNETS,
        contractAddresses: List<String> = emptyList(),
        transactionHashes: List<String> = emptyList(),
        metaTransactionIds: List<String> = emptyList(),
        fromBlock: Long? = null,
        toBlock: Long? = null,
        tokenId: String? = null,
        includeMetadata: Boolean = true,
        omitPrices: Boolean? = null,
        metadataOptions: MetadataOptions? = null,
        page: TokenBalancesPageRequest = TokenBalancesPageRequest(),
    ): TransactionHistoryResult {
        val operation = OMSWalletOperation.IndexerGetTransactionHistory
        requireWalletAddress(walletAddress, operation)
        val response =
            postIndexerGatewayJson(
                operation = operation,
                path = "/GetTransactionHistory",
                body =
                    buildJsonObject {
                        if (networks.isNotEmpty()) {
                            putJsonArray("chainIds") {
                                networks.forEach { network -> add(network.id) }
                            }
                        } else {
                            put("networkType", networkType.wireValue)
                        }
                        putJsonObject("filter") {
                            putJsonArray("accountAddresses") {
                                add(walletAddress)
                            }
                            putStringArrayIfNotEmpty("contractAddresses", contractAddresses)
                            putStringArrayIfNotEmpty("transactionHashes", transactionHashes)
                            putStringArrayIfNotEmpty("metaTransactionIDs", metaTransactionIds)
                            fromBlock?.let { put("fromBlock", it) }
                            toBlock?.let { put("toBlock", it) }
                            tokenId?.let { put("tokenID", it) }
                            omitPrices?.let { put("omitPrices", it) }
                        }
                        put("includeMetadata", includeMetadata)
                        metadataOptions?.let { options ->
                            putJsonObject("metadataOptions") {
                                options.verifiedOnly?.let { put("verifiedOnly", it) }
                                options.unverifiedOnly?.let { put("unverifiedOnly", it) }
                                putStringArrayIfNotEmpty("includeContracts", options.includeContracts)
                            }
                        }
                        putPage(page)
                    }.toString(),
            )

        return decodeIndexerResponse(response, operation) { root ->
            val errors = LinkedHashSet<IndexerNetworkError>()
            val transactions = flattenGatewayResults(root.requiredObjectArray("transactions"), errors).map { it.toTransaction() }
            TransactionHistoryResult(
                status = response.statusCode,
                page = root.objectOrNull("page")?.toTokenBalancesPage(),
                transactions = transactions,
                errors = errors.toList(),
            )
        }
    }

    /**
     * Gets native SOL and fungible-token balances for [walletAddress].
     *
     * Main error codes: [OMSWalletErrorCode.HttpError], [OMSWalletErrorCode.RequestFailed].
     */
    suspend fun getSolanaBalances(
        walletAddress: String,
        networks: List<SolanaNetwork> = listOf(SolanaNetwork.Mainnet, SolanaNetwork.Devnet),
        includeMetadata: Boolean = true,
        omitNativeBalances: Boolean? = null,
        mintAddresses: List<String> = emptyList(),
        excludedMintAddresses: List<String> = emptyList(),
    ): SolanaBalancesResult {
        val operation = OMSWalletOperation.IndexerGetSolanaBalances
        val response =
            postNonEvmBalances(
                operation = operation,
                baseUrl = environment.solanaIndexerGatewayUrl,
                webRpcHeaderValue = solanaIndexerGatewayWebrpcHeaderValue,
                networks = networks.map { it.wireValue },
                walletAddress = walletAddress,
                includeMetadata = includeMetadata,
                omitNativeBalances = omitNativeBalances,
                contractWhitelist = mintAddresses,
                contractBlacklist = excludedMintAddresses,
            )
        return decodeIndexerResponse(response, operation) { root ->
            SolanaBalancesResult(
                status = response.statusCode,
                balances = root.requiredObjectArray("balances").map { it.toSolanaBalance() },
                errors = root.requiredObjectArray("errors").map { it.toSolanaNetworkError() },
            )
        }
    }

    /**
     * Gets native TRX and TRC-20 balances for the Base58Check [walletAddress] (`T…`).
     *
     * [contractAddresses] limits fungible results to those TRC-20 contracts, and
     * [excludedContractAddresses] removes them. TRC-10 tokens are not supported.
     *
     * Main error codes: [OMSWalletErrorCode.HttpError], [OMSWalletErrorCode.RequestFailed].
     */
    suspend fun getTronBalances(
        walletAddress: String,
        networks: List<TronNetwork> = listOf(TronNetwork.Mainnet, TronNetwork.Nile),
        includeMetadata: Boolean = true,
        omitNativeBalances: Boolean? = null,
        contractAddresses: List<String> = emptyList(),
        excludedContractAddresses: List<String> = emptyList(),
    ): TronBalancesResult {
        val operation = OMSWalletOperation.IndexerGetTronBalances
        val response =
            postNonEvmBalances(
                operation = operation,
                baseUrl = environment.tronIndexerGatewayUrl,
                webRpcHeaderValue = tronIndexerGatewayWebrpcHeaderValue,
                networks = networks.map { it.wireValue },
                walletAddress = walletAddress,
                includeMetadata = includeMetadata,
                omitNativeBalances = omitNativeBalances,
                contractWhitelist = contractAddresses,
                contractBlacklist = excludedContractAddresses,
            )
        return decodeIndexerResponse(response, operation) { root ->
            TronBalancesResult(
                status = response.statusCode,
                balances = root.requiredObjectArray("balances").map { it.toTronBalance() },
                errors = root.requiredObjectArray("errors").map { it.toTronNetworkError() },
            )
        }
    }

    /** The request the Solana and Tron gateways share. */
    private suspend fun postNonEvmBalances(
        operation: OMSWalletOperation,
        baseUrl: String,
        webRpcHeaderValue: String,
        networks: List<String>,
        walletAddress: String,
        includeMetadata: Boolean,
        omitNativeBalances: Boolean?,
        contractWhitelist: List<String>,
        contractBlacklist: List<String>,
    ): OMSWalletHttpResponse =
        postIndexerGatewayJson(
            operation = operation,
            baseUrl = baseUrl,
            webRpcHeaderValue = webRpcHeaderValue,
            path = "/GetTokenBalancesDetails",
            body =
                buildJsonObject {
                    putJsonArray("networks") { networks.forEach { add(it) } }
                    putJsonObject("filter") {
                        putJsonArray("accountAddresses") { add(walletAddress) }
                        omitNativeBalances?.let { put("omitNativeBalances", it) }
                        putStringArrayIfNotEmpty("contractWhitelist", contractWhitelist)
                        putStringArrayIfNotEmpty("contractBlacklist", contractBlacklist)
                    }
                    put("omitMetadata", !includeMetadata)
                }.toString(),
        )

    private fun requireWalletAddress(
        walletAddress: String,
        operation: OMSWalletOperation,
    ) {
        try {
            requireEvmWalletAddress(walletAddress)
        } catch (exception: IllegalArgumentException) {
            throw OMSWalletValidationException(operation = operation, message = exception.message.orEmpty(), cause = exception)
        }
    }

    private suspend fun postIndexerGatewayJson(
        operation: OMSWalletOperation,
        baseUrl: String = environment.indexerGatewayUrl,
        webRpcHeaderValue: String = indexerGatewayWebrpcHeaderValue,
        path: String,
        body: String,
    ): OMSWalletHttpResponse {
        val response =
            try {
                transport.postJsonWithStatus(
                    baseUrl = baseUrl,
                    path = path,
                    body = body,
                    headers = defaultGatewayHeaders(webRpcHeaderValue),
                    timeoutMillis = INDEXER_REQUEST_TIMEOUT_MILLIS,
                )
            } catch (throwable: CancellationException) {
                throw throwable
            } catch (throwable: Throwable) {
                throw OMSWalletRequestException(
                    operation = operation,
                    upstreamError = throwable.toIndexerUpstreamError(),
                    message = throwable.message ?: "${operation.id} request failed",
                    cause = throwable,
                )
            }

        if (response.statusCode !in 200..299) {
            val parsed = parseJsonOrText(response.body)
            val message = indexerResponseMessage(parsed, operation, response.statusCode)
            throw OMSWalletRequestException(
                code = OMSWalletErrorCode.HttpError,
                operation = operation,
                status = response.statusCode,
                retryable = response.statusCode >= 500,
                upstreamError =
                    parsed.toIndexerUpstreamError(
                        status = response.statusCode,
                        fallbackMessage = message,
                    ),
                message = message,
            )
        }

        return response
    }

    private fun invalidResponse(
        response: OMSWalletHttpResponse,
        operation: OMSWalletOperation,
        message: String,
        cause: Throwable,
    ): OMSWalletResponseException =
        OMSWalletResponseException(
            operation = operation,
            status = response.statusCode,
            upstreamError =
                OMSWalletUpstreamError(
                    service = OMSWalletUpstreamService.Indexer,
                    message = message,
                    status = response.statusCode,
                ),
            message = message,
            cause = cause,
        )

    private fun parseIndexerJsonObject(
        response: OMSWalletHttpResponse,
        operation: OMSWalletOperation,
    ): JsonObject =
        try {
            parseJsonObject(response.body)
        } catch (throwable: Throwable) {
            throw invalidResponse(response, operation, "Invalid JSON response from ${operation.id}", throwable)
        }

    private fun <T> decodeIndexerResponse(
        response: OMSWalletHttpResponse,
        operation: OMSWalletOperation,
        decode: (JsonObject) -> T,
    ): T =
        try {
            decode(parseIndexerJsonObject(response, operation))
        } catch (throwable: CancellationException) {
            throw throwable
        } catch (throwable: OMSWalletResponseException) {
            throw throwable
        } catch (throwable: Throwable) {
            throw invalidResponse(response, operation, "Invalid response from ${operation.id}", throwable)
        }

    private fun defaultGatewayHeaders(webRpcHeaderValue: String): Map<String, String> =
        mapOf(
            OMSWalletEnvironment.accessKeyHeaderName to publishableKey(),
            "Accept" to "application/json",
            "Webrpc" to webRpcHeaderValue,
        )

    private fun JsonObject.toSolanaBalance(): SolanaBalance {
        val network = requiredSolanaNetwork("network")
        val accountAddress = requiredString("accountAddress")
        val name = requiredString("name")
        val symbol = requiredString("symbol")
        val decimals = requiredInt("decimals")
        val balance = requiredString("balance")
        val formattedBalance = requiredString("formattedBalance")
        val imageUrl = optionalNonEmptyString("imageUrl")
        val metadataUri = optionalNonEmptyString("metadataUri")
        val verificationStatus = requiredVerificationStatus("verificationStatus")
        val verificationSource = requiredVerificationSource("verificationSource")
        val priceUSD = optionalString("priceUSD")
        val balanceUSD = optionalString("balanceUSD")
        return when (requiredString("assetType")) {
            "native" -> {
                require(this["tokenProgram"] == null || this["tokenProgram"] === JsonNull)
                require(this["mintAddress"] == null || this["mintAddress"] === JsonNull)
                SolanaBalance.Native(
                    network,
                    accountAddress,
                    name,
                    symbol,
                    decimals,
                    balance,
                    formattedBalance,
                    imageUrl,
                    metadataUri,
                    verificationStatus,
                    verificationSource,
                    priceUSD,
                    balanceUSD,
                )
            }

            "fungible-token" -> {
                SolanaBalance.FungibleToken(
                    network,
                    accountAddress,
                    requiredTokenProgram("tokenProgram"),
                    requiredString("mintAddress"),
                    name,
                    symbol,
                    decimals,
                    balance,
                    formattedBalance,
                    imageUrl,
                    metadataUri,
                    verificationStatus,
                    verificationSource,
                    priceUSD,
                    balanceUSD,
                )
            }

            else -> {
                throw IllegalArgumentException("Invalid assetType")
            }
        }
    }

    private fun JsonObject.toSolanaNetworkError(): SolanaNetworkError =
        SolanaNetworkError(requiredSolanaNetwork("network"), requiredString("reason"))

    private fun JsonObject.requiredSolanaNetwork(name: String): SolanaNetwork =
        when (requiredString(name)) {
            SolanaNetwork.Mainnet.wireValue -> SolanaNetwork.Mainnet
            SolanaNetwork.Devnet.wireValue -> SolanaNetwork.Devnet
            else -> throw IllegalArgumentException("Invalid $name")
        }

    private fun JsonObject.requiredTokenProgram(name: String): SolanaTokenProgram =
        when (requiredString(name)) {
            "spl-token" -> SolanaTokenProgram.SplToken
            "token-2022" -> SolanaTokenProgram.Token2022
            else -> throw IllegalArgumentException("Invalid $name")
        }

    private fun JsonObject.requiredVerificationStatus(name: String): SolanaVerificationStatus =
        when (requiredString(name)) {
            "verified" -> SolanaVerificationStatus.Verified
            "unverified" -> SolanaVerificationStatus.Unverified
            "unknown" -> SolanaVerificationStatus.Unknown
            else -> throw IllegalArgumentException("Invalid $name")
        }

    private fun JsonObject.requiredVerificationSource(name: String): SolanaVerificationSource =
        when (requiredString(name)) {
            "jupiter" -> SolanaVerificationSource.Jupiter
            "solflare-utl" -> SolanaVerificationSource.SolflareUtl
            "none" -> SolanaVerificationSource.None
            else -> throw IllegalArgumentException("Invalid $name")
        }

    private fun JsonObject.toTronBalance(): TronBalance {
        val network = requiredTronNetwork("network")
        val accountAddress = requiredString("accountAddress")
        val name = requiredString("name")
        val symbol = requiredString("symbol")
        val decimals = requiredInt("decimals")
        val balance = requiredString("balance")
        val formattedBalance = requiredString("formattedBalance")
        val imageUrl = optionalNonEmptyString("imageUrl")
        val metadataUri = optionalNonEmptyString("metadataUri")
        val verificationStatus = requiredTronVerificationStatus("verificationStatus")
        val verificationSource = requiredString("verificationSource")
        val priceUSD = optionalString("priceUSD")
        val balanceUSD = optionalString("balanceUSD")
        return when (requiredString("assetType")) {
            "native" -> {
                require(this["tokenStandard"] == null || this["tokenStandard"] === JsonNull)
                require(this["contractAddress"] == null || this["contractAddress"] === JsonNull)
                TronBalance.Native(
                    network,
                    accountAddress,
                    name,
                    symbol,
                    decimals,
                    balance,
                    formattedBalance,
                    imageUrl,
                    metadataUri,
                    verificationStatus,
                    verificationSource,
                    priceUSD,
                    balanceUSD,
                )
            }

            "fungible-token" -> {
                TronBalance.FungibleToken(
                    network,
                    accountAddress,
                    requiredTronTokenStandard("tokenStandard"),
                    requiredString("contractAddress"),
                    name,
                    symbol,
                    decimals,
                    balance,
                    formattedBalance,
                    imageUrl,
                    metadataUri,
                    verificationStatus,
                    verificationSource,
                    priceUSD,
                    balanceUSD,
                )
            }

            else -> {
                throw IllegalArgumentException("Invalid assetType")
            }
        }
    }

    private fun JsonObject.toTronNetworkError(): TronNetworkError =
        TronNetworkError(requiredTronNetwork("network"), requiredString("reason"))

    private fun JsonObject.requiredTronNetwork(name: String): TronNetwork {
        val value = requiredString(name)
        return TronNetwork.entries.firstOrNull { it.wireValue == value } ?: throw IllegalArgumentException("Invalid $name")
    }

    private fun JsonObject.requiredTronTokenStandard(name: String): TronTokenStandard =
        when (requiredString(name)) {
            "trc20" -> TronTokenStandard.Trc20
            else -> throw IllegalArgumentException("Invalid $name")
        }

    private fun JsonObject.requiredTronVerificationStatus(name: String): TronVerificationStatus =
        when (requiredString(name)) {
            "verified" -> TronVerificationStatus.Verified
            "unverified" -> TronVerificationStatus.Unverified
            "unknown" -> TronVerificationStatus.Unknown
            else -> throw IllegalArgumentException("Invalid $name")
        }

    private fun JsonObject.optionalNonEmptyString(name: String): String? = optionalString(name)?.takeIf(String::isNotEmpty)

    private fun JsonObject.toTokenBalancesPage(): TokenBalancesPage =
        TokenBalancesPage(
            page = requiredInt("page"),
            pageSize = requiredInt("pageSize"),
            more = requiredBoolean("more"),
            column = optionalString("column"),
            before = this["before"]?.takeUnless { it === JsonNull },
            after = this["after"]?.takeUnless { it === JsonNull },
            sort = optionalObjectArray("sort")?.map { it.toSortBy() },
        )

    private fun JsonObject.toSortBy(): SortBy =
        SortBy(
            column = requiredString("column"),
            order =
                requiredString("order").let { order ->
                    SortOrder.entries.firstOrNull { it.wireValue == order }
                        ?: throw IllegalArgumentException("Invalid sort order")
                },
        )

    private fun JsonObject.toNativeTokenBalance(): NativeTokenBalance =
        NativeTokenBalance(
            accountAddress = requiredString("accountAddress"),
            name = requiredString("name"),
            symbol = requiredString("symbol"),
            balance = requiredString("balance"),
            balanceUSD = optionalString("balanceUSD"),
            priceUSD = optionalString("priceUSD"),
            priceUpdatedAt = optionalString("priceUpdatedAt"),
            chainId = requiredLong("chainId"),
        )

    private fun JsonObject.toTokenBalance(): ContractTokenBalance =
        ContractTokenBalance(
            contractType = requiredString("contractType"),
            contractAddress = requiredString("contractAddress"),
            accountAddress = requiredString("accountAddress"),
            tokenId = requiredString("tokenID"),
            balance = requiredString("balance"),
            balanceUSD = optionalString("balanceUSD"),
            priceUSD = optionalString("priceUSD"),
            priceUpdatedAt = optionalString("priceUpdatedAt"),
            blockHash = requiredString("blockHash"),
            blockNumber = requiredLong("blockNumber"),
            chainId = requiredLong("chainId"),
            uniqueCollectibles = optionalString("uniqueCollectibles"),
            isSummary = optionalBoolean("isSummary"),
            contractInfo = objectOrNull("contractInfo")?.toTokenContractInfo(),
            tokenMetadata = objectOrNull("tokenMetadata")?.toTokenMetadata(),
        )

    private fun JsonObject.toTransaction(): Transaction =
        Transaction(
            txnHash = requiredString("txnHash"),
            blockNumber = requiredLong("blockNumber"),
            blockHash = requiredString("blockHash"),
            chainId = requiredLong("chainId"),
            metaTxnId = optionalString("metaTxnID"),
            transfers = requiredObjectArray("transfers").map { it.toTransactionTransfer() },
            timestamp = requiredString("timestamp"),
        )

    private fun JsonObject.toTransactionTransfer(): TransactionTransfer =
        TransactionTransfer(
            transferType = requiredString("transferType"),
            contractAddress = requiredString("contractAddress"),
            contractType = requiredString("contractType"),
            from = requiredString("from"),
            to = requiredString("to"),
            tokenIds = stringArrayOrNull("tokenIds"),
            amounts = requiredStringArray("amounts"),
            logIndex = requiredLong("logIndex"),
            amountsUSD = stringArrayOrNull("amountsUSD"),
            pricesUSD = stringArrayOrNull("pricesUSD"),
            contractInfo = objectOrNull("contractInfo")?.toTokenContractInfo(),
            tokenMetadata = objectOrNull("tokenMetadata")?.toTokenMetadataRecord(),
        )

    private fun JsonObject.toTokenContractInfo(): TokenContractInfo =
        TokenContractInfo(
            chainId = requiredLong("chainId"),
            address = requiredString("address"),
            source = requiredString("source"),
            name = requiredString("name"),
            type = requiredString("type"),
            symbol = requiredString("symbol"),
            decimals = optionalInt("decimals"),
            logoURI = optionalString("logoURI"),
            deployed = requiredBoolean("deployed"),
            bytecodeHash = requiredString("bytecodeHash"),
            extensions = requiredObject("extensions").toMap(),
            updatedAt = requiredString("updatedAt"),
            queuedAt = optionalString("queuedAt"),
            status = requiredString("status"),
        )

    private fun JsonObject.toTokenMetadata(): TokenMetadata =
        TokenMetadata(
            chainId = optionalLong("chainId"),
            contractAddress = optionalString("contractAddress"),
            tokenId = requiredString("tokenId"),
            source = requiredString("source"),
            name = requiredString("name"),
            description = optionalString("description"),
            image = optionalString("image"),
            video = optionalString("video"),
            audio = optionalString("audio"),
            properties = objectOrNull("properties")?.toMap(),
            attributes =
                (this["attributes"] as? JsonArray)
                    ?.map { attribute ->
                        (attribute as? JsonObject)?.toMap()
                            ?: throw IllegalArgumentException("Invalid token metadata attribute")
                    }
                    ?: throw IllegalArgumentException("Missing or invalid attributes"),
            imageData = optionalString("image_data"),
            externalUrl = optionalString("external_url"),
            backgroundColor = optionalString("background_color"),
            animationUrl = optionalString("animation_url"),
            decimals = optionalInt("decimals"),
            updatedAt = optionalString("updatedAt"),
            assets = optionalObjectArray("assets")?.map { it.toTokenMetadataAsset() },
            status = requiredString("status"),
            queuedAt = optionalString("queuedAt"),
            lastFetched = optionalString("lastFetched"),
        )

    private fun JsonObject.toTokenMetadataAsset(): TokenMetadataAsset =
        TokenMetadataAsset(
            id = optionalLong("id"),
            collectionId = optionalLong("collectionId"),
            tokenId = optionalString("tokenId"),
            url = optionalString("url"),
            metadataField = optionalString("metadataField"),
            name = optionalString("name"),
            filesize = optionalLong("filesize"),
            mimeType = optionalString("mimeType"),
            width = optionalInt("width"),
            height = optionalInt("height"),
            updatedAt = optionalString("updatedAt"),
        )

    private fun JsonObject.toTokenMetadataRecord(): Map<String, TokenMetadata> =
        entries
            .associate { (tokenId, metadata) ->
                val metadataObject =
                    metadata as? JsonObject
                        ?: throw IllegalArgumentException("Invalid token metadata for $tokenId")
                tokenId to metadataObject.toTokenMetadata()
            }.toMap()

    private fun JsonObject.stringArrayOrNull(name: String): List<String>? {
        val value = this[name] ?: return null
        if (value === JsonNull) return null
        val values = value as? JsonArray ?: throw IllegalArgumentException("Invalid $name")
        return values.map { item ->
            (item as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: throw IllegalArgumentException("Invalid $name entry")
        }
    }

    private fun JsonObject.requiredString(name: String): String =
        optionalString(name) ?: throw IllegalArgumentException("Missing or invalid $name")

    private fun JsonObject.optionalString(name: String): String? {
        val value = this[name] ?: return null
        if (value === JsonNull) return null
        val primitive = value as? JsonPrimitive ?: throw IllegalArgumentException("Invalid $name")
        if (!primitive.isString) {
            throw IllegalArgumentException("Invalid $name")
        }
        return primitive.contentOrNull
    }

    private fun JsonObject.requiredLong(name: String): Long =
        optionalLong(name) ?: throw IllegalArgumentException("Missing or invalid $name")

    private fun JsonObject.optionalLong(name: String): Long? {
        val value = this[name] ?: return null
        if (value === JsonNull) return null
        val primitive = value as? JsonPrimitive ?: throw IllegalArgumentException("Invalid $name")
        if (primitive.isString) {
            throw IllegalArgumentException("Invalid $name")
        }
        return primitive.longOrNull ?: throw IllegalArgumentException("Invalid $name")
    }

    private fun JsonObject.requiredInt(name: String): Int = optionalInt(name) ?: throw IllegalArgumentException("Missing or invalid $name")

    private fun JsonObject.optionalInt(name: String): Int? {
        val value = this[name] ?: return null
        if (value === JsonNull) return null
        val primitive = value as? JsonPrimitive ?: throw IllegalArgumentException("Invalid $name")
        if (primitive.isString) {
            throw IllegalArgumentException("Invalid $name")
        }
        return primitive.intOrNull ?: throw IllegalArgumentException("Invalid $name")
    }

    private fun JsonObject.requiredBoolean(name: String): Boolean =
        optionalBoolean(name) ?: throw IllegalArgumentException("Missing or invalid $name")

    private fun JsonObject.optionalBoolean(name: String): Boolean? {
        val value = this[name] ?: return null
        if (value === JsonNull) return null
        val primitive = value as? JsonPrimitive ?: throw IllegalArgumentException("Invalid $name")
        if (primitive.isString) {
            throw IllegalArgumentException("Invalid $name")
        }
        return primitive.booleanOrNull ?: throw IllegalArgumentException("Invalid $name")
    }

    private fun JsonObject.requiredObject(name: String): JsonObject =
        objectOrNull(name) ?: throw IllegalArgumentException("Missing or invalid $name")

    private fun JsonObject.requiredObjectArray(name: String): List<JsonObject> {
        val values = this[name] as? JsonArray ?: throw IllegalArgumentException("Missing or invalid $name")
        return values.map { value ->
            value as? JsonObject ?: throw IllegalArgumentException("Invalid $name entry")
        }
    }

    private fun JsonObject.optionalObjectArray(name: String): List<JsonObject>? {
        val value = this[name] ?: return null
        if (value === JsonNull) return null
        val values = value as? JsonArray ?: throw IllegalArgumentException("Invalid $name")
        return values.map { item ->
            item as? JsonObject ?: throw IllegalArgumentException("Invalid $name entry")
        }
    }

    private fun JsonObject.requiredStringArray(name: String): List<String> =
        stringArrayOrNull(name) ?: throw IllegalArgumentException("Missing or invalid $name")

    /**
     * The results of every group, with each reported error added to [errors] in response order. A group
     * with an error may omit its results. With [rowsReportErrors], a row with an error is left out.
     */
    private fun flattenGatewayResults(
        groups: List<JsonObject>,
        errors: MutableSet<IndexerNetworkError>,
        rowsReportErrors: Boolean = false,
    ): List<JsonObject> =
        groups.flatMap { group ->
            val groupError = group.toIndexerNetworkError()?.also(errors::add)
            val results =
                if (groupError == null) {
                    group.requiredObjectArray("results")
                } else {
                    group.optionalObjectArray("results").orEmpty()
                }
            if (!rowsReportErrors) {
                results
            } else {
                results.filter { row -> row.toIndexerNetworkError()?.also(errors::add) == null }
            }
        }

    private fun JsonObject.toIndexerNetworkError(): IndexerNetworkError? =
        optionalNonEmptyString("errorReason")?.let { IndexerNetworkError(requiredLong("chainId"), it) }

    private fun JsonObjectBuilder.putPage(page: TokenBalancesPageRequest) {
        putJsonObject("page") {
            put("page", page.page)
            put("pageSize", page.pageSize)
            page.column?.let { put("column", it) }
            page.before?.let { put("before", it) }
            page.after?.let { put("after", it) }
            page.sort?.let { sort ->
                putJsonArray("sort") {
                    sort.forEach { sortBy ->
                        add(
                            buildJsonObject {
                                put("column", sortBy.column)
                                put("order", sortBy.order.wireValue)
                            },
                        )
                    }
                }
            }
        }
    }

    private fun JsonObjectBuilder.putStringArrayIfNotEmpty(
        name: String,
        values: List<String>,
    ) {
        if (values.isEmpty()) {
            return
        }
        putJsonArray(name) {
            values.forEach { value -> add(value) }
        }
    }

    private fun parseJsonOrText(body: String): Any = runCatching { OMSWalletJson.json.parseToJsonElement(body) }.getOrElse { body }

    private fun indexerResponseMessage(
        payload: Any,
        operation: OMSWalletOperation,
        status: Int,
    ): String {
        if (payload !is JsonObject && status >= 500) return unreadableResponseMessage(status)
        val error = payload as? JsonObject
        val generic = error?.string("message") ?: error?.string("msg") ?: "${operation.id} failed with HTTP $status"
        // Only a structured service error (one with a code) carries the service's own reason.
        val reason = error?.takeIf { it.stringOrNumber("code") != null }?.string("cause")?.takeIf { it.isNotEmpty() && it != generic }
        return withUnauthorizedHint(if (reason == null) generic else "$generic: $reason", status)
    }

    private fun Any.toIndexerUpstreamError(
        status: Int,
        fallbackMessage: String,
    ): OMSWalletUpstreamError =
        when (this) {
            is JsonObject -> {
                OMSWalletUpstreamError(
                    service = OMSWalletUpstreamService.Indexer,
                    name = string("name") ?: string("error"),
                    code = stringOrNumber("code"),
                    message = string("message") ?: string("msg") ?: fallbackMessage,
                    status = status,
                    cause = string("cause")?.takeIf { it.isNotEmpty() },
                )
            }

            else -> {
                OMSWalletUpstreamError(
                    service = OMSWalletUpstreamService.Indexer,
                    message = fallbackMessage,
                    status = status,
                )
            }
        }

    private fun Throwable.toIndexerUpstreamError(): OMSWalletUpstreamError =
        OMSWalletUpstreamError(
            service = OMSWalletUpstreamService.Indexer,
            name = javaClass.simpleName,
            message = message,
            status = null,
        )

    private fun JsonObject.stringOrNumber(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

    companion object {
        @JvmSynthetic
        internal fun create(
            publishableKey: String,
            environment: OMSWalletEnvironment,
            transport: OMSWalletHttpClient = OMSWalletHttpClient(),
        ): IndexerClient = IndexerClient({ publishableKey }, environment, transport)

        /** An indexer client whose requests carry the key [publishableKey] returns at the time. */
        @JvmSynthetic
        internal fun create(
            publishableKey: () -> String,
            environment: OMSWalletEnvironment,
            transport: OMSWalletHttpClient,
        ): IndexerClient = IndexerClient(publishableKey, environment, transport)

        private const val INDEXER_REQUEST_TIMEOUT_MILLIS: Long = 30_000L
        private const val indexerGatewayWebrpcHeaderValue: String =
            "webrpc@v0.31.2;gen-typescript@v0.23.1;sequence-indexer@v0.4.0"
        private const val solanaIndexerGatewayWebrpcHeaderValue: String =
            "webrpc@v0.31.2;gen-kotlin@v0.3.2;solana-indexer-gateway@v1"
        private const val tronIndexerGatewayWebrpcHeaderValue: String =
            "webrpc@v0.31.2;gen-kotlin@v0.3.2;tron-indexer-gateway@v1"
    }
}
