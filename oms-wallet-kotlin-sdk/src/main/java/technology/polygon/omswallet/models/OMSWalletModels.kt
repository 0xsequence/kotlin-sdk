package technology.polygon.omswallet.models

import kotlinx.serialization.json.JsonElement
import java.math.BigInteger

enum class WalletType(
    val wireValue: String,
) {
    Ethereum("ethereum"),
    Solana("solana"),
    Tron("tron"),
    UNKNOWN_DEFAULT("UNKNOWN_DEFAULT"),
}

/** Whether a wallet key was created in wallet service custody or imported by its owner. */
enum class WalletKeyOrigin(
    val wireValue: String,
) {
    Enclave("enclave"),
    Imported("imported"),
    UNKNOWN_DEFAULT("UNKNOWN_DEFAULT"),
}

enum class TransactionMode(
    val wireValue: String,
) {
    Native("native"),
    Relayer("relayer"),
    UNKNOWN_DEFAULT("UNKNOWN_DEFAULT"),
}

enum class TransactionStatus(
    val wireValue: String,
) {
    Quoted("quoted"),
    Pending("pending"),
    Executed("executed"),
    Failed("failed"),
    UNKNOWN_DEFAULT("UNKNOWN_DEFAULT"),
}

/**
 * A wallet available to the authenticated user.
 *
 * [address] is a `0x` hex address for [WalletType.Ethereum], a base58 public key
 * for [WalletType.Solana], and a Base58Check `T…` address for [WalletType.Tron].
 */
data class Wallet(
    val id: String,
    val type: WalletType,
    val address: String,
    val reference: String? = null,
    val keyOrigin: WalletKeyOrigin,
)

data class FeeToken(
    val network: String,
    val name: String,
    val symbol: String,
    val type: String,
    val decimals: UInt? = null,
    val logoUrl: String? = null,
    val contractAddress: String? = null,
    val tokenId: String? = null,
)

data class FeeOption(
    val token: FeeToken,
    val value: String,
    val displayValue: String,
)

data class FeeOptionSelection(
    val token: String,
    val index: UInt? = null,
) {
    constructor(feeOption: FeeOption, index: UInt? = null) : this(
        token = feeOption.selectionToken(),
        index = index,
    )
}

data class Page(
    val limit: UInt? = null,
    val cursor: String? = null,
)

data class AbiArg(
    val type: String,
    val value: JsonElement,
)

/** A credential currently authorized to use the selected wallet. */
data class WalletCredential(
    val credentialId: String,
    /**
     * ISO-8601 expiry of the credential as reported when this value was returned. It is not
     * updated afterwards; the wallet service extends the expiry with use up to the requested lifetime, and the
     * live expiry is `WalletClient.session?.expiresAt`.
     */
    val expiresAt: String,
    val isCaller: Boolean,
)

/** Display metadata supplied by a remote application credential. */
data class RemoteCredentialMetadata(
    val appUrl: String,
    val appName: String,
    val appLogoUrl: String,
    val custom: Map<String, String>,
)

/** How a smart-session constraint compares a value with the one it pins. */
enum class SmartSessionRuleOperation(
    val wireValue: String,
) {
    Equal("equal"),
    NotEqual("notEqual"),
    Gte("gte"),
    Lte("lte"),
}

/** A constraint on one ABI parameter of a [SmartSessionGrant.ContractCall] grant. */
data class ContractCallParamConstraint(
    /** The parameter's name in the grant's signature. */
    val name: String,
    /** Its ABI type: `address`, `bool`, `bytes32` or `uintN`. */
    val type: String,
    val operation: SmartSessionRuleOperation,
    /** Decimal for `uintN`, `0x` hex for `address` and `bytes32`, `true` or `false` for `bool`. */
    val value: String,
    /** Sums the parameter over the session's calls instead of checking each call; [SmartSessionRuleOperation.Lte] only. */
    val cumulative: Boolean? = null,
)

/** A constraint on one field of an EIP-712 message signed under a [SmartSessionGrant.TypedDataSign] grant. */
data class TypedDataFieldConstraint(
    /** Dotted path into the message. */
    val path: String,
    val operation: SmartSessionRuleOperation,
    val value: String,
    /** Sums the field over the grant's signatures (per window, with one); [SmartSessionRuleOperation.Lte] only. */
    val cumulative: Boolean? = null,
)

/**
 * The EIP-712 domain a [SmartSessionGrant.TypedDataSign] grant pins. A null field means the domain
 * has no such field; it is not a wildcard.
 */
data class TypedDataDomainPin(
    val name: String? = null,
    val version: String? = null,
    val chainId: Long,
    val verifyingContract: String? = null,
    /** 32 bytes as `0x` hex. */
    val salt: String? = null,
)

/** Anchored windows of [durationSeconds] from [start], each allowing [maxUses] signatures. */
data class SmartSessionUsageWindow(
    /** ISO-8601 start of the first window, which is also the earliest signing time. */
    val start: String,
    val durationSeconds: UInt,
    val maxUses: UInt,
)

/** Owner-approved EVM operation allowed during a bounded smart session. */
sealed interface SmartSessionGrant {
    /**
     * Native value transfers to [to], which share one native budget of [limit]. A null [to] allows
     * any recipient. A session has at most one native transfer grant.
     */
    data class NativeTransfer(
        val to: List<String>? = null,
        val limit: BigInteger,
    ) : SmartSessionGrant {
        /** Native value transfers to the single recipient [to]. */
        constructor(to: String, limit: BigInteger) : this(listOf(to), limit)
    }

    data class Erc20Transfer(
        val token: String,
        val to: String? = null,
        val limit: BigInteger,
        val cumulative: Boolean? = null,
    ) : SmartSessionGrant

    /** Calls of one method on contract [to], pinned by its ABI [signature], with optional parameter constraints. */
    data class ContractCall(
        val to: String,
        /** The method as an ABI signature, for example `transfer(address to,uint256 amount)`. */
        val signature: String,
        val params: List<ContractCallParamConstraint>? = null,
    ) : SmartSessionGrant

    /** EIP-712 signatures of [primaryType] messages in [domain]. */
    data class TypedDataSign(
        val domain: TypedDataDomainPin,
        /** The EIP-712 `types` object, without `EIP712Domain`. */
        val types: JsonElement,
        val primaryType: String,
        val fields: List<TypedDataFieldConstraint>? = null,
        /** Lifetime signature count. */
        val maxUses: UInt? = null,
        val window: SmartSessionUsageWindow? = null,
    ) : SmartSessionGrant

    /**
     * A grant kind this SDK version does not know, read from the wallet service. It cannot be passed to
     * `authorizeRemoteAccess`.
     */
    data object Unknown : SmartSessionGrant
}

/** An identity the wallet service authenticates: an email, an OIDC or OAuth 2.0 subject, or a device key. */
data class OMSWalletIdentity(
    /** `email`, `oidc`, `oauth2` or `device`. */
    val type: String,
    /** The issuer of an `oidc` or `oauth2` identity. */
    val issuer: String? = null,
    val subject: String,
)

/** An identity linked to a wallet. Every linked identity has full owner rights on it. */
data class LinkedAccount(
    val identity: OMSWalletIdentity,
    val walletId: String,
    val email: String? = null,
    /** ISO-8601 time the identity was linked; the wallet service reports the zero time for accounts older than the field. */
    val linkedAt: String,
    /** Whether this is the signed-in identity. */
    val isCaller: Boolean,
)

/** Filter for direct or remotely authorized wallet access. */
enum class AccessGrantType {
    Direct,
    Remote,
}

/** Direct or remote credential access associated with a wallet. */
sealed interface AccessGrant {
    val credential: WalletCredential

    /**
     * The identity accountable for the entry: for a direct credential the identity that obtained
     * the binding, for a session the owner that authorized it. Null on older entries.
     */
    val identity: OMSWalletIdentity?

    data class Direct(
        override val credential: WalletCredential,
        override val identity: OMSWalletIdentity? = null,
    ) : AccessGrant

    data class Remote(
        override val credential: WalletCredential,
        val sessionId: String,
        val metadata: RemoteCredentialMetadata,
        val grants: List<SmartSessionGrant>,
        override val identity: OMSWalletIdentity? = null,
    ) : AccessGrant
}

/** One page of wallet access grants and its continuation cursor. */
data class AccessGrantPage(
    val grants: List<AccessGrant>,
    val page: Page? = null,
)

/** Identifiers returned after an owner authorizes a remote smart session. */
data class AuthorizedRemoteAccess(
    val walletId: String,
    val sessionId: String,
    val expiresAt: String,
)

/** Owner-visible details for one authorized smart session. */
data class RemoteAccessSession(
    val sessionId: String,
    val walletId: String,
    val signerAddress: String,
    val grants: List<SmartSessionGrant>,
    val chainId: Int,
    val expiresAt: String,
)

/** Current usage for one bounded smart-session grant. */
data class SmartSessionGrantUsage(
    val grant: SmartSessionGrant,
    /** The cumulative amount used, for a grant with a cumulative limit or constraint. */
    val used: BigInteger? = null,
    /** Signatures made under a [SmartSessionGrant.TypedDataSign] grant. */
    val uses: UInt? = null,
    /** The current window of a [SmartSessionGrant.TypedDataSign] grant with one. */
    val window: SmartSessionWindowUsage? = null,
)

/** Usage in the current window of a windowed [SmartSessionGrant.TypedDataSign] grant. */
data class SmartSessionWindowUsage(
    val index: ULong,
    val uses: UInt,
    val used: BigInteger? = null,
)

data class TransactionStatusResponse(
    val status: TransactionStatus,
    val txnHash: String? = null,
)

/**
 * Selects a fee option before execution. Sponsored transactions pass an empty list;
 * returning null acknowledges the free fee. An exception stops the send before anything is submitted
 * and reaches the caller as the cause of an [technology.polygon.omswallet.OMSWalletValidationException];
 * cancellation passes through. Returning null for an
 * unsponsored transaction fails with [technology.polygon.omswallet.OMSWalletErrorCode.FeeOptionNotSelected]
 * and sends nothing.
 */
fun interface FeeOptionSelector {
    suspend fun select(feeOptions: List<FeeOptionWithBalance>): FeeOptionSelection?

    companion object {
        /**
         * Selects the first fee option whose available raw balance covers the
         * quoted fee value. Returns null when no option has sufficient balance, including when the
         * balance lookup failed.
         */
        val firstAvailable: FeeOptionSelector =
            FeeOptionSelector { feeOptions ->
                feeOptions.firstOrNull { it.hasEnoughBalance() }?.selection
            }
    }
}

/**
 * Called with a send's transaction ID after it is prepared and before fee selection and the request
 * that submits it. Store the ID here to check the transaction with `getTransactionStatus` if the
 * send does not return. An exception stops the send before anything is submitted and reaches the
 * caller as the cause of an [technology.polygon.omswallet.OMSWalletValidationException]; cancellation
 * passes through.
 */
class TransactionPreparedCallback(
    internal val onPrepared: suspend (txnId: String) -> Unit,
)

data class FeeOptionWithBalance(
    val feeOption: FeeOption,
    val selection: FeeOptionSelection = FeeOptionSelection(feeOption),
    val balance: TokenBalance? = null,
    val available: String? = null,
    val availableRaw: String? = null,
    val decimals: Int? = null,
)

private fun FeeOptionWithBalance.hasEnoughBalance(): Boolean {
    val balance = availableRaw?.toBigIntegerOrNull() ?: return false
    val fee = feeOption.value.toBigIntegerOrNull() ?: return false
    return balance >= fee
}

private fun FeeOption.selectionToken(): String =
    token.tokenId
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: token.symbol

data class SendTransactionRequest(
    val to: String,
    /**
     * Raw base-unit transaction value. Use
     * [technology.polygon.omswallet.utils.parseUnits] to convert decimal display
     * values before sending.
     */
    val value: BigInteger,
    val data: String? = null,
    val mode: TransactionMode = TransactionMode.Relayer,
)

data class SendTransactionResponse(
    val txnId: String,
    val status: TransactionStatus,
    val txnHash: String?,
    val statusResolution: TransactionStatusResolution,
)

enum class TransactionStatusResolution {
    NotRequested,
    Resolved,
    TimedOut,
}

/**
 * Transaction status polling after execution. The first [fastPollCount] polls wait
 * [fastIntervalMs] between requests, later polls wait [intervalMs], and polling
 * stops after [timeoutMs]. All durations are in milliseconds.
 */
data class TransactionStatusPollingOptions(
    val fastIntervalMs: Long = 400L,
    val fastPollCount: Int = 5,
    val intervalMs: Long = 2_000L,
    val timeoutMs: Long = 60_000L,
)

/**
 * Indexer page request. [column], [before], [after], and [sort] are the
 * indexer's optional cursor fields and are sent only when set.
 */
data class TokenBalancesPageRequest(
    val page: Int = 0,
    val pageSize: Int = 40,
    val column: String? = null,
    val before: JsonElement? = null,
    val after: JsonElement? = null,
    val sort: List<SortBy>? = null,
)

/** Indexer sort column and direction. */
data class SortBy(
    val column: String,
    val order: SortOrder,
)

/** Indexer sort direction. */
enum class SortOrder(
    val wireValue: String,
) {
    DESC("DESC"),
    ASC("ASC"),
}

enum class IndexerNetworkType(
    val wireValue: String,
) {
    MAINNETS("MAINNETS"),
    TESTNETS("TESTNETS"),
    ALL("ALL"),
}

enum class ContractVerificationStatus(
    val wireValue: String,
) {
    VERIFIED("VERIFIED"),
    UNVERIFIED("UNVERIFIED"),
    ALL("ALL"),
}

/**
 * Indexer page returned with results. [before], [after], [column], and [sort]
 * are present when the indexer returns cursor paging state.
 */
data class TokenBalancesPage(
    val page: Int,
    val pageSize: Int,
    val more: Boolean,
    val column: String? = null,
    val before: JsonElement? = null,
    val after: JsonElement? = null,
    val sort: List<SortBy>? = null,
)

data class MetadataOptions(
    val verifiedOnly: Boolean? = null,
    val unverifiedOnly: Boolean? = null,
    val includeContracts: List<String> = emptyList(),
)

data class TokenContractInfo(
    val chainId: Long,
    val address: String,
    val source: String,
    val name: String,
    val type: String,
    val symbol: String,
    val decimals: Int? = null,
    val logoURI: String? = null,
    val deployed: Boolean,
    val bytecodeHash: String,
    val extensions: Map<String, JsonElement>,
    val updatedAt: String,
    val queuedAt: String? = null,
    val status: String,
)

data class TokenMetadataAsset(
    val id: Long? = null,
    val collectionId: Long? = null,
    val tokenId: String? = null,
    val url: String? = null,
    val metadataField: String? = null,
    val name: String? = null,
    val filesize: Long? = null,
    val mimeType: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val updatedAt: String? = null,
)

data class TokenMetadata(
    val chainId: Long? = null,
    val contractAddress: String? = null,
    val tokenId: String,
    val source: String,
    val name: String,
    val description: String? = null,
    val image: String? = null,
    val video: String? = null,
    val audio: String? = null,
    val properties: Map<String, JsonElement>? = null,
    val attributes: List<Map<String, JsonElement>>,
    val imageData: String? = null,
    val externalUrl: String? = null,
    val backgroundColor: String? = null,
    val animationUrl: String? = null,
    val decimals: Int? = null,
    val updatedAt: String? = null,
    val assets: List<TokenMetadataAsset>? = null,
    val status: String,
    val queuedAt: String? = null,
    val lastFetched: String? = null,
)

sealed interface TokenBalance {
    val contractType: String
    val accountAddress: String
    val balance: String
    val chainId: Long
    val balanceUSD: String?
    val priceUSD: String?
    val priceUpdatedAt: String?
}

/**
 * Native token balance in base units. Every network in [technology.polygon.omswallet.Network.entries]
 * has an 18-decimal native token.
 */
data class NativeTokenBalance(
    override val accountAddress: String,
    val name: String,
    val symbol: String,
    override val balance: String,
    override val chainId: Long,
    override val balanceUSD: String? = null,
    override val priceUSD: String? = null,
    override val priceUpdatedAt: String? = null,
) : TokenBalance {
    override val contractType: String = "NATIVE"
}

data class ContractTokenBalance(
    override val contractType: String,
    val contractAddress: String,
    override val accountAddress: String,
    val tokenId: String,
    override val balance: String,
    val blockHash: String,
    val blockNumber: Long,
    override val chainId: Long,
    override val balanceUSD: String? = null,
    override val priceUSD: String? = null,
    override val priceUpdatedAt: String? = null,
    val uniqueCollectibles: String? = null,
    val isSummary: Boolean? = null,
    val contractInfo: TokenContractInfo? = null,
    val tokenMetadata: TokenMetadata? = null,
) : TokenBalance

/** A network that failed to answer an indexer request. */
data class IndexerNetworkError(
    val chainId: Long,
    val reason: String,
)

/** EVM balances and partial network errors returned by the gateway. */
data class BalancesResult(
    val status: Int,
    val page: TokenBalancesPage?,
    val balances: List<ContractTokenBalance>,
    val nativeBalances: List<NativeTokenBalance> = emptyList(),
    /** Networks that failed to answer. Their balances are missing from this result, not zero. */
    val errors: List<IndexerNetworkError> = emptyList(),
)

data class TransactionTransfer(
    val transferType: String,
    val contractAddress: String,
    val contractType: String,
    val from: String,
    val to: String,
    val tokenIds: List<String>? = null,
    val amounts: List<String>,
    val logIndex: Long,
    val amountsUSD: List<String>? = null,
    val pricesUSD: List<String>? = null,
    val contractInfo: TokenContractInfo? = null,
    val tokenMetadata: Map<String, TokenMetadata>? = null,
)

data class Transaction(
    val txnHash: String,
    val blockNumber: Long,
    val blockHash: String,
    val chainId: Long,
    val metaTxnId: String? = null,
    val transfers: List<TransactionTransfer> = emptyList(),
    val timestamp: String,
)

data class TransactionHistoryResult(
    val status: Int,
    val page: TokenBalancesPage?,
    val transactions: List<Transaction>,
    /** Networks that failed to answer. Their transactions are missing from this result. */
    val errors: List<IndexerNetworkError> = emptyList(),
)
