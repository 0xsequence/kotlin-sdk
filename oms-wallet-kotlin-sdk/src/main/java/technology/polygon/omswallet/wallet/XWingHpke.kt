package technology.polygon.omswallet.wallet

import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.pqc.crypto.xwing.XWingKEMGenerator
import org.bouncycastle.pqc.crypto.xwing.XWingPublicKeyParameters
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Single-shot HPKE (RFC 9180) base-mode sender with the X-Wing KEM (0x647a) and HKDF-SHA256.
 *
 * Bouncy Castle provides the X-Wing KEM but its HPKE class does not offer it, so the key schedule
 * is written out here. `XWingHpkeTest` replays Go's crypto/hpke X-Wing vector through it.
 */
internal object XWingHpke {
    enum class Aead(
        val id: Int,
    ) {
        Aes256Gcm(0x0002),
        ChaCha20Poly1305(0x0003),
    }

    private const val KEM_ID = 0x647a
    private const val KDF_HKDF_SHA256 = 0x0001
    private const val KEY_LENGTH = 32
    private const val NONCE_LENGTH = 12
    private const val TAG_BITS = 128
    private val hpkeVersion = "HPKE-v1".toByteArray(Charsets.US_ASCII)

    /** Returns enc (ML-KEM ciphertext followed by the X25519 ephemeral key) to the sealed plaintext. */
    fun seal(
        recipientPublicKey: ByteArray,
        plaintext: ByteArray,
        aead: Aead,
        random: SecureRandom,
        info: ByteArray = byteArrayOf(),
        aad: ByteArray = byteArrayOf(),
    ): Pair<ByteArray, ByteArray> {
        val encapsulated = XWingKEMGenerator(random).generateEncapsulated(XWingPublicKeyParameters(recipientPublicKey))
        val sharedSecret = encapsulated.secret
        val (key, nonce) = keySchedule(sharedSecret, aead, info)
        sharedSecret.fill(0)
        try {
            val cipher =
                when (aead) {
                    Aead.Aes256Gcm -> GCMBlockCipher.newInstance(AESEngine.newInstance())
                    Aead.ChaCha20Poly1305 -> ChaCha20Poly1305()
                }
            cipher.init(true, AEADParameters(KeyParameter(key), TAG_BITS, nonce, aad))
            val ciphertext = ByteArray(cipher.getOutputSize(plaintext.size))
            val written = cipher.processBytes(plaintext, 0, plaintext.size, ciphertext, 0)
            cipher.doFinal(ciphertext, written)
            return encapsulated.encapsulation to ciphertext
        } finally {
            key.fill(0)
        }
    }

    /** RFC 9180 base-mode KeySchedule: returns key to base_nonce for the X-Wing suite with [aead]. */
    fun keySchedule(
        sharedSecret: ByteArray,
        aead: Aead,
        info: ByteArray,
    ): Pair<ByteArray, ByteArray> {
        val suiteId =
            "HPKE".toByteArray(Charsets.US_ASCII) + i2osp2(KEM_ID) + i2osp2(KDF_HKDF_SHA256) + i2osp2(aead.id)
        val pskIdHash = labeledExtract(suiteId, byteArrayOf(), "psk_id_hash", byteArrayOf())
        val infoHash = labeledExtract(suiteId, byteArrayOf(), "info_hash", info)
        val context = byteArrayOf(0x00) + pskIdHash + infoHash
        val secret = labeledExtract(suiteId, sharedSecret, "secret", byteArrayOf())
        try {
            // Single-shot: the only message uses sequence number 0, so its nonce is base_nonce itself.
            return labeledExpand(suiteId, secret, "key", context, KEY_LENGTH) to
                labeledExpand(suiteId, secret, "base_nonce", context, NONCE_LENGTH)
        } finally {
            secret.fill(0)
        }
    }

    private fun labeledExtract(
        suiteId: ByteArray,
        salt: ByteArray,
        label: String,
        ikm: ByteArray,
    ): ByteArray = hmac(salt, hpkeVersion + suiteId + label.toByteArray(Charsets.US_ASCII) + ikm)

    private fun labeledExpand(
        suiteId: ByteArray,
        prk: ByteArray,
        label: String,
        info: ByteArray,
        length: Int,
    ): ByteArray {
        // HKDF-Expand with one HMAC block, enough for the 32-byte key and 12-byte nonce.
        check(length <= 32)
        val labeledInfo = i2osp2(length) + hpkeVersion + suiteId + label.toByteArray(Charsets.US_ASCII) + info
        return hmac(prk, labeledInfo + byteArrayOf(0x01)).copyOf(length)
    }

    private fun hmac(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        // HKDF-Extract with an empty salt uses a block of zeros as the HMAC key (RFC 5869).
        mac.init(SecretKeySpec(if (key.isEmpty()) ByteArray(32) else key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun i2osp2(value: Int): ByteArray = byteArrayOf((value ushr 8).toByte(), value.toByte())
}
