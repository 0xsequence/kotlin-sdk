package technology.polygon.omswallet.wallet

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.bouncycastle.pqc.crypto.xwing.XWingKeyGenerationParameters
import org.bouncycastle.pqc.crypto.xwing.XWingKeyPairGenerator
import org.bouncycastle.pqc.crypto.xwing.XWingPublicKeyParameters
import technology.polygon.omswallet.network.OMSWalletEnvironment
import technology.polygon.omswallet.utils.OMSWalletIsoTimestamps
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections

/**
 * An in-memory WaaS that keeps the server's auth rules: an email OTP answer is
 * base64url(sha256(challenge + code)); a guest signs in with CommitVerifier and CompleteAuth on its
 * own device key and an empty answer; a caller reaches only wallets its identity owns; a link needs
 * a `link` commitment and a recent sign-in; device callers cannot unlink, nobody unlinks their own
 * identity; a revoked or expired credential is refused. Credentials are keyed by the signer's
 * credential ID. [now] is the server clock.
 */
internal class FakeWaas(
    private val now: () -> Long,
) : Dispatcher() {
    data class Identity(
        val type: String,
        val iss: String? = null,
        val sub: String,
    )

    data class Request(
        val method: String,
        val body: JsonObject,
        val credentialId: String?,
    )

    private data class Owner(
        val identity: Identity,
        val email: String?,
        val linkedAt: String,
    )

    private class Credential(
        val credentialId: String,
        val identity: Identity,
        val email: String?,
        var expiresAt: Long,
        var revoked: Boolean = false,
    )

    private data class Commitment(
        val identityType: String,
        val authMode: String,
        val purpose: String,
        val challenge: String,
        val email: String? = null,
        val callerCredentialId: String? = null,
        val iss: String? = null,
    )

    val requests: MutableList<Request> = Collections.synchronizedList(mutableListOf())

    /** The OTP last sent to each email. */
    val sentCodes = mutableMapOf<String, String>()
    var credentialLifetimeMillis: Long = 180L * 24 * 60 * 60 * 1000

    /** Answers a method ahead of the fake's rules while it returns non-null. */
    val overrides = mutableMapOf<String, (Request) -> MockResponse?>()

    /** Headers added to every response, as the host proxy adds `X-Attestation-Endorsement`. */
    val responseHeaders = mutableMapOf<String, String>()

    private val stepUpRequired = mutableSetOf<String>()
    private val wallets = linkedMapOf<String, JsonObject>()
    private val owners = mutableMapOf<String, MutableList<Owner>>()
    private val credentials = mutableMapOf<String, Credential>()
    private val commitments = mutableMapOf<String, Commitment>()
    private var counter = 0
    private val recipientKeyIds = mutableSetOf<String>()

    fun methods(): List<String> = synchronized(requests) { requests.map { it.method } }

    fun requestsOf(method: String): List<Request> = synchronized(requests) { requests.filter { it.method == method } }

    fun emailIdentity(email: String): Identity = Identity(type = "email", sub = email.lowercase())

    fun deviceIdentity(credentialId: String): Identity = Identity(type = "device", sub = credentialId)

    fun ownersOf(walletId: String): List<Identity> = synchronized(this) { owners[walletId].orEmpty().map { it.identity } }

    fun credentialOf(credentialId: String): Pair<Identity, Long>? =
        synchronized(this) { credentials[credentialId]?.let { it.identity to it.expiresAt } }

    /** Adds an EVM wallet owned by [identity]. */
    fun addWallet(
        identity: Identity,
        email: String? = null,
    ): String = synchronized(this) { createWallet(identity, email, "evm")["id"]!!.jsonPrimitive.content }

    /** Makes [credentialId]'s next link or unlink need a fresh sign-in (StepUpRequired). */
    fun requireStepUp(credentialId: String) {
        synchronized(this) { stepUpRequired += credentialId }
    }

    /** Ends [credentialId]'s credential now. */
    fun expireCredential(credentialId: String) {
        synchronized(this) { credentials[credentialId]?.expiresAt = now() - 1_000 }
    }

    /** Removes [walletId], as WaaS reports a wallet that is gone or in another scope. */
    fun removeWallet(walletId: String) {
        synchronized(this) {
            wallets.remove(walletId)
            owners.remove(walletId)
        }
    }

    /** Moves [walletId] from its owners to [identity] alone, as a link elsewhere and an unlink would. */
    fun reassignWallet(
        walletId: String,
        identity: Identity,
    ) {
        synchronized(this) { owners[walletId] = mutableListOf(Owner(identity, null, timestamp())) }
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val method = request.target.substringAfterLast('/')
        val body =
            request.body
                ?.utf8()
                ?.takeIf { it.isNotBlank() }
                ?.let {
                    technology.polygon.omswallet.network.OMSWalletJson.json
                        .parseToJsonElement(it)
                        .jsonObject
                }
                ?: JsonObject(emptyMap())
        val credentialId =
            request.headers[OMSWalletEnvironment.walletSignatureHeaderName]
                ?.let { Regex("cred=\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
        val recorded = Request(method, body, credentialId)
        requests += recorded
        val response = overrides[method]?.invoke(recorded) ?: synchronized(this) { answer(recorded) }
        if (responseHeaders.isEmpty()) return response
        return response.newBuilder().apply { responseHeaders.forEach { (name, value) -> addHeader(name, value) } }.build()
    }

    private fun answer(request: Request): MockResponse {
        val body = request.body
        val credentialId = request.credentialId
        when (request.method) {
            "CommitVerifier" -> return commitVerifier(body, credentialId)
            "CompleteAuth" -> return completeAuth(body, credentialId)
        }
        val caller = credentialId?.let(credentials::get)
        if (caller == null || caller.revoked) return error("KeyNotFound", 7202, 404)
        if (caller.expiresAt <= now()) return error("KeyExpired", 7203, 400)
        return when (request.method) {
            "GetCredential" -> {
                ok(buildJsonObject { put("credential", credentialInfo(caller)) })
            }

            "ListWallets" -> {
                ok(buildJsonObject { put("wallets", JsonArray(walletsOf(caller.identity))) })
            }

            "CreateWallet" -> {
                ok(
                    buildJsonObject {
                        put(
                            "wallet",
                            createWallet(
                                caller.identity,
                                caller.email,
                                body.string("networkFamily") ?: familyOf(body.string("type")),
                            ),
                        )
                    },
                )
            }

            "UseWallet" -> {
                // As WaaS: a wallet that is gone is WalletNotFound, one the caller does not own AccountNotFound.
                val walletId = body.string("walletId")
                when {
                    walletId !in wallets -> {
                        error("WalletNotFound", 7300, 404)
                    }

                    else -> {
                        reachable(caller, walletId)?.let { ok(buildJsonObject { put("wallet", it) }) }
                            ?: error("AccountNotFound", 7301, 404)
                    }
                }
            }

            "ClaimWallet" -> {
                reachable(caller, body.string("walletId"))?.let { ok(buildJsonObject { put("wallet", it) }) }
                    ?: error("Unauthorized", 7207, 401)
            }

            "SignMessage", "SignTypedData" -> {
                if (reachable(caller, body.string("walletId")) == null) {
                    error("Unauthorized", 7207, 401)
                } else {
                    ok(buildJsonObject { put("signature", "0x" + "ab".repeat(65)) })
                }
            }

            "ListAccounts" -> {
                val walletId = body.string("walletId")
                if (reachable(caller, walletId) == null) return error("Unauthorized", 7207, 401)
                ok(
                    buildJsonObject {
                        putJsonArray("accounts") {
                            owners[walletId].orEmpty().forEach { owner ->
                                add(
                                    buildJsonObject {
                                        put("identity", owner.identity.toJson())
                                        put("walletId", walletId)
                                        owner.email?.let { put("email", it) }
                                        put("linkedAt", owner.linkedAt)
                                        put("isCaller", owner.identity == caller.identity)
                                    },
                                )
                            }
                        }
                    },
                )
            }

            "GetRecipientKey" -> {
                // An X-Wing recipient key; the fake keeps only its ID, as it does not open the payload.
                val keyPair =
                    XWingKeyPairGenerator()
                        .apply { init(XWingKeyGenerationParameters(SecureRandom())) }
                        .generateKeyPair()
                counter += 1
                recipientKeyIds += "recipient-$counter"
                ok(
                    buildJsonObject {
                        put("keyId", "recipient-$counter")
                        put("publicKey", Base64.getEncoder().encodeToString((keyPair.public as XWingPublicKeyParameters).encoded))
                    },
                )
            }

            "ImportWallet" -> {
                val payload = body["keyMaterial"] as? JsonObject
                val encapsulatedKey = payload?.string("encapsulatedKey")?.let { Base64.getDecoder().decode(it) }
                if (payload?.string("keyId") !in recipientKeyIds || encapsulatedKey?.size != X_WING_ENC_LENGTH) {
                    return error("InvalidRequest", 7200, 400)
                }
                ok(
                    buildJsonObject {
                        put(
                            "wallet",
                            createWallet(caller.identity, caller.email, body.string("networkFamily") ?: "evm", keyOrigin = "imported"),
                        )
                    },
                )
            }

            "LinkAccount", "LinkAndSwitchAccount" -> {
                link(request.method, body, caller)
            }

            "UnlinkAccount" -> {
                unlink(body, caller)
            }

            "RevokeAccess" -> {
                if (reachable(caller, body.string("walletId")) == null) return error("Unauthorized", 7207, 401)
                if (body["sessionId"] == null || body["sessionId"] == JsonNull) {
                    val target = credentials[body.string("targetCredentialId")] ?: return error("KeyNotFound", 7202, 404)
                    target.revoked = true
                }
                ok(buildJsonObject { put("ok", true) })
            }

            else -> {
                error("WebrpcBadRoute", -2, 404)
            }
        }
    }

    private fun commitVerifier(
        body: JsonObject,
        credentialId: String?,
    ): MockResponse {
        counter += 1
        val identityType = body.string("identityType").orEmpty()
        val commitment =
            Commitment(
                identityType = identityType,
                authMode = body.string("authMode").orEmpty(),
                purpose = body.string("purpose") ?: "authenticate",
                challenge = "challenge-$counter",
                iss = (body["metadata"] as? JsonObject)?.string("iss"),
            )
        if (identityType == "device") {
            if (commitment.authMode != "device" || credentialId == null) return error("InvalidRequest", 7200, 400)
            // The device verifier is the key itself: there is nothing to answer.
            commitments[credentialId] = commitment.copy(challenge = "", callerCredentialId = credentialId)
            return ok(
                buildJsonObject {
                    put("verifier", credentialId)
                    put("challenge", "")
                },
            )
        }
        if (identityType == "email") {
            val email = body.string("handle")?.lowercase() ?: return error("InvalidRequest", 7200, 400)
            sentCodes[email] = (100_000 + counter).toString().takeLast(6)
            commitments["verifier-$counter"] = commitment.copy(email = email)
        } else {
            commitments["verifier-$counter"] = commitment
        }
        return ok(
            buildJsonObject {
                put("verifier", "verifier-$counter")
                put("challenge", commitment.challenge)
            },
        )
    }

    private sealed interface Proof {
        data class Verified(
            val identity: Identity,
            val email: String?,
            val commitment: Commitment,
        ) : Proof

        data object Refused : Proof
    }

    private fun verify(
        body: JsonObject,
        credentialId: String?,
    ): Proof {
        val verifier = body.string("verifier")
        val commitment = verifier?.let(commitments::get)
        if (commitment == null || commitment.identityType != body.string("identityType")) return Proof.Refused
        val answer = body.string("answer")
        return when (commitment.identityType) {
            "device" -> {
                if (answer != "" || commitment.callerCredentialId != credentialId) return Proof.Refused
                commitments.remove(verifier)
                Proof.Verified(deviceIdentity(credentialId!!), null, commitment)
            }

            "email" -> {
                val email = checkNotNull(commitment.email)
                val expected =
                    Base64.getUrlEncoder().withoutPadding().encodeToString(
                        MessageDigest.getInstance("SHA-256").digest((commitment.challenge + sentCodes[email]).toByteArray()),
                    )
                if (answer != expected) return Proof.Refused
                commitments.remove(verifier)
                Proof.Verified(emailIdentity(email), email, commitment)
            }

            else -> {
                commitments.remove(verifier)
                // An authorization code names its subject directly.
                Proof.Verified(Identity(commitment.identityType, commitment.iss, answer.orEmpty()), null, commitment)
            }
        }
    }

    private fun completeAuth(
        body: JsonObject,
        credentialId: String?,
    ): MockResponse {
        credentialId ?: return error("InvalidRequest", 7200, 400)
        val proof = verify(body, credentialId) as? Proof.Verified ?: return error("InvalidRequest", 7200, 400)
        if (proof.commitment.purpose == "link") return error("InvalidRequest", 7200, 400)
        val credential = bind(credentialId, proof.identity, proof.email, body.long("lifetime"))
        return ok(signInResponse(proof.identity, proof.email, credential))
    }

    private fun link(
        method: String,
        body: JsonObject,
        caller: Credential,
    ): MockResponse {
        if (caller.credentialId in stepUpRequired) return error("StepUpRequired", 7209, 401)
        val walletIds = body["walletIds"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        if (walletIds.any { reachable(caller, it) == null }) return error("Unauthorized", 7207, 401)
        val proof = verify(body, caller.credentialId) as? Proof.Verified ?: return error("InvalidRequest", 7200, 400)
        if (proof.commitment.purpose != "link") return error("InvalidRequest", 7200, 400)
        walletIds.forEach { walletId ->
            val walletOwners = owners.getValue(walletId)
            if (walletOwners.none { it.identity == proof.identity }) walletOwners += Owner(proof.identity, proof.email, timestamp())
            // The guest is replaced by the account on its wallets.
            if (method == "LinkAndSwitchAccount") walletOwners.removeAll { it.identity == caller.identity }
        }
        if (method == "LinkAccount") return ok(buildJsonObject { put("ok", true) })
        // The caller's key now signs in as the linked identity.
        val credential = bind(caller.credentialId, proof.identity, proof.email, body.long("lifetime"))
        return ok(signInResponse(proof.identity, proof.email, credential))
    }

    private fun unlink(
        body: JsonObject,
        caller: Credential,
    ): MockResponse {
        if (caller.credentialId in stepUpRequired) return error("StepUpRequired", 7209, 401)
        val walletId = body.string("walletId")
        if (reachable(caller, walletId) == null) return error("Unauthorized", 7207, 401)
        if (caller.identity.type == "device") return error("InvalidRequest", 7200, 400)
        val identity = (body["identity"] as? JsonObject)?.toIdentity() ?: return error("InvalidRequest", 7200, 400)
        if (identity == caller.identity) return error("InvalidRequest", 7200, 400)
        if (owners.getValue(walletId!!).removeAll { it.identity == identity }.not()) return error("InvalidRequest", 7200, 400)
        return ok(buildJsonObject { put("ok", true) })
    }

    private fun bind(
        credentialId: String,
        identity: Identity,
        email: String?,
        lifetimeSeconds: Long?,
    ): Credential {
        val credential =
            Credential(
                credentialId = credentialId,
                identity = identity,
                email = email,
                expiresAt = now() + (lifetimeSeconds?.times(1_000) ?: credentialLifetimeMillis),
            )
        credentials[credentialId] = credential
        stepUpRequired -= credentialId
        return credential
    }

    private fun signInResponse(
        identity: Identity,
        email: String?,
        credential: Credential,
    ): JsonObject =
        buildJsonObject {
            put("identity", identity.toJson())
            put("wallets", JsonArray(walletsOf(identity)))
            email?.let { put("email", it) }
            put("credential", credentialInfo(credential))
        }

    private fun createWallet(
        identity: Identity,
        email: String?,
        networkFamily: String,
        keyOrigin: String = "enclave",
    ): JsonObject {
        counter += 1
        val wallet =
            buildJsonObject {
                put("id", "wallet-$counter")
                put("networkFamily", networkFamily)
                put("keyOrigin", keyOrigin)
                put("address", "0x" + counter.toString(16).padStart(40, '0'))
            }
        wallets[wallet["id"]!!.jsonPrimitive.content] = wallet
        owners[wallet["id"]!!.jsonPrimitive.content] = mutableListOf(Owner(identity, email, timestamp()))
        return wallet
    }

    private fun familyOf(type: String?): String =
        when (type) {
            "solana" -> "solana"
            "tron" -> "tron"
            else -> "evm"
        }

    private fun walletsOf(identity: Identity): List<JsonObject> =
        wallets.values.filter { wallet -> owners[wallet.string("id")].orEmpty().any { it.identity == identity } }

    private fun reachable(
        caller: Credential,
        walletId: String?,
    ): JsonObject? = walletsOf(caller.identity).firstOrNull { it.string("id") == walletId }

    private fun credentialInfo(credential: Credential): JsonObject =
        buildJsonObject {
            put("type", "direct")
            put("credentialId", credential.credentialId)
            put("expiresAt", OMSWalletIsoTimestamps.formatEpochMillis(credential.expiresAt))
            put("isCaller", true)
            put("identity", credential.identity.toJson())
        }

    private fun timestamp(): String = OMSWalletIsoTimestamps.formatEpochMillis(now())

    private fun Identity.toJson(): JsonObject =
        buildJsonObject {
            put("type", type)
            iss?.let { put("iss", it) }
            put("sub", sub)
        }

    private fun JsonObject.toIdentity(): Identity? {
        val type = string("type") ?: return null
        val sub = string("sub") ?: return null
        return Identity(type, string("iss"), sub)
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

    private fun ok(body: JsonElement): MockResponse =
        MockResponse
            .Builder()
            .code(200)
            .body(body.toString())
            .build()

    companion object {
        private const val X_WING_ENC_LENGTH = 1120

        fun error(
            name: String,
            code: Int,
            status: Int,
        ): MockResponse =
            MockResponse
                .Builder()
                .code(status)
                .body("""{"error":"$name","code":$code,"msg":"$name","status":$status}""")
                .build()
    }
}
