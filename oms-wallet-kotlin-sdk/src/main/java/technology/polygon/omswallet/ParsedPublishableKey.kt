package technology.polygon.omswallet

import technology.polygon.omswallet.wallet.EndorsementConfig

/**
 * Service routing derived from an OMS publishable key.
 */
internal data class ParsedPublishableKey(
    val projectId: String,
    val walletApiUrl: String,
    val indexerGatewayUrl: String,
    val solanaIndexerGatewayUrl: String = "${walletApiUrl.trimEnd('/')}/v1/SolanaIndexerGateway/",
    val tronIndexerGatewayUrl: String = "${walletApiUrl.trimEnd('/')}/v1/TronIndexerGateway/",
    val walletImportTrustedPcr0s: Set<String>,
    /**
     * How an enclave release is endorsed for this environment; null where none is, and the
     * [OMSWalletAttestationPolicy.Council] and [OMSWalletAttestationPolicy.Both] policies then reject.
     */
    val endorsement: EndorsementConfig? = null,
)

/**
 * Parses an OMS publishable key into the project id and service URLs it routes to.
 *
 * @throws OMSWalletValidationException when [publishableKey] does not match a supported OMS key shape.
 */
internal fun parsePublishableKey(publishableKey: String): ParsedPublishableKey {
    if (publishableKey.trimStart().startsWith("sk_")) {
        throw invalidPublishableKey(", got a secret key. Secret keys belong on a server only.")
    }
    if (publishableKey.any { it.isWhitespace() }) throw invalidPublishableKey()
    val route =
        publishableKeyRoutes.firstOrNull { route ->
            publishableKey.startsWith(route.prefix)
        } ?: throw invalidPublishableKey()
    val keyParts = publishableKey.removePrefix(route.prefix).split('_')
    if (keyParts.size != 2 || keyParts.any { it.isEmpty() }) {
        throw invalidPublishableKey()
    }
    return ParsedPublishableKey(
        projectId = "prj_${keyParts[0]}",
        walletApiUrl = route.apiUrl,
        indexerGatewayUrl = "${route.apiUrl}/v1/IndexerGateway/",
        solanaIndexerGatewayUrl = "${route.apiUrl}/v1/SolanaIndexerGateway/",
        tronIndexerGatewayUrl = "${route.apiUrl}/v1/TronIndexerGateway/",
        walletImportTrustedPcr0s = route.walletImportTrustedPcr0s,
        endorsement = route.endorsement,
    )
}

private data class PublishableKeyRoute(
    val prefix: String,
    val apiUrl: String,
    val walletImportTrustedPcr0s: Set<String>,
    val endorsement: EndorsementConfig? = null,
)

// Measurements are pinned to the deployed WaaS builds. Production measurements are published in
// WaaS GitHub releases; Staging can advance between releases. During rotation, publish an SDK that
// trusts both measurements before deploying the replacement, then remove the retired measurement.
private val debugWalletImportPcr0s = setOf("0".repeat(96))

// v1.3.0 is the first release whose attestations are `Sequence/2`, which sign-in requires, so no
// earlier measurement is trusted.
private val stagingWalletImportPcr0s =
    setOf(
        // v1.3.0+next
        "982d091f57a360e79219dfdd5fcb469318766702127cc546eee8bd7b5e275c99ab12ebc3dba91d01e8de6bc862761485",
    )
private val productionWalletImportPcr0s =
    setOf(
        // v1.3.0
        "c2f51e0dfe9032b98e6d8ce242aeafde599bb10b3814a1b399c50c30700cd09632da5f9f097f2c4626f8a1a2f66905a9",
    )

// Trusted third parties sign `waas-endorsement/1;release="<release>";pcr0="<hex>"`, and the council
// policies accept a PCR0 that enough of them signed. Production has three parties and needs two of
// them, over a release named `vMAJOR.MINOR.PATCH`. Staging has one key and needs it, over a release
// named `vMAJOR.MINOR.PATCH+next`, so neither accepts the other's endorsement whoever signed it.
// Development runs debug enclaves and has no endorsement.
//
// `ttps` has one entry per party, holding its P-384 public keys as lowercase hex of the
// uncompressed point; a party has more than one key only while it rotates, and no key may appear
// twice. No key exists yet, so both lists are empty and those policies reject everywhere. Adding
// keys must not change a threshold: it is set here, never worked out from the number of keys.
private val stagingEndorsement = EndorsementConfig(ttps = emptyList(), threshold = 1, releaseSuffix = "+next")
private val productionEndorsement = EndorsementConfig(ttps = emptyList(), threshold = 2, releaseSuffix = "")

private val publishableKeyRoutes =
    listOf(
        PublishableKeyRoute("pk_dev_sdbx_", "https://sandbox-api.dev.polygon-dev.technology", debugWalletImportPcr0s),
        PublishableKeyRoute("pk_dev_live_", "https://api.dev.polygon-dev.technology", debugWalletImportPcr0s),
        PublishableKeyRoute("pk_stg_sdbx_", "https://sandbox-api.stg.polygon-dev.technology", stagingWalletImportPcr0s, stagingEndorsement),
        PublishableKeyRoute("pk_stg_live_", "https://api.stg.polygon-dev.technology", stagingWalletImportPcr0s, stagingEndorsement),
        PublishableKeyRoute("pk_sdbx_", "https://sandbox-api.polygon.technology", productionWalletImportPcr0s, productionEndorsement),
        PublishableKeyRoute("pk_live_", "https://api.polygon.technology", productionWalletImportPcr0s, productionEndorsement),
    )

private fun invalidPublishableKey(detail: String = "."): OMSWalletValidationException =
    OMSWalletValidationException(
        message = "Invalid publishableKey: expected pk_sdbx_... or pk_live_... from the OMS Dashboard$detail",
    )
