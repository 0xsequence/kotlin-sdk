package technology.polygon.omswallet.wallet

import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.crypto.digests.SHA384Digest
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import technology.polygon.omswallet.OMSWalletAttestationException
import java.math.BigInteger

/**
 * How one environment's endorsements are checked. Each is a constant of the SDK: nothing in it may
 * come from the header, the server or a caller's option.
 *
 * [ttps] has one entry per trusted third party, holding its P-384 public keys as lowercase hex of
 * the uncompressed point; it has more than one key only while it rotates. [threshold] is the number
 * of distinct trusted third parties that must each have signed the release, never derived from
 * [ttps]. [releaseSuffix] is what follows `vMAJOR.MINOR.PATCH` in this environment's release names,
 * `""` for none; it is in the signed message, so an endorsement for one environment is not one for
 * another.
 */
internal data class EndorsementConfig(
    val ttps: List<List<String>>,
    val threshold: Int,
    val releaseSuffix: String,
)

/**
 * Verifies the `X-Attestation-Endorsement` response header: trusted third parties' signatures over
 * an enclave release. The host proxy adds the header, not the enclave, so it is untrusted:
 * everything in it is checked against the configured keys.
 */
internal object AttestationEndorsement {
    /** Response header name, lowercase as the transport stores headers. */
    const val HEADER = "x-attestation-endorsement"

    private const val MAX_SIGNATURES = 8
    private val releasePattern = Regex("v(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)")

    // A byte sequence holding exactly 96 bytes in standard base64, which has no padding at that length.
    private val signaturePattern = Regex(":[A-Za-z0-9+/]{128}:")
    private val keyPattern = Regex("04[0-9a-f]{192}")
    private val pcr0Pattern = Regex("[0-9a-f]{96}")
    private val memberSeparator = Regex("[ \t]*,[ \t]*")
    private val memberPattern = Regex("([a-z]+)=(.+)")
    private val stringPattern = Regex("\"([^\"\\\\]*)\"")
    private val innerListPattern = Regex("\\( *(.*?) *\\)")
    private val p384 = SECNamedCurves.getByName("secp384r1").let { ECDomainParameters(it.curve, it.g, it.n, it.h) }

    /**
     * Verifies that at least `config.threshold` of `config.ttps` signed the release named by
     * [header] for [pcr0], the lowercase hex PCR0 of an attestation document that has already been
     * verified. Throws [OMSWalletAttestationException] naming the failed check; no config, a
     * threshold below 1 or above the number of trusted third parties, or a missing or malformed
     * header is a failure.
     */
    fun verify(
        header: String?,
        pcr0: String,
        config: EndorsementConfig?,
    ) {
        if (config == null) fail("WaaS attestation endorsement is not configured for this environment")
        if (config.threshold < 1) fail("WaaS attestation endorsement has an invalid threshold configured")
        if (config.ttps.size < config.threshold) {
            fail("WaaS attestation endorsement has too few trusted third parties configured")
        }
        val keys = config.ttps.flatten()
        // A key listed twice would let one signer count as two trusted third parties. The length
        // admits only a P-384 point: a key on another curve is refused, not skipped.
        if (keys.toSet().size != keys.size || keys.any { !keyPattern.matches(it) }) invalidKeys()
        if (header.isNullOrEmpty()) fail("WaaS response is missing its attestation endorsement")
        val (release, signatures) = parse(header)
        // The version, then exactly the suffix: no pattern is built from the suffix.
        if (!release.endsWith(config.releaseSuffix) ||
            !releasePattern.matches(release.dropLast(config.releaseSuffix.length))
        ) {
            fail("WaaS attestation endorsement does not name a release version")
        }
        if (!pcr0Pattern.matches(pcr0)) fail("WaaS attestation PCR0 is not a 48-byte measurement")
        val ttpKeys = config.ttps.map { ttp -> ttp.map(::publicKey) }

        // The PCR0 is the attested one: the header only names the release and carries signatures.
        val digest = sha384("waas-endorsement/1;release=\"$release\";pcr0=\"$pcr0\"".toByteArray(Charsets.UTF_8))
        // Counts trusted third parties, not signatures or keys: `(r, n - s)` verifies wherever
        // `(r, s)` does, and a rotating one has two valid keys.
        val matched = mutableSetOf<Int>()
        for (signature in signatures) {
            for (ttp in ttpKeys.indices) {
                if (ttp in matched) continue
                if (ttpKeys[ttp].any { key -> verifies(key, signature, digest) }) {
                    matched += ttp
                    break
                }
            }
        }
        if (matched.size < config.threshold) {
            fail("WaaS attestation endorsement is not signed by enough trusted third parties")
        }
    }

    /**
     * Reads `release="<text>", signatures=(:<base64>: :<base64>:)`: an RFC 9651 dictionary with
     * exactly the members `release`, a string, and `signatures`, an inner list of 96-byte byte
     * sequences. Parameters, other members, a repeated member and any other type are refused.
     */
    private fun parse(header: String): Pair<String, List<ByteArray>> {
        val members = mutableMapOf<String, String>()
        for (member in header.split(memberSeparator)) {
            val parts = memberPattern.matchEntire(member) ?: malformed()
            val name = parts.groupValues[1]
            if (name in members) malformed()
            members[name] = parts.groupValues[2]
        }
        val release = stringPattern.matchEntire(members["release"].orEmpty())
        val list = innerListPattern.matchEntire(members["signatures"].orEmpty())
        if (members.size != 2 || release == null || list == null) malformed()

        val items = list.groupValues[1].let { if (it.isEmpty()) emptyList() else it.split(Regex(" +")) }
        if (items.size > MAX_SIGNATURES || items.any { !signaturePattern.matches(it) }) malformed()
        return release.groupValues[1] to
            items.map { WalletImportBase64.decodeCanonical(it.substring(1, it.length - 1), "endorsement signature") }
    }

    private fun publicKey(hex: String): ECPublicKeyParameters =
        try {
            ECPublicKeyParameters(p384.curve.decodePoint(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()), p384)
        } catch (exception: IllegalArgumentException) {
            invalidKeys()
        }

    /** [signature] is the raw 96-byte `r || s`. */
    private fun verifies(
        key: ECPublicKeyParameters,
        signature: ByteArray,
        digest: ByteArray,
    ): Boolean {
        val signer = ECDSASigner().apply { init(false, key) }
        return signer.verifySignature(
            digest,
            BigInteger(1, signature.copyOfRange(0, 48)),
            BigInteger(1, signature.copyOfRange(48, 96)),
        )
    }

    private fun sha384(message: ByteArray): ByteArray =
        SHA384Digest().run {
            update(message, 0, message.size)
            ByteArray(digestSize).also { doFinal(it, 0) }
        }

    private fun invalidKeys(): Nothing = fail("WaaS attestation endorsement has invalid trusted third party keys configured")

    private fun malformed(): Nothing = fail("WaaS attestation endorsement is malformed")

    private fun fail(message: String): Nothing = throw OMSWalletAttestationException(message = message)
}
