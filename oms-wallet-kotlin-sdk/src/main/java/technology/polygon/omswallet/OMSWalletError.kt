package technology.polygon.omswallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import technology.polygon.omswallet.internal.generated.waas.ErrorKind
import technology.polygon.omswallet.internal.generated.waas.WebRpcError
import technology.polygon.omswallet.internal.generated.waas.WebRpcTransportException
import technology.polygon.omswallet.network.RequestNeverSent
import technology.polygon.omswallet.session.SessionChangedException
import technology.polygon.omswallet.waas.SignedRequestNotSentException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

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

/**
 * A non-2xx answer to an attested call that carried no attestation document, such as a gateway's while
 * the service is down. Its body is not WaaS's, so only the status is reported.
 */
internal fun unattestedHttpFailure(status: Int): OMSWalletRequestException {
    val message = "The request to the wallet service failed (HTTP $status)."
    return OMSWalletRequestException(
        status = status,
        retryable = status == 429 || status >= 500,
        message = if (status == 401 || status == 403) "$message $UNAUTHORIZED_HINT" else message,
    )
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
     * A wallet create, claim or import, or a remote access authorization, may have happened: the request
     * may have reached the wallet service, which did not refuse it. Do not repeat it blindly. List the
     * wallets (or sign in again after a sign-in), or list access and revoke the entry you do not recognise.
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

/** The dispatcher a public operation was called on, for the app callbacks it runs. */
internal class CallerDispatcher(
    val context: CoroutineContext,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CallerDispatcher>
}

/**
 * Runs a public operation off the caller's thread, so that its storage, Keystore and attestation work
 * does not block it, and classifies its failure.
 */
internal suspend fun <T> runOMSWalletOperation(
    operation: OMSWalletOperation,
    block: suspend (OMSWalletOperation) -> T,
): T {
    val context = currentCoroutineContext()
    val interceptor = context[ContinuationInterceptor]
    // A nested operation keeps the dispatcher the outer one was called on.
    val caller =
        context[CallerDispatcher].takeIf { interceptor === Dispatchers.IO }
            ?: CallerDispatcher(interceptor ?: EmptyCoroutineContext)
    return withContext(Dispatchers.IO + caller) {
        // Classified before it crosses back, where debugging may copy an exception.
        try {
            block(operation)
        } catch (throwable: CancellationException) {
            throw throwable
        } catch (throwable: Throwable) {
            // Any other failure is not the SDK's to classify and reaches the caller unchanged.
            val classified =
                when (throwable) {
                    is OMSWalletException -> !throwable.isNestedTransactionBoundary()
                    is WebRpcError, is WebRpcTransportException, is IllegalArgumentException, is IllegalStateException -> true
                    else -> false
                }
            throw if (classified) throwable.toOMSWalletException(operation) else throwable
        }
    }
}

private fun WebRpcError.toOMSWalletException(operation: OMSWalletOperation): OMSWalletException {
    val status = normalizedStatus()
    val upstreamError = toWaasUpstreamError(status)
    val emailCode = emailCodeFailure(operation)
    val (code, retryable) =
        when {
            emailCode != null -> {
                emailCode.first to false
            }

            errorKind == ErrorKind.ADDRESS_ALREADY_IMPORTED || error == "AddressAlreadyImported" -> {
                OMSWalletErrorCode.WalletAddressAlreadyImported to false
            }

            errorKind == ErrorKind.STEP_UP_REQUIRED -> {
                OMSWalletErrorCode.StepUpRequired to false
            }

            errorKind == ErrorKind.GUARD_REJECTED -> {
                OMSWalletErrorCode.GuardRejected to false
            }

            errorKind == ErrorKind.GUARD_UNAVAILABLE -> {
                OMSWalletErrorCode.GuardUnavailable to true
            }

            errorKind == ErrorKind.COMMITMENT_CONSUMED -> {
                OMSWalletErrorCode.AuthCommitmentConsumed to false
            }

            isHttpWebRpcError(status) -> {
                OMSWalletErrorCode.HttpError to (status != null && status >= 500)
            }

            errorKind == ErrorKind.WEBRPC_BAD_RESPONSE || (errorKind == ErrorKind.UNKNOWN && code == ErrorKind.UNKNOWN.code) -> {
                return OMSWalletResponseException(
                    operation = operation,
                    status = status,
                    upstreamError = upstreamError,
                    message = errorMessage(status),
                    cause = this,
                )
            }

            else -> {
                // 7206 after the SDK's own resends: a nonce or account conflict a later attempt can clear.
                OMSWalletErrorCode.RequestFailed to
                    (status == null || status >= 500 || errorKind == ErrorKind.PRECONDITION_FAILED)
            }
        }
    return OMSWalletRequestException(
        code = code,
        operation = operation,
        status = if (code == OMSWalletErrorCode.WalletAddressAlreadyImported) 409 else status,
        retryable = retryable,
        upstreamError = upstreamError,
        message = emailCode?.second ?: errorMessage(status),
        cause = this,
    )
}

/**
 * Whether WaaS may have acted on the request that failed with this: the request may have left, and
 * what came back is no refusal. There is no answer, a 5xx, or an answer that is unreadable or not
 * proven to be WaaS's.
 */
internal fun Throwable.leavesOutcomeUnknown(): Boolean {
    val causes = generateSequence(this) { it.cause }
    if (causes.any { it is SignedRequestNotSentException || it is SessionChangedException }) return false
    if (causes.any { cause -> cause.suppressed.any { it is RequestNeverSent } }) return false
    // A negative code is an answer that could not be read; with a 4xx it still turned the request away.
    if (this is WebRpcError) return status >= 500 || (code < 0 && status !in 400..499)
    // An HTTP failure without an attestation: only a 4xx says the request was turned away.
    val httpStatus = ((this as? WebRpcTransportException)?.cause as? OMSWalletRequestException)?.status
    if (httpStatus != null) return httpStatus !in 400..499
    // The transport raises a session error for a credential WaaS refused.
    return (this as? WebRpcTransportException)?.cause !is OMSWalletSessionException
}

/**
 * Runs [request], which creates a wallet or grants access to one, so must not be repeated blindly.
 * Once it may have left, any failure but a refusal or a failed attestation fails as
 * [OMSWalletErrorCode.WalletOutcomeUnconfirmed] with [message], which says how to find out.
 * `PreconditionFailed` (7206) is no refusal: WaaS stores a wallet before it grants the caller access
 * to it, and that grant can fail with 7206.
 */
internal suspend fun <T> unconfirmedUnlessRefused(
    message: String,
    request: suspend () -> T,
): T =
    try {
        request()
    } catch (throwable: CancellationException) {
        throw throwable
    } catch (throwable: Throwable) {
        if ((throwable as? WebRpcTransportException)?.cause is OMSWalletAttestationException) throw throwable
        val answer = throwable as? WebRpcError
        // A 4xx that WaaS did not write turned the request away: reported as on an attested call.
        if (answer?.code == ErrorKind.UNKNOWN.code && answer.status in 400..499) throw unattestedHttpFailure(answer.status)
        if (answer?.errorKind != ErrorKind.PRECONDITION_FAILED && !throwable.leavesOutcomeUnknown()) throw throwable
        val transport = throwable as? WebRpcTransportException
        throw OMSWalletRequestException(
            code = OMSWalletErrorCode.WalletOutcomeUnconfirmed,
            status = answer?.normalizedStatus() ?: (transport?.cause as? OMSWalletException)?.status,
            retryable = false,
            upstreamError = answer?.toWaasUpstreamError() ?: transport?.toWaasUpstreamError(),
            message = message,
            cause = throwable,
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
 * SDK failures raised inside a WaaS transport, which the generated client wraps in
 * [WebRpcTransportException]: attestation failures, unattested HTTP failures, the session-expired error raised when WaaS
 * rejects the active session's credential (7202 KeyNotFound or 7203 KeyExpired), and whatever the
 * SDK itself failed with before the request was sent.
 */
private fun WebRpcTransportException.sdkFailure(operation: OMSWalletOperation): OMSWalletException? {
    val unsent = (cause as? SignedRequestNotSentException)?.cause
    val failure =
        (cause as? OMSWalletAttestationException)
            ?: (cause as? OMSWalletRequestException)
            ?: (cause as? OMSWalletSessionException)?.takeIf { it.code == OMSWalletErrorCode.SessionExpired }
            ?: unsent?.takeIf { it is OMSWalletException || it is SessionChangedException }
    return failure?.toOMSWalletException(operation)
}

private fun WebRpcError.normalizedStatus(): Int? {
    if (error == "WebrpcRequestFailed" && code == ErrorKind.WEBRPC_REQUEST_FAILED.code && status == 400) {
        return null
    }
    return status
}

/** The code and message for a refused emailed code, which only the calls that complete email auth report. */
private fun WebRpcError.emailCodeFailure(operation: OMSWalletOperation): Pair<OMSWalletErrorCode, String>? {
    val startMethod =
        when (operation) {
            OMSWalletOperation.WalletCompleteEmailAuth -> "startEmailAuth"
            OMSWalletOperation.WalletCompleteEmailLink -> "startEmailLink"
            else -> return null
        }
    return when (errorKind) {
        ErrorKind.ANSWER_INCORRECT -> {
            OMSWalletErrorCode.CodeIncorrect to "The code is incorrect. Check it and try again."
        }

        ErrorKind.CHALLENGE_EXPIRED, ErrorKind.TOO_MANY_ATTEMPTS -> {
            OMSWalletErrorCode.CodeExpired to "This code can no longer be used. Call $startMethod to send a new one."
        }

        else -> {
            null
        }
    }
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
