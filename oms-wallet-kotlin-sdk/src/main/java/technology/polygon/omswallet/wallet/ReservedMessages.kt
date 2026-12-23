package technology.polygon.omswallet.wallet

/** OMS Wallet derives keys from signatures over messages with this prefix, so apps cannot have them signed. */
private const val RESERVED_MESSAGE_PREFIX = "OMS Wallet reserved message:"

private val reservedPrefixHex = RESERVED_MESSAGE_PREFIX.toByteArray().joinToString("") { "%02x".format(it) }

/** Throws if [message], or the bytes it hex-encodes, start with the reserved prefix. */
@JvmSynthetic
internal fun requireUnreservedMessage(message: String) {
    val hex = message.removePrefix("0x")
    val hexEncoded =
        hex != message &&
            hex.length % 2 == 0 &&
            hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } &&
            hex.startsWith(reservedPrefixHex, ignoreCase = true)
    require(!message.startsWith(RESERVED_MESSAGE_PREFIX) && !hexEncoded) {
        "Messages that start with \"$RESERVED_MESSAGE_PREFIX\" are reserved for OMS Wallet"
    }
}
