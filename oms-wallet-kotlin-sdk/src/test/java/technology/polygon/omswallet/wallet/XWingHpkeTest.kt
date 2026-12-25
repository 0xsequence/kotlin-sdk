package technology.polygon.omswallet.wallet

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.pqc.crypto.xwing.XWingKEMExtractor
import org.bouncycastle.pqc.crypto.xwing.XWingKeyGenerationParameters
import org.bouncycastle.pqc.crypto.xwing.XWingKeyPairGenerator
import org.bouncycastle.pqc.crypto.xwing.XWingPrivateKeyParameters
import org.bouncycastle.pqc.crypto.xwing.XWingPublicKeyParameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import technology.polygon.omswallet.utils.OMSWalletHex
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class XWingHpkeTest {
    private val vectors =
        Json
            .parseToJsonElement(
                requireNotNull(javaClass.classLoader?.getResource("fixtures/x-wing-hpke-vectors.json")).readText(),
            ).jsonObject["vectors"]!!
            .jsonArray
            .map { it.jsonObject }

    @Test
    fun encapsulatesGoXWingVectors() {
        vectors.forEach { vector ->
            val encapsulated =
                org.bouncycastle.pqc.crypto.xwing
                    .XWingKEMGenerator(FixedRandom(vector.hex("ikmE")))
                    .generateEncapsulated(XWingPublicKeyParameters(vector.hex("pkRm")))

            assertArrayEquals(vector.hex("enc"), encapsulated.encapsulation)
            assertArrayEquals(vector.hex("shared_secret"), encapsulated.secret)
        }
    }

    @Test
    fun sealsGoXWingHkdfSha256Vector() {
        val vector = vectors.single { it["kdf_id"]!!.jsonPrimitive.int == 1 }
        assertEquals(3, vector["aead_id"]!!.jsonPrimitive.int)

        val (key, baseNonce) =
            XWingHpke.keySchedule(vector.hex("shared_secret"), XWingHpke.Aead.ChaCha20Poly1305, vector.hex("info"))
        assertArrayEquals(vector.hex("key"), key)
        assertArrayEquals(vector.hex("base_nonce"), baseNonce)

        val (enc, ciphertext) =
            XWingHpke.seal(
                recipientPublicKey = vector.hex("pkRm"),
                plaintext = vector.hex("pt"),
                aead = XWingHpke.Aead.ChaCha20Poly1305,
                random = FixedRandom(vector.hex("ikmE")),
                info = vector.hex("info"),
                aad = vector.hex("aad"),
            )
        assertArrayEquals(vector.hex("enc"), enc)
        assertArrayEquals(vector.hex("ct"), ciphertext)
    }

    @Test
    fun walletImportSealOpensWithXWingAes256GcmReceiver() {
        val keyPair = XWingKeyPairGenerator().apply { init(XWingKeyGenerationParameters(SecureRandom())) }.generateKeyPair()
        val publicKey = (keyPair.public as XWingPublicKeyParameters).encoded
        val plaintext = ("0x" + "11".repeat(32)).toByteArray()

        val (enc, ciphertext) = WalletImportCrypto.sealXWingAes256Gcm(publicKey, plaintext)

        assertEquals(1120, enc.size)
        val sharedSecret = XWingKEMExtractor(keyPair.private as XWingPrivateKeyParameters).extractSecret(enc)
        val (key, nonce) = XWingHpke.keySchedule(sharedSecret, XWingHpke.Aead.Aes256Gcm, byteArrayOf())
        val opened =
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                doFinal(ciphertext)
            }
        assertArrayEquals(plaintext, opened)
    }

    @Test
    fun walletImportSealRefusesKeysThatAreNotXWing() {
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                WalletImportCrypto.sealXWingAes256Gcm(ByteArray(91), ByteArray(32))
            }
        assertEquals("recipient publicKey is not an X-Wing public key", error.message)
    }

    private fun JsonObject.hex(field: String): ByteArray = OMSWalletHex.decode(this[field]!!.jsonPrimitive.content)

    /** Hands out the vector's ikmE in order: ML-KEM encapsulation randomness first, then the X25519 ephemeral key. */
    private class FixedRandom(
        private val bytes: ByteArray,
    ) : SecureRandom() {
        private var offset = 0

        override fun nextBytes(output: ByteArray) {
            check(offset + output.size <= bytes.size) { "vector randomness exhausted" }
            bytes.copyInto(output, 0, offset, offset + output.size)
            offset += output.size
        }
    }
}
