package technology.polygon.omswallet.wallet

import technology.polygon.omswallet.OMSWalletAttestationException
import technology.polygon.omswallet.OMSWalletAttestationPolicy

/**
 * Checks the attestation document WaaS returns for an attested request: sign-in, account linking
 * and wallet import. Production clients use [EnclaveAttestationCheck]; a client without one refuses
 * attested requests instead of sending them unattested.
 */
internal fun interface WaasAttestationCheck {
    fun verify(
        document: String?,
        endorsementHeader: String?,
        path: String,
        signatureHeader: String?,
        requestBody: String,
        responseBody: String,
        nonce: String,
        minimumVersion: Int,
    )
}

/**
 * Verifies AWS Nitro attestation documents. [policy] decides what trusts the enclave's PCR0: the
 * measurements [trustedPcr0s], an endorsement checked against [endorsement], or both.
 */
internal class EnclaveAttestationCheck(
    private val trustedPcr0s: Set<String>,
    val policy: OMSWalletAttestationPolicy = OMSWalletAttestationPolicy.Pinned,
    private val endorsement: EndorsementConfig? = null,
) : WaasAttestationCheck {
    override fun verify(
        document: String?,
        endorsementHeader: String?,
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
            policy = policy,
            endorsementHeader = endorsementHeader,
            endorsement = endorsement,
        )
    }
}
