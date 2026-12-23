package technology.polygon.omswallet.wallet

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import technology.polygon.omswallet.OMSWalletAttestationException
import technology.polygon.omswallet.OMSWalletErrorCode
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Instant

/**
 * A real `Sequence/2` attested `CommitVerifier` response captured from dev WaaS, which runs a debug
 * enclave (all-zero PCR0). The expected hash is not computed here: the verifier must accept exactly
 * these bytes. The fixture file is shared with the Swift SDK.
 */
class AttestationSequence2FixtureTest {
    private val fixture =
        Json
            .parseToJsonElement(
                requireNotNull(javaClass.classLoader?.getResource("fixtures/attestation-sequence2-dev.json")) {
                    "missing fixtures/attestation-sequence2-dev.json"
                }.readText(),
            ).jsonObject

    private fun field(name: String): String = requireNotNull(fixture[name]).jsonPrimitive.content

    private val devPcr0s = setOf("0".repeat(96))

    private fun verify(
        path: String = field("path"),
        signature: String? = field("signature"),
        requestBody: String = field("requestBody"),
        responseBody: String = field("responseBody"),
        nonce: String = field("nonce"),
        trustedPcr0s: Set<String> = devPcr0s,
        nowMillis: Long = Instant.parse(field("now")).toEpochMilli(),
    ): Int =
        AttestationVerifier.verify(
            encodedDocument = field("document"),
            method = "POST",
            path = path,
            signatureHeader = signature,
            requestBody = requestBody,
            responseBody = responseBody,
            nonce = nonce,
            trustedPcr0s = trustedPcr0s,
            minimumVersion = 2,
            nowMillis = nowMillis,
        )

    @Test
    fun acceptsTheCapturedResponseAsSequence2() {
        assertEquals(2, verify())
    }

    @Test
    fun rejectsTheCapturedResponseWithOneByteChanged() {
        val signature = field("signature")
        listOf(
            "signature" to { verify(signature = signature.flipLast()) },
            "signature omitted" to { verify(signature = null) },
            "request body" to { verify(requestBody = field("requestBody").flipLast()) },
            "response body" to { verify(responseBody = field("responseBody").flipLast()) },
            "path" to { verify(path = field("path").flipLast()) },
        ).forEach { (name, block) -> expectFailure(name, "not bound to the request and response", block) }
        expectFailure("nonce", "nonce does not match the request") { verify(nonce = field("nonce").flipLast()) }
        expectFailure("PCR0", "PCR0 is not trusted") { verify(trustedPcr0s = setOf("1".repeat(96))) }
        expectFailure("clock", "freshness window") {
            verify(nowMillis = Instant.parse(field("now")).toEpochMilli() + 6 * 60 * 1_000L)
        }
    }

    @Test
    fun acceptsOnlyAP384LeafKey() {
        val data = "signed".toByteArray()
        listOf("secp384r1" to true, "secp256r1" to false, "secp521r1" to false).forEach { (curve, accepted) ->
            val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()
            val error = runCatching { AttestationVerifier.requireP384(keys.public) }.exceptionOrNull()
            assertEquals("$curve: $error", accepted, error == null)
        }
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        assertTrue(runCatching { AttestationVerifier.requireP384(rsa.public) }.isFailure)
    }

    private fun String.flipLast(): String = dropLast(1) + (last().code xor 1).toChar()

    private fun expectFailure(
        name: String,
        message: String,
        block: () -> Any,
    ) {
        val error =
            try {
                block()
                throw AssertionError("expected an attestation failure for a changed $name")
            } catch (exception: OMSWalletAttestationException) {
                exception
            }
        assertEquals(OMSWalletErrorCode.AttestationVerificationFailed, error.code)
        assertTrue("$name: ${error.message}", error.message.orEmpty().contains(message))
    }
}
