package technology.polygon.omswallet.waas

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import technology.polygon.omswallet.OMSWalletResponseException
import technology.polygon.omswallet.internal.generated.waas.Account
import technology.polygon.omswallet.internal.generated.waas.AuthMode
import technology.polygon.omswallet.internal.generated.waas.AuthPurpose
import technology.polygon.omswallet.internal.generated.waas.Ciphersuite
import technology.polygon.omswallet.internal.generated.waas.CommitVerifierRequest
import technology.polygon.omswallet.internal.generated.waas.CommitVerifierResponse
import technology.polygon.omswallet.internal.generated.waas.CompleteAuthRequest
import technology.polygon.omswallet.internal.generated.waas.CompleteAuthResponse
import technology.polygon.omswallet.internal.generated.waas.ContractCallGrant
import technology.polygon.omswallet.internal.generated.waas.ERC20TransferGrant
import technology.polygon.omswallet.internal.generated.waas.Grant
import technology.polygon.omswallet.internal.generated.waas.GrantKind
import technology.polygon.omswallet.internal.generated.waas.Identity
import technology.polygon.omswallet.internal.generated.waas.IdentityType
import technology.polygon.omswallet.internal.generated.waas.ListWalletsResponse
import technology.polygon.omswallet.internal.generated.waas.NativeTransferGrant
import technology.polygon.omswallet.internal.generated.waas.ParamConstraint
import technology.polygon.omswallet.internal.generated.waas.PrepareResponse
import technology.polygon.omswallet.internal.generated.waas.RuleOperation
import technology.polygon.omswallet.internal.generated.waas.TypedDataDomainPin
import technology.polygon.omswallet.internal.generated.waas.TypedDataSignGrant
import technology.polygon.omswallet.internal.generated.waas.UsageWindow
import technology.polygon.omswallet.models.AbiArg
import technology.polygon.omswallet.models.AccessGrant
import technology.polygon.omswallet.models.AccessGrantPage
import technology.polygon.omswallet.models.AccessGrantType
import technology.polygon.omswallet.models.ContractCallParamConstraint
import technology.polygon.omswallet.models.FeeOption
import technology.polygon.omswallet.models.FeeOptionSelection
import technology.polygon.omswallet.models.FeeToken
import technology.polygon.omswallet.models.LinkedAccount
import technology.polygon.omswallet.models.OMSWalletIdentity
import technology.polygon.omswallet.models.Page
import technology.polygon.omswallet.models.RemoteAccessSession
import technology.polygon.omswallet.models.RemoteCredentialMetadata
import technology.polygon.omswallet.models.SmartSessionGrant
import technology.polygon.omswallet.models.SmartSessionGrantUsage
import technology.polygon.omswallet.models.SmartSessionRuleOperation
import technology.polygon.omswallet.models.SmartSessionUsageWindow
import technology.polygon.omswallet.models.SmartSessionWindowUsage
import technology.polygon.omswallet.models.TransactionMode
import technology.polygon.omswallet.models.TransactionStatus
import technology.polygon.omswallet.models.TransactionStatusResponse
import technology.polygon.omswallet.models.TypedDataFieldConstraint
import technology.polygon.omswallet.models.Wallet
import technology.polygon.omswallet.models.WalletCredential
import technology.polygon.omswallet.models.WalletImportCipherSuite
import technology.polygon.omswallet.models.WalletKeyOrigin
import technology.polygon.omswallet.models.WalletType
import technology.polygon.omswallet.wallet.OidcIdToken
import technology.polygon.omswallet.wallet.isEthereumHexAddress
import technology.polygon.omswallet.wallet.requireValidAddressChecksum
import java.math.BigInteger
import technology.polygon.omswallet.internal.generated.waas.AbiArg as WaasAbiArg
import technology.polygon.omswallet.internal.generated.waas.CredentialInfo as WaasCredentialInfo
import technology.polygon.omswallet.internal.generated.waas.CredentialMetadata as WaasCredentialMetadata
import technology.polygon.omswallet.internal.generated.waas.CredentialType as WaasCredentialType
import technology.polygon.omswallet.internal.generated.waas.FeeOption as WaasFeeOption
import technology.polygon.omswallet.internal.generated.waas.FeeOptionSelection as WaasFeeOptionSelection
import technology.polygon.omswallet.internal.generated.waas.FeeToken as WaasFeeToken
import technology.polygon.omswallet.internal.generated.waas.GrantUsage as WaasGrantUsage
import technology.polygon.omswallet.internal.generated.waas.KeyOrigin as WaasKeyOrigin
import technology.polygon.omswallet.internal.generated.waas.ListAccessResponse as WaasListAccessResponse
import technology.polygon.omswallet.internal.generated.waas.NetworkFamily as WaasNetworkFamily
import technology.polygon.omswallet.internal.generated.waas.Page as WaasPage
import technology.polygon.omswallet.internal.generated.waas.SessionInfo as WaasSessionInfo
import technology.polygon.omswallet.internal.generated.waas.TransactionMode as WaasTransactionMode
import technology.polygon.omswallet.internal.generated.waas.TransactionStatus as WaasTransactionStatus
import technology.polygon.omswallet.internal.generated.waas.TransactionStatusResponse as WaasTransactionStatusResponse
import technology.polygon.omswallet.internal.generated.waas.TypedDataFieldConstraint as WaasTypedDataFieldConstraint
import technology.polygon.omswallet.internal.generated.waas.Wallet as WaasWallet
import technology.polygon.omswallet.internal.generated.waas.WalletType as WaasWalletType

private val UNSIGNED_DECIMAL_PATTERN = Regex("^(0|[1-9][0-9]*)$")
private val HEX32_PATTERN = Regex("^0x[0-9a-fA-F]{64}$")

internal data class VerifierCommitment(
    val verifier: String,
    val challenge: String,
)

internal data class WalletAuthCompletion(
    val wallets: List<Wallet>,
    val nextWalletsCursor: String?,
    val claimableWallets: List<Wallet>,
    val email: String?,
    val identity: Identity,
    val credential: WalletCredential,
)

internal data class WalletsPage(
    val wallets: List<Wallet>,
    val nextCursor: String?,
)

internal data class PreparedWalletTransaction(
    val txnId: String,
    val sponsored: Boolean,
    val feeOptions: List<FeeOption>,
    /** The worst-case Tron burn WaaS fit the transaction under, in sun; present only when a cap was applied. */
    val maxBurn: String? = null,
) {
    /**
     * WaaS applied a requested cap only if the quote carries `maxBurn`; an enclave without the
     * feature ignores the request field. Nothing has been sent yet, so a quote that does not prove the
     * cap stops here.
     */
    fun requireTronMaxBurnFits(cap: BigInteger?) {
        if (cap == null) return
        val quoted =
            maxBurn?.takeIf { UNSIGNED_DECIMAL_PATTERN.matches(it) }?.let(::BigInteger)
                ?: throw OMSWalletResponseException(message = "WaaS did not confirm the maxBurn cap; nothing was sent")
        if (quoted > cap) {
            throw OMSWalletResponseException(
                message = "WaaS quoted a worst-case burn of $quoted sun, above the maxBurn cap of $cap; nothing was sent",
            )
        }
    }
}

/**
 * Typed data is sent as a JSON string: the wallet API rounds integers above 2^53 in a JSON object.
 * A [JsonElement] keeps a number's digits, so its string form is exact.
 */
internal fun typedDataJsonString(typedData: JsonElement): JsonElement =
    if (typedData is JsonPrimitive && typedData.isString) typedData else JsonPrimitive(typedData.toString())

internal fun emailCommitRequest(
    email: String,
    purpose: AuthPurpose? = null,
): CommitVerifierRequest =
    CommitVerifierRequest(
        identityType = IdentityType.Email,
        authMode = AuthMode.OTP,
        metadata = emptyMap(),
        handle = email,
        purpose = purpose,
    )

internal fun oidcIdTokenCommitRequest(
    idToken: String,
    issuer: String,
    audience: String,
    purpose: AuthPurpose? = null,
): CommitVerifierRequest =
    CommitVerifierRequest(
        identityType = IdentityType.OIDC,
        authMode = AuthMode.IDToken,
        metadata =
            mapOf(
                "iss" to issuer,
                "aud" to audience,
                "exp" to OidcIdToken.expiresAtEpochSeconds(idToken).toString(),
            ),
        handle = OidcIdToken.handleHash(idToken),
        purpose = purpose,
    )

internal fun redirectCommitRequest(
    identityType: IdentityType,
    issuer: String,
    clientId: String,
    redirectUri: String,
    authMode: AuthMode,
    purpose: AuthPurpose? = null,
): CommitVerifierRequest =
    CommitVerifierRequest(
        identityType = identityType,
        authMode = authMode,
        metadata =
            mapOf(
                "iss" to issuer,
                "aud" to clientId,
                "redirect_uri" to redirectUri,
            ),
        purpose = purpose,
    )

/** Guest sign-in: the device identity is the signing key itself, so there is nothing to prove. */
internal fun deviceCommitRequest(): CommitVerifierRequest =
    CommitVerifierRequest(
        identityType = IdentityType.Device,
        authMode = AuthMode.Device,
        metadata = emptyMap(),
    )

internal fun deviceCompleteRequest(
    verifier: String,
    sessionLifetimeSeconds: UInt,
): CompleteAuthRequest =
    CompleteAuthRequest(
        identityType = IdentityType.Device,
        authMode = AuthMode.Device,
        verifier = verifier,
        answer = "",
        lifetime = sessionLifetimeSeconds,
    )

internal fun ListWalletsResponse.toModel(): WalletsPage =
    WalletsPage(
        wallets = wallets.map { it.toModel() },
        nextCursor = page?.cursor?.takeIf { it.isNotBlank() },
    )

internal fun CommitVerifierResponse.toVerifierCommitment(): VerifierCommitment =
    VerifierCommitment(
        verifier = verifier,
        challenge = challenge,
    )

internal fun CompleteAuthResponse.toWalletAuthCompletion(): WalletAuthCompletion =
    WalletAuthCompletion(
        wallets = wallets.map { it.toModel() },
        nextWalletsCursor = page?.cursor?.takeIf { it.isNotBlank() },
        claimableWallets = claimable.orEmpty().map { it.toModel() },
        email = email,
        identity = identity,
        credential = credential.toWalletCredential(),
    )

internal fun WalletType.toNetworkFamily(): WaasNetworkFamily =
    when (this) {
        WalletType.Ethereum -> WaasNetworkFamily.EVM
        WalletType.Solana -> WaasNetworkFamily.Solana
        WalletType.Tron -> WaasNetworkFamily.Tron
        WalletType.UNKNOWN_DEFAULT -> WaasNetworkFamily.UNKNOWN_DEFAULT
    }

internal fun WalletImportCipherSuite.toWaas(): Ciphersuite =
    when (this) {
        WalletImportCipherSuite.X25519Sha256Aes256Gcm -> Ciphersuite.X25519_SHA256_AES_256_GCM
        WalletImportCipherSuite.X25519Sha256ChaCha20Poly1305 -> Ciphersuite.X25519_SHA256_ChaCha20_Poly1305
        WalletImportCipherSuite.P256Sha256Aes256Gcm -> Ciphersuite.P256_SHA256_AES_256_GCM
        WalletImportCipherSuite.P256Sha256ChaCha20Poly1305 -> Ciphersuite.P256_SHA256_ChaCha20_Poly1305
        WalletImportCipherSuite.MlKem768X25519Sha256Aes256Gcm -> Ciphersuite.MLKEM768_X25519_SHA256_AES_256_GCM
        WalletImportCipherSuite.MlKem768X25519Sha256ChaCha20Poly1305 -> Ciphersuite.MLKEM768_X25519_SHA256_ChaCha20_Poly1305
    }

private fun WaasWalletType.toModel(): WalletType =
    when (this) {
        WaasWalletType.Ethereum -> WalletType.Ethereum
        WaasWalletType.Solana -> WalletType.Solana
        WaasWalletType.Tron -> WalletType.Tron
        WaasWalletType.UNKNOWN_DEFAULT -> WalletType.UNKNOWN_DEFAULT
    }

private fun WaasNetworkFamily.toWalletType(): WalletType =
    when (this) {
        WaasNetworkFamily.EVM -> WalletType.Ethereum

        WaasNetworkFamily.Solana -> WalletType.Solana

        WaasNetworkFamily.Tron -> WalletType.Tron

        WaasNetworkFamily.UNKNOWN_DEFAULT -> throw OMSWalletResponseException(
            message = "Wallet response has an invalid networkFamily",
        )
    }

private fun WaasKeyOrigin.toModel(): WalletKeyOrigin =
    when (this) {
        WaasKeyOrigin.Enclave -> WalletKeyOrigin.Enclave

        WaasKeyOrigin.Imported -> WalletKeyOrigin.Imported

        WaasKeyOrigin.UNKNOWN_DEFAULT -> throw OMSWalletResponseException(
            message = "Wallet response has an invalid keyOrigin",
        )
    }

internal fun TransactionMode.toWaas(): WaasTransactionMode =
    when (this) {
        TransactionMode.Native -> WaasTransactionMode.Native
        TransactionMode.Relayer -> WaasTransactionMode.Relayer
        TransactionMode.UNKNOWN_DEFAULT -> WaasTransactionMode.UNKNOWN_DEFAULT
    }

internal fun WaasTransactionStatus.toModel(): TransactionStatus =
    when (this) {
        WaasTransactionStatus.Quoted -> TransactionStatus.Quoted
        WaasTransactionStatus.Pending -> TransactionStatus.Pending
        WaasTransactionStatus.Executed -> TransactionStatus.Executed
        WaasTransactionStatus.Failed -> TransactionStatus.Failed
        WaasTransactionStatus.UNKNOWN_DEFAULT -> TransactionStatus.UNKNOWN_DEFAULT
    }

internal fun WaasWallet.toModel(): Wallet {
    val type =
        networkFamily?.toWalletType() ?: throw OMSWalletResponseException(
            message = "Wallet response is missing networkFamily",
        )
    // Checks the shape only; EIP-55 checksum casing is not enforced.
    if (type == WalletType.Ethereum && !address.isEthereumHexAddress()) {
        throw OMSWalletResponseException(message = "Ethereum wallet response has an invalid address")
    }
    return Wallet(
        id = id,
        type = type,
        address = address,
        reference = reference,
        keyOrigin =
            keyOrigin?.toModel() ?: throw OMSWalletResponseException(
                message = "Wallet response is missing keyOrigin",
            ),
    )
}

private fun WaasFeeToken.toModel(): FeeToken =
    FeeToken(
        network = network,
        name = name,
        symbol = symbol,
        type = type,
        decimals = decimals,
        logoUrl = logoUrl,
        contractAddress = contractAddress,
        tokenId = tokenId,
    )

private fun WaasFeeOption.toModel(): FeeOption =
    FeeOption(
        token = token.toModel(),
        value = value,
        displayValue = displayValue,
    )

internal fun FeeOptionSelection.toWaas(): WaasFeeOptionSelection =
    WaasFeeOptionSelection(
        token = token,
        index = index,
    )

internal fun Page.toWaas(): WaasPage =
    WaasPage(
        limit = limit,
        cursor = cursor,
    )

internal fun AbiArg.toWaas(): WaasAbiArg =
    WaasAbiArg(
        type = type,
        value = value,
    )

internal fun WaasCredentialInfo.toWalletCredential(): WalletCredential =
    WalletCredential(
        credentialId = credentialId,
        expiresAt = expiresAt,
        isCaller = isCaller,
    )

private fun WaasCredentialInfo.toModel(): AccessGrant =
    when (type) {
        WaasCredentialType.Direct -> {
            AccessGrant.Direct(toWalletCredential(), identity?.toModel())
        }

        WaasCredentialType.Remote -> {
            AccessGrant.Remote(
                credential = toWalletCredential(),
                sessionId =
                    sessionId?.takeIf(String::isNotBlank)
                        ?: throw OMSWalletResponseException(message = "Remote access credential is missing sessionId"),
                metadata =
                    metadata?.toModel()
                        ?: throw OMSWalletResponseException(message = "Remote access credential is missing metadata"),
                grants =
                    grants?.entries?.map { it.toModel() }
                        ?: throw OMSWalletResponseException(message = "Remote access credential is missing grants"),
                identity = identity?.toModel(),
            )
        }

        WaasCredentialType.UNKNOWN_DEFAULT -> {
            throw OMSWalletResponseException(message = "Access response has an invalid credential type")
        }
    }

internal fun Account.toModel(): LinkedAccount =
    LinkedAccount(
        identity = identity.toModel(),
        walletId = walletId,
        email = email,
        linkedAt = linkedAt,
        isCaller = isCaller,
    )

private fun Identity.toModel(): OMSWalletIdentity {
    if (type == IdentityType.UNKNOWN_DEFAULT || sub.isBlank()) {
        throw OMSWalletResponseException(message = "Identity is missing required fields")
    }
    return OMSWalletIdentity(type = type.wireValue, issuer = iss?.takeIf(String::isNotBlank), subject = sub)
}

internal fun WaasListAccessResponse.toModel(): AccessGrantPage =
    AccessGrantPage(
        grants = credentials.map { it.toModel() },
        page =
            page?.let {
                Page(
                    limit = it.limit,
                    cursor = it.cursor,
                )
            },
    )

internal fun AccessGrantType.toWaas(): WaasCredentialType =
    when (this) {
        AccessGrantType.Direct -> WaasCredentialType.Direct
        AccessGrantType.Remote -> WaasCredentialType.Remote
    }

internal fun WaasCredentialMetadata.toModel(): RemoteCredentialMetadata =
    RemoteCredentialMetadata(
        appUrl = appUrl,
        appName = appName,
        appLogoUrl = appLogoUrl,
        custom = custom,
    )

internal fun SmartSessionGrant.toWaas(index: Int): Grant =
    when (this) {
        is SmartSessionGrant.NativeTransfer -> {
            to?.forEachIndexed { recipient, address ->
                require(address.isEthereumHexAddress()) { "Invalid native transfer recipient" }
                requireValidAddressChecksum(address, "grants[$index].to[$recipient]")
            }
            require(limit.signum() >= 0) { "Native transfer limit must be non-negative" }
            Grant(
                kind = GrantKind.NativeTransfer,
                nativeTransfer = NativeTransferGrant(to = to, limit = limit.toString()),
            )
        }

        is SmartSessionGrant.Erc20Transfer -> {
            require(token.isEthereumHexAddress()) { "Invalid ERC-20 token address" }
            require(to?.isEthereumHexAddress() != false) { "Invalid ERC-20 recipient" }
            requireValidAddressChecksum(token, "grants[$index].token")
            to?.let { requireValidAddressChecksum(it, "grants[$index].to") }
            require(limit.signum() >= 0) { "ERC-20 transfer limit must be non-negative" }
            Grant(
                kind = GrantKind.ERC20Transfer,
                erc20transfer =
                    ERC20TransferGrant(
                        token = token,
                        to = to,
                        limit = limit.toString(),
                        cumulative = cumulative,
                    ),
            )
        }

        is SmartSessionGrant.ContractCall -> {
            require(to.isEthereumHexAddress()) { "Invalid contract address" }
            requireValidAddressChecksum(to, "grants[$index].to")
            params?.forEachIndexed { paramIndex, param ->
                if (param.type == "address") {
                    requireValidAddressChecksum(param.value, "grants[$index].params[$paramIndex].value")
                }
            }
            Grant(
                kind = GrantKind.ContractCall,
                contractCall =
                    ContractCallGrant(
                        to = to,
                        signature = signature,
                        params =
                            params?.map {
                                ParamConstraint(
                                    name = it.name,
                                    type = it.type,
                                    operation = it.operation.toWaas(),
                                    value = it.value,
                                    cumulative = it.cumulative,
                                )
                            },
                    ),
            )
        }

        is SmartSessionGrant.TypedDataSign -> {
            Grant(
                kind = GrantKind.TypedDataSign,
                typedDataSign =
                    TypedDataSignGrant(
                        domain =
                            TypedDataDomainPin(
                                name = domain.name,
                                version = domain.version,
                                chainId = domain.chainId.toString(),
                                verifyingContract = domain.verifyingContract,
                                salt = domain.salt,
                            ),
                        types = types,
                        primaryType = primaryType,
                        fields =
                            fields?.map {
                                WaasTypedDataFieldConstraint(
                                    path = it.path,
                                    operation = it.operation.toWaas(),
                                    value = it.value,
                                    cumulative = it.cumulative,
                                )
                            },
                        maxUses = maxUses,
                        window = window?.let { UsageWindow(start = it.start, duration = it.durationSeconds, maxUses = it.maxUses) },
                    ),
            )
        }

        SmartSessionGrant.Unknown -> {
            throw IllegalArgumentException("A grant of a kind this SDK version does not know cannot be authorized")
        }
    }

private fun SmartSessionRuleOperation.toWaas(): RuleOperation =
    when (this) {
        SmartSessionRuleOperation.Equal -> RuleOperation.Equal
        SmartSessionRuleOperation.NotEqual -> RuleOperation.NotEqual
        SmartSessionRuleOperation.Gte -> RuleOperation.Gte
        SmartSessionRuleOperation.Lte -> RuleOperation.Lte
    }

private fun RuleOperation.toModel(): SmartSessionRuleOperation =
    when (this) {
        RuleOperation.Equal -> SmartSessionRuleOperation.Equal
        RuleOperation.NotEqual -> SmartSessionRuleOperation.NotEqual
        RuleOperation.Gte -> SmartSessionRuleOperation.Gte
        RuleOperation.Lte -> SmartSessionRuleOperation.Lte
        RuleOperation.UNKNOWN_DEFAULT -> throw OMSWalletResponseException(message = "Session contains an invalid constraint operation")
    }

/**
 * Reads a grant WaaS returned. Shape only: WaaS validated it when it was authorized. A kind this
 * SDK does not know is [SmartSessionGrant.Unknown], so one new grant does not make a whole
 * session unreadable.
 */
private fun Grant.toModel(): SmartSessionGrant =
    when (kind) {
        GrantKind.NativeTransfer -> {
            val entry =
                nativeTransfer
                    ?: throw OMSWalletResponseException(message = "Session contains an invalid native transfer grant")
            entry.to?.forEach { requireResponseAddress(it, "native transfer recipient") }
            SmartSessionGrant.NativeTransfer(
                to = entry.to,
                limit = entry.limit.toUnsignedBigInteger("native transfer limit"),
            )
        }

        GrantKind.ERC20Transfer -> {
            val entry =
                erc20transfer
                    ?: throw OMSWalletResponseException(message = "Session contains an invalid ERC-20 transfer grant")
            requireResponseAddress(entry.token, "ERC-20 token")
            entry.to?.let { requireResponseAddress(it, "ERC-20 recipient") }
            SmartSessionGrant.Erc20Transfer(
                token = entry.token,
                to = entry.to,
                limit = entry.limit.toUnsignedBigInteger("ERC-20 transfer limit"),
                cumulative = entry.cumulative,
            )
        }

        GrantKind.ContractCall -> {
            val entry =
                contractCall
                    ?: throw OMSWalletResponseException(message = "Session contains an invalid contract call grant")
            requireResponseAddress(entry.to, "contract")
            SmartSessionGrant.ContractCall(
                to = entry.to,
                signature = entry.signature,
                params =
                    entry.params?.map {
                        ContractCallParamConstraint(
                            name = it.name,
                            type = it.type,
                            operation = it.operation.toModel(),
                            value = it.value,
                            cumulative = it.cumulative,
                        )
                    },
            )
        }

        GrantKind.TypedDataSign -> {
            val entry =
                typedDataSign
                    ?: throw OMSWalletResponseException(message = "Session contains an invalid typed-data grant")
            val chainId = entry.domain.chainId.toLongOrNull()
            if (chainId == null || chainId <= 0 || chainId.toString() != entry.domain.chainId) {
                throw OMSWalletResponseException(message = "Session contains an invalid typed-data chain ID")
            }
            entry.domain.verifyingContract?.let { requireResponseAddress(it, "typed-data verifying contract") }
            if (entry.domain.salt?.matches(HEX32_PATTERN) == false) {
                throw OMSWalletResponseException(message = "Session contains an invalid typed-data salt")
            }
            if (entry.types !is JsonObject) {
                throw OMSWalletResponseException(message = "Session contains invalid typed-data types")
            }
            SmartSessionGrant.TypedDataSign(
                domain =
                    technology.polygon.omswallet.models.TypedDataDomainPin(
                        name = entry.domain.name,
                        version = entry.domain.version,
                        chainId = chainId,
                        verifyingContract = entry.domain.verifyingContract,
                        salt = entry.domain.salt,
                    ),
                types = entry.types,
                primaryType = entry.primaryType,
                fields =
                    entry.fields?.map {
                        TypedDataFieldConstraint(
                            path = it.path,
                            operation = it.operation.toModel(),
                            value = it.value,
                            cumulative = it.cumulative,
                        )
                    },
                maxUses = entry.maxUses,
                window =
                    entry.window?.let {
                        SmartSessionUsageWindow(start = it.start, durationSeconds = it.duration, maxUses = it.maxUses)
                    },
            )
        }

        GrantKind.UNKNOWN_DEFAULT -> {
            SmartSessionGrant.Unknown
        }
    }

internal fun WaasSessionInfo.toModel(): RemoteAccessSession {
    val parsedChainId = chainId.toIntOrNull()
    if (parsedChainId == null || parsedChainId <= 0 || parsedChainId.toString() != chainId) {
        throw OMSWalletResponseException(message = "Session contains an invalid chain ID")
    }
    requireResponseAddress(signerAddress, "signer address")
    if (sessionId.isBlank() || walletId.isBlank() || expiresAt.isBlank()) {
        throw OMSWalletResponseException(message = "Session response is missing required fields")
    }
    return RemoteAccessSession(
        sessionId = sessionId,
        walletId = walletId,
        signerAddress = signerAddress,
        grants = grants.entries.map { it.toModel() },
        chainId = parsedChainId,
        expiresAt = expiresAt,
    )
}

internal fun WaasGrantUsage.toModel(): SmartSessionGrantUsage =
    SmartSessionGrantUsage(
        grant = grant.toModel(),
        used = used?.toUnsignedBigInteger("grant usage"),
        uses = uses,
        window =
            window?.let {
                SmartSessionWindowUsage(
                    index = it.index,
                    uses = it.uses,
                    used = it.used?.toUnsignedBigInteger("grant usage window"),
                )
            },
    )

private fun String.toUnsignedBigInteger(field: String): BigInteger {
    val parsed = toBigIntegerOrNull()
    if (parsed == null || parsed.signum() < 0 || parsed.toString() != this) {
        throw OMSWalletResponseException(message = "Session contains an invalid $field")
    }
    return parsed
}

private fun requireResponseAddress(
    value: String,
    field: String,
) {
    if (!value.isEthereumHexAddress()) {
        throw OMSWalletResponseException(message = "Session contains an invalid $field")
    }
}

internal fun WaasTransactionStatusResponse.toModel(): TransactionStatusResponse =
    TransactionStatusResponse(
        status = status.toModel(),
        txnHash = txnHash,
    )

internal fun PrepareResponse.toPreparedWalletTransaction(): PreparedWalletTransaction =
    PreparedWalletTransaction(
        txnId = txnId,
        sponsored = sponsored,
        feeOptions = feeOptions.map { it.toModel() },
        maxBurn = maxBurn,
    )
