package technology.polygon.omswallet.wallet

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.crypto.digests.SHA384Digest
import org.bouncycastle.crypto.generators.ECKeyPairGenerator
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECKeyGenerationParameters
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import technology.polygon.omswallet.OMSWallet
import technology.polygon.omswallet.OMSWalletAttestationException
import technology.polygon.omswallet.OMSWalletAttestationPolicy
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletParts
import technology.polygon.omswallet.OMSWalletValidationException
import technology.polygon.omswallet.network.OMSWalletEnvironment
import technology.polygon.omswallet.parsePublishableKey
import java.math.BigInteger
import java.security.SecureRandom
import java.time.Instant

class AttestationEndorsementTest {
    private data class Case(
        val name: String,
        val header: String,
        val attestedPcr0: String,
        val accept: Boolean,
    )

    // Shared with the other WaaS SDKs: every one must accept and reject the same cases. The top
    // level is the production config with its cases, `staging` the staging config with its own.
    private val vectors = Json.parseToJsonElement(resource("fixtures/endorsement-vectors.json")).jsonObject
    private val production = configOf(vectors)
    private val staging = configOf(vectors.getValue("staging").jsonObject)
    private val productionCases = casesOf(vectors)
    private val stagingCases = casesOf(vectors.getValue("staging").jsonObject)
    private val ttps = production.ttps
    private val pcr0 = productionCases[0].attestedPcr0

    // Two valid signatures, by ttp-a and ttp-b.
    private val signatureA: String
    private val signatureB: String

    init {
        val found = Regex(":[^:]+:").findAll(productionCases[1].header).map { it.value }.toList()
        signatureA = found[0]
        signatureB = found[1]
    }

    private val signatures = "signatures=($signatureA $signatureB)"
    private val release = "release=\"v1.4.0\""

    @Test
    fun vectorsCoverTheProductionAndStagingCases() {
        assertEquals(15, productionCases.size)
        assertEquals(7, stagingCases.size)
        assertEquals(EndorsementConfig(production.ttps, 2, ""), production)
        assertEquals(3, production.ttps.size)
        assertEquals(1, staging.threshold)
        assertEquals("+next", staging.releaseSuffix)
        assertEquals(1, staging.ttps.size)
    }

    @Test
    fun productionVectors() {
        productionCases.forEach { expectCase(production, it) }
    }

    @Test
    fun stagingVectors() {
        stagingCases.forEach { expectCase(staging, it) }
    }

    @Test
    fun eachEnvironmentRejectsTheOtherEnvironmentsHeaders() {
        // Whoever signed it: the release suffix and the keys keep the two environments apart.
        stagingCases.forEach { expectCase(production, it, accept = false) }
        productionCases.forEach { expectCase(staging, it, accept = false) }
    }

    @Test
    fun acceptsTheDictionaryInItsAllowedForms() {
        listOf(
            "$release, $signatures",
            "$signatures, $release",
            "$release,$signatures",
            "$release \t,\t $signatures",
            "$release, signatures=(  $signatureA   $signatureB )",
        ).forEach { header -> verify(header) }
    }

    @Test
    fun rejectsAMissingHeader() {
        listOf(null, "").forEach { header ->
            expectFailure("WaaS response is missing its attestation endorsement") { verify(header) }
        }
    }

    @Test
    fun rejectsAMalformedHeader() {
        listOf(
            signatures,
            release,
            "$release, $signatures, extra=1",
            "$release, extra=($signatureA $signatureB)",
            "$release, $release, $signatures",
            "$release, $signatures, $signatures",
            "release=v1.4.0, $signatures",
            "release=:djEuNC4w:, $signatures",
            "release=(\"v1.4.0\"), $signatures",
            "release, $signatures",
            "release=\"v1.4.0\\\"\", $signatures",
            "$release;a=1, $signatures",
            "$release, signatures=$signatureA",
            "$release, signatures=(\"a\" \"b\")",
            "$release, signatures=(1 2)",
            "$release, signatures",
            "$release, $signatures;a=1",
            "$release, signatures=($signatureA;a=1 $signatureB)",
            "$release, signatures=($signatureA\t$signatureB)",
            "$release, signatures=($signatureA, $signatureB)",
            "$release, signatures=($signatureA $signatureB",
            "$release, $signatures,",
            ", $release, $signatures",
            "Release=\"v1.4.0\", $signatures",
            "$release, signatures=(:${"!".repeat(128)}: $signatureB)",
            "$release, signatures=(:${"-_".repeat(64)}: $signatureB)",
            "$release, signatures=(${signatureA.dropLast(1)}=: $signatureB)",
            "$release, signatures=(${zeroBytes(95)} $signatureA $signatureB)",
            "$release, signatures=(${zeroBytes(97)} $signatureA $signatureB)",
            "$release, signatures=(${zeroBytes(64)} $signatureA $signatureB)",
            "$release, signatures=(:: $signatureA $signatureB)",
            "$release, signatures=($signatureA $signatureB${" ${zeroBytes(96)}".repeat(7)})",
            // A line break: Kotlin's regex `$` would otherwise match before it.
            "$release, $signatures\n",
        ).forEach { header ->
            expectFailure("WaaS attestation endorsement is malformed", header) { verify(header) }
        }
    }

    @Test
    fun accepts8Signatures() {
        verify("$release, signatures=(${"${zeroBytes(96)} ".repeat(6)}$signatureA $signatureB)")
    }

    @Test
    fun rejectsAReleaseThatIsNotAVersionBeforeCheckingASignature() {
        listOf(
            "v1.4",
            "1.4.0",
            "V1.4.0",
            "v01.4.0",
            "v1.04.0",
            "v1.4.00",
            "v1.4.0-rc.1",
            "v1.4.0+next",
            "v1.4.0 ",
            " v1.4.0",
            "v1.4.0.1",
            "v１.4.0",
            "dev-20261126-7c4dafd7",
            "",
        ).forEach { name ->
            expectFailure("WaaS attestation endorsement does not name a release version", name) {
                verify("release=\"$name\", $signatures")
            }
        }
    }

    @Test
    fun rejectsAReleaseWithoutExactlyTheSuffixWhereReleasesEndInNext() {
        listOf(
            "v1.4.0",
            "v1.4.0+nextx",
            "v1.4.0+nex",
            "v1.4.0+NEXT",
            "v1.4.0+next+next",
            "v1.4.0-next",
            "v1.4.0 +next",
            "v1.4+next",
            "v01.4.0+next",
            "+next",
        ).forEach { name ->
            expectFailure("WaaS attestation endorsement does not name a release version", name) {
                AttestationEndorsement.verify("release=\"$name\", $signatures", pcr0, staging)
            }
        }
    }

    @Test
    fun neverReadsAPcr0FromTheHeader() {
        expectFailure("malformed") { verify("$release, $signatures, pcr0=\"$pcr0\"") }
    }

    @Test
    fun rejectsAPcr0ThatIsNot48BytesOfLowercaseHex() {
        listOf(pcr0.uppercase(), "0x$pcr0", pcr0.take(64)).forEach { measurement ->
            expectFailure("WaaS attestation PCR0 is not a 48-byte measurement") {
                AttestationEndorsement.verify("$release, $signatures", measurement, production)
            }
        }
    }

    @Test
    fun rejectsAValidEndorsementWithTooFewTrustedThirdPartiesConfigured() {
        listOf(emptyList(), listOf(ttps[0])).forEach { configured ->
            expectFailure("WaaS attestation endorsement has too few trusted third parties configured") {
                verify("$release, $signatures", configured)
            }
        }
        expectFailure("WaaS attestation endorsement has too few trusted third parties configured") {
            AttestationEndorsement.verify("$release, $signatures", pcr0, production.copy(threshold = 4))
        }
    }

    @Test
    fun rejectsWithoutAConfig() {
        expectFailure("WaaS attestation endorsement is not configured for this environment") {
            AttestationEndorsement.verify("$release, $signatures", pcr0, null)
        }
    }

    @Test
    fun rejectsAThresholdBelowOne() {
        listOf(0, -1).forEach { threshold ->
            expectFailure("WaaS attestation endorsement has an invalid threshold configured") {
                AttestationEndorsement.verify("$release, $signatures", pcr0, production.copy(threshold = threshold))
            }
        }
    }

    @Test
    fun needsAsManyDistinctTrustedThirdPartiesAsTheThreshold() {
        val one = productionCases.first { it.name == "one signature" }
        expectCase(production.copy(threshold = 3), productionCases[0], accept = true)
        expectCase(production.copy(threshold = 3), productionCases[1], accept = false)
        expectCase(production.copy(threshold = 1), one, accept = true)
    }

    @Test
    fun rejectsSignersThatAreNotAmongTheConfiguredOnes() {
        expectFailure("not signed by enough trusted third parties") {
            verify("$release, $signatures", listOf(ttps[2], listOf(ttps[0][1])))
        }
    }

    @Test
    fun rejectsAKeyConfiguredForTwoTrustedThirdParties() {
        // Otherwise ttp-a alone would pass with a signature and its `(r, n - s)` form.
        val malleated = productionCases.first { "malleated" in it.name }
        expectFailure("WaaS attestation endorsement has invalid trusted third party keys configured") {
            verify(malleated.header, listOf(listOf(ttps[0][0]), listOf(ttps[0][0]), ttps[2]))
        }
    }

    @Test
    fun rejectsKeysThatAreNotUncompressedP384Points() {
        val p256 =
            SECNamedCurves
                .getByName("secp256r1")
                .g
                .getEncoded(false)
                .toHex()
        val offCurve = "04" + "00".repeat(96)
        listOf(
            ttps[1][0].uppercase(),
            "02" + ttps[1][0].substring(2, 98),
            "0x${ttps[1][0]}",
            p256,
            offCurve,
        ).forEach { key ->
            expectFailure("WaaS attestation endorsement has invalid trusted third party keys configured", key) {
                verify("$release, $signatures", listOf(ttps[0], listOf(key), ttps[2]))
            }
        }
    }

    // The PCR0 policy over a real AWS Nitro document, as `AttestationVerifier` applies it.

    @Test
    fun pinnedIgnoresTheEndorsement() {
        // Neither a malformed endorsement nor a missing one, with no trusted third parties, matters.
        verifyFixture(OMSWalletAttestationPolicy.Pinned, endorsementHeader = "malformed", endorsement = null)
        verifyFixture(OMSWalletAttestationPolicy.Pinned)
        // And a valid one does not make up for an unpinned PCR0.
        val endorsed = endorse()
        expectFailure("PCR0 is not trusted") {
            verifyFixture(OMSWalletAttestationPolicy.Pinned, otherPcr0s, endorsed.header, endorsed.config)
        }
    }

    @Test
    fun councilAcceptsAnEndorsedPcr0ThatIsNotPinned() {
        val endorsed = endorse()
        verifyFixture(OMSWalletAttestationPolicy.Council, otherPcr0s, endorsed.header, endorsed.config)
    }

    @Test
    fun councilRejectsAPinnedPcr0ThatIsNotEndorsed() {
        val endorsed = endorse()
        expectFailure("WaaS response is missing its attestation endorsement") {
            verifyFixture(OMSWalletAttestationPolicy.Council, endorsement = endorsed.config)
        }
        expectFailure("WaaS attestation endorsement is malformed") {
            verifyFixture(OMSWalletAttestationPolicy.Council, endorsementHeader = "malformed", endorsement = endorsed.config)
        }
        val other = endorse(pcr0 = "2".repeat(96))
        expectFailure("not signed by enough trusted third parties") {
            verifyFixture(OMSWalletAttestationPolicy.Council, endorsementHeader = other.header, endorsement = other.config)
        }
    }

    @Test
    fun bothRequiresThePinAndTheEndorsement() {
        val endorsed = endorse()
        verifyFixture(OMSWalletAttestationPolicy.Both, endorsementHeader = endorsed.header, endorsement = endorsed.config)
        expectFailure("PCR0 is not trusted") {
            verifyFixture(OMSWalletAttestationPolicy.Both, otherPcr0s, endorsed.header, endorsed.config)
        }
        expectFailure("WaaS response is missing its attestation endorsement") {
            verifyFixture(OMSWalletAttestationPolicy.Both, endorsement = endorsed.config)
        }
    }

    @Test
    fun councilPoliciesRejectWithTooFewTrustedThirdPartiesWithoutFallingBackToThePin() {
        val endorsed = endorse()
        listOf(OMSWalletAttestationPolicy.Council, OMSWalletAttestationPolicy.Both).forEach { policy ->
            listOf(emptyList(), endorsed.config.ttps.take(1)).forEach { configured ->
                expectFailure("too few trusted third parties configured") {
                    verifyFixture(policy, endorsementHeader = endorsed.header, endorsement = endorsed.config.copy(ttps = configured))
                }
            }
            // An environment with no endorsement config, such as Development.
            expectFailure("endorsement is not configured for this environment") {
                verifyFixture(policy, endorsementHeader = endorsed.header, endorsement = null)
            }
        }
    }

    @Test
    fun councilAcceptsOneSignatureWhereTheEnvironmentAsksForOne() {
        val endorsed = endorse(suffix = "+next")
        val single = EndorsementConfig(endorsed.config.ttps.take(1), threshold = 1, releaseSuffix = "+next")
        verifyFixture(OMSWalletAttestationPolicy.Council, endorsementHeader = endorsed.header, endorsement = single)
        // The same header where releases have no suffix.
        expectFailure("does not name a release version") {
            verifyFixture(OMSWalletAttestationPolicy.Council, endorsementHeader = endorsed.header, endorsement = endorsed.config)
        }
    }

    @Test
    fun checksTheEndorsementOnlyForADocumentThatVerified() {
        val tampered = WalletImportBase64.decodeCanonical(fixture("encodedDocument"), "fixture")
        tampered[tampered.size - 1] = (tampered.last().toInt() xor 1).toByte()
        val endorsed = endorse()
        expectFailure("signature is invalid") {
            verifyFixture(
                OMSWalletAttestationPolicy.Council,
                endorsementHeader = endorsed.header,
                endorsement = endorsed.config,
                encodedDocument = WalletImportBase64.encode(tampered),
            )
        }
    }

    @Test
    fun omsWalletRejectsCouncilPoliciesWithoutShippedTrustedThirdParties() {
        val keys = listOf("pk_dev_sdbx_proj_secret", "pk_stg_live_proj_secret", "pk_sdbx_proj_secret", "pk_live_proj_secret")
        for (key in keys) {
            OMSWallet.attestationCheckFor(parsePublishableKey(key), OMSWalletAttestationPolicy.Pinned)
            listOf(OMSWalletAttestationPolicy.Council, OMSWalletAttestationPolicy.Both).forEach { policy ->
                val error =
                    assertThrows(OMSWalletValidationException::class.java) {
                        OMSWallet.attestationCheckFor(parsePublishableKey(key), policy)
                    }
                assertEquals(OMSWalletErrorCode.ValidationError, error.code)
                assertEquals(
                    "attestationPolicy $policy needs trusted third parties this SDK version does not ship for this environment.",
                    error.message,
                )
            }
        }
    }

    @Test
    fun clientsSharingASessionMustUseTheSameAttestationPolicy() {
        val scope = "endorsement-policy-scope-${System.nanoTime()}"
        val endorsed = endorse()

        fun create(policy: OMSWalletAttestationPolicy) =
            WalletClient.create(
                publishableKey = "test-publishable-key",
                projectId = "test-project-id",
                environment = OMSWalletEnvironment(walletApiUrl = "https://waas.invalid/", indexerGatewayUrl = "https://indexer.invalid/"),
                projectScopeKey = scope,
                attestationCheck = EnclaveAttestationCheck(otherPcr0s, policy, endorsed.config),
            )

        create(OMSWalletAttestationPolicy.Pinned)
        create(OMSWalletAttestationPolicy.Pinned)
        listOf(OMSWalletAttestationPolicy.Council, OMSWalletAttestationPolicy.Both).forEach { policy ->
            val error = assertThrows(OMSWalletValidationException::class.java) { create(policy) }
            assertTrue(error.message, error.message.orEmpty().contains("attestationPolicy Pinned"))
        }
    }

    private val otherPcr0s = setOf("1".repeat(96))

    private val fixtureFields = Json.parseToJsonElement(resource("fixtures/attestation.json")).jsonObject

    private fun fixture(name: String): String =
        fixtureFields
            .getValue(name)
            .jsonPrimitive.content
            .trim()

    private fun verifyFixture(
        policy: OMSWalletAttestationPolicy,
        trustedPcr0s: Set<String> = setOf(fixture("pcr0")),
        endorsementHeader: String? = null,
        endorsement: EndorsementConfig? = null,
        encodedDocument: String = fixture("encodedDocument"),
    ) {
        AttestationVerifier.verify(
            encodedDocument = encodedDocument,
            method = fixture("method"),
            path = fixture("path"),
            signatureHeader = null,
            requestBody = fixture("requestBody"),
            responseBody = fixture("responseBody"),
            nonce = fixture("nonce"),
            trustedPcr0s = trustedPcr0s,
            policy = policy,
            endorsementHeader = endorsementHeader,
            endorsement = endorsement,
            nowMillis = Instant.parse(fixture("now")).toEpochMilli(),
        )
    }

    private class Endorsed(
        val header: String,
        val config: EndorsementConfig,
    )

    /**
     * Three fresh trusted third parties needing two signatures, and an endorsement of [pcr0] by the
     * first two for the release `v1.4.0` followed by [suffix].
     */
    private fun endorse(
        pcr0: String = fixture("pcr0"),
        suffix: String = "",
    ): Endorsed {
        val curve = SECNamedCurves.getByName("secp384r1")
        val domain = ECDomainParameters(curve.curve, curve.g, curve.n, curve.h)
        val digest =
            "waas-endorsement/1;release=\"v1.4.0$suffix\";pcr0=\"$pcr0\"".toByteArray().let { message ->
                SHA384Digest().run {
                    update(message, 0, message.size)
                    ByteArray(digestSize).also { doFinal(it, 0) }
                }
            }
        val parties =
            List(3) {
                val pair =
                    ECKeyPairGenerator()
                        .apply { init(ECKeyGenerationParameters(domain, SecureRandom())) }
                        .generateKeyPair()
                val (r, s) =
                    ECDSASigner().run {
                        init(true, pair.private as ECPrivateKeyParameters)
                        generateSignature(digest).toList()
                    }
                val key = (pair.public as ECPublicKeyParameters).q.getEncoded(false).toHex()
                key to WalletImportBase64.encode(r.toFixed48() + s.toFixed48())
            }
        return Endorsed(
            header = "release=\"v1.4.0$suffix\", signatures=(:${parties[0].second}: :${parties[1].second}:)",
            config = EndorsementConfig(parties.map { listOf(it.first) }, threshold = 2, releaseSuffix = ""),
        )
    }

    private fun verify(
        header: String?,
        configured: List<List<String>> = ttps,
    ) = AttestationEndorsement.verify(header, pcr0, production.copy(ttps = configured))

    private fun expectCase(
        config: EndorsementConfig,
        case: Case,
        accept: Boolean = case.accept,
    ) {
        if (accept) {
            AttestationEndorsement.verify(case.header, case.attestedPcr0, config)
        } else {
            expectFailure("WaaS attestation endorsement ", case.name) {
                AttestationEndorsement.verify(case.header, case.attestedPcr0, config)
            }
        }
    }

    private fun expectFailure(
        message: String,
        label: String = message,
        block: () -> Unit,
    ) {
        val error =
            try {
                block()
                throw AssertionError("expected an attestation failure for: $label")
            } catch (exception: OMSWalletAttestationException) {
                exception
            }
        assertEquals(OMSWalletErrorCode.AttestationVerificationFailed, error.code)
        assertTrue("$label: ${error.message}", error.message.orEmpty().contains(message))
    }

    private fun resource(path: String): String = requireNotNull(javaClass.classLoader?.getResource(path)) { "missing $path" }.readText()

    private fun configOf(source: JsonObject): EndorsementConfig =
        EndorsementConfig(
            ttps =
                source.getValue("ttps").jsonArray.map { ttp ->
                    ttp.jsonObject
                        .getValue("publicKeysUncompressedHex")
                        .jsonArray
                        .map { it.jsonPrimitive.content }
                },
            threshold = source.getValue("threshold").jsonPrimitive.int,
            releaseSuffix = source.getValue("releaseSuffix").jsonPrimitive.content,
        )

    private fun casesOf(source: JsonObject): List<Case> =
        source.getValue("cases").jsonArray.map { entry ->
            val case = entry.jsonObject
            Case(
                name = case.getValue("name").jsonPrimitive.content,
                header = case.getValue("header").jsonPrimitive.content,
                attestedPcr0 = case.getValue("attestedPcr0").jsonPrimitive.content,
                accept = case.getValue("accept").jsonPrimitive.boolean,
            )
        }

    /** A byte sequence of [length] zero bytes. */
    private fun zeroBytes(length: Int): String = ":${WalletImportBase64.encode(ByteArray(length))}:"

    private fun BigInteger.toFixed48(): ByteArray {
        val bytes = toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        return ByteArray(48 - bytes.size) + bytes
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
