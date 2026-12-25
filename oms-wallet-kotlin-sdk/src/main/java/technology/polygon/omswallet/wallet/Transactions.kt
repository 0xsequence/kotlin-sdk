package technology.polygon.omswallet.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import technology.polygon.omswallet.CallerDispatcher
import technology.polygon.omswallet.Network
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletException
import technology.polygon.omswallet.OMSWalletOperation
import technology.polygon.omswallet.OMSWalletTransactionException
import technology.polygon.omswallet.OMSWalletValidationException
import technology.polygon.omswallet.SolanaNetwork
import technology.polygon.omswallet.TronNetwork
import technology.polygon.omswallet.internal.generated.waas.ErrorKind
import technology.polygon.omswallet.internal.generated.waas.ExecuteRequest
import technology.polygon.omswallet.internal.generated.waas.TransactionStatusRequest
import technology.polygon.omswallet.internal.generated.waas.WebRpcError
import technology.polygon.omswallet.internal.generated.waas.WebRpcTransportException
import technology.polygon.omswallet.models.FeeOption
import technology.polygon.omswallet.models.FeeOptionSelection
import technology.polygon.omswallet.models.FeeOptionSelector
import technology.polygon.omswallet.models.FeeOptionWithBalance
import technology.polygon.omswallet.models.FeeToken
import technology.polygon.omswallet.models.SendTransactionResponse
import technology.polygon.omswallet.models.SolanaBalance
import technology.polygon.omswallet.models.TokenBalance
import technology.polygon.omswallet.models.TransactionStatus
import technology.polygon.omswallet.models.TransactionStatusPollingOptions
import technology.polygon.omswallet.models.TransactionStatusResolution
import technology.polygon.omswallet.models.TransactionStatusResponse
import technology.polygon.omswallet.models.TronBalance
import technology.polygon.omswallet.session.SessionOwner
import technology.polygon.omswallet.session.SessionState
import technology.polygon.omswallet.session.walletAddress
import technology.polygon.omswallet.toOMSWalletException
import technology.polygon.omswallet.utils.formatUnits
import technology.polygon.omswallet.waas.PreparedWalletTransaction
import technology.polygon.omswallet.waas.SignedRequestNotSentException
import technology.polygon.omswallet.waas.toModel
import technology.polygon.omswallet.waas.toWaas
import java.math.BigInteger
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

internal suspend fun WalletClient.requestTransactionStatus(
    txnId: String,
    owner: SessionOwner,
): TransactionStatusResponse =
    waas
        .signed(owner)
        .transactionStatus(TransactionStatusRequest(txnId = txnId))
        .toModel()

/** A call by the wallet to itself can change who controls it. */
internal fun SessionState.Active.requireNotOwnAddress(
    target: String,
    name: String,
) {
    require(!target.withoutHexPrefix().equals(walletAddress.withoutHexPrefix(), ignoreCase = true)) {
        "$name must not be the active wallet's own address"
    }
}

/** An address means the same with and without its `0x`. */
private fun String.withoutHexPrefix(): String = removePrefix("0x").removePrefix("0X")

/**
 * Executes [prepared]. [enrichFeeOptions] adds the wallet's balances to the
 * fee options; it is only called when the caller passes [selectFeeOption]. A failure of an app
 * callback is reported as [operation]'s.
 */
internal suspend fun WalletClient.executePreparedTransaction(
    operation: OMSWalletOperation,
    onPrepared: (suspend (txnId: String) -> Unit)?,
    enrichFeeOptions: suspend (List<FeeOption>) -> List<FeeOptionWithBalance>,
    prepared: PreparedWalletTransaction,
    owner: SessionOwner,
    selectFeeOption: FeeOptionSelector?,
    waitForStatus: Boolean,
    statusPolling: TransactionStatusPollingOptions?,
): SendTransactionResponse {
    if (waitForStatus) {
        requireValidTransactionStatusPollingOptions(
            statusPolling ?: defaultStatusPolling,
        )
    }
    onPrepared?.let { appCallback(operation, "onPrepared") { it(prepared.txnId) } }
    val feeOption =
        when {
            prepared.sponsored -> {
                selectFeeOption?.let { appCallback(operation, "selectFeeOption") { it.select(emptyList()) } }
                null
            }

            prepared.feeOptions.isEmpty() -> {
                throw IllegalArgumentException(
                    "No fee options available for unsponsored transaction",
                )
            }

            selectFeeOption == null -> {
                prepared.feeOptions.defaultSelection()
            }

            else -> {
                val options = enrichFeeOptions(prepared.feeOptions)
                appCallback(operation, "selectFeeOption") { selectFeeOption.select(options) } ?: throw OMSWalletTransactionException(
                    code = OMSWalletErrorCode.FeeOptionNotSelected,
                    retryable = false,
                    message =
                        if (selectFeeOption === FeeOptionSelector.firstAvailable) {
                            "No offered fee option is covered by the balance found for this wallet. Nothing was sent. " +
                                "If the wallet has funds, try again."
                        } else {
                            "No fee option was selected. Nothing was sent."
                        },
                )
            }
        }
    val executedStatus = executeWithResends(prepared.txnId, feeOption, owner)
    if (!waitForStatus) {
        return SendTransactionResponse(
            txnId = prepared.txnId,
            status = executedStatus,
            txnHash = null,
            statusResolution = TransactionStatusResolution.NotRequested,
        )
    }
    val status =
        waitForTransactionStatus(
            txnId = prepared.txnId,
            fallbackStatus = executedStatus,
            options = statusPolling ?: defaultStatusPolling,
            owner = owner,
        )
    return SendTransactionResponse(
        txnId = prepared.txnId,
        status = status.response.status,
        txnHash = status.response.txnHash,
        statusResolution = status.resolution,
    )
}

/** Runs the app's callback [name] on the caller's dispatcher; its failure, other than cancellation, is the app's. */
private suspend fun <T> appCallback(
    operation: OMSWalletOperation,
    name: String,
    callback: suspend () -> T,
): T {
    val caller = currentCoroutineContext()[CallerDispatcher]?.context ?: EmptyCoroutineContext
    // Returned as a value, so the dispatcher switch leaves the app's exception as it was thrown.
    return withContext(caller) { runCatching { callback() } }.getOrElse { throwable ->
        if (throwable is CancellationException) throw throwable
        throw OMSWalletValidationException(operation = operation, message = "$name threw an exception", cause = throwable)
    }
}

/**
 * Sends `Execute` for [txnId] and sends it again, with the same [txnId], while its outcome is
 * unknown: no WaaS answer (transport failure or timeout), TransactionBroadcastFailed (7311), or a
 * 5xx. WaaS never executes one [txnId] twice. A first answer that refuses the transaction before
 * submission, or TransactionSimulationFailed (7314), fails as a request error; any other end is
 * [OMSWalletErrorCode.TransactionExecutionUnconfirmed] with [txnId]. A resend runs only while the
 * session that sent the first request is still current.
 */
private suspend fun WalletClient.executeWithResends(
    txnId: String,
    feeOption: FeeOptionSelection?,
    owner: SessionOwner,
): TransactionStatus {
    var lastUnconfirmed: OMSWalletException? = null
    for (attempt in 0..EXECUTE_RESEND_BACKOFF_MILLIS.size) {
        if (attempt > 0) {
            transactionStatusDelay(EXECUTE_RESEND_BACKOFF_MILLIS[attempt - 1])
            // A resend must not run under a session that ended, replaced, or switched the one that sent first.
            if (!holder.locked { holder.isCurrent(owner) }) break
        }
        try {
            return waas
                .signed(owner)
                .execute(ExecuteRequest(txnId = txnId, feeOption = feeOption?.toWaas()))
                .status
                .toModel()
        } catch (throwable: CancellationException) {
            throw throwable
        } catch (throwable: Throwable) {
            val notSent = (throwable as? WebRpcTransportException)?.cause as? SignedRequestNotSentException
            val sdkError = (notSent?.let { it.cause ?: it } ?: throwable).toOMSWalletException(OMSWalletOperation.WalletExecute)
            if (attempt == 0) {
                // The first request never left this client, so nothing was submitted.
                if (notSent != null) throw sdkError
                // WaaS rejected the session credential before running Execute.
                if (sdkError.code == OMSWalletErrorCode.SessionExpired) throw sdkError
                // WaaS refused Execute before submitting anything; on 7314 it closed the transaction as failed.
                if (throwable is WebRpcError &&
                    (
                        throwable.errorKind == ErrorKind.TRANSACTION_SIMULATION_FAILED ||
                            throwable.errorKind in EXECUTE_REFUSED_BEFORE_SUBMISSION
                    )
                ) {
                    throw sdkError
                }
            }
            lastUnconfirmed = sdkError
            // Any other WaaS answer is final for this txnId, and after an earlier send it settles
            // only this request, since that send may still land.
            val waasAnswered = throwable is WebRpcError && throwable.code >= 0
            if (waasAnswered &&
                (throwable as WebRpcError).errorKind != ErrorKind.TRANSACTION_BROADCAST_FAILED &&
                (sdkError.status ?: 0) < 500
            ) {
                break
            }
        }
    }
    val sdkError = checkNotNull(lastUnconfirmed)
    throw OMSWalletTransactionException(
        code = OMSWalletErrorCode.TransactionExecutionUnconfirmed,
        operation = OMSWalletOperation.WalletExecute,
        status = sdkError.status,
        txnId = txnId,
        retryable = false,
        upstreamError = sdkError.upstreamError,
        message = "Transaction execution failed before status could be confirmed",
        cause = sdkError,
    )
}

/** Balances only describe the fee options, so a failed lookup leaves them without; cancellation still stops the send. */
private suspend fun <T> balancesOrNull(lookup: suspend () -> T): T? =
    try {
        lookup()
    } catch (throwable: CancellationException) {
        throw throwable
    } catch (_: Throwable) {
        null
    }

internal suspend fun WalletClient.enrichFeeOptionsWithBalances(
    network: Network,
    walletAddress: String,
    feeOptions: List<FeeOption>,
): List<FeeOptionWithBalance> {
    val contractAddresses =
        feeOptions
            .mapNotNull { it.token.contractAddress?.normalizeAddress() }
            .distinct()
    val balances =
        balancesOrNull {
            indexerClient.getBalances(
                networks = listOf(network),
                contractAddresses = contractAddresses,
                walletAddress = walletAddress,
                includeMetadata = false,
            )
        }
    return feeOptions.withBalances<TokenBalance>(
        nativeBalance = balances?.nativeBalances?.firstOrNull { it.chainId == network.id.toLong() },
        balanceAt = { contractAddress ->
            contractAddress.normalizeAddress()?.let { wanted ->
                balances?.balances?.firstOrNull { it.contractAddress.normalizeAddress() == wanted }
            }
        },
        rawBalance = { it.balance },
        decimalsOf = { token, _ -> token.balanceDecimals() },
    )
}

internal suspend fun WalletClient.enrichSolanaFeeOptionsWithBalances(
    network: SolanaNetwork,
    walletAddress: String,
    feeOptions: List<FeeOption>,
): List<FeeOptionWithBalance> {
    val balances =
        balancesOrNull {
            indexerClient.getSolanaBalances(
                walletAddress = walletAddress,
                networks = listOf(network),
                includeMetadata = false,
                omitNativeBalances = !feeOptions.includesNativeToken(),
                mintAddresses = feeOptions.gatewayTokenAddresses(),
            )
        }
    val nativeBalance =
        balances?.balances?.firstOrNull { balance ->
            balance is SolanaBalance.Native && balance.network == network
        }
    val balancesByMint =
        balances
            ?.balances
            ?.filterIsInstance<SolanaBalance.FungibleToken>()
            ?.filter { it.network == network }
            ?.associateBy { it.mintAddress }
            .orEmpty()
    return feeOptions.withBalances(
        nativeBalance = nativeBalance,
        balanceAt = { it.normalizeCaseSensitiveAddress()?.let(balancesByMint::get) },
        rawBalance = { it.balance },
        decimalsOf = { token, balance -> balance?.decimals ?: token.decimals?.toInt() },
    )
}

internal suspend fun WalletClient.enrichTronFeeOptionsWithBalances(
    network: TronNetwork,
    walletAddress: String,
    feeOptions: List<FeeOption>,
): List<FeeOptionWithBalance> {
    val balances =
        balancesOrNull {
            indexerClient.getTronBalances(
                walletAddress = walletAddress,
                networks = listOf(network),
                includeMetadata = false,
                omitNativeBalances = !feeOptions.includesNativeToken(),
                contractAddresses = feeOptions.gatewayTokenAddresses(),
            )
        }
    val nativeBalance =
        balances?.balances?.firstOrNull { balance ->
            balance is TronBalance.Native && balance.network == network
        }
    val balancesByContract =
        balances
            ?.balances
            ?.filterIsInstance<TronBalance.FungibleToken>()
            ?.filter { it.network == network }
            ?.associateBy { it.contractAddress }
            .orEmpty()
    return feeOptions.withBalances(
        nativeBalance = nativeBalance,
        balanceAt = { it.normalizeCaseSensitiveAddress()?.let(balancesByContract::get) },
        rawBalance = { it.balance },
        decimalsOf = { token, balance -> balance?.decimals ?: token.decimals?.toInt() },
    )
}

private fun List<FeeOption>.includesNativeToken(): Boolean = any { it.token.isNativeToken() }

/** Distinct case-sensitive token addresses (Solana mints, Tron contracts) of the non-native fee options. */
private fun List<FeeOption>.gatewayTokenAddresses(): List<String> =
    filterNot { it.token.isNativeToken() }
        .mapNotNull { it.token.contractAddress.normalizeCaseSensitiveAddress() }
        .distinct()

/**
 * Pairs each fee option with the wallet's balance of its token: [nativeBalance] for the native
 * token, otherwise [balanceAt] its contract or mint address. Only an EVM balance is a
 * [TokenBalance], which the option then carries.
 */
private fun <B : Any> List<FeeOption>.withBalances(
    nativeBalance: B?,
    balanceAt: (contractAddress: String?) -> B?,
    rawBalance: (B) -> String,
    decimalsOf: (FeeToken, B?) -> Int?,
): List<FeeOptionWithBalance> =
    mapIndexed { index, feeOption ->
        val balance =
            if (feeOption.token.isNativeToken()) nativeBalance else balanceAt(feeOption.token.contractAddress)
        val available = balance?.let(rawBalance)
        val decimals = decimalsOf(feeOption.token, balance)
        FeeOptionWithBalance(
            feeOption = feeOption,
            selection = FeeOptionSelection(feeOption, index.toUInt()),
            balance = balance as? TokenBalance,
            available = available?.formatTokenAmount(decimals),
            availableRaw = available,
            decimals = decimals,
        )
    }

private fun String?.normalizeAddress(): String? =
    this
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.lowercase()

private fun String?.normalizeCaseSensitiveAddress(): String? =
    this
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

private fun FeeToken.isNativeToken(): Boolean =
    type.equals("native", ignoreCase = true) ||
        (contractAddress.isNullOrBlank() && tokenId.isNullOrBlank())

private fun FeeToken.balanceDecimals(): Int? = decimals?.toInt() ?: if (isNativeToken()) 18 else null

/** Null without [decimals]: base units must not read as a formatted amount. */
private fun String.formatTokenAmount(decimals: Int?): String? =
    decimals?.let { scale ->
        runCatching { formatUnits(BigInteger(this), scale) }.getOrNull()
    }

private fun List<FeeOption>.defaultSelection(): FeeOptionSelection = FeeOptionSelection(first(), 0u)

private suspend fun WalletClient.waitForTransactionStatus(
    txnId: String,
    fallbackStatus: TransactionStatus,
    options: TransactionStatusPollingOptions,
    owner: SessionOwner,
): ResolvedTransactionStatus {
    val startNanos = monotonicNanos()
    var lastStatus = TransactionStatusResponse(status = fallbackStatus)
    var completedStatusPolls = 0

    do {
        lastStatus =
            try {
                requestTransactionStatus(txnId, owner)
            } catch (throwable: CancellationException) {
                throw throwable
            } catch (throwable: Throwable) {
                val sdkError = throwable.toOMSWalletException(OMSWalletOperation.WalletTransactionStatus)
                throw OMSWalletTransactionException(
                    operation = OMSWalletOperation.WalletTransactionStatus,
                    status = sdkError.status,
                    txnId = txnId,
                    retryable = true,
                    upstreamError = sdkError.upstreamError,
                    message = "Transaction was submitted, but status polling failed",
                    cause = sdkError,
                )
            }
        completedStatusPolls += 1
        if (lastStatus.status == TransactionStatus.Executed ||
            lastStatus.status == TransactionStatus.Failed ||
            !lastStatus.txnHash.isNullOrBlank()
        ) {
            return ResolvedTransactionStatus(
                response = lastStatus,
                resolution = TransactionStatusResolution.Resolved,
            )
        }
        val remainingMillis = options.timeoutMs - TimeUnit.NANOSECONDS.toMillis(monotonicNanos() - startNanos)
        if (remainingMillis <= 0L) {
            return ResolvedTransactionStatus(
                response = lastStatus,
                resolution = TransactionStatusResolution.TimedOut,
            )
        }
        val nextDelayMillis =
            if (completedStatusPolls < options.fastPollCount) {
                options.fastIntervalMs
            } else {
                options.intervalMs
            }
        transactionStatusDelay(minOf(nextDelayMillis, remainingMillis))
    } while (true)
}

private fun requireValidTransactionStatusPollingOptions(options: TransactionStatusPollingOptions) {
    require(options.fastIntervalMs > 0L) {
        "fastIntervalMs must be greater than zero"
    }
    require(options.fastPollCount >= 0) {
        "fastPollCount must not be negative"
    }
    require(options.intervalMs > 0L) {
        "intervalMs must be greater than zero"
    }
    require(options.timeoutMs >= 0L) {
        "timeoutMs must not be negative"
    }
}

private data class ResolvedTransactionStatus(
    val response: TransactionStatusResponse,
    val resolution: TransactionStatusResolution,
)

internal fun requireValidTronMaxBurn(maxBurn: BigInteger?) {
    require(maxBurn == null || maxBurn.signum() > 0) { "maxBurn must be positive, in sun" }
}

// Mirrors the wallet service: it builds the signature from the arg types and accepts a bare name.
private val contractMethodNamePattern = Regex("^[a-zA-Z_][a-zA-Z0-9_]*$")

internal fun requireContractMethodName(method: String) {
    require(contractMethodNamePattern.matches(method)) {
        "method must be a function name such as 'transfer', not a signature; got '$method'"
    }
}

/**
 * WaaS codes with which an Execute is refused before anything is submitted, on every network: the
 * refusals of the credential itself (7201, 7205, 7206, 7207), and InvalidRequest (7200),
 * TransactionNotFound (7308), InvalidFeeOption (7310), GuardRejected (7315) and GuardUnavailable
 * (7316), which WaaS raises only before it claims the transaction as pending. After the claim WaaS
 * answers only TransactionBroadcastFailed (7311) or, for EVM, TransactionSimulationFailed (7314).
 * TransactionExpired (7309) is left out: WaaS also returns it for a transaction an earlier Execute
 * already claimed.
 */
private val EXECUTE_REFUSED_BEFORE_SUBMISSION =
    setOf(
        // A guest session's rejected credential (other sessions end with OMS_SESSION_EXPIRED first).
        ErrorKind.KEY_NOT_FOUND,
        ErrorKind.KEY_EXPIRED,
        ErrorKind.INVALID_REQUEST,
        ErrorKind.INVALID_SIGNATURE,
        ErrorKind.USAGE_LIMIT_EXCEEDED,
        ErrorKind.PRECONDITION_FAILED,
        ErrorKind.UNAUTHORIZED,
        ErrorKind.TRANSACTION_NOT_FOUND,
        ErrorKind.INVALID_FEE_OPTION,
        ErrorKind.GUARD_REJECTED,
        ErrorKind.GUARD_UNAVAILABLE,
    )

/** Waits before each resend of an unconfirmed Execute; all fit well inside WaaS's 30-minute resend window. */
private val EXECUTE_RESEND_BACKOFF_MILLIS = longArrayOf(1_000L, 2_000L, 4_000L)
