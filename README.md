# OMS Wallet Kotlin SDK

Add non-custodial OMS Wallet sign-in, signing, transactions and balances to Android apps.

[API reference](https://docs.polygon.technology/wallets/sdk/kotlin/api-reference) ·
[docs/api.md](docs/api.md)

## Requirements

- Kotlin 2.1 or newer, with coroutines. SDK calls are `suspend` functions.
- `compileSdk` 34 or newer, Java 17 compile options.
- Android 10 (API 29) or newer at runtime, because the service endpoints require TLS 1.3. The
  published artifact declares `minSdk 24`, so apps with a lower manifest floor, including Expo and
  React Native apps, can include it. Core library desugaring is not needed.
- The `INTERNET` permission in your app manifest. The SDK's library manifest declares no
  permissions, so network calls fail without it:

  ```xml
  <uses-permission android:name="android.permission.INTERNET" />
  ```
- An OMS publishable key from the [OMS Dashboard](https://dashboard.polygon.technology). Use a
  sandbox key for development and testnets.

## Install

The SDK is on Maven Central:

```kotlin
implementation("io.github.0xsequence:oms-wallet-kotlin-sdk:0.4.0")
```

It is pre-1.0: minor releases can contain breaking changes. This README also covers changes that
are not released yet, such as guest sign-in, account linking and Sign in with X. They are not in
`0.4.0`. See [Unreleased](MIGRATION.md#unreleased-waas-v130) in the migration guide.

## Quickstart

Turn on **Email** in the wallet settings of the [OMS Dashboard](https://dashboard.polygon.technology),
then sign in with an emailed code, sign a message and send a transaction:

```kotlin
import android.content.Context
import java.math.BigInteger
import technology.polygon.omswallet.Network
import technology.polygon.omswallet.OMSWallet

suspend fun quickstart(context: Context, readCode: suspend () -> String) {
    val omsWallet = OMSWallet(context = context, publishableKey = "your-publishable-key")

    omsWallet.wallet.startEmailAuth("user@example.com")
    // The code the user received by email.
    val wallet = omsWallet.wallet.completeEmailAuth(readCode()).wallet ?: return
    println("Wallet address: ${wallet.address}")

    val signature = omsWallet.wallet.signMessage(Network.AMOY, "hello from OMS Wallet")
    println("Signature: $signature")

    // A zero-value transaction to your own wallet on Polygon Amoy (testnet).
    // If your project does not sponsor gas, fund the wallet with test POL first.
    val transaction =
        omsWallet.wallet.sendTransaction(
            network = Network.AMOY,
            to = wallet.address,
            value = BigInteger.ZERO,
        )
    println("Status: ${transaction.status} ${transaction.txnHash ?: "no hash yet"}")
}
```

Call it from a coroutine, for example in `lifecycleScope.launch`
(`androidx.lifecycle:lifecycle-runtime-ktx`).

- A transaction that failed on chain is returned with status `Failed`. It is not thrown, so check
  `status`.
- If the call throws with code `TransactionExecutionUnconfirmed`, the transaction may have been
  sent. Do not send it again. Call `getTransactionStatus(txnId)` with the error's `txnId`.

To start without an account, sign in as a guest. The wallet's key stays on the device:

```kotlin
val guest = omsWallet.wallet.signInAsGuest()
println("Wallet address: ${guest.wallet.address}")
```

Guest sign-in has to be enabled for your project. Otherwise it fails with `OMS_REQUEST_FAILED` and
`upstreamError.name` is `"AuthMethodUnavailable"`. To keep a guest's wallets beyond the device,
[link an account](docs/sign-in.md#linked-accounts).

Create `OMSWallet` once at app startup. It restores a saved session automatically.

## Project settings

- **Publishable key.** The SDK derives the wallet API and indexer URLs from the key prefix and
  project segment. Choose the environment with the key; there is no endpoint setting.

  | Prefix | API base |
  |---|---|
  | `pk_sdbx_` | `https://sandbox-api.polygon.technology` |
  | `pk_live_` | `https://api.polygon.technology` |

- **Allowed origins.** The SDK sends no `Origin` header. Use a publishable key without allowed
  origins.
- **Sign-in methods.** Turn on Email, Google or Apple in the OMS Dashboard. Guest sign-in has to be
  enabled for your project.
- **OIDC redirects.** Register your return URI, such as `yourapp://auth/callback`, as an Android
  app link or intent filter before you test redirect auth.
- **Own sign-in providers.** A Google ID token needs a web client ID that OMS accepts as the
  audience. [Sign in with X](docs/sign-in.md#sign-in-with-x) needs your X app's client ID and secret
  configured for your project.

## What you can do

| Task | Start with | Guide |
|---|---|---|
| Sign in with email, Google, Apple, X or a custom OIDC provider | `signInWithOidcIdToken`, `startOidcRedirectAuth` | [Sign-in](docs/sign-in.md) |
| Sign in as a guest, or link accounts | `signInAsGuest`, `startEmailLink` | [Guest sessions](docs/sign-in.md#guest-sessions), [Linked accounts](docs/sign-in.md#linked-accounts) |
| Choose or claim a wallet yourself | `WalletSelectionBehavior.Manual` | [Manual wallet selection](docs/sign-in.md#manual-wallet-selection) |
| Follow session state and sign out | `onSessionChange`, `signOut` | [Sessions](docs/sessions.md) |
| Sign messages and typed data | `signMessage`, `signTypedData` | [Wallets and signing](docs/wallets.md) |
| Use Tron wallets or import a private key | `createWallet`, `importWallet` | [Tron wallets](docs/wallets.md#tron-wallets), [Import a wallet](docs/wallets.md#import-a-wallet) |
| Send transactions and call contracts | `sendTransaction`, `callContract` | [Transactions](docs/transactions.md) |
| Read balances and history | `indexer.getBalances`, `indexer.getTransactionHistory` | [Balances](docs/balances.md) |
| Format token amounts | `parseUnits`, `formatUnits` | [Unit formatting](docs/transactions.md#unit-formatting) |
| Manage access and remote sessions | `listAccess`, `authorizeRemoteAccess` | [Access and remote sessions](docs/remote-access.md) |

### Packages

Snippets in the guides omit most imports. All packages are under `technology.polygon.omswallet`:

- root: `OMSWallet`, `Network`, `SolanaNetwork`, `TronNetwork`, `OMSWalletException`,
  `OMSWalletErrorCode`, `OMSWalletOperation` and the session types (`OMSWalletSession`,
  `OMSWalletSessionAuth` and related).
- `.wallet`: auth and wallet-action results such as `CompleteAuthResult`,
  `PendingWalletSelection` and `OidcRedirectAuthResult`, plus OIDC provider configuration.
- `.models`: data models such as `Wallet`, `WalletType`, `WalletKeyOrigin`, `AccessGrant`,
  `SmartSessionGrant` and `WalletImportPrivateKey`.
- `.indexer`: `IndexerClient`, reached through `omsWallet.indexer`.
- `.utils`: helpers such as `parseUnits` and `formatUnits`.

## Errors

SDK methods throw `OMSWalletException` subclasses. Branch on `code`, an `OMSWalletErrorCode`. The
[error table](docs/error-contracts.md#error-codes) says for each code whether anything was sent and
what to do. The three to handle first:

- **Unknown outcome** (`TransactionExecutionUnconfirmed`, `WalletOutcomeUnconfirmed`): do not
  repeat the call. Check `getTransactionStatus(txnId)`, `listWallets()` or `listAccess()`.
- **Session ended** (`SessionExpired`, `SessionMissing`): sign in again.
- **Wrong key** (`OMSWalletValidationException` when creating `OMSWallet`, or HTTP 401): check the
  publishable key.

## Security

- Wallet API requests are signed with a non-extractable P-256 key in the Android Keystore.
- Sign-in, account linking, wallet listing, selection, creation, claim and import verify an AWS
  Nitro enclave attestation.
- Session restore does not store private signing material.
- Publishable keys are public identifiers. Never put a secret key (`sk_`) in an app.
- Details: [Security model](docs/security.md). To report a vulnerability, see
  [SECURITY.md](SECURITY.md).

## Examples and links

- [Sample app](app/README.md): Google, Apple, email and guest sign-in, signing and transactions.
- [Trails Actions](trails-actions/): a separate Android app for Trails swap and Earn flows.
- [API reference](docs/api.md)
- [Migration guide](MIGRATION.md): breaking changes in `0.3.0`, `0.4.0` and since `0.4.0`.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md).

## License

Apache-2.0. See [LICENSE](LICENSE).
