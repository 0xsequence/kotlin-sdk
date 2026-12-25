package technology.polygon.omswallet.utils

import org.bouncycastle.util.encoders.Base64

internal object OMSWalletBase64Url {
    private val urlSafeAlphabet = Regex("[A-Za-z0-9_-]*")

    fun encodeNoPadding(bytes: ByteArray): String =
        Base64
            .toBase64String(bytes)
            .trimEnd('=')
            .replace('+', '-')
            .replace('/', '_')

    /** Accepts any amount of trailing padding; Bouncy Castle would skip whitespace, so it is refused here. */
    fun decode(value: String): ByteArray {
        val encoded = value.trimEnd('=')
        require(urlSafeAlphabet.matches(encoded)) { "Invalid Base64 URL character" }
        require(encoded.length % 4 != 1) { "Invalid Base64 URL length" }
        val standard = encoded.replace('-', '+').replace('_', '/')
        return Base64.decode(standard.padEnd((standard.length + 3) / 4 * 4, '='))
    }
}
