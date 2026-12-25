# Access and remote sessions

## List and revoke access

```kotlin
val grants = omsWallet.wallet.listAccess(pageSize = 25u)
omsWallet.wallet.listAccessPages(pageSize = 25u).collect { page ->
    println(page.grants)
}

grants
    .firstOrNull { !it.credential.isCaller }
    ?.let { grant ->
        when (grant) {
            is AccessGrant.Direct ->
                omsWallet.wallet.revokeAccess(credentialId = grant.credential.credentialId)
            is AccessGrant.Remote ->
                omsWallet.wallet.revokeAccess(
                    credentialId = grant.credential.credentialId,
                    sessionId = grant.sessionId,
                )
        }
    }
```

## Remote access (smart sessions)

For an owner-approved smart session, inspect the remote credential before showing consent, then
authorize bounded grants: `SmartSessionGrant.NativeTransfer`, `Erc20Transfer`, `ContractCall` (one
contract function, with optional parameter constraints) and `TypedDataSign` (one EIP-712 primary
type). Backend credential registration and execution stay outside
this SDK surface. The wallet service caps the requested session expiry at the remote credential's expiry.

A wallet can have a limited number of active remote sessions (100 by default). When it is at the
limit, `authorizeRemoteAccess` throws `OMSWalletRequestException` (`OMS_REQUEST_FAILED`, status `409`,
`retryable = false`) with `upstreamError.name = "SessionCapExceeded"` and `upstreamError.code = "7208"`.
Revoke an existing remote session with `revokeAccess` (find it with `listAccess`) and authorize again.

When `authorizeRemoteAccess` fails with `OMS_WALLET_OUTCOME_UNCONFIRMED`, the access may have been
authorized: call `listAccess` and revoke the entry you do not recognise before authorizing again.

```kotlin
val credentialId = "remote-credential-id"
val metadata = omsWallet.wallet.inspectRemoteCredential(credentialId)
// Render these returned public fields in your app's consent UI before authorizing access.
println("${metadata.appName} ${metadata.appUrl}")

val requestedExpiry = java.time.Instant.now().plusSeconds(3_600).toString()

val session =
    omsWallet.wallet.authorizeRemoteAccess(
        credentialId = credentialId,
        network = Network.POLYGON,
        grants =
            listOf(
                SmartSessionGrant.NativeTransfer(
                    to = "0x1111111111111111111111111111111111111111",
                    limit = java.math.BigInteger("1000000000000000"),
                ),
            ),
        expiresAt = requestedExpiry,
    )

val details = omsWallet.wallet.getRemoteAccessSession(session.sessionId)
// Grants read back may include SmartSessionGrant.ContractCall, TypedDataSign, and Unknown for kinds this SDK version does not know.
val usage = omsWallet.wallet.getRemoteAccessSessionUsage(session.sessionId, Network.POLYGON)
omsWallet.wallet.revokeAccess(
    credentialId = credentialId,
    sessionId = session.sessionId,
)
```
