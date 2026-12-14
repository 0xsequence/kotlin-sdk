package technology.polygon.omswallet.wallet

import technology.polygon.omswallet.OMSWalletAttestationException

/**
 * Checks the attestation document WaaS returns for an attested request: sign-in, account linking
 * and wallet import. Production clients use [PinnedAttestationCheck]; a client without one refuses
 * attested requests instead of sending them unattested.
 */
internal fun interface WaasAttestationCheck {
    fun verify(
        document: String?,
        path: String,
        signatureHeader: String?,
        requestBody: String,
        responseBody: String,
        nonce: String,
        minimumVersion: Int,
    )
}

/** Verifies AWS Nitro attestation documents against the enclave measurements [trustedPcr0s]. */
internal class PinnedAttestationCheck(
    private val trustedPcr0s: Set<String>,
) : WaasAttestationCheck {
    override fun verify(
        document: String?,
        path: String,
        signatureHeader: String?,
        requestBody: String,
        responseBody: String,
        nonce: String,
        minimumVersion: Int,
    ) {
        AttestationVerifier.verify(
            encodedDocument =
                document ?: throw OMSWalletAttestationException(message = "WaaS response is missing its attestation document"),
            method = "POST",
            path = path,
            signatureHeader = signatureHeader,
            requestBody = requestBody,
            responseBody = responseBody,
            nonce = nonce,
            trustedPcr0s = trustedPcr0s,
            minimumVersion = minimumVersion,
        )
    }
}
