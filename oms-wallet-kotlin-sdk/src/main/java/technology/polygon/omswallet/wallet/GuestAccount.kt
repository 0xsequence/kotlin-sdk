package technology.polygon.omswallet.wallet

import kotlinx.serialization.Serializable

/**
 * Signs with the session key or, while a guest session runs, the guest key. The guest key lives in
 * its own slot (its own Keystore alias and nonces) so normal sign-in and sign-out, which replace the
 * session key, never touch it: it is the guest's only way back to its wallets.
 */
internal class SlottedCredentialSigner(
    val main: CredentialSigner,
    val guest: CredentialSigner?,
) : CredentialSigner {
    /** Whether requests are signed with [guest]; changed only under the scope's lifecycle lock. */
    @Volatile
    var usesGuest: Boolean = false
        set(value) {
            check(!value || guest != null) { "No guest credential signer configured" }
            field = value
        }

    /** The key of the slot in use. */
    val current: CredentialSigner
        get() = if (usesGuest) checkNotNull(guest) else main

    override val signingAlgorithm: WalletSigningAlgorithm
        get() = current.signingAlgorithm

    override fun credentialId(): String = current.credentialId()

    override fun existingCredentialId(): String? = current.existingCredentialId()

    override fun nextNonce(): String = current.nextNonce()

    override fun sign(preimage: String): String = current.sign(preimage)

    override fun hasCredential(): Boolean = current.hasCredential()

    override fun clear() = current.clear()

    override fun clearIfCredentialId(credentialId: String) = current.clearIfCredentialId(credentialId)
}

/**
 * The guest's wallets, by wallet type wire value. A device identity owns at most one wallet per type,
 * and every one is kept: an upgrade links the account to all of them, and a re-auth binds them again.
 */
@Serializable
internal data class GuestAccountRecord(
    val version: Int,
    val projectId: String,
    val walletApiUrl: String,
    val walletIds: Map<String, String> = emptyMap(),
) {
    companion object {
        const val VERSION: Int = 1
    }
}

internal interface GuestAccountStore {
    fun load(): GuestAccountRecord?

    fun save(record: GuestAccountRecord)

    fun clear()
}
