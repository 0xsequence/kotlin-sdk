# Wallets and signing

## Sign and verify messages

`signMessage` refuses a message that starts with `OMS Wallet reserved message:`, as text or
hex-encoded, with `OMSWalletValidationException`.

Use the selected wallet for signing.

```kotlin
val network = Network.AMOY

val signResult = omsWallet.wallet.signMessage(
    network = network,
    message = "hello from OMS Wallet",
)

val verifyResult = omsWallet.wallet.isValidMessageSignature(
    network = network,
    message = "hello from OMS Wallet",
    signature = signResult,
)
```

Every signature verification method (`isValidMessageSignature`,
`isValidTypedDataSignature`, `isValidSolanaMessageSignature`,
`isValidTronMessageSignature`, and `isValidTronTypedDataSignature`) accepts an optional
`walletAddress`. Pass it to verify a signature from any wallet, even while signed out.
When it is omitted, the SDK uses the active wallet's address: without a session it throws
`OMSWalletSessionException`, and when the active wallet belongs to another family (for
example an Ethereum wallet for `isValidSolanaMessageSignature`) it throws
`OMSWalletValidationException` before any request.

```kotlin
val valid = omsWallet.wallet.isValidMessageSignature(
    network = network,
    message = "hello from OMS Wallet",
    signature = signResult,
    walletAddress = "0x1111111111111111111111111111111111111111",
)
```

For a selected Solana wallet, off-chain messages use the Solana-specific methods and do not require
a cluster:

```kotlin
val signature = omsWallet.wallet.signSolanaMessage("hello from Solana")
val valid = omsWallet.wallet.isValidSolanaMessageSignature(
    message = "hello from Solana",
    signature = signature,
)
```

## Sign typed data

Typed data is a JSON object, or a `JsonPrimitive` string that holds one. The SDK sends it as a
string, so integers above 2^53 are signed and verified exactly. This also applies to Tron typed data.

```kotlin
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

val network = Network.AMOY
val typedDataJson =
    buildJsonObject {
        putJsonObject("types") {
            putJsonArray("EIP712Domain") {
                add(buildJsonObject {
                    put("name", "name")
                    put("type", "string")
                })
                add(buildJsonObject {
                    put("name", "version")
                    put("type", "string")
                })
                add(buildJsonObject {
                    put("name", "chainId")
                    put("type", "uint256")
                })
            }
            putJsonArray("Message") {
                add(buildJsonObject {
                    put("name", "contents")
                    put("type", "string")
                })
            }
        }
        put("primaryType", "Message")
        putJsonObject("domain") {
            put("name", "OMS Wallet")
            put("version", "1")
            put("chainId", JsonPrimitive(network.id.toLong()))
        }
        putJsonObject("message") {
            put("contents", "hello from OMS Wallet")
        }
    }

val typedSignature = omsWallet.wallet.signTypedData(
    network = network,
    typedData = typedDataJson,
)

val typedDataValid = omsWallet.wallet.isValidTypedDataSignature(
    network = network,
    typedData = typedDataJson,
    signature = typedSignature,
)
```

## Tron wallets

Tron wallets are EOAs and always execute in native mode, so the Tron methods take no
`mode` parameter. Create one with `createWallet(walletType = WalletType.Tron)`, sign in
with `walletType = WalletType.Tron`, or import a secp256k1 private key with
`WalletImportPrivateKey.Tron`. Tron addresses are Base58Check strings (`T…`). Supported
networks are `TronNetwork.Mainnet` (`tron:mainnet`) and `TronNetwork.Nile`
(`tron:nile`). TRC-10 tokens are not supported. Tron wallets are rejected by the EVM
and Solana signing and transaction methods and by `authorizeRemoteAccess` (and vice versa)
with `OMSWalletValidationException` before any request, based on the stored wallet type.

```kotlin
val wallet = omsWallet.wallet.createWallet(walletType = WalletType.Tron).wallet

val signature = omsWallet.wallet.signTronMessage("some message to sign")
val isValid =
    omsWallet.wallet.isValidTronMessageSignature(
        message = "some message to sign",
        signature = signature,
        walletAddress = wallet.address,
    )
```

`signTronTypedData` and `isValidTronTypedDataSignature` sign and verify TIP-712 typed
data, whose address values may be Base58Check. The verification methods accept an
optional Base58Check `walletAddress`; when it is omitted they verify against the active
Tron wallet. For TRX and TRC-20 transfers, see [Tron transactions](transactions.md#tron-transactions).

## Import a wallet

Listing, selecting, creating, claiming and importing wallets verify AWS Nitro enclave attestations;
see [Attestation](security.md#attestation).

```kotlin
val omsWallet =
    OMSWallet(
        context = context,
        publishableKey = "your-publishable-key",
    )

val imported =
    omsWallet.wallet.importWallet(
        privateKey = WalletImportPrivateKey.Ethereum("0x..."),
        reference = "Imported wallet",
    )
println(imported.wallet.keyOrigin == WalletKeyOrigin.Imported)
```

Importing a key whose address is already imported fails with `OMSWalletRequestException` and
`OMSWalletErrorCode.WalletAddressAlreadyImported` (`status` 409, not retryable).

Ethereum and Tron imports (`WalletImportPrivateKey.Ethereum`/`EthereumBytes` and
`WalletImportPrivateKey.Tron`/`TronBytes`) accept the same secp256k1 key format: a 32-byte raw
scalar or 64 hexadecimal digits, optionally prefixed with `0x`. Solana imports accept a 32-byte
seed or 64-byte keypair as raw bytes, or the base58 encoding of either. The SDK does not persist plaintext imported keys. For
caller-managed HPKE, use `getWalletImportRecipientKey` followed by `importEncryptedWallet`; both
responses remain attestation verified. `importWallet` seals the key with HPKE X-Wing
(ML-KEM-768 with X25519, `WalletImportCipherSuite.MlKem768X25519Sha256Aes256Gcm`).

## Get a wallet ID token

```kotlin
import kotlinx.serialization.json.JsonPrimitive

val idToken = omsWallet.wallet.getIdToken(ttlSeconds = 300u)
val scopedIdToken =
    omsWallet.wallet.getIdToken(
        ttlSeconds = 3_600u,
        customClaims = mapOf("role" to JsonPrimitive("member")),
    )
```
