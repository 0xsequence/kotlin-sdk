# Sessions

## The client

`OMSWallet` is the root object of the SDK. Create it once at app startup. It restores a saved session
automatically.

`OMSWallet` exposes two sub-clients:

| Property | Type | Description |
|---|---|---|
| `omsWallet.wallet` | `WalletClient` | Authentication, session, signing, access management, and transaction helpers. |
| `omsWallet.indexer` | `IndexerClient` | Token balance and on-chain query helpers. |

Every `OMSWallet` created for the same project and environment in the process shares one
session: the active wallet, sign-out, expiry, and listeners. A rotated publishable key for the
same project keeps the session, and requests switch to the newest key. Another project or
environment is a separate session that needs its own sign-in. A second `OMSWallet` for the same
project and environment with a different `attestationPolicy` throws `OMSWalletValidationException`,
because the shared session has one. Requests signed with the session's
credential go one at a time, in order, so the wallet service does not reject the nonces of requests this app
sends through this SDK version; requests from another process, device, or SDK version with the
same credential are not ordered with them, and a rejected nonce is still signed again and resent.

## Session state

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

## Lifetime and expiry

Completed auth requests ask the wallet API for the maximum session lifetime, 180 days, by default
(`WalletClient.DEFAULT_SESSION_LIFETIME_SECONDS`, `15_552_000` seconds). The wallet API also ends an
idle session about 10 days after its last use. When the local expiry passes, the SDK reads the
current expiry once the app is in the foreground (reading counts as use) and the wallet API decides,
so an ended session is noticed at its expiry as long as the device clock is accurate and the app is
running in the foreground (the timer cannot fire while the app is suspended or not running). When a
read cannot reach the wallet API, the SDK keeps the session and retries the read while the app is in
the foreground, at most 15 minutes apart.

Pass `sessionLifetimeSeconds` to `startEmailAuth`, `signInWithOidcIdToken`,
`startOidcRedirectAuth`, or `handleOidcRedirectCallback` to request a different
value from 1 through `WalletClient.MAX_SESSION_LIFETIME_SECONDS` (`15_552_000`
seconds, 180 days). Invalid lifetimes are reported as
`OMSWalletErrorCode.ValidationError`. The lifetime is a ceiling: the wallet
API keeps a session alive with use, extending its expiry up to that ceiling.

For email auth, `startEmailAuth` stores `sessionLifetimeSeconds` with the pending OTP attempt and
uses it when `completeEmailAuth` succeeds. For OIDC redirects, values passed to
`startOidcRedirectAuth` are stored with the pending redirect state and used on callback completion
unless `handleOidcRedirectCallback` overrides them.

A stored session whose expiry has passed may still be active on the wallet API, so unless its
requested lifetime has run out it is restored and the read after the restore decides. Before treating a session that is active in memory as
expired, the SDK asks the wallet API for the credential's current expiry, which may have
been extended with use (a session whose requested lifetime has run out ends without asking). If the device is offline at that point, the session is kept: the
expiry check is retried later, and protected operations fail with the network error
instead. Sessions the wallet API reports as expired, unknown, or revoked are made inactive
before protected wallet operations and throw `OMSWalletSessionException` with
`code = OMSWalletErrorCode.SessionExpired`. The same happens when the wallet API rejects
the session's credential as unknown or expired during a request, except in a guest session: there
7202 and 7203 fail as `OMS_REQUEST_FAILED` and the session is kept (see [Guest sessions](sign-in.md#guest-sessions)). The SDK
clears the active signer/session state, but keeps expired completed-session
metadata in storage until the app starts a new auth flow or calls `signOut()`, so the
expiry is replayed to listeners after the process is recreated.

Suspend functions do their storage, Keystore and attestation work off the calling thread, so you
can call them from the main thread. Creating `OMSWallet` restores the session, and `signOut()`
clears it, on the thread that calls them.

## Keep your UI in sync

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

`Expired` changes carry the expired `session` and the `wallet` that was
active, or a null `wallet` when the credential expired while a manual wallet
selection was still pending.

## Restore and sign out

A fresh SDK instance restores completed wallet sessions, including the full active
wallet and the session expiry and auth metadata returned by the wallet API, but not
email OTP pending state.

To end the session, call:

```kotlin
omsWallet.wallet.signOut()
```

`signOut()` clears in-memory wallet state even when persistent storage or
Keystore cleanup fails. Handle `OMSWalletStorageException` to report or retry a
persistent cleanup failure.
