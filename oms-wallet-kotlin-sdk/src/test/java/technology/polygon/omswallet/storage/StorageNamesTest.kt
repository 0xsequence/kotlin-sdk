package technology.polygon.omswallet.storage

import org.junit.Assert.assertEquals
import org.junit.Test
import technology.polygon.omswallet.parsePublishableKey

/** These names hold sessions, keys and guest records on devices; a change signs people out. */
class StorageNamesTest {
    @Test
    fun aLiveKeysStorageNamesAreStable() =
        assertNames("pk_live_project_key", "b707e4d47aec16577e6bdb555ecf56134ae351440b4271b86eddb40a32cd333a")

    @Test
    fun aSandboxKeysStorageNamesAreStable() =
        assertNames("pk_sdbx_project_key", "1e8ed70008e96005919dc6fc6c57c4bae05a7431bda0d2f53771b3bf7880156b")

    private fun assertNames(
        publishableKey: String,
        scope: String,
    ) {
        val names = StorageNames(parsePublishableKey(publishableKey))

        assertEquals(scope, names.scope)
        assertEquals("oms-wallet-session-$scope.json", names.sessionFile)
        assertEquals("oms-wallet-oidc-redirect-auth-$scope.json", names.oidcRedirectAuthFile)
        assertEquals("oms-wallet-guest-$scope.json", names.guestAccountFile)
        assertEquals("oms-wallet-credential-$scope", names.credentialKeyAlias)
        assertEquals("oms-wallet-credential-nonces-$scope", names.credentialNonceStore)
        assertEquals("oms-wallet-credential-$scope-guest", names.guestCredentialKeyAlias)
        assertEquals("oms-wallet-credential-nonces-$scope-guest", names.guestCredentialNonceStore)
    }
}
