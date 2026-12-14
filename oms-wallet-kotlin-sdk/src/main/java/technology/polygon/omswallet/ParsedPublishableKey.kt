package technology.polygon.omswallet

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
)

/**
 * Parses an OMS publishable key into the project id and service URLs it routes to.
 *
 * @throws OMSWalletValidationException when [publishableKey] does not match a supported OMS key shape.
 */
internal fun parsePublishableKey(publishableKey: String): ParsedPublishableKey {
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
    )
}

private data class PublishableKeyRoute(
    val prefix: String,
    val apiUrl: String,
    val walletImportTrustedPcr0s: Set<String>,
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

private val publishableKeyRoutes =
    listOf(
        PublishableKeyRoute("pk_dev_sdbx_", "https://sandbox-api.dev.polygon-dev.technology", debugWalletImportPcr0s),
        PublishableKeyRoute("pk_dev_live_", "https://api.dev.polygon-dev.technology", debugWalletImportPcr0s),
        PublishableKeyRoute("pk_stg_sdbx_", "https://sandbox-api.stg.polygon-dev.technology", stagingWalletImportPcr0s),
        PublishableKeyRoute("pk_stg_live_", "https://api.stg.polygon-dev.technology", stagingWalletImportPcr0s),
        PublishableKeyRoute("pk_sdbx_", "https://sandbox-api.polygon.technology", productionWalletImportPcr0s),
        PublishableKeyRoute("pk_live_", "https://api.polygon.technology", productionWalletImportPcr0s),
    )

private fun invalidPublishableKey(): OMSWalletValidationException = OMSWalletValidationException(message = "Invalid publishableKey.")
