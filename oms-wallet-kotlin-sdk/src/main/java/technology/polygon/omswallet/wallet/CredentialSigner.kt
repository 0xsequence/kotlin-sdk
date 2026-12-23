package technology.polygon.omswallet.wallet

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import technology.polygon.omswallet.OMSWalletStorageException

@Serializable(with = WalletSigningAlgorithmSerializer::class)
internal enum class WalletSigningAlgorithm(
    val wireValue: String,
) {
    ECDSA_P256_SHA256("ecdsa-p256-sha256"),
    UNKNOWN_DEFAULT("UNKNOWN_DEFAULT"),
    ;

    companion object {
        fun fromWireValue(value: String): WalletSigningAlgorithm = values().find { it.wireValue == value } ?: UNKNOWN_DEFAULT
    }
}

internal object WalletSigningAlgorithmSerializer : KSerializer<WalletSigningAlgorithm> {
    override val descriptor: SerialDescriptor = String.serializer().descriptor

    override fun serialize(
        encoder: Encoder,
        value: WalletSigningAlgorithm,
    ) {
        encoder.encodeString(value.wireValue)
    }

    override fun deserialize(decoder: Decoder): WalletSigningAlgorithm = WalletSigningAlgorithm.fromWireValue(decoder.decodeString())
}

internal interface CredentialSigner {
    val signingAlgorithm: WalletSigningAlgorithm

    fun credentialId(): String

    fun existingCredentialId(): String?

    fun nextNonce(): String

    fun sign(preimage: String): String

    fun hasCredential(): Boolean

    fun clear()

    /**
     * Deletes the key only while it is [credentialId], for a session that ended on its own: a key a
     * newer sign-in stored meanwhile is kept, and so is the nonce, whose later values only need to keep
     * increasing.
     */
    fun clearIfCredentialId(credentialId: String) {
        if (existingCredentialId()?.equals(credentialId, ignoreCase = true) == true) clear()
    }
}

/** Reports every failure to create, read, use or delete the key of [signer] as the storage error. */
internal class StorageErrorCredentialSigner(
    private val signer: CredentialSigner,
) : CredentialSigner {
    override val signingAlgorithm: WalletSigningAlgorithm get() = signer.signingAlgorithm

    override fun credentialId(): String = stored("Failed to create the wallet signing key") { signer.credentialId() }

    override fun existingCredentialId(): String? = stored(READ_FAILED) { signer.existingCredentialId() }

    override fun nextNonce(): String = stored("Failed to persist the request nonce") { signer.nextNonce() }

    override fun sign(preimage: String): String = stored("Failed to sign with the wallet signing key") { signer.sign(preimage) }

    override fun hasCredential(): Boolean = stored(READ_FAILED) { signer.hasCredential() }

    override fun clear() = stored(DELETE_FAILED) { signer.clear() }

    override fun clearIfCredentialId(credentialId: String) = stored(DELETE_FAILED) { signer.clearIfCredentialId(credentialId) }

    private inline fun <T> stored(
        message: String,
        use: () -> T,
    ): T =
        try {
            use()
        } catch (throwable: Exception) {
            throw OMSWalletStorageException(message = message, cause = throwable)
        }

    private companion object {
        const val READ_FAILED = "Failed to read the wallet signing key"
        const val DELETE_FAILED = "Failed to delete the wallet signing key"
    }
}

internal object MissingCredentialSigner : CredentialSigner {
    override val signingAlgorithm: WalletSigningAlgorithm = WalletSigningAlgorithm.UNKNOWN_DEFAULT

    override fun credentialId(): String = throw missingCredentialSigner()

    override fun existingCredentialId(): String? = null

    override fun nextNonce(): String = throw missingCredentialSigner()

    override fun sign(preimage: String): String = throw missingCredentialSigner()

    override fun hasCredential(): Boolean = false

    override fun clear() = Unit

    private fun missingCredentialSigner(): IllegalStateException = IllegalStateException("No OMS Wallet credential signer configured")
}
