package technology.polygon.omswallet

import kotlinx.coroutines.CancellationException
import technology.polygon.omswallet.internal.generated.waas.ErrorKind
import technology.polygon.omswallet.internal.generated.waas.WebRpcError
import technology.polygon.omswallet.internal.generated.waas.WebRpcTransportException

internal const val NO_ACTIVE_SESSION_MESSAGE: String = "No active wallet session. Sign in first with startEmailAuth or signInAsGuest."

private const val UNAUTHORIZED_HINT: String =
    "Check the publishable key in the OMS Dashboard. It must have no allowed origins, because this SDK sends no origin."

/** WaaS credential and session codes, where a 401 says nothing about the publishable key. */
private val SESSION_ERROR_CODES: Set<Int> = (7201..7207).toSet() + ErrorKind.STEP_UP_REQUIRED.code

/** [message] with the publishable key hint appended for a 401. */
internal fun withUnauthorizedHint(
    message: String,
    status: Int?,
): String = if (status == 401) "${message.removeSuffix(".")}. $UNAUTHORIZED_HINT" else message

internal fun unreadableResponseMessage(status: Int): String =
    "Unreadable response from the wallet service (HTTP $status). If this repeats, check the publishable key."

/** An attestation failure for a non-2xx response that carried no attestation document. */
internal fun OMSWalletAttestationException.withHttpStatus(status: Int): OMSWalletAttestationException {
    val hint =
        if (status == 401 || status == 403) UNAUTHORIZED_HINT else "The request failed before it reached the wallet service."
    return OMSWalletAttestationException(message = "$message (HTTP $status). $hint", cause = this)
}

/**
 * Stable SDK-level error categories for app-facing error handling.
 */
enum class OMSWalletErrorCode(
    val id: String,
) {
    HttpError("OMS_HTTP_ERROR"),
    InvalidResponse("OMS_INVALID_RESPONSE"),
    RequestFailed("OMS_REQUEST_FAILED"),
    AuthCommitmentConsumed("OMS_AUTH_COMMITMENT_CONSUMED"),
    SessionMissing("OMS_SESSION_MISSING"),
    SessionExpired("OMS_SESSION_EXPIRED"),
    WalletSelectionStale("OMS_WALLET_SELECTION_STALE"),
    WalletSelectionUnavailable("OMS_WALLET_SELECTION_UNAVAILABLE"),
    WalletSelectionInFlight("OMS_WALLET_SELECTION_IN_FLIGHT"),

    /**
     * The transaction may or may not have been submitted. Do not send it again: check it with
     * [technology.polygon.omswallet.wallet.WalletClient.getTransactionStatus] using [OMSWalletException.txnId].
     */
    TransactionExecutionUnconfirmed("OMS_TRANSACTION_EXECUTION_UNCONFIRMED"),
    TransactionStatusLookupFailed("OMS_TRANSACTION_STATUS_LOOKUP_FAILED"),
    ValidationError("OMS_VALIDATION_ERROR"),

    /** An unsponsored transaction got no fee option. Nothing was sent. */
    FeeOptionNotSelected("OMS_FEE_OPTION_NOT_SELECTED"),

    /** The emailed code was wrong; the pending sign-in or link stays, so the user can try again. */
    CodeIncorrect("OMS_CODE_INCORRECT"),

    /** The emailed code can no longer be used; send a new one. */
    CodeExpired("OMS_CODE_EXPIRED"),

    /** The user cancelled or declined the sign-in at the provider. */
    SignInCancelled("OMS_SIGN_IN_CANCELLED"),
    StorageError("OMS_STORAGE_ERROR"),
    AttestationVerificationFailed("OMS_ATTESTATION_VERIFICATION_FAILED"),
    WalletAddressAlreadyImported("OMS_WALLET_ADDRESS_ALREADY_IMPORTED"),

    /**
     * The wallet service answered `PreconditionFailed` (7206) to a wallet create, claim or import. It stores the
     * wallet before it grants the session access to it, so the wallet may exist: list the wallets
     * before trying again.
     */
    WalletOutcomeUnconfirmed("OMS_WALLET_OUTCOME_UNCONFIRMED"),

    /** Linking and unlinking need a sign-in less than 10 minutes old (`StepUpRequired`, 7209). */
    StepUpRequired("OMS_STEP_UP_REQUIRED"),

    /** The wallet's guard co-signer refused the request (`GuardRejected`, 7315). */
    GuardRejected("OMS_GUARD_REJECTED"),

    /** The wallet's guard co-signer could not be reached (`GuardUnavailable`, 7316); retry later. */
    GuardUnavailable("OMS_GUARD_UNAVAILABLE"),

    /**
     * The wallet service reports the guest wallet stored for the wallet type gone (`WalletNotFound`, 7300) or no
     * longer the guest's (`AccountNotFound`, 7301).
     */
    GuestWalletUnreachable("OMS_GUEST_WALLET_UNREACHABLE"),
}

/**
 * Stable identifiers for SDK operations that can appear on [OMSWalletException].
 */
enum class OMSWalletOperation(
    val id: String,
) {
    PendingWalletSelection("wallet.pendingWalletSelection"),
    PendingWalletSelectionClaimAndSelectWallet("wallet.pendingWalletSelection.claimAndSelectWallet"),
    PendingWalletSelectionCreateAndSelectWallet("wallet.pendingWalletSelection.createAndSelectWallet"),
    PendingWalletSelectionSelectWallet("wallet.pendingWalletSelection.selectWallet"),
    IndexerGetBalances("indexer.getBalances"),
    IndexerGetSolanaBalances("indexer.getSolanaBalances"),
    IndexerGetTronBalances("indexer.getTronBalances"),
    IndexerGetTransactionHistory("indexer.getTransactionHistory"),
    WalletCallContract("wallet.callContract"),
    WalletCallTronContract("wallet.callTronContract"),
    WalletClaimWallet("wallet.claimWallet"),
    WalletAuthorizeRemoteAccess("wallet.authorizeRemoteAccess"),
    WalletCompleteEmailAuth("wallet.completeEmailAuth"),
    WalletCompleteEmailLink("wallet.completeEmailLink"),
    WalletCreateWallet("wallet.createWallet"),
    WalletDeleteGuestAccount("wallet.deleteGuestAccount"),
    WalletImportWallet("wallet.importWallet"),
    WalletGetImportRecipientKey("wallet.getWalletImportRecipientKey"),
    WalletImportEncryptedWallet("wallet.importEncryptedWallet"),
    WalletExecute("wallet.execute"),
    WalletGetIdToken("wallet.getIdToken"),
    WalletGetRemoteAccessSession("wallet.getRemoteAccessSession"),
    WalletGetRemoteAccessSessionUsage("wallet.getRemoteAccessSessionUsage"),
    WalletHandleOidcRedirectCallback("wallet.handleOidcRedirectCallback"),
    WalletHandleOidcRedirectLinkCallback("wallet.handleOidcRedirectLinkCallback"),
    WalletGetTransactionStatus("wallet.getTransactionStatus"),
    WalletIsValidMessageSignature("wallet.isValidMessageSignature"),
    WalletIsValidSolanaMessageSignature("wallet.isValidSolanaMessageSignature"),
    WalletIsValidTypedDataSignature("wallet.isValidTypedDataSignature"),
    WalletIsValidTronMessageSignature("wallet.isValidTronMessageSignature"),
    WalletIsValidTronTypedDataSignature("wallet.isValidTronTypedDataSignature"),
    WalletInspectRemoteCredential("wallet.inspectRemoteCredential"),
    WalletLinkOidcIdToken("wallet.linkOidcIdToken"),
    WalletListAccess("wallet.listAccess"),
    WalletListAccessPage("wallet.listAccessPage"),
    WalletListAccessPages("wallet.listAccessPages"),
    WalletListAccounts("wallet.listAccounts"),
    WalletListWallets("wallet.listWallets"),
    WalletRevokeAccess("wallet.revokeAccess"),
    WalletSendTransaction("wallet.sendTransaction"),
    WalletSendSolanaTransfer("wallet.sendSolanaTransfer"),
    WalletSendTronTransaction("wallet.sendTronTransaction"),
    WalletSignInAsGuest("wallet.signInAsGuest"),
    WalletSignInWithOidcIdToken("wallet.signInWithOidcIdToken"),
    WalletSignMessage("wallet.signMessage"),
    WalletSignSolanaMessage("wallet.signSolanaMessage"),
    WalletSignOut("wallet.signOut"),
    WalletSignTypedData("wallet.signTypedData"),
    WalletSignTronMessage("wallet.signTronMessage"),
    WalletSignTronTypedData("wallet.signTronTypedData"),
    WalletStartEmailAuth("wallet.startEmailAuth"),
    WalletStartEmailLink("wallet.startEmailLink"),
    WalletStartOidcRedirectAuth("wallet.startOidcRedirectAuth"),
    WalletStartOidcRedirectLink("wallet.startOidcRedirectLink"),
    WalletTransactionStatus("wallet.transactionStatus"),
    WalletUnlinkAccount("wallet.unlinkAccount"),
    WalletUseWallet("wallet.useWallet"),
}

/**
 * Remote OMS service that produced diagnostic failure details. [wireValue] is the
 * service identifier shared with the TypeScript and Swift SDKs.
 */
enum class OMSWalletUpstreamService(
    val wireValue: String,
) {
    Waas("waas"),
    Indexer("indexer"),
}

/**
 * Normalized diagnostic detail from a remote OMS service response or transport failure.
 *
 * Branch app behavior on [OMSWalletException.code]; use upstream details for logs and
 * service-specific troubleshooting.
 */
data class OMSWalletUpstreamError(
    val service: OMSWalletUpstreamService,
    val name: String? = null,
    val code: String? = null,
    val message: String? = null,
    val status: Int? = null,
    /** The service's reason for this error, when it gives one, for example why a request was invalid. */
    val cause: String? = null,
)

/**
 * Base exception type thrown by public OMS Wallet SDK APIs.
 *
 * @property retryable whether the failed operation may work when called again. It never means that a
 * transaction may be sent again: after [OMSWalletErrorCode.TransactionExecutionUnconfirmed] or
 * [OMSWalletErrorCode.TransactionStatusLookupFailed], check the transaction with
 * [technology.polygon.omswallet.wallet.WalletClient.getTransactionStatus] using [txnId] instead of resending it.
 */
sealed class OMSWalletException(
    val code: OMSWalletErrorCode,
    val operation: OMSWalletOperation? = null,
    val status: Int? = null,
    val txnId: String? = null,
    val retryable: Boolean? = null,
    val upstreamError: OMSWalletUpstreamError? = null,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class OMSWalletSessionException(
    code: OMSWalletErrorCode = OMSWalletErrorCode.SessionMissing,
    operation: OMSWalletOperation? = null,
    message: String = NO_ACTIVE_SESSION_MESSAGE,
    cause: Throwable? = null,
) : OMSWalletException(
        code = code,
        operation = operation,
        message = message,
        cause = cause,
    ) {
    init {
        require(
            code == OMSWalletErrorCode.SessionMissing ||
                code == OMSWalletErrorCode.SessionExpired ||
                code == OMSWalletErrorCode.GuestWalletUnreachable,
        ) {
            "OMSWalletSessionException requires a session error code"
        }
    }
}

class OMSWalletRequestException(
    code: OMSWalletErrorCode = OMSWalletErrorCode.RequestFailed,
    operation: OMSWalletOperation? = null,
    status: Int? = null,
    retryable: Boolean? = status == null || status >= 500,
    upstreamError: OMSWalletUpstreamError? = null,
    message: String = "OMS request failed",
    cause: Throwable? = null,
) : OMSWalletException(
        code = code,
        operation = operation,
        status = status,
        retryable = retryable,
        upstreamError = upstreamError,
        message = message,
        cause = cause,
    ) {
    init {
        require(
            code == OMSWalletErrorCode.RequestFailed ||
                code == OMSWalletErrorCode.HttpError ||
                code == OMSWalletErrorCode.AuthCommitmentConsumed ||
                code == OMSWalletErrorCode.WalletAddressAlreadyImported ||
                code == OMSWalletErrorCode.WalletOutcomeUnconfirmed ||
                code == OMSWalletErrorCode.StepUpRequired ||
                code == OMSWalletErrorCode.GuardRejected ||
                code == OMSWalletErrorCode.GuardUnavailable ||
                code == OMSWalletErrorCode.CodeIncorrect ||
                code == OMSWalletErrorCode.CodeExpired ||
                code == OMSWalletErrorCode.SignInCancelled,
        ) {
            "OMSWalletRequestException requires a request error code"
        }
    }
}

class OMSWalletResponseException(
    operation: OMSWalletOperation? = null,
    status: Int? = null,
    upstreamError: OMSWalletUpstreamError? = null,
    message: String = "OMS response was invalid",
    cause: Throwable? = null,
) : OMSWalletException(
        code = OMSWalletErrorCode.InvalidResponse,
        operation = operation,
        status = status,
        upstreamError = upstreamError,
        message = message,
        cause = cause,
    )

/** Thrown when a wallet-import response cannot be authenticated as an approved enclave. */
class OMSWalletAttestationException(
    operation: OMSWalletOperation? = null,
    message: String,
    cause: Throwable? = null,
) : OMSWalletException(
        code = OMSWalletErrorCode.AttestationVerificationFailed,
        operation = operation,
        retryable = false,
        message = message,
        cause = cause,
    )

class OMSWalletTransactionException(
    code: OMSWalletErrorCode = OMSWalletErrorCode.TransactionStatusLookupFailed,
    operation: OMSWalletOperation? = null,
    status: Int? = null,
    txnId: String? = null,
    retryable: Boolean? = true,
    upstreamError: OMSWalletUpstreamError? = null,
    message: String = "Transaction status lookup failed",
    cause: Throwable? = null,
) : OMSWalletException(
        code = code,
        operation = operation,
        status = status,
        txnId = txnId,
        retryable = retryable,
        upstreamError = upstreamError,
        message = message,
        cause = cause,
    ) {
    init {
        require(
            code == OMSWalletErrorCode.TransactionExecutionUnconfirmed ||
                code == OMSWalletErrorCode.TransactionStatusLookupFailed ||
                code == OMSWalletErrorCode.FeeOptionNotSelected,
        ) {
            "OMSWalletTransactionException requires a transaction error code"
        }
    }
}

class OMSWalletSelectionException(
    code: OMSWalletErrorCode,
    operation: OMSWalletOperation? = null,
    message: String,
    cause: Throwable? = null,
) : OMSWalletException(
        code = code,
        operation = operation,
        message = message,
        cause = cause,
    ) {
    init {
        require(
            code == OMSWalletErrorCode.WalletSelectionStale ||
                code == OMSWalletErrorCode.WalletSelectionUnavailable ||
                code == OMSWalletErrorCode.WalletSelectionInFlight,
        ) {
            "OMSWalletSelectionException requires a wallet selection error code"
        }
    }
}

class OMSWalletValidationException(
    operation: OMSWalletOperation? = null,
    message: String,
    cause: Throwable? = null,
) : OMSWalletException(
        code = OMSWalletErrorCode.ValidationError,
        operation = operation,
        message = message,
        cause = cause,
    )

class OMSWalletStorageException(
    operation: OMSWalletOperation? = null,
    message: String,
    cause: Throwable? = null,
) : OMSWalletException(
        code = OMSWalletErrorCode.StorageError,
        operation = operation,
        message = message,
        cause = cause,
    )

internal suspend fun <T> runOMSWalletOperation(
    operation: OMSWalletOperation,
    block: suspend () -> T,
): T =
    try {
        block()
    } catch (throwable: CancellationException) {
        throw throwable
    } catch (throwable: OMSWalletException) {
        if (throwable.operation == operation || throwable.isNestedTransactionBoundary()) {
            throw throwable
        }
        throw throwable.withOperation(operation)
    } catch (throwable: WebRpcError) {
        throw throwable.toOMSWalletException(operation)
    } catch (throwable: WebRpcTransportException) {
        val sdkFailure = throwable.sdkFailure(operation)
        if (sdkFailure != null) {
            throw sdkFailure
        }
        throw OMSWalletRequestException(
            operation = operation,
            upstreamError = throwable.toWaasUpstreamError(),
            message = throwable.message ?: "WebRPC transport failed",
            cause = throwable,
        )
    } catch (throwable: IllegalArgumentException) {
        throw OMSWalletValidationException(
            operation = operation,
            message = throwable.message ?: "Validation failed",
            cause = throwable,
        )
    } catch (throwable: IllegalStateException) {
        throw OMSWalletSessionException(
            operation = operation,
            message = throwable.message ?: NO_ACTIVE_SESSION_MESSAGE,
            cause = throwable,
        )
    }

private fun WebRpcError.toOMSWalletException(operation: OMSWalletOperation): OMSWalletException {
    val normalizedStatus = normalizedStatus()
    val upstreamError = toWaasUpstreamError(normalizedStatus)
    val normalizedMessage = errorMessage(normalizedStatus)
    emailCodeFailure(operation, normalizedStatus, upstreamError)?.let { return it }

    return when {
        errorKind == ErrorKind.ADDRESS_ALREADY_IMPORTED || error == "AddressAlreadyImported" -> {
            OMSWalletRequestException(
                code = OMSWalletErrorCode.WalletAddressAlreadyImported,
                operation = operation,
                status = 409,
                retryable = false,
                upstreamError = upstreamError,
                message = normalizedMessage,
                cause = this,
            )
        }

        errorKind == ErrorKind.STEP_UP_REQUIRED -> {
            OMSWalletRequestException(
                code = OMSWalletErrorCode.StepUpRequired,
                operation = operation,
                status = normalizedStatus,
                retryable = false,
                upstreamError = upstreamError,
                message = normalizedMessage,
                cause = this,
            )
        }

        errorKind == ErrorKind.GUARD_REJECTED || errorKind == ErrorKind.GUARD_UNAVAILABLE -> {
            OMSWalletRequestException(
                code = if (errorKind == ErrorKind.GUARD_REJECTED) OMSWalletErrorCode.GuardRejected else OMSWalletErrorCode.GuardUnavailable,
                operation = operation,
                status = normalizedStatus,
                retryable = errorKind == ErrorKind.GUARD_UNAVAILABLE,
                upstreamError = upstreamError,
                message = normalizedMessage,
                cause = this,
            )
        }

        errorKind == ErrorKind.COMMITMENT_CONSUMED -> {
            OMSWalletRequestException(
                code = OMSWalletErrorCode.AuthCommitmentConsumed,
                operation = operation,
                status = normalizedStatus,
                retryable = false,
                upstreamError = upstreamError,
                message = normalizedMessage,
                cause = this,
            )
        }

        isHttpWebRpcError(normalizedStatus) -> {
            OMSWalletRequestException(
                code = OMSWalletErrorCode.HttpError,
                operation = operation,
                status = normalizedStatus,
                retryable = normalizedStatus != null && normalizedStatus >= 500,
                upstreamError = upstreamError,
                message = normalizedMessage,
                cause = this,
            )
        }

        errorKind == ErrorKind.WEBRPC_BAD_RESPONSE ||
            (errorKind == ErrorKind.UNKNOWN && code == ErrorKind.UNKNOWN.code) -> {
            OMSWalletResponseException(
                operation = operation,
                status = normalizedStatus,
                upstreamError = upstreamError,
                message = normalizedMessage,
                cause = this,
            )
        }

        else -> {
            OMSWalletRequestException(
                operation = operation,
                status = normalizedStatus,
                // 7206 after the SDK's own resends: a nonce or account conflict a later attempt can clear.
                retryable = normalizedStatus == null || normalizedStatus >= 500 || errorKind == ErrorKind.PRECONDITION_FAILED,
                upstreamError = upstreamError,
                message = normalizedMessage,
                cause = this,
            )
        }
    }
}

/**
 * A `PreconditionFailed` (7206) answer to `CreateWallet`, `ClaimWallet` or `ImportWallet` as an
 * unconfirmed outcome: WaaS stores the wallet before it grants the caller access, and that grant can
 * fail with 7206, so the wallet may exist. Other errors are returned unchanged.
 */
internal fun Throwable.asWalletOutcomeUnconfirmed(action: String): Throwable {
    if (this !is WebRpcError || errorKind != ErrorKind.PRECONDITION_FAILED) return this
    return OMSWalletRequestException(
        code = OMSWalletErrorCode.WalletOutcomeUnconfirmed,
        status = normalizedStatus(),
        retryable = false,
        upstreamError = toWaasUpstreamError(),
        message = "WaaS may have $action the wallet; list the account's wallets before trying again",
        cause = this,
    )
}

private fun OMSWalletException.isNestedTransactionBoundary(): Boolean =
    code == OMSWalletErrorCode.TransactionExecutionUnconfirmed ||
        code == OMSWalletErrorCode.TransactionStatusLookupFailed

internal fun Throwable.toOMSWalletException(operation: OMSWalletOperation): OMSWalletException =
    when (this) {
        is OMSWalletException -> {
            if (this.operation == operation) {
                this
            } else {
                withOperation(operation)
            }
        }

        is WebRpcError -> {
            toOMSWalletException(operation)
        }

        is WebRpcTransportException -> {
            sdkFailure(operation)
                ?: OMSWalletRequestException(
                    operation = operation,
                    upstreamError = toWaasUpstreamError(),
                    message = message ?: "WebRPC transport failed",
                    cause = this,
                )
        }

        is IllegalArgumentException -> {
            OMSWalletValidationException(
                operation = operation,
                message = message ?: "Validation failed",
                cause = this,
            )
        }

        is IllegalStateException -> {
            OMSWalletSessionException(
                operation = operation,
                message = message ?: NO_ACTIVE_SESSION_MESSAGE,
                cause = this,
            )
        }

        else -> {
            OMSWalletRequestException(
                operation = operation,
                message = message ?: operation.id,
                cause = this,
            )
        }
    }

private fun OMSWalletException.withOperation(operation: OMSWalletOperation): OMSWalletException =
    when (this) {
        is OMSWalletRequestException -> {
            OMSWalletRequestException(
                code = code,
                operation = operation,
                status = status,
                retryable = retryable,
                upstreamError = upstreamError,
                message = message ?: operation.id,
                cause = this,
            )
        }

        is OMSWalletResponseException -> {
            OMSWalletResponseException(
                operation = operation,
                status = status,
                upstreamError = upstreamError,
                message = message ?: operation.id,
                cause = this,
            )
        }

        is OMSWalletTransactionException -> {
            OMSWalletTransactionException(
                code = code,
                operation = operation,
                status = status,
                txnId = txnId,
                retryable = retryable,
                upstreamError = upstreamError,
                message = message ?: operation.id,
                cause = this,
            )
        }

        is OMSWalletSessionException -> {
            OMSWalletSessionException(
                code = code,
                operation = operation,
                message = message ?: operation.id,
                cause = this,
            )
        }

        is OMSWalletSelectionException -> {
            OMSWalletSelectionException(
                code = code,
                operation = operation,
                message = message ?: operation.id,
                cause = this,
            )
        }

        is OMSWalletValidationException -> {
            OMSWalletValidationException(
                operation = operation,
                message = message ?: operation.id,
                cause = this,
            )
        }

        is OMSWalletStorageException -> {
            OMSWalletStorageException(
                operation = operation,
                message = message ?: operation.id,
                cause = this,
            )
        }

        is OMSWalletAttestationException -> {
            OMSWalletAttestationException(
                operation = operation,
                message = message ?: operation.id,
                cause = this,
            )
        }
    }

/**
 * SDK failures raised inside a WaaS transport: attestation failures, and the session-expired
 * error raised when WaaS rejects the active session's credential (7202 KeyNotFound or 7203
 * KeyExpired). The generated client wraps both in [WebRpcTransportException].
 */
private fun WebRpcTransportException.sdkFailure(operation: OMSWalletOperation): OMSWalletException? =
    (
        (cause as? OMSWalletAttestationException)
            ?: (cause as? OMSWalletSessionException)?.takeIf { it.code == OMSWalletErrorCode.SessionExpired }
    )?.let { failure ->
        if (failure.operation == operation) failure else failure.withOperation(operation)
    }

private fun WebRpcError.normalizedStatus(): Int? {
    if (error == "WebrpcRequestFailed" && code == ErrorKind.WEBRPC_REQUEST_FAILED.code && status == 400) {
        return null
    }
    return status
}

private fun WebRpcError.emailCodeFailure(
    operation: OMSWalletOperation,
    status: Int?,
    upstreamError: OMSWalletUpstreamError,
): OMSWalletRequestException? {
    val startMethod =
        when (operation) {
            OMSWalletOperation.WalletCompleteEmailAuth -> "startEmailAuth"
            OMSWalletOperation.WalletCompleteEmailLink -> "startEmailLink"
            else -> return null
        }
    val (code, message) =
        when (errorKind) {
            ErrorKind.ANSWER_INCORRECT -> {
                OMSWalletErrorCode.CodeIncorrect to "The code is incorrect. Check it and try again."
            }

            ErrorKind.CHALLENGE_EXPIRED, ErrorKind.TOO_MANY_ATTEMPTS -> {
                OMSWalletErrorCode.CodeExpired to "This code can no longer be used. Call $startMethod to send a new one."
            }

            else -> {
                return null
            }
        }
    return OMSWalletRequestException(
        code = code,
        operation = operation,
        status = status,
        retryable = false,
        upstreamError = upstreamError,
        message = message,
        cause = this,
    )
}

private fun WebRpcError.errorMessage(status: Int?): String {
    if (code == ErrorKind.UNKNOWN.code && status != null && status >= 500) return unreadableResponseMessage(status)
    val reason = serviceCause()?.takeIf { it != message }
    val detailed = if (reason == null) normalizedMessage() else "${normalizedMessage()}: $reason"
    return if (code in SESSION_ERROR_CODES) detailed else withUnauthorizedHint(detailed, status)
}

private fun WebRpcError.toWaasUpstreamError(status: Int? = normalizedStatus()): OMSWalletUpstreamError =
    OMSWalletUpstreamError(
        service = OMSWalletUpstreamService.Waas,
        name = error,
        code = normalizedCode(),
        message = normalizedMessage(),
        status = status,
        cause = serviceCause(),
    )

/**
 * Only errors the service sent (code 0 and up) carry its reason in `cause`: the client's own transport
 * errors (negative codes) put local details there, such as an unparsable response body.
 */
private fun WebRpcError.serviceCause(): String? = causeString.takeIf { code >= 0 && it.isNotEmpty() }

private fun WebRpcError.normalizedCode(): String =
    if (error == "WebrpcBadResponse" && code == ErrorKind.UNKNOWN.code) {
        ErrorKind.WEBRPC_BAD_RESPONSE.code.toString()
    } else {
        code.toString()
    }

private fun WebRpcError.normalizedMessage(): String =
    if (error == "WebrpcBadResponse" && code == ErrorKind.UNKNOWN.code) {
        "bad response"
    } else {
        message
    }

private fun WebRpcTransportException.toWaasUpstreamError(): OMSWalletUpstreamError =
    OMSWalletUpstreamError(
        service = OMSWalletUpstreamService.Waas,
        name = "WebrpcRequestFailed",
        code = ErrorKind.WEBRPC_REQUEST_FAILED.code.toString(),
        message = message ?: "WebRPC transport failed",
        status = null,
    )

private fun WebRpcError.isHttpWebRpcError(status: Int?): Boolean =
    status != null &&
        status >= 400 &&
        (
            errorKind == ErrorKind.WEBRPC_BAD_ROUTE ||
                errorKind == ErrorKind.WEBRPC_BAD_METHOD ||
                errorKind == ErrorKind.WEBRPC_BAD_REQUEST ||
                errorKind == ErrorKind.WEBRPC_BAD_RESPONSE ||
                errorKind == ErrorKind.WEBRPC_SERVER_PANIC ||
                errorKind == ErrorKind.WEBRPC_INTERNAL_ERROR ||
                error == "WebrpcBadResponse"
        )
