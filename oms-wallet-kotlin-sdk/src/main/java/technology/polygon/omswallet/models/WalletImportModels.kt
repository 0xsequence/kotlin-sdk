package technology.polygon.omswallet.models

/** HPKE cipher suites accepted by the wallet-import transport. */
enum class WalletImportCipherSuite(
    val wireValue: String,
) {
    X25519Sha256Aes256Gcm("x25519-sha256-aes256gcm"),
    X25519Sha256ChaCha20Poly1305("x25519-sha256-chacha20poly1305"),
    P256Sha256Aes256Gcm("p256-sha256-aes256gcm"),
    P256Sha256ChaCha20Poly1305("p256-sha256-chacha20poly1305"),

    /** HPKE X-Wing (ML-KEM-768 + X25519), HKDF-SHA256, AES-256-GCM: the suite `importWallet` seals with. */
    MlKem768X25519Sha256Aes256Gcm("mlkem768-x25519-sha256-aes256gcm"),

    /** HPKE X-Wing (ML-KEM-768 + X25519), HKDF-SHA256, ChaCha20-Poly1305. */
    MlKem768X25519Sha256ChaCha20Poly1305("mlkem768-x25519-sha256-chacha20poly1305"),
}

/** Plaintext private-key input for high-level wallet import. */
sealed interface WalletImportPrivateKey {
    val walletType: WalletType

    /** Ethereum private key supplied as hexadecimal text. */
    data class Ethereum(
        val value: String,
    ) : WalletImportPrivateKey {
        override val walletType: WalletType = WalletType.Ethereum

        /** Redacted so the key does not reach logs or crash reports. */
        override fun toString(): String = "Ethereum(value=<redacted>)"
    }

    /** Ethereum private key supplied as 32 raw bytes. */
    class EthereumBytes(
        val value: ByteArray,
    ) : WalletImportPrivateKey {
        override val walletType: WalletType = WalletType.Ethereum
    }

    /** Tron (secp256k1) private key supplied as hexadecimal text. */
    data class Tron(
        val value: String,
    ) : WalletImportPrivateKey {
        override val walletType: WalletType = WalletType.Tron

        /** Redacted so the key does not reach logs or crash reports. */
        override fun toString(): String = "Tron(value=<redacted>)"
    }

    /** Tron (secp256k1) private key supplied as 32 raw bytes. */
    class TronBytes(
        val value: ByteArray,
    ) : WalletImportPrivateKey {
        override val walletType: WalletType = WalletType.Tron
    }

    /** Solana seed or keypair supplied as base58 text. */
    data class Solana(
        val value: String,
    ) : WalletImportPrivateKey {
        override val walletType: WalletType = WalletType.Solana

        /** Redacted so the key does not reach logs or crash reports. */
        override fun toString(): String = "Solana(value=<redacted>)"
    }

    /** Solana seed or keypair supplied as 32 or 64 raw bytes. */
    class SolanaBytes(
        val value: ByteArray,
    ) : WalletImportPrivateKey {
        override val walletType: WalletType = WalletType.Solana
    }
}

/** Attested public key returned for an advanced wallet-import encryption flow. */
data class WalletImportRecipientKey(
    val keyId: String,
    val cipherSuite: WalletImportCipherSuite,
    val publicKey: String,
)

/** Caller-encrypted private-key material accepted by advanced wallet import. */
data class EncryptedWalletImportKeyMaterial(
    val keyId: String,
    val cipherSuite: WalletImportCipherSuite,
    val encapsulatedKey: String,
    val ciphertext: String,
)
