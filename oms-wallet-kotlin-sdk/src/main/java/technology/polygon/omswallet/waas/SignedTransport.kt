package technology.polygon.omswallet.waas

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import technology.polygon.omswallet.OMSWalletAttestationException
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletSessionException
import technology.polygon.omswallet.internal.generated.waas.ErrorKind
import technology.polygon.omswallet.internal.generated.waas.LambdaWebRpcTransport
import technology.polygon.omswallet.internal.generated.waas.WEBRPC_SCHEMA_VERSION
import technology.polygon.omswallet.internal.generated.waas.WaasApi
import technology.polygon.omswallet.internal.generated.waas.WaasClient
import technology.polygon.omswallet.internal.generated.waas.WaasPublicClient
import technology.polygon.omswallet.internal.generated.waas.WebRpcHttpResponse
import technology.polygon.omswallet.internal.generated.waas.decodeWebRpcError
import technology.polygon.omswallet.models.Wallet
import technology.polygon.omswallet.network.OMSWalletEnvironment
import technology.polygon.omswallet.network.OMSWalletHttpClient
import technology.polygon.omswallet.session.SessionOwner
import technology.polygon.omswallet.session.offCallerThread
import technology.polygon.omswallet.unattestedHttpFailure
import technology.polygon.omswallet.wallet.AttestationEndorsement
import technology.polygon.omswallet.wallet.WaasAttestationCheck
import technology.polygon.omswallet.wallet.WalletImportBase64
import java.security.SecureRandom

/** How many times a signed request is re-signed after WaaS answers 412, 7206 PreconditionFailed. */
private const val REJECTED_NONCE_MAX_RETRIES: Int = 2

/** Milliseconds before the first 7206 resend; each later one waits twice as long. */
private const val REJECTED_NONCE_RESEND_BACKOFF_MILLIS: Long = 100L

/**
 * Methods whose 7206 can follow a committed effect: WaaS stores the new wallet before it grants the
 * caller access, and that grant can fail with 7206. Resending would create a second wallet, or report
 * an imported key as already imported.
 */
private val NOT_RESENT_ON_PRECONDITION_FAILED =
    setOf(WaasApi.CreateWallet.path, WaasApi.ClaimWallet.path, WaasApi.ImportWallet.path)

/** What signing a request produced. */
internal data class SignedRequestAuthorization(
    val walletSignatureHeader: String,
    val usesSessionCredential: Boolean,
    val credentialId: String,
)

private data class SignedResponse(
    val authorization: SignedRequestAuthorization,
    val statusCode: Int,
    val body: String,
)

/** A WaaS answer to a request signed with the session credential that needs a follow-up. */
private enum class SessionCredentialAnswer {
    Accepted,
    Unauthorized,
}

/** The clients of the wallet API, over one signed transport and one public one. */
internal class WaasTransport(
    /** The scope's current publishable key, read for each request. */
    private val publishableKey: () -> String,
    private val environment: OMSWalletEnvironment,
    private val transport: OMSWalletHttpClient,
    private val authorizeSignedRequest: (
        owner: SessionOwner,
        allowCredentialCreation: Boolean,
        endpoint: String,
        body: String,
    ) -> SignedRequestAuthorization,
    /** Returns whether the session continues after its credential was rejected. */
    private val onSessionCredentialRejected: (credentialId: String) -> Boolean,
    private val onSessionCredentialAccepted: (owner: SessionOwner) -> Unit,
    private val onSessionCredentialUnauthorized: (owner: SessionOwner) -> Unit,
    private val keyQueue: KeyQueue,
    private val signingCredentialId: (owner: SessionOwner) -> String,
    private val attestation: WaasAttestationCheck?,
    private val signedRequestTimeoutMillis: Long,
) {
    val public: WaasPublicClient =
        WaasPublicClient(
            baseUrl = environment.walletApiBaseUrl(),
            transport =
                LambdaWebRpcTransport { baseUrl, path, body, headers ->
                    val response =
                        transport.postJsonWithStatus(
                            baseUrl = baseUrl,
                            path = path,
                            body = body,
                            headers = headers,
                        )
                    WebRpcHttpResponse(
                        statusCode = response.statusCode,
                        body = response.body,
                    )
                },
            headers = { defaultPublicHeaders() },
        )

    /** A [deadline] that started before the request, such as an awaited refresh's, bounds it too. */
    fun signed(
        owner: SessionOwner,
        allowCredentialCreation: Boolean = false,
        deadline: SignedRequestDeadline? = null,
    ): WaasClient = client(owner, allowCredentialCreation, attestation = null, deadline = deadline)

    /**
     * Calls whose answers are verified against an enclave attestation that binds the signature header
     * (user-data version 2), as sign-in requires. A client without an attestation check refuses them.
     */
    fun attested(
        owner: SessionOwner,
        allowCredentialCreation: Boolean = false,
    ): WaasClient =
        client(
            owner,
            allowCredentialCreation,
            attestation
                ?: throw OMSWalletAttestationException(message = "WaaS attestation is not configured for this client"),
        )

    private fun client(
        owner: SessionOwner,
        allowCredentialCreation: Boolean,
        attestation: WaasAttestationCheck?,
        deadline: SignedRequestDeadline? = null,
    ): WaasClient =
        WaasClient(
            baseUrl = environment.walletApiBaseUrl(),
            transport = signedTransport(owner, allowCredentialCreation, attestation, deadline),
        )

    /** A non-null [attestation] sends a fresh nonce and verifies the answer against it. */
    private fun signedTransport(
        owner: SessionOwner,
        allowCredentialCreation: Boolean,
        attestation: WaasAttestationCheck?,
        callerDeadline: SignedRequestDeadline?,
    ): LambdaWebRpcTransport =
        LambdaWebRpcTransport { baseUrl, path, body, headers ->
            val endpoint = resolveEndpoint(path)
            val requestPath = WaasApi.basePath + endpoint
            val deadline = callerDeadline ?: SignedRequestDeadline(signedRequestTimeoutMillis)
            queuedSignedRequest(owner, endpoint, deadline) {
                val signed =
                    resendingRejectedNonce(endpoint) {
                        val authorization =
                            beforeSend {
                                withContext(Dispatchers.IO) {
                                    authorizeSignedRequest(owner, allowCredentialCreation, endpoint, body)
                                }
                            }
                        val timeoutMillis = deadline.remainingMillisBeforeSend()
                        val nonce = attestation?.let { WalletImportBase64.encode(ByteArray(18).also(SecureRandom()::nextBytes)) }
                        val requestHeaders = defaultSignedHeaders(headers, authorization.walletSignatureHeader).toMutableMap()
                        if (nonce != null) requestHeaders["X-Attestation-Nonce"] = nonce
                        val response =
                            transport.postJsonWithStatus(
                                baseUrl = baseUrl,
                                path = requestPath,
                                body = body,
                                headers = requestHeaders,
                                timeoutMillis = timeoutMillis,
                            )
                        if (attestation != null && nonce != null) {
                            val document = response.headers["x-attestation-document"]
                            try {
                                offCallerThread {
                                    attestation.verify(
                                        document = document,
                                        endorsementHeader = response.headers[AttestationEndorsement.HEADER],
                                        path = requestPath,
                                        signatureHeader = requestHeaders[OMSWalletEnvironment.walletSignatureHeaderName],
                                        requestBody = body,
                                        responseBody = response.body,
                                        nonce = nonce,
                                        minimumVersion = 2,
                                    )
                                }
                            } catch (exception: OMSWalletAttestationException) {
                                if (document != null || response.statusCode in 200..299) throw exception
                                throw unattestedHttpFailure(response.statusCode)
                            }
                        }
                        SignedResponse(authorization, response.statusCode, response.body)
                    }
                val answer =
                    offCallerThread {
                        observeSessionCredentialResponse(signed.authorization, endpoint, signed.statusCode, signed.body)
                    }
                WebRpcHttpResponse(signed.statusCode, signed.body) to answer
            }
        }

    /**
     * Sends a signed request, signing it again with a fresh nonce when WaaS answers 412, 7206
     * PreconditionFailed: its nonce was not above the last one (a concurrent request with a later
     * nonce reached WaaS first), or the account or wallet binding changed while it ran. Both end the
     * request before it takes effect, except on [NOT_RESENT_ON_PRECONDITION_FAILED], which are sent
     * once. After [REJECTED_NONCE_MAX_RETRIES] resends the last answer is returned as is.
     */
    private suspend fun resendingRejectedNonce(
        endpoint: String,
        send: suspend () -> SignedResponse,
    ): SignedResponse {
        if (endpoint in NOT_RESENT_ON_PRECONDITION_FAILED) return send()
        repeat(REJECTED_NONCE_MAX_RETRIES) { retry ->
            val response = send()
            if (!response.isRejectedNonce()) return response
            delay(REJECTED_NONCE_RESEND_BACKOFF_MILLIS shl retry)
        }
        return send()
    }

    /** Runs a step before the HTTP call starts, reporting its failure as [SignedRequestNotSentException]. */
    private suspend fun <T> beforeSend(step: suspend () -> T): T =
        try {
            step()
        } catch (throwable: CancellationException) {
            throw throwable
        } catch (throwable: SignedRequestNotSentException) {
            throw throwable
        } catch (throwable: Throwable) {
            throw SignedRequestNotSentException(throwable)
        }

    private fun SignedResponse.isRejectedNonce(): Boolean =
        statusCode == 412 && decodeWebRpcError(statusCode, body).errorKind == ErrorKind.PRECONDITION_FAILED

    /**
     * Signs and sends one request in its credential's turn (GetCredential is the refresh that
     * takes the turn itself), then reports an accepted or unauthorized session credential once the
     * turn is over so a background refresh can start.
     */
    private suspend fun queuedSignedRequest(
        owner: SessionOwner,
        endpoint: String,
        deadline: SignedRequestDeadline,
        block: suspend () -> Pair<WebRpcHttpResponse, SessionCredentialAnswer?>,
    ): WebRpcHttpResponse {
        val (response, answer) =
            if (endpoint == WaasApi.GetCredential.path) {
                block()
            } else {
                keyQueue.inTurn(offCallerThread { signingCredentialId(owner) }, deadline, block)
            }
        when (answer) {
            SessionCredentialAnswer.Accepted -> onSessionCredentialAccepted(owner)
            SessionCredentialAnswer.Unauthorized -> onSessionCredentialUnauthorized(owner)
            null -> Unit
        }
        return response
    }

    /**
     * Reports how WaaS answered a request signed with the wallet session's credential, or null
     * when there is nothing to follow up. A 7202 KeyNotFound or 7203 KeyExpired rejection ends the
     * session and fails the request as expired.
     */
    private fun observeSessionCredentialResponse(
        authorization: SignedRequestAuthorization,
        endpoint: String,
        statusCode: Int,
        body: String,
    ): SessionCredentialAnswer? {
        if (!authorization.usesSessionCredential) return null
        val isCredentialRead = endpoint == WaasApi.GetCredential.path
        if (statusCode in 200..299) {
            return if (isCredentialRead) null else SessionCredentialAnswer.Accepted
        }
        val error = decodeWebRpcError(statusCode, body)
        if (error.errorKind == ErrorKind.KEY_NOT_FOUND || error.errorKind == ErrorKind.KEY_EXPIRED) {
            // A guest session signs in again in the background: this request fails as sent, the session stays.
            if (onSessionCredentialRejected(authorization.credentialId)) return null
            throw OMSWalletSessionException(
                code = OMSWalletErrorCode.SessionExpired,
                message = "Wallet session expired",
                cause = error,
            )
        }
        // 7207 means a revoked credential or only a wallet access error; a credential read tells which.
        return if (!isCredentialRead && error.errorKind == ErrorKind.UNAUTHORIZED) SessionCredentialAnswer.Unauthorized else null
    }

    private fun resolveEndpoint(path: String): String =
        when {
            path.startsWith(WaasApi.basePath) -> path.removePrefix(WaasApi.basePath)
            path.startsWith("/") -> path
            else -> "/$path"
        }

    private fun defaultSignedHeaders(
        headers: Map<String, String>,
        walletSignatureHeader: String,
    ): Map<String, String> =
        linkedMapOf(
            OMSWalletEnvironment.accessKeyHeaderName to publishableKey(),
            "Accept" to "application/json",
            "Webrpc" to waasWebrpcHeaderValue,
            OMSWalletEnvironment.walletSignatureHeaderName to
                walletSignatureHeader.removePrefix(OMSWalletEnvironment.walletSignatureHeaderPrefix),
        ).apply {
            putAll(headers)
        }

    private fun defaultPublicHeaders(): Map<String, String> =
        mapOf(
            OMSWalletEnvironment.accessKeyHeaderName to publishableKey(),
            "Accept" to "application/json",
            "Webrpc" to waasWebrpcHeaderValue,
        )

    private companion object {
        // Mirrors the generated TypeScript/Swift WebrpcHeaderValue; the Kotlin target emits no
        // header constant, so the generator versions come from the WaasWalletClient.kt header.
        const val waasWebrpcHeaderValue =
            "webrpc@v0.47.0;kotlin@v0.47.0;waas@$WEBRPC_SCHEMA_VERSION"
    }
}
