# Sign-in

OMS Wallet supports email one-time codes, OIDC ID tokens, OIDC redirects, X (OAuth 2.0) redirects and
[guest sign-in](#guest-sessions). The SDK requires wallet service v1.3.0 or later.

## Automatic wallet selection

Starting a new auth flow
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

Auth completion loads all wallet pages before selecting or creating a wallet. If
auth completes but wallet selection, wallet creation, or session persistence
fails, the SDK clears the in-memory auth session instead of retaining
unrecoverable transient state. For session state, lifetime, expiry and sign-out, see
[Sessions](sessions.md).

## Manual wallet selection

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

### Claimable wallets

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

## OIDC ID token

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

## OIDC redirect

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

Pass `loginHint` only to prefill a Google account, such as during session-expiry
reauth. When omitted, the SDK can use the previous active session email. Pass an
empty string to suppress `login_hint`. Custom provider scopes and auth mode are
used as supplied; empty scopes omit the `scope` parameter.

Always pass incoming app links to `handleOidcRedirectCallback`. If it returns
`NoPendingAuth`, show sign-in UI and let the user start again.

## Sign in with X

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

## Guest sessions

Guest sign-in has to be enabled for your project. Otherwise `signInAsGuest` fails with
`OMS_REQUEST_FAILED` and `upstreamError.name == "AuthMethodUnavailable"`.

`signInAsGuest` signs in without an account: the wallet service binds a wallet to a device key kept in the
Android Keystore under its own alias, separate from the account sign-in key. The session auth is
`OMSWalletGuestSessionAuth`.

```kotlin
val guest = omsWallet.wallet.signInAsGuest() // WalletType.Ethereum by default
```

- Until it is upgraded by linking an account, the guest keeps its wallets across `signOut` and
  later account sign-ins: the next `signInAsGuest` returns the same wallet for that wallet type.
- `signInAsGuest`, and linking from a guest session, fail with `OMS_GUEST_WALLET_UNREACHABLE` when
  the wallet service reports the guest wallet gone or no longer the guest's (7300 `WalletNotFound`, 7301
  `AccountNotFound`). An account may own it already, so offer account sign-in first;
  `deleteGuestAccount` starts over as a new guest. The SDK never creates a replacement wallet. Any
  other failure (a timeout, a 5xx) is the usual request error and keeps the guest; retry it.
- When the guest credential ends or the wallet service revokes it, the SDK signs in again with the same key without publishing
  `Expired` or `SignedOut`; listeners see only `ExpiryUpdated`. A call that the wallet service rejected because
  the credential had ended fails with `OMS_REQUEST_FAILED`, not `OMS_SESSION_EXPIRED`; retry it.
- `deleteGuestAccount` deletes the guest key and forgets the guest's wallets. Nobody can reach them
  afterwards unless an account was linked to them.
- `revokeAccess` without a `sessionId` is refused for a guest: the guest key's own binding is the
  only one its wallet has.
- To keep the wallet, upgrade the guest by linking an account ([Linked accounts](#linked-accounts)). Every wallet the guest owns
  moves to the account, including wallets it created, claimed or imported, also while the link was
  waiting for its code or callback; the session switches to
  it, and the stored guest record is cleared, so a later `signInAsGuest` starts a new guest. A
  wallet the wallet service reports gone or no longer the guest's is left out. If any other guest wallet cannot be
  bound first, the link fails with the request error and nothing changes: the session, key and
  record stay the guest's. If the connection drops while the upgrade completes, the SDK checks
  whether it went through and finishes it, or does so when the link is tried again. If only selecting
  the wallet fails, the link call fails but the session is already the account's: call `useWallet`
  with the wallet's ID.

## Linked accounts

Several identities can own one wallet. `startEmailLink` and `completeEmailLink`,
`linkOidcIdToken`, and `startOidcRedirectLink` with `handleOidcRedirectLinkCallback` link another
identity to the active wallet; `listAccounts` lists them and `unlinkAccount` removes one. Linking and
unlinking need a sign-in less than 10 minutes old, otherwise they fail with
`OMS_STEP_UP_REQUIRED`; a guest signs in again by itself. A device (guest) identity cannot unlink,
and nobody unlinks their own identity.

Outside a guest session, finish a link with the wallet it was started on active; with another one
active it fails with `OMS_SESSION_MISSING`.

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
