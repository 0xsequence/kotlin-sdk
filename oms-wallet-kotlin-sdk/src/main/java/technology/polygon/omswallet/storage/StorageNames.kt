package technology.polygon.omswallet.storage

import technology.polygon.omswallet.network.OMSWalletEnvironment
import technology.polygon.omswallet.parsePublishableKey
import java.net.URI
import java.security.MessageDigest

/**
 * Every persisted name of one session. Changing any of them signs out everyone who is signed in.
 *
 * The scope is the wallet API origin and the project, not the publishable key itself.
 */
internal class StorageNames(
    projectId: String,
    environment: OMSWalletEnvironment,
) {
    val scope: String = sha256Hex("${normalizedOrigin(environment.walletApiUrl)}\u0000$projectId")
    val sessionFile: String = "oms-wallet-session-$scope.json"
    val oidcRedirectAuthFile: String = "oms-wallet-oidc-redirect-auth-$scope.json"
    val guestAccountFile: String = "oms-wallet-guest-$scope.json"
    val credentialKeyAlias: String = "oms-wallet-credential-$scope"
    val credentialNonceStore: String = "oms-wallet-credential-nonces-$scope"

    // The guest key has its own alias and nonces: signing in or out never replaces it.
    val guestCredentialKeyAlias: String = "$credentialKeyAlias-guest"
    val guestCredentialNonceStore: String = "$credentialNonceStore-guest"

    companion object {
        fun fromPublishableKey(publishableKey: String): StorageNames =
            StorageNames(
                projectId = parsePublishableKey(publishableKey).projectId,
                environment = OMSWalletEnvironment.fromPublishableKey(publishableKey),
            )

        private fun sha256Hex(source: String): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(source.toByteArray(Charsets.UTF_8))
                .joinToString(separator = "") { "%02x".format(it) }

        private fun normalizedOrigin(url: String): String {
            val uri = URI(url)
            return URI(uri.scheme?.lowercase(), uri.userInfo, uri.host?.lowercase(), uri.port, null, null, null).toString()
        }
    }
}
