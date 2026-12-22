# OMS Wallet Kotlin SDK

Build non-custodial OMS Wallet experiences on Android and Kotlin with email and
OIDC auth, secure session restore, message signing, transactions, and indexer
reads through a single `OMSWallet` root object.

[API reference](https://docs.polygon.technology/wallets/sdk/kotlin/api-reference)

## Installation

Maven Central:

```kotlin
implementation("io.github.0xsequence:oms-wallet-kotlin-sdk:0.4.0")
```

## Compatibility

- Android 10 / API 29 or newer
- Android `compileSdk 34` or newer
- Java 17 Android compile options
- Kotlin/Android app using the Android library module

The SDK does not require consumer apps to enable core library desugaring.

The SDK targets WaaS v1.3.0. It trusts only the v1.3.0 enclave measurements (PCR0) for Staging and
Production, and sign-in and wallet import require `Sequence/2` attestations, which earlier WaaS
releases do not emit.

## Before You Start

- Use an OMS publishable key for your project. Use sandbox/dev keys for local
  development and testnet flows.
- Register any OIDC return URI you use, such as `yourapp://auth/callback`, as an
  Android app link or intent filter before testing redirect auth.
- Declare the `INTERNET` permission in your app manifest. The SDK's library
  manifest declares no permissions, so network calls fail without it:

  ```xml
  <uses-permission android:name="android.permission.INTERNET" />
  ```
- Start with sign-in, message signing, or balance reads. Transaction examples
  below use Polygon Amoy; mainnet transactions can move real funds.

## Quick Start

```kotlin
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import technology.polygon.omswallet.Network
import technology.polygon.omswallet.OMSWallet
import technology.polygon.omswallet.wallet.CompleteAuthResult

lifecycleScope.launch {
    val omsWallet = OMSWallet(
        context = this@MainActivity,
        publishableKey = "your-publishable-key",
    )

    omsWallet.wallet.startEmailAuth("user@example.com")

    // Use the one-time code the user enters from their email inbox.
    val result = omsWallet.wallet.completeEmailAuth("123456")
    if (result is CompleteAuthResult.WalletSelected) {
        val wallet = result.wallet
        println("Wallet address: ${wallet.address}")

        val signature =
            omsWallet.wallet.signMessage(
                network = Network.AMOY,
                message = "hello from OMS Wallet",
            )
        println("Signature: $signature")

        // Read balances from the chains your app needs.
        val balances =
            omsWallet.indexer.getBalances(
                walletAddress = wallet.address,
                networks = listOf(Network.POLYGON, Network.BASE, Network.ARBITRUM),
                includeMetadata = true,
            )
        println("Balances: $balances")
    }
}
```

The SDK derives wallet API and indexer routing from the publishable key.

### Packages

Snippets after the Quick Start omit imports. Types live in these packages, all
under `technology.polygon.omswallet`:

- `technology.polygon.omswallet`: the `OMSWallet` entry point, `Network`,
  `OMSWalletException`, `OMSWalletErrorCode`, `OMSWalletOperation`, and the
  session types (`OMSWalletSession`, `OMSWalletSessionAuth`, and related), and the
  Solana and Tron network enums (`SolanaNetwork`, `TronNetwork`).
- `technology.polygon.omswallet.wallet`: auth and wallet-action results such as
  `CompleteAuthResult`, `PendingWalletSelection`, and `OidcRedirectAuthResult`,
  plus OIDC provider configuration.
- `technology.polygon.omswallet.models`: data models such as `Wallet`,
  `WalletType`, `WalletKeyOrigin`, `AccessGrant`, `SmartSessionGrant`, and
  `WalletImportPrivateKey`.
- `technology.polygon.omswallet.indexer`: `IndexerClient`, reached through
  `omsWallet.indexer`.
- `technology.polygon.omswallet.utils`: helpers such as `parseUnits` and
  `formatUnits`.

## Overview

`OMSWallet` exposes two sub-clients:

| Property | Type | Description |
|---|---|---|
| `omsWallet.wallet` | `WalletClient` | Authentication, session, signing, access management, and transaction helpers. |
| `omsWallet.indexer` | `IndexerClient` | Token balance and on-chain query helpers. |

## Capabilities

- email sign-in
- OIDC ID-token sign-in
- OIDC redirect sign-in with built-in Google and Apple provider defaults, and X sign-in through your own X app
- guest sign-in without an account, upgraded later by linking one
- linked accounts: link, list, and unlink identities on one wallet
- Android Keystore-backed request signing
- enclave attestation checks with a pinned, council, or combined endorsement policy
- persisted wallet session metadata
- wallet selection and wallet creation flows
- Ethereum, Solana, and Tron wallets (create, import, select)
- message and typed-data signing
- transaction sending, contract calls, and transaction status lookup
- wallet access listing and revocation
- message and typed-data signature verification
- native and token balance lookups plus transaction history through the indexer
- unit formatting and parsing helpers for raw token amounts

## Security Model

Sign-in (`CommitVerifier` and `CompleteAuth`, including guest sign-in), account linking
(`startEmailLink`, `completeEmailLink`, `linkOidcIdToken`, and the redirect link), and wallet import
verify the AWS Nitro enclave attestation that the wallet API attaches to each response (`X-Attestation-Document`). Its user data is
`Sequence/<version>:<base64 SHA-256>` over the method, path, request body, and response body; version 2
also covers the exact `OMS-Wallet-Signature` header the SDK sent (or an empty line when there is none),
so a relay cannot re-sign a sign-in with its own credential unnoticed. Sign-in, linking, and wallet
import require version 2; sign-in fails with `OMSWalletAttestationException` before the SDK submits any OTP
or token.

Completed wallet-session metadata is restored automatically when `OMSWallet` is
created. Session restore does not store private signing material. Pending email
OTP state is kept in memory. OIDC redirect state is stored only to complete the
browser redirect flow and is cleared when the flow completes, fails, or is
replaced.

A stored session whose expiry has passed may still be active on the wallet API, so unless its
requested lifetime has run out it is restored and the read after the restore decides. Before treating a session that is active in memory as
expired, the SDK asks the wallet API for the credential's current expiry, which may have
been extended with use (a session whose requested lifetime has run out ends without asking). If the device is offline at that point, the session is kept: the
expiry check is retried later, and protected operations fail with the network error
instead. Sessions the wallet API reports as expired, unknown, or revoked are made inactive
before protected wallet operations and throw `OMSWalletSessionException` with
`code = OMSWalletErrorCode.SessionExpired`. The same happens when the wallet API rejects
the session's credential as unknown or expired during a request, except in a guest session: there
7202 and 7203 fail as `OMS_REQUEST_FAILED` and the session is kept (see Guest Sessions). The SDK
clears the active signer/session state, but keeps expired completed-session
metadata in storage until the app starts a new auth flow or calls `signOut()`, so the
expiry is replayed to listeners after the process is recreated.

### Keep your UI in sync

`onSessionChange` calls your listener on the Android main thread after every change of
`activeWallet` or `session`: a sign-in, a wallet switch, an expiry update, a sign-out, or an
expiry. Subscribe first, then read `activeWallet` and `session`, so no change is missed. Listeners
run shortly after the change, never during the call that made it, so `activeWallet` and `session`
are always the current state.

| Change | Meaning |
| --- | --- |
| `SignedIn` | A sign-in made a wallet active |
| `WalletChanged` | Another wallet of the same sign-in became active |
| `ExpiryUpdated` | `session.expiresAt` moved; safe to ignore unless you show it |
| `SignedOut` | There is no session any more and it did not expire: `signOut()`, a new sign-in started while signed in, or another process signing in. Not necessarily the user's choice; don't navigate away from a sign-in in progress |
| `Expired` | The session expired, or the wallet API no longer accepts it; `expiredSession` has its wallet and auth for reauthentication |

A listener added while signed out first receives the last `Expired` change, if a session expired
since the last sign-in or sign-out (for example while the app was not running). Each new listener
receives it, so keep one listener in a `ViewModel` and keep the prompt as state.

Every `OMSWallet` created for the same project and environment in the process shares one
session: the active wallet, sign-out, expiry, and listeners. A rotated publishable key for the
same project keeps the session, and requests switch to the newest key. Another project or
environment is a separate session that needs its own sign-in. A second `OMSWallet` for the same
project and environment with a different `attestationPolicy` throws `OMSWalletValidationException`,
because the shared session has one. Requests signed with the session's
credential go one at a time, in order, so WaaS does not reject the nonces of requests this app
sends through this SDK version; requests from another process, device, or SDK version with the
same credential are not ordered with them, and a rejected nonce is still signed again and resent.

Because listeners are shared this way, they stay registered after the `OMSWallet` that added
them is gone. Call the returned
function when the owner goes away; a listener that captures an Activity otherwise keeps
it in memory for the life of the process:

```kotlin
data class SessionUiState(
    val wallet: Wallet? = null,
    val session: OMSWalletSession? = null,
    val expired: OMSWalletExpiredSession? = null,
)

class SessionViewModel(private val wallet: WalletClient) : ViewModel() {
    private val _state = MutableStateFlow(SessionUiState())
    val state: StateFlow<SessionUiState> = _state.asStateFlow()

    // Subscribe first, then read, so no change is missed.
    private val unsubscribe =
        wallet.onSessionChange { change ->
            _state.update {
                SessionUiState(
                    wallet = change.activeWallet,
                    session = change.session,
                    expired = (change as? OMSWalletSessionChangeEvent.Expired)?.expiredSession
                        ?: it.expired.takeIf { change.activeWallet == null },
                )
            }
        }

    init {
        _state.update { it.copy(wallet = wallet.activeWallet, session = wallet.session) }
    }

    override fun onCleared() = unsubscribe()
}
```

Prefer a `Flow`? Wrap the listener:

```kotlin
fun WalletClient.sessionChanges(): Flow<OMSWalletSessionChangeEvent> =
    callbackFlow {
        val unsubscribe = onSessionChange { trySend(it) }
        awaitClose { unsubscribe() }
    }
```

## Authentication

The quick start uses automatic wallet selection. Starting a new auth flow
intentionally replaces any existing wallet session so users can re-authenticate
or switch accounts.

By default email OTP and OIDC ID-token auth completion use
`WalletSelectionBehavior.Automatic`. They select a wallet for the requested
wallet type, claim a claimable wallet of that type when none exists (see
[Claimable Wallets](#claimable-wallets)), create one when there is none to claim,
and return `CompleteAuthResult.WalletSelected`. If more than one matching wallet exists,
automatic mode selects the first matching wallet returned by the wallet API. Use manual
mode for apps that need to let users choose between multiple wallets. Every
`CompleteAuthResult` exposes `credential`, and `wallet` is the selected wallet or `null`
while a manual selection is pending.

Completed auth requests ask the wallet API for the maximum session lifetime, 180 days, by default
(`WalletClient.DEFAULT_SESSION_LIFETIME_SECONDS`, `15_552_000` seconds). The wallet API also ends an
idle session about 10 days after its last use. When the local expiry passes, the SDK reads the
current expiry once the app is in the foreground (reading counts as use) and the wallet API decides,
so an ended session is noticed at its expiry as long as the device clock is accurate and the app is
running in the foreground (the timer cannot fire while the app is suspended or not running). When a
read cannot reach the wallet API, the SDK keeps the session and retries the read while the app is in
the foreground, at most 15 minutes apart. Wallet API versions without sliding expiry clamp the requested
lifetime to their 30-day maximum and have no idle timeout, so the default gives a fixed 30-day
session there.
Pass `sessionLifetimeSeconds` to `startEmailAuth`, `signInWithOidcIdToken`,
`startOidcRedirectAuth`, or `handleOidcRedirectCallback` to request a different
value from 1 through `WalletClient.MAX_SESSION_LIFETIME_SECONDS` (`15_552_000`
seconds, 180 days). Invalid lifetimes are reported as
`OMSWalletErrorCode.ValidationError`. The lifetime is a ceiling: with sliding expiry, the wallet
API keeps a session alive with use, extending its expiry up to that ceiling.

### OIDC ID-Token Auth

For native mobile sign-in, prefer an ID-token flow when the identity provider
supports it. For example, use Google Sign-In with Credential Manager to obtain
an ID token, then pass it to the wallet SDK:

```kotlin
val result =
    omsWallet.wallet.signInWithOidcIdToken(
        idToken = googleIdToken,
        issuer = "https://accounts.google.com",
        audience = "YOUR_WEB_CLIENT_ID",
    )
if (result is CompleteAuthResult.WalletSelected) {
    println("Wallet address: ${result.wallet.address}")
}
```

Pass `provider` and `providerLabel` to `signInWithOidcIdToken` for custom
ID-token providers when you want those labels stored in `omsWallet.wallet.session.auth`.

An ID token works once: get a fresh one for each sign-in or link attempt.

### OIDC Redirect Auth

Use redirect auth when the provider requires a browser authorization-code flow.
For the OMS-managed Google and Apple configurations, choose a fixed relay
provider and provide the deep link where the relay should return to your app:

```kotlin
val started = omsWallet.wallet.startOidcRedirectAuth(
    provider = OmsRelayOidcProviders.google,
    omsRelayReturnUri = "yourapp://auth/callback",
)

// Open started.authorizationUrl in Custom Tabs.

when (val callback = omsWallet.wallet.handleOidcRedirectCallback(intent.data?.toString())) {
    is OidcRedirectAuthResult.Completed -> when (val auth = callback.result) {
        is CompleteAuthResult.WalletSelected -> println("Wallet address: ${auth.wallet.address}")
        is CompleteAuthResult.WalletSelection -> Unit // Show your wallet picker.
    }
    OidcRedirectAuthResult.NotOidcRedirectCallback -> Unit
    OidcRedirectAuthResult.NoPendingAuth -> Unit
}
```

Provider or completion failures throw `OMSWalletException`. Register an app link
or intent filter that matches `omsRelayReturnUri`, then pass incoming links from
`onCreate` and `onNewIntent` to `handleOidcRedirectCallback`.

`OmsRelayOidcProviders.google` and `OmsRelayOidcProviders.apple` are immutable
OMS relay choices. Their client IDs, scopes, authorization parameters, and PKCE
mode are SDK-owned and cannot be edited. The SDK derives the provider callback
as `{walletApiUrl}/auth/waas/callback/{google|apple}` and stores the app return
URI in OIDC state. Apple `form_post` is handled by this relay.

| Flow | Provider value | App callback | Provider OAuth callback |
|---|---|---|---|
| OMS relay Google/Apple | `OmsRelayOidcProviders.google` / `OmsRelayOidcProviders.apple` | `omsRelayReturnUri` | SDK-derived OMS relay URL |
| Caller-owned OIDC | `CustomOidcProviderConfig` | `providerRedirectUri` | `providerRedirectUri` |

For a caller-owned provider, construct `CustomOidcProviderConfig`. Its
`providerRedirectUri` is required, and the custom-provider overload does not
accept `omsRelayReturnUri`:

```kotlin
val acmeProvider =
    CustomOidcProviderConfig(
        issuer = "https://login.acme.example",
        clientId = "acme-client-id",
        authorizationUrl = "https://login.acme.example/oauth/authorize",
        providerRedirectUri = "yourapp://auth/callback",
        provider = "acme",
        providerLabel = "Acme",
        scopes = listOf("openid", "email"),
    )

val started = omsWallet.wallet.startOidcRedirectAuth(provider = acmeProvider)
```

On mobile, prefer `signInWithOidcIdToken` over defining a custom Google or Apple
redirect configuration when the native provider SDK can supply an ID token.
Use custom redirect auth when you own the provider configuration or need a
browser-only provider.

#### Sign in with X

X is an OAuth 2.0 provider without ID tokens. `CustomOidcProviderConfig.xOAuth` configures it for
your X app's client ID and registered redirect URI. Configure the X app's client ID and secret
on the project as well. The session auth is `OMSWalletOAuth2SessionAuth`:

```kotlin
val started =
    omsWallet.wallet.startOidcRedirectAuth(
        provider = CustomOidcProviderConfig.xOAuth(clientId = "x-client-id", providerRedirectUri = "yourapp://auth/x"),
    )
```

X accepts the authorization code for 30 seconds after the redirect, so pass the callback to
`handleOidcRedirectCallback` as soon as it arrives. `email` is null for X accounts without a
confirmed email.

Pass `loginHint` only to prefill a Google account, such as during session-expiry
reauth. When omitted, the SDK can use the previous active session email. Pass an
empty string to suppress `login_hint`. Custom provider scopes and auth mode are
used as supplied; empty scopes omit the `scope` parameter.

### Manual Wallet Selection

To use your own wallet-selection UI, pass
`walletSelection = WalletSelectionBehavior.Manual` when completing auth:

```kotlin
val result =
    omsWallet.wallet.completeEmailAuth(
        code = "123456",
        walletSelection = WalletSelectionBehavior.Manual,
    )
if (result is CompleteAuthResult.WalletSelection) {
    // Show result.pendingSelection.wallets in your app UI.
    val selected = result.pendingSelection.selectWallet("wallet-id")
    // or:
    // val selected = result.pendingSelection.createAndSelectWallet()
    // or, for one of result.pendingSelection.claimableWallets:
    // val selected = result.pendingSelection.claimAndSelectWallet("claimable-wallet-id")
    println("Wallet address: ${selected.wallet.address}")
}
```

Manual mode completes auth but does not select or create a wallet until the app
calls `pendingSelection.selectWallet(...)`,
`pendingSelection.createAndSelectWallet(...)`, or
`pendingSelection.claimAndSelectWallet(...)`. `pendingSelection.wallets` is
already filtered to the requested wallet type, so the app picker can show those
wallets plus a "Create New Wallet" action. `pendingSelection.claimableWallets` lists
claimable wallets of the requested type (see [Claimable Wallets](#claimable-wallets));
`claimAndSelectWallet` accepts only those ids. Each of these SDK calls returns the selected
wallet and persists it as the active wallet session.

For OIDC redirect auth, pass the behavior when starting redirect auth to store it
with the pending redirect state:

```kotlin
val started = omsWallet.wallet.startOidcRedirectAuth(
    provider = OmsRelayOidcProviders.google,
    omsRelayReturnUri = "yourapp://auth/callback",
    walletSelection = WalletSelectionBehavior.Manual,
)
```

You can also pass a callback value to override the pending redirect preference:

```kotlin
when (
    val result =
        omsWallet.wallet.handleOidcRedirectCallback(
            callbackUrl = intent.data?.toString(),
            walletSelection = WalletSelectionBehavior.Manual,
        )
) {
    is OidcRedirectAuthResult.Completed -> when (val auth = result.result) {
        is CompleteAuthResult.WalletSelection -> {
            // Show auth.pendingSelection.wallets in your app UI.
            val selected = auth.pendingSelection.selectWallet("wallet-id")
            println("Wallet address: ${selected.wallet.address}")
        }
        is CompleteAuthResult.WalletSelected -> Unit
    }
    OidcRedirectAuthResult.NotOidcRedirectCallback -> Unit
    OidcRedirectAuthResult.NoPendingAuth -> Unit
}
```

### Claimable Wallets

A project can preallocate a receive-only wallet for an email address before that user
signs in, for example to fund it ahead of time. When a user signs in and proves control
of that email (email OTP, or an OIDC provider that reports it as verified), auth
completion reports the wallet as claimable. Claimable wallets are only reported at
sign-in; `listWallets()` does not include them until they are claimed.

Automatic wallet selection picks, for the requested wallet type:

1. the first wallet the user already owns,
2. otherwise a claimable wallet, which it claims and selects,
3. otherwise a new wallet, which it creates and selects.

If the claim fails, sign-in fails the same way a failed wallet creation does; the SDK does
not fall back to creating a wallet. `CompleteAuthResult.WalletSelected.claimableWallets`
lists the claimable wallets that sign-in did not claim, such as those of another wallet
type.

Claim one yourself during a manual selection with
`pendingSelection.claimAndSelectWallet(walletId)`, which accepts only ids from
`pendingSelection.claimableWallets` and completes the selection like `selectWallet`. With an
active session, `omsWallet.wallet.claimWallet(walletId)` claims a wallet and switches the active
wallet to it; like `useWallet`, it also completes a pending selection. Claiming grants the
signed-in credential access to the wallet and makes it one of the user's owned wallets:

```kotlin
if (result is CompleteAuthResult.WalletSelection) {
    result.pendingSelection.claimableWallets.firstOrNull()?.let { wallet ->
        val claimed = result.pendingSelection.claimAndSelectWallet(wallet.id)
        println("Claimed wallet: ${claimed.wallet.address}")
    }
}
```

A wallet that is not allocated to the signed-in user's verified email, or was already
claimed, fails with `OMSWalletRequestException` (`OMS_REQUEST_FAILED`, status `404`) and
`upstreamError.name == "AccountNotFound"`; the active wallet is unchanged.

### Guest Sessions

`signInAsGuest` signs in without an account: WaaS binds a wallet to a device key kept in the
Android Keystore under its own alias, separate from the account sign-in key. The session auth is
`OMSWalletGuestSessionAuth`.

```kotlin
val guest = omsWallet.wallet.signInAsGuest() // WalletType.Ethereum by default
```

- Until it is upgraded by linking an account, the guest keeps its wallets across `signOut` and
  later account sign-ins: the next `signInAsGuest` returns the same wallet for that wallet type.
- `signInAsGuest`, and linking from a guest session, fail with `OMS_GUEST_WALLET_UNREACHABLE` when
  WaaS reports the guest wallet gone or no longer the guest's (7300 `WalletNotFound`, 7301
  `AccountNotFound`). An account may own it already, so offer account sign-in first;
  `deleteGuestAccount` starts over as a new guest. The SDK never creates a replacement wallet. Any
  other failure (a timeout, a 5xx) is the usual request error and keeps the guest; retry it.
- When the guest credential ends or WaaS revokes it, the SDK signs in again with the same key without publishing
  `Expired` or `SignedOut`; listeners see only `ExpiryUpdated`. A call that WaaS rejected because
  the credential had ended fails with `OMS_REQUEST_FAILED`, not `OMS_SESSION_EXPIRED`; retry it.
- `deleteGuestAccount` deletes the guest key and forgets the guest's wallets. Nobody can reach them
  afterwards unless an account was linked to them.
- `revokeAccess` without a `sessionId` is refused for a guest: the guest key's own binding is the
  only one its wallet has.
- To keep the wallet, upgrade the guest by linking an account (below). Every wallet the guest owns
  moves to the account, including wallets it created, claimed or imported; the session switches to
  it, and the stored guest record is cleared, so a later `signInAsGuest` starts a new guest. A
  wallet WaaS reports gone or no longer the guest's is left out. If any other guest wallet cannot be
  bound first, the link fails with the request error and nothing changes: the session, key and
  record stay the guest's. If the connection drops while the upgrade completes, the SDK checks
  whether it went through and finishes it, or does so when the link is tried again. If only selecting
  the wallet fails, the link call fails but the session is already the account's: call `useWallet`
  with the wallet's ID.

### Linked Accounts

Several identities can own one wallet. `startEmailLink` and `completeEmailLink`,
`linkOidcIdToken`, and `startOidcRedirectLink` with `handleOidcRedirectLinkCallback` link another
identity to the active wallet; `listAccounts` lists them and `unlinkAccount` removes one. Linking and
unlinking need a sign-in less than 10 minutes old, otherwise they fail with
`OMS_STEP_UP_REQUIRED`; a guest signs in again by itself. A device (guest) identity cannot unlink,
and nobody unlinks their own identity.

```kotlin
omsWallet.wallet.startEmailLink("user@example.com")
omsWallet.wallet.completeEmailLink(code)

omsWallet.wallet.linkOidcIdToken(idToken = googleIdToken, issuer = "https://accounts.google.com", audience = googleClientId)

val accounts = omsWallet.wallet.listAccounts()
accounts.firstOrNull { !it.isCaller }?.let { omsWallet.wallet.unlinkAccount(it.identity) }
```

A redirect link starts like a redirect sign-in and ends in `handleOidcRedirectLinkCallback`, which
returns false for a URL that is not a link callback:

```kotlin
val started =
    omsWallet.wallet.startOidcRedirectLink(
        provider = OmsRelayOidcProviders.google,
        omsRelayReturnUri = "yourapp://auth/callback",
    )
// Open started.authorizationUrl in Custom Tabs, then pass the callback URL:
val linked = omsWallet.wallet.handleOidcRedirectLinkCallback(callbackUrl)
```

### Session State

Useful state checks:

```kotlin
val activeWallet = omsWallet.wallet.activeWallet // Wallet? (null when signed out)
val session = omsWallet.wallet.session // OMSWalletSession? (null when signed out)
val expiresAt = session?.expiresAt
val authEmail = session?.auth?.email

when (activeWallet?.type) {
    WalletType.Ethereum -> println("EVM address ${activeWallet.address}")
    WalletType.Solana -> println("Solana address ${activeWallet.address}")
    WalletType.Tron -> println("Tron address ${activeWallet.address}")
    else -> println("Signed out")
}
```

`activeWallet` has the same shape as `listWallets()` entries (`id`, `type`,
`address`, `reference`, `keyOrigin`). `session` is non-null exactly when
`activeWallet` is. `expiresAt` is an ISO-8601 timestamp string with the session's current
expiry: with sliding expiry the wallet API extends it with use up to the requested lifetime, and the SDK refreshes it
after a session is restored, before treating a session that is active in memory as expired, and periodically while the
session is in use, so the value can change while the session stays active. Refreshing extends an idle session, so when
the app process starts in the background (for example for a push message or a scheduled job), the refresh after a restore
waits until an activity of the app starts. `CompleteAuthResult.credential.expiresAt`
is the same current expiry at sign-in. OIDC
sessions include issuer/provider metadata on `OMSWalletOidcSessionAuth`, so apps
can display built-in Google and Apple sessions by provider label.

`omsWallet.wallet.session` only reports completed wallet-session state. It does
not include pending auth progress. Show OTP or redirect waiting UI from the
method result that started the flow, not from session state.

Always pass incoming app links to `handleOidcRedirectCallback`. If it returns
`NoPendingAuth`, show sign-in UI and let the user start again.

A fresh SDK instance restores completed wallet sessions, including the full active
wallet and the session expiry and auth metadata returned by the wallet API, but not
email OTP pending state. Sessions saved by SDK 0.3.x do not record the wallet type,
so they are discarded on load and users sign in once after upgrading.

`Expired` changes carry the expired `session` and the `wallet` that was
active, or a null `wallet` when the credential expired while a manual wallet
selection was still pending.

For email auth, `startEmailAuth` stores `sessionLifetimeSeconds` with the pending OTP attempt and
uses it when `completeEmailAuth` succeeds. For OIDC redirects, values passed to
`startOidcRedirectAuth` are stored with the pending redirect state and used on callback completion
unless `handleOidcRedirectCallback` overrides them.

Auth completion loads all wallet pages before selecting or creating a wallet. If
auth completes but wallet selection, wallet creation, or session persistence
fails, the SDK clears the in-memory auth session instead of retaining
unrecoverable transient state.

To end the session, call:

```kotlin
omsWallet.wallet.signOut()
```

`signOut()` clears in-memory wallet state even when persistent storage or
Keystore cleanup fails. Handle `OMSWalletStorageException` to report or retry a
persistent cleanup failure.

### Import a Wallet

Wallet import, like sign-in, verifies AWS Nitro enclave attestations against measurements managed by each OMS
environment. Development uses Nitro debug mode, whose all-zero PCR0 does not identify a specific
enclave image; use only disposable test keys there. Staging and Production accept only the release
measurements shipped by the SDK.

The `attestationPolicy` constructor parameter of `OMSWallet` selects what must accept the enclave's
measurement (PCR0), for sign-in and wallet import alike:

| `attestationPolicy` | Accepts the enclave when |
|---|---|
| `OMSWalletAttestationPolicy.Pinned` (default) | its PCR0 is one of the measurements shipped by the SDK |
| `OMSWalletAttestationPolicy.Council` | enough of the trusted third parties whose public keys ship with the SDK signed that PCR0 for a release: two in Production, one in Staging. WaaS returns their signatures in the `X-Attestation-Endorsement` response header |
| `OMSWalletAttestationPolicy.Both` | both of the above hold |

Development has no trusted third parties, and this SDK version ships no trusted third party keys
for Production or Staging either, so the `OMSWallet` constructor rejects `Council` and `Both` with
`OMSWalletValidationException`. They never fall back to `Pinned`. `Pinned` does not read the
endorsement header. A missing, malformed or insufficiently signed endorsement under `Council` or
`Both` fails sign-in and wallet import with `OMSWalletAttestationException`
(`OMS_ATTESTATION_VERIFICATION_FAILED`).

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

## Core Workflows

### Sign and Verify Messages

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

### Sign Typed Data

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

### Send a First Transaction

Transaction examples use Polygon Amoy and can move testnet funds; fund the
wallet from a faucet before sending and switch networks only when you are ready
for production.

```kotlin
import technology.polygon.omswallet.utils.parseUnits

val network = Network.AMOY

val txResult = omsWallet.wallet.sendTransaction(
    network = network,
    to = "0x1111111111111111111111111111111111111111",
    value = parseUnits("0.001", 18),
)
```

`sendTransaction` prepares and executes the transaction, then polls the wallet API
status endpoint briefly for an executed status or transaction hash. If the
transaction is still nonterminal when polling times out, the response keeps the
`txnId`, latest status, any available hash, and
`statusResolution = TransactionStatusResolution.TimedOut`. Set
`waitForStatus = false` to return after submission with `NotRequested`;
completed polling returns `Resolved`. Pass
`statusPolling = TransactionStatusPollingOptions(...)` to change `timeoutMs` (default
`60_000`), `intervalMs` (`2_000`), `fastIntervalMs` (`400`), or `fastPollCount` (`5`).
Like `callContract`, the `to`/`value` overload accepts `mode`, which defaults to
`TransactionMode.Relayer`.
Transaction values are raw base-unit integers. Use `parseUnits` to convert
human-entered decimal values before sending. Import the helpers from
`technology.polygon.omswallet.utils`.

### Query Balances

```kotlin
val walletAddress = requireNotNull(omsWallet.wallet.activeWallet).address

val tokenBalances = omsWallet.indexer.getBalances(
    walletAddress = walletAddress,
    networks = listOf(Network.POLYGON, Network.BASE, Network.ARBITRUM),
    contractAddresses = listOf("0x3333333333333333333333333333333333333333"),
    includeMetadata = true,
)

tokenBalances.nativeBalances.forEach { balance ->
    println("${balance.symbol} ${balance.balance}")
}

tokenBalances.balances.forEach { balance ->
    println("${balance.contractInfo?.symbol.orEmpty()} ${balance.contractInfo?.decimals ?: 0}")
}
```

Query native SOL and fungible token balances through the Solana indexer gateway:

```kotlin
val result =
    omsWallet.indexer.getSolanaBalances(
        walletAddress = "solana-wallet-address",
        networks = listOf(SolanaNetwork.Mainnet, SolanaNetwork.Devnet),
    )
result.balances.forEach(::println)
```

`getBalances` returns a `BalancesResult`. `includeMetadata` defaults to `true`, so
`balance.contractInfo` and `balance.tokenMetadata` carry token contract details and
NFT/token metadata; pass `includeMetadata = false` to omit them.

The call succeeds when some networks fail to answer. `errors` lists them as
`IndexerNetworkError(chainId, reason)`; their balances are missing from the result, not zero.
`errors` is empty when all networks answered. `getTransactionHistory` reports failed networks the
same way, and their transactions are missing.

`getBalances` and `getTransactionHistory` accept a `TokenBalancesPageRequest` with `page` and
`pageSize`, plus the indexer's optional cursor fields `column`, `before`, `after`, and `sort`
(`SortBy` with `SortOrder.DESC` or `SortOrder.ASC`). Omitted fields are not sent. The returned
`page` (`TokenBalancesPage`) carries the same fields when the indexer returns them.

### Query Transaction History

```kotlin
val history = omsWallet.indexer.getTransactionHistory(
    walletAddress = walletAddress,
    networks = listOf(Network.POLYGON, Network.BASE, Network.ARBITRUM),
)
```

### Advanced Transactions

For raw calldata or transaction parameters beyond `to` and `value`, use the request overload:

```kotlin
val network = Network.AMOY

val txResult = omsWallet.wallet.sendTransaction(
    network = network,
    request = SendTransactionRequest(
        to = "0x3333333333333333333333333333333333333333",
        value = parseUnits("0", 18),
        data = "0x1234",
        mode = TransactionMode.Native,
    ),
)
```

EVM addresses that receive funds, are called or are granted access are checked before anything is
signed or sent: Ethereum send recipients, contract addresses, `address` values in contract call
arguments (also inside arrays and tuples), and the token, recipient, contract and `address`
parameter constraint values of smart session grants. A mixed-case address whose EIP-55 checksum
does not match fails with `OMSWalletValidationException`. All-lowercase and all-uppercase
addresses carry no checksum and are accepted.

For ABI-style contract calls, use `callContract`. Pass the bare function name as
`method` (for example `"transfer"`, not `"transfer(address,uint256)"`); the wallet
service builds the signature from the `args` types, and the SDK rejects full
signatures with `OMSWalletValidationException` before sending a request:

```kotlin
val txResult = omsWallet.wallet.callContract(
    network = network,
    contractAddress = "0x3333333333333333333333333333333333333333",
    method = "transfer",
    args =
        listOf(
            AbiArg(type = "address", value = JsonPrimitive("0x1111111111111111111111111111111111111111")),
            AbiArg(type = "uint256", value = JsonPrimitive("1000000000000000000")),
        ),
)
```

To pick the first fee option the selected wallet can afford, pass the built-in
selector:

```kotlin
val txResult = omsWallet.wallet.sendTransaction(
    network = network,
    request = SendTransactionRequest(
        to = "0x3333333333333333333333333333333333333333",
        value = parseUnits("0", 18),
        data = "0x1234",
        mode = TransactionMode.Native,
    ),
    selectFeeOption = FeeOptionSelector.firstAvailable,
)
```

For a custom fee picker, return the selected option's `selection`:

```kotlin
val txResult = omsWallet.wallet.sendTransaction(
    network = network,
    request = SendTransactionRequest(
        to = "0x3333333333333333333333333333333333333333",
        value = parseUnits("0", 18),
        data = "0x1234",
        mode = TransactionMode.Native,
    ),
) { feeOptions ->
    if (feeOptions.isEmpty()) {
        // Present the sponsored transaction for confirmation here.
        null
    } else {
        feeOptions.first().selection
    }
}
```

The selector receives `FeeOptionWithBalance` values. For Ethereum fees, `balance`
contains the matching `TokenBalance` when available. For Ethereum, Solana, and Tron
fees, `available` is formatted with the token decimals, while `availableRaw` keeps
the raw integer value. `decimals` is exposed as `Int?`, allowing
`FeeOptionSelector.firstAvailable` to select the first affordable option on any
network family. `selection` preserves the quoted option index and the API-provided
`tokenID` when present, falling back to the token symbol. Sponsored
transactions invoke the selector with an empty list; return `null` after acknowledging
the free fee, or throw to stop execution. `FeeOptionSelector.firstAvailable` returns
`null` for that empty list and continues execution as before. An unsponsored transaction
with no selected fee option fails with `OMS_FEE_OPTION_NOT_SELECTED` and nothing is submitted.

To refresh a transaction later:

```kotlin
val status = omsWallet.wallet.getTransactionStatus(txnId = txResult.txnId)
```

For a selected Solana wallet, amounts are smallest units (lamports for SOL and base units for SPL
tokens):

```kotlin
val result =
    omsWallet.wallet.sendSolanaTransfer(
        network = SolanaNetwork.Devnet,
        asset = "SOL",
        to = "solana-recipient-address",
        amount = java.math.BigInteger("1000000"),
    )
```

### Tron Wallets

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

// Replace with the Base58Check (`T…`) address that should receive the funds.
val recipient = "<recipient T… address>"

// TRX transfer. Values are in sun (1 TRX = 1,000,000 sun).
val trxTransfer =
    omsWallet.wallet.sendTronTransaction(
        network = TronNetwork.Nile,
        to = recipient,
        value = java.math.BigInteger("1000000"),
    )

// TRC-20 transfer. The wallet service ABI-encodes the call; address arguments accept `T…`.
val trc20Transfer =
    omsWallet.wallet.callTronContract(
        network = TronNetwork.Nile,
        contractAddress = "TXYZopYRdj2D9XRtbG411XZZ3kM5VkAeBf",
        method = "transfer",
        args =
            listOf(
                AbiArg(type = "address", value = JsonPrimitive(recipient)),
                AbiArg(type = "uint256", value = JsonPrimitive("1000000")),
            ),
    )
```

`signTronTypedData` and `isValidTronTypedDataSignature` sign and verify TIP-712 typed
data, whose address values may be Base58Check. The verification methods accept an
optional Base58Check `walletAddress`; when it is omitted they verify against the active
Tron wallet.

Omitting `data` from `sendTronTransaction` sends a plain TRX transfer. Passing `data`,
even `"0x"`, makes the transaction a contract call: `"0x"` calls the recipient
contract's payable fallback.

Pass `maxBurn` (in sun) to `sendTronTransaction` or `callTronContract` to cap the TRX the
transaction may burn. WaaS quotes the worst case and refuses a cap below it when preparing the
transaction (HTTP 400, upstream `7200` `InvalidRequest`): the call throws
`OMSWalletRequestException` with `OMS_REQUEST_FAILED`, and nothing is sent. The SDK also checks
the quote itself: a quote without `maxBurn`, or with one above the cap, throws
`OMSWalletResponseException` and nothing is sent. A `maxBurn` of zero or less throws
`OMSWalletValidationException` before any request. If prices rise after the quote and the
transaction no longer fits the cap, Execute is refused with `7310` `InvalidFeeOption`
(`OMS_REQUEST_FAILED`) and nothing is broadcast; prepare the transaction again.

Every Tron account gets a daily free bandwidth allowance (600 points, about two TRX
transfers), so prepared Tron transactions are often sponsored even without a relayer.
When the allowance is spent, WaaS quotes the TRX to burn as a single native fee option,
which a fee selector receives like any other fee option. Tron transactions report
`TransactionStatus.Pending` with a `txnHash` until they solidify (about one minute);
status polling stops once the hash is available.

Use `getTronBalances` for TRX and TRC-20 balances. Omit `networks` to query both Tron
Mainnet and Nile, or pass either network explicitly. Results have the same structure as
`getSolanaBalances`: precision-safe raw and formatted balance strings, with TRC-20
entries (`TronBalance.FungibleToken`) identified by `tokenStandard` and `contractAddress`
where Solana tokens use `tokenProgram` and `mintAddress`. Pass
`contractAddresses` or `excludedContractAddresses` to filter tokens. Individual network
failures are reported in `errors` without discarding balances returned by the other
requested network.

```kotlin
val balances =
    omsWallet.indexer.getTronBalances(
        walletAddress = wallet.address,
        networks = listOf(TronNetwork.Nile),
    )
balances.balances.forEach { balance ->
    println("${balance.network} ${balance.symbol} ${balance.formattedBalance}")
}
```

## Reference

When upgrading from an earlier version, see [MIGRATION.md](./MIGRATION.md) for the breaking
changes in `0.3.0` and `0.4.0`, and in its "Unreleased (WaaS v1.3.0)" section for the changes
since `0.4.0`.

### Errors

Public SDK APIs throw `OMSWalletException` subclasses with stable fields such as
`code`, `operation`, `status`, nullable `retryable`, and `txnId`. When a failure comes
from a remote OMS service response or transport failure, the error also includes
`upstreamError` with normalized wallet API or indexer details for logging and
service-specific troubleshooting. For `OMSWalletException` values, branch
application logic on the SDK-level `code`. When the service explains the error,
`upstreamError.cause` holds its reason, for example
`"wallet is not activated on chain: it must receive TRX or a token before it can send"`
behind the generic message `"The request was invalid"`.

For transaction writes, `OMS_TRANSACTION_EXECUTION_UNCONFIRMED` means the SDK
has a `txnId` from preparation, but the execute request failed before the SDK
could confirm whether the transaction was submitted; do not blindly resend the
same write. A transaction that the wallet API refuses to send because it would
revert (WaaS `TransactionSimulationFailed`, code `7314`) throws
`OMSWalletRequestException` (`OMS_REQUEST_FAILED`, status `400`) with that
`upstreamError` instead; it was never sent. The same applies when the wallet API
refuses the execute request before submitting it, or when the SDK never sent it.
An execute request that fails without such an answer (WaaS `TransactionBroadcastFailed`, code
`7311`, a 5xx, or a network failure) is resent with the same `txnId` up to 3 times;
WaaS runs a `txnId` at most once. Wallets co-signed by a WaaS guard can fail with
`OMS_GUARD_REJECTED` or `OMS_GUARD_UNAVAILABLE` (retryable). `createWallet`, `claimWallet` and
wallet import answered with WaaS `PreconditionFailed` (7206) fail with
`OMS_WALLET_OUTCOME_UNCONFIRMED`: the wallet may exist, so call `listWallets` before trying again.
Signed wallet API requests time out after 30 seconds, counting the wait for their turn and their
signing, and return within that time unless the device's signer itself is stuck; a signature that
finishes after the deadline is never sent. A shorter timeout on the `OkHttpClient` passed to
`OMSWallet` still applies.
Indexer requests also time out after 30 seconds for the whole call.
`OMS_TRANSACTION_STATUS_LOOKUP_FAILED` means the transaction was submitted but
status polling failed, so retry status lookup with the returned `txnId`.
`retryable` describes the failed SDK operation, not the whole user intent; it never means that a
transaction may be sent again. See [error contracts](docs/error-contracts.md#error-codes) for every code.

```kotlin
try {
    omsWallet.wallet.startEmailAuth("user@example.com")
} catch (error: OMSWalletException) {
    println("${error.code} ${error.operation?.id} ${error.upstreamError}")
}
```

### Unit Formatting

```kotlin
val rawAmount = parseUnits("1.5", 18)
val displayAmount = formatUnits(rawAmount, 18)
```

### Wallet ID Tokens and Access

```kotlin
import kotlinx.serialization.json.JsonPrimitive

val idToken = omsWallet.wallet.getIdToken(ttlSeconds = 300u)
val scopedIdToken =
    omsWallet.wallet.getIdToken(
        ttlSeconds = 3_600u,
        customClaims = mapOf("role" to JsonPrimitive("member")),
    )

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

For an owner-approved smart session, inspect the remote credential before showing consent, then
authorize bounded EVM transfer grants. Backend credential registration and execution stay outside
this SDK surface. WaaS caps the requested session expiry at the remote credential's expiry.

A wallet can have a limited number of active remote sessions (100 by default). When it is at the
limit, `authorizeRemoteAccess` throws `OMSWalletRequestException` (`OMS_REQUEST_FAILED`, status `409`,
`retryable = false`) with `upstreamError.name = "SessionCapExceeded"` and `upstreamError.code = "7208"`.
Revoke an existing remote session with `revokeAccess` (find it with `listAccess`) and authorize again.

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

## API Reference

The full public API surface is documented in [docs/api.md](docs/api.md).

## Android Compatibility Notes

The published artifact declares `minSdk 24` so apps with lower manifest floors,
including Expo/React Native apps, can include the dependency. This is only a
packaging compatibility floor: the SDK requires Android 10 / API 29 or newer at
runtime because the service endpoints require TLS 1.3.

Release CI also builds the locally published SDK through the current stable
Expo release and its default Kotlin toolchain. The fixture is updated from the
npm `latest` tag and must match its major and minor version before a release
can pass. A second
fixture builds through Expo SDK 56, the oldest Expo SDK the React Native SDK
supports.

## Sample App

This repository includes an Android sample app in [`app/`](app/) that demonstrates:

- Google sign-in with Android Credential Manager
- Google and Apple OIDC redirect sign-in
- email sign-in
- custom session lifetime input for expiry testing
- expired-session reauth UI
- wallet selection after sign-in
- message signing and verification
- transaction sending
- Solana balances, message signing, and transfers on Devnet (default) or mainnet
- Tron balances, message signing, and TRX/TRC-20 transfers on Nile (default) or
  mainnet
- guest sign-in and linked accounts (below)

The sign-in card's **Continue as guest** calls `signInAsGuest`. Once a wallet is
active, the **Accounts** card offers:

- **List linked accounts**: `listAccounts`; the signed-in identity is marked
  "(you)" and has no Unlink control.
- **Unlink** on another account's row: `unlinkAccount` for that identity, then
  the list reloads.
- **Send link code** and **Link email**: `startEmailLink` with the email
  entered, then `completeEmailLink` with the code from that email. For a guest
  the controls read **Upgrade: send email code**, and linking moves the
  session to the email account on the same wallet.
- **Link Google** (**Upgrade with Google** for a guest):
  `startOidcRedirectLink` with the app's `omsclientkotlindemo://auth/callback`
  return URI; the callback goes to `handleOidcRedirectLinkCallback` before the
  sign-in redirect handler.
- **Delete guest account** (guest sessions only): `deleteGuestAccount`.

A link or unlink refused with `OMS_STEP_UP_REQUIRED` shows a step-up message:
the sign-in is more than 10 minutes old, so sign out, sign in again and retry.

The repository also includes a [`trails-actions/`](trails-actions/) sample
module, a separate Android app for Trails swap and Earn flows built on the SDK.

The sample app uses additional Google Sign-In / AndroidX Credential Manager
dependencies and therefore compiles with SDK 35. That sample app requirement
does not raise the published SDK artifact's consumer `compileSdk` floor.

## Build From Source

To enable the local pre-push Kotlin style gate for this checkout:

```sh
tools/install-git-hooks.sh
```

The hook runs `./gradlew ktlintCheck` before push. This is intentionally local
and is not wired into GitHub CI.

```sh
./gradlew :oms-wallet-kotlin-sdk:testDebugUnitTest
./gradlew ktlintCheck
./gradlew :oms-wallet-kotlin-sdk:lintDebug
./gradlew :app:lintDebug
./gradlew :app:assembleDebug
```

CI runs the full check below and, in parallel jobs, the Expo compatibility
check, which needs Node 24 and network access:

```sh
./gradlew --build-cache verify
tools/check-expo-compatibility.sh
```

Pass `current` or `minimum` to `tools/check-expo-compatibility.sh` to build
only one Expo fixture.

## Publishing

See [publishing.md](publishing.md) for release PR and Maven Central publishing
steps.

## License

Apache-2.0. See [LICENSE](LICENSE).
