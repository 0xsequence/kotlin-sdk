package technology.polygon.omswallet.utils

import org.junit.Assert.assertEquals
import org.junit.Test
import technology.polygon.omswallet.wallet.requireValidAddressChecksum

class OMSWalletAddressChecksumTest {
    @Test
    fun refusesOnlyMixedCaseAddressesWithAWrongEip55Checksum() {
        val specAddresses =
            listOf(
                "0x5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAed",
                "0xfB6916095ca1df60bB79Ce92cE3Ea74c37c5d359",
                "0xdbF03B407c01E7cD3CBea99509d93f8DDDC8C6FB",
                "0xD1220A0cf47c7B9Be7A2E6BA89F429762e7b9aDb",
            )
        val accepted =
            specAddresses +
                specAddresses.map { "0x" + it.drop(2).lowercase() } +
                specAddresses.map { "0x" + it.drop(2).uppercase() } +
                specAddresses.map { it.drop(2) } +
                specAddresses.map { "0X" + it.drop(2) } +
                listOf("0x5aAeb6", "not an address", "")
        val flipped = specAddresses.map { it.replaceFirst('a', 'A') }

        val refused =
            (accepted + flipped).filter { address ->
                runCatching { requireValidAddressChecksum(address, "to") }.isFailure
            }

        assertEquals(flipped, refused)
    }
}
