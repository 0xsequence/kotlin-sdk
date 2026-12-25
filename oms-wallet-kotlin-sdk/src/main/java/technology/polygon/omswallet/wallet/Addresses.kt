package technology.polygon.omswallet.wallet

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.crypto.digests.KeccakDigest
import technology.polygon.omswallet.network.OMSWalletJson
import technology.polygon.omswallet.session.walletAddress

/** Shape-only `0x` + 40 hex check; EIP-55 checksum casing is not enforced. */
@JvmSynthetic
internal fun String.isEthereumHexAddress(): Boolean = length == 42 && startsWith("0x") && drop(2).all { it.digitToIntOrNull(16) != null }

@JvmSynthetic
internal fun requireEvmWalletAddress(walletAddress: String) {
    require(walletAddress.isEthereumHexAddress()) { "walletAddress is not a valid EVM address: $walletAddress" }
}

/**
 * Throws if [value] is a mixed-case EVM address whose casing is not its EIP-55 checksum. All other
 * strings pass, including single-case addresses and strings that are not addresses.
 */
@JvmSynthetic
internal fun requireValidAddressChecksum(
    value: String,
    field: String,
) {
    val digits = if (value.startsWith("0x") || value.startsWith("0X")) value.substring(2) else value
    if (digits.length != 40 || !digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return
    if (digits.none { it in 'a'..'f' } || digits.none { it in 'A'..'F' }) return

    val lowercase = digits.lowercase()
    val keccak = KeccakDigest(256)
    keccak.update(lowercase.toByteArray(Charsets.US_ASCII), 0, lowercase.length)
    val hash = ByteArray(keccak.digestSize).also { keccak.doFinal(it, 0) }
    val checksummed =
        lowercase
            .mapIndexed { index, digit ->
                val nibble = (hash[index / 2].toInt() shr if (index % 2 == 0) 4 else 0) and 0x0f
                if (nibble >= 8) digit.uppercaseChar() else digit
            }.joinToString("")
    require(digits == checksummed) {
        "$field is not a valid address: the checksum of $value does not match. Copy the address again from its source."
    }
}

/** Applies [requireValidAddressChecksum] to every address in a contract call argument. */
internal fun requireValidAbiAddressChecksums(
    type: String,
    value: JsonElement,
    field: String,
) {
    when {
        type == "tuple" -> {
            (value as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach { child ->
                val childType = (child["type"] as? JsonPrimitive)?.content ?: return@forEach
                requireValidAbiAddressChecksums(childType, child["value"] ?: return@forEach, field)
            }
        }

        type == "tuple[]" -> {
            (value as? JsonArray)?.forEach { requireValidAbiAddressChecksums("tuple", it, field) }
        }

        type == "address" || type.startsWith("address[") -> {
            if (value is JsonArray) {
                value.forEach { requireValidAbiAddressChecksums(type, it, field) }
            } else if (value is JsonPrimitive && value.isString) {
                // WaaS also reads an address array from a string that holds a JSON array.
                val array =
                    value.content
                        .takeIf { type != "address" && it.trimStart().startsWith("[") }
                        ?.let { runCatching { OMSWalletJson.json.parseToJsonElement(it) }.getOrNull() as? JsonArray }
                if (array != null) {
                    requireValidAbiAddressChecksums(type, array, field)
                } else {
                    requireValidAddressChecksum(value.content, field)
                }
            }
        }
    }
}
