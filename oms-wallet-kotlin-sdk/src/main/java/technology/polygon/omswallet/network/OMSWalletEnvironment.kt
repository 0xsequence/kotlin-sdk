package technology.polygon.omswallet.network

import java.net.URI

internal data class OMSWalletEnvironment(
    val walletApiUrl: String,
    val indexerGatewayUrl: String,
    val solanaIndexerGatewayUrl: String = "${walletApiUrl.trimEnd('/')}/v1/SolanaIndexerGateway/",
    val tronIndexerGatewayUrl: String = "${walletApiUrl.trimEnd('/')}/v1/TronIndexerGateway/",
) {
    internal fun walletApiBaseUrl(): String {
        val uri = URI(walletApiUrl)
        return "${uri.scheme}://${uri.rawAuthority}"
    }

    companion object {
        internal const val accessKeyHeaderName: String = "Api-Key"
        internal const val walletSignatureHeaderName: String = "OMS-Wallet-Signature"
        internal const val walletSignatureHeaderPrefix: String = "$walletSignatureHeaderName: "
    }
}
