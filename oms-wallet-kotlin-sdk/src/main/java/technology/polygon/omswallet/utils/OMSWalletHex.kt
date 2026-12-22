package technology.polygon.omswallet.utils

import org.bouncycastle.util.encoders.Hex

internal object OMSWalletHex {
    private val hexPattern = Regex("[0-9a-fA-F]*")

    fun encode(bytes: ByteArray): String = "0x${encodeNoPrefix(bytes)}"

    fun encodeNoPrefix(bytes: ByteArray): String = Hex.toHexString(bytes)

    fun decode(value: String): ByteArray {
        val hex = value.removePrefix("0x").removePrefix("0X")
        require(hex.length % 2 == 0) { "Hex value must have an even number of characters" }
        require(hexPattern.matches(hex)) { "Invalid hex character" }
        return Hex.decode(hex)
    }
}
