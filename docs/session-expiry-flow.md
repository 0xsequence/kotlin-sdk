# Session Expiry Flow

This note documents the wallet session expiry flow for maintainers. Public API
behavior is covered in `docs/api.md`; this file focuses on how restored, active,
and stale expiry paths are coordinated.

## Behavior Contract

- `OMSWalletSession.expiresAt` (and `WalletCredential.expiresAt`) is the current
  expiry: WaaS slides it forward with use up to the requested lifetime (at most
  180 days), and the SDK refreshes it with WaaS `GetCredential`.
- A valid stored session is restored into memory, gets an expiry task, and is
  refreshed in the background. Restore itself never waits for or fails on the
  refresh.
- A stored session whose expiry has passed may still be active on WaaS:
  requests after the last read can have moved the server expiry. Unless its
  lifetime cap has passed, it is restored as active and the restore read
  decides. Past the cap, or without its signing key (an earlier launch already
  ended it), it is not restored as active, but its metadata stays in storage so
  its `Expired` change replays to listeners after process recreation.
- A session active in memory can expire from the scheduled task or from a
  protected wallet operation checking the session before use. Past the lifetime
  cap, both end it without a request; otherwise both read the expiry from WaaS
  first: an extended expiry keeps the session, and only a session WaaS reports
  ended expires. A guest session whose credential ended signs in again with the
  guest key instead (see Guest sessions below).
- WaaS ends a session about 10 days after its last use, and never after its
  lifetime cap `N`. Every request signed with the session's credential,
  `GetCredential` included, moves the expiry toward 10 days after it, capped at
  `N`. The read at the local expiry therefore extends a live session, which is
  intended: the app is in use when it runs, and the read becomes the session's
  last use, so the next read after the new expiry finds the session ended unless
  something else used it. With an accurate device clock (the expiry is WaaS time
  compared with device time) and an app running in the foreground, an ended
  session is noticed at its expiry; the task cannot fire while the app is
  suspended or not running.
- Sign-in records the session's lifetime cap `N` from `CompleteAuth`: with
  `C0` the request's send time, `L0` the returned expiry, and `R` the requested
  lifetime, `N = max(C0 + R, L0)` (unknown when `L0` does not parse or is not
  after `C0`). It is kept with the session and saved in the session store record
  as `expiryCeilingEpochMillis`. A stored record without a valid cap (saved by an
  earlier 0.4.0 build, or for a session whose cap was unknown) is discarded on
  restore like any invalid record, and the user signs in again; an
  `idleWindowMillis` field from 0.4.0 pre-releases is ignored.
- A request signed with the session's credential that WaaS rejects with 7202
  `KeyNotFound` or 7203 `KeyExpired`, or a `GetCredential` that WaaS answers with
  7207 `Unauthorized` (the credential was revoked), ends the session like local
  expiry and fails with `OMS_SESSION_EXPIRED`. 7207 from any other call stays a
  request error. Unsigned `WaasPublic` calls never end the session.
- `signOut()` or a new auth flow clears or replaces stored session metadata,
  which cancels stale expired-session replay.

## Session state

`SessionHolder` (`session/SessionHolder.kt`) is the only writer of a scope's session. The session is one
`SessionState`: signed out, signing in, choosing a wallet, or active. Each
sign-in step and wallet switch is a new state object, and one `Login` object
stands for the sign-in across them, so `===` answers whether an operation still
belongs to the session: a wallet operation keeps the state it was called in, and
a guest upgrade keeps the `Login`. `install` is the only way into a state and
`end` the only way out of a sign-in.

Another client or process can sign in with the same key and stores. A sign-in the
SDK ends after its key was replaced, or ends as expired, deletes only what still
names its own key, and an update to a session never recreates a deleted record or
overwrites another sign-in's.

## Credential Refresh

`renew` (`session/Renewal.kt`) is the only refresh primitive. One `GetCredential`
runs per session state at a time, concurrent callers share it, and its result
is applied only while that state is current (an expiry update keeps the state,
so in-flight operations keep their ownership). It runs apart from its callers:
cancelling one stops only that wait. Outcomes:

| Outcome | Cause | Effect |
|---|---|---|
| Renewed | `GetCredential` succeeded with a parseable `expiresAt` | The expiry replaces the session expiry (later or earlier), is saved to the session store, and reschedules the expiry task; its completion time becomes the last expiry read |
| Ended | 7202 or 7203 (the transport ends the session), or 7207 (the refresh ends it) | The session ended and listeners were notified |
| Unreachable | Network or any other error, or an `expiresAt` that does not parse | Session unchanged |
| Skipped | A signed session request was in flight when a background refresh tried to start, or the state was left | Skipped until the next trigger; a caller that needs an answer (a protected operation) starts a new refresh |

Triggers:

- Session read (`readExpiryInForeground`), after a restore and from the
  expiry task: reads the expiry once the app has a started activity (the
  process lifecycle, `ProcessLifecycleOwner`), because the read extends the
  session: a process started in the background (a push message, a broadcast, a
  scheduled job, or boot) runs it once an activity starts, and skips it if the
  session changed meanwhile or another read succeeded since it was requested.
  Only one read is pending at a time; the expiry task joins one already waiting,
  and a wallet switch or sign-out cancels it. Renewed keeps the session; Ended
  expires it; Unreachable or Skipped keep the session and retry the read after 60
  seconds, doubling up to 15 minutes, each time once the app is in the
  foreground. A restore leaves the 6-hour refresh clock unset, and so does a
  read that is Skipped or Unreachable, so until a read reaches WaaS the next
  successful signed call refreshes. A renewed expiry that is still past by the
  device clock (the clock is far ahead) ends an account session; a guest session
  is kept and read again with the same backoff.
- Expiry task at the local expiry `L`: a session past its lifetime cap or a
  pending manual wallet selection expires without a request; any other session
  starts the session read.
- Protected operation on a locally expired session: past the lifetime cap,
  throws `OMS_SESSION_EXPIRED` without a request; otherwise awaits the refresh.
  Renewed continues the operation; Ended throws `OMS_SESSION_EXPIRED` (a guest
  session waits for its re-auth and continues); Unreachable throws the network error and keeps the
  session. A guest session goes on after WaaS confirms or renews its credential even
  when the expiry is still past by the device clock.
- After a successful signed call (not `GetCredential`): background refresh when
  the last `GetCredential` sent or sign-in was at least 6 hours ago, or no
  `GetCredential` has reached WaaS since a restore. A refresh skipped as busy
  sends nothing, so it does not restart the 6 hours and the next successful
  signed call tries again.
- A signed call other than `GetCredential` answered with 7207 `Unauthorized`:
  background refresh (shared with one already in flight), because 7207 can mean
  a revoked credential or only a wallet access error. A 7207 answer to the
  refresh ends the session; otherwise the call stays a request error and the
  session continues.

WaaS requires strictly increasing nonces per credential, so every request
signed with one credential, refreshes included, takes one turn at a time, first
come first served, across every client of the scope in the process; requests
signed with another credential (a new sign-in's key) do not wait for them. A
background refresh starts only when the credential's queue is empty and is
skipped otherwise; an awaited refresh waits for its turn within its 30-second
deadline. Requests from another process, device, or SDK version with the same
credential are not ordered with these, so one can still reach WaaS after a
request with a later nonce; WaaS then rejects it before running the method,
with 7206 `PreconditionFailed` (HTTP 412), and the
signed transport signs it again with a fresh nonce and resends it, at most 2
times. `CreateWallet`, `ClaimWallet` and `ImportWallet` are not resent: WaaS also
answers 7206 when it stored the wallet but lost the race granting access to it.

## Guest sessions

A guest session ends on the same triggers, but the SDK does not publish
`Expired`: it signs in again with the guest key (device `CommitVerifier` and
`CompleteAuth`), binds the active wallet again with `UseWallet`, and
publishes `ExpiryUpdated`. A wallet switched to meanwhile is bound and kept. One
re-auth runs at a time, in the background, and never during a guest link; an
operation that found the session locally expired waits for it and continues.
When the re-auth fails, the session expires as any other. A request that WaaS
rejects with 7202 or 7203 fails as a request error (`OMS_REQUEST_FAILED` with
the WaaS status) instead of `OMS_SESSION_EXPIRED`: the session is kept, and the
call can be retried once the re-auth completes. A `GetCredential` that WaaS
answers with 7207 `Unauthorized` (the credential was revoked) also starts the
re-auth instead of ending the session.

## Flow

```mermaid
flowchart TD
  A["WalletClient.restorePersistedSession"] --> B{"Stored restorable session?"}
  B -- "No" --> C["Start signed out"]

  B -- "Yes" --> D["Build restored session snapshot"]
  D --> E{"Expired and past its lifetime cap, or signing key gone?"}

  E -- "No" --> F["Restore active in-memory session"]
  F --> G["Schedule active session expiry task"]
  F --> RF

  E -- "Yes" --> H["Keep expired metadata in storage"]
  H --> I["Do not restore active in-memory session"]
  I --> J["Clear signer credential"]
  J --> K["Publish Expired (replayed to new listeners)"]

  G --> L["Expiry task fires"]
  L --> M{"In-memory session snapshot still current?"}
  M -- "No" --> N["Ignore stale task"]
  M -- "Yes" --> O{"Session expired now?"}
  O -- "No" --> G
  O -- "Yes" --> CP{"Past its lifetime cap or pending selection?"}
  CP -- "Yes" --> P
  CP -- "No" --> RF{"Read the expiry once the app is in the foreground"}
  RF -- "Renewed" --> G
  RF -- "Unreachable or Skipped" --> RT["Keep session, read again after a backoff"]
  RT --> RF
  RF -- "Ended" --> P["Clear in-memory session and signer"]
  P --> Q["Keep expired metadata in storage"]
  Q --> K

  S0["Protected wallet operation"] --> S{"Current session expired?"}
  S -- "No" --> T["Continue operation"]
  S -- "Yes, past its lifetime cap" --> P
  S -- "Yes" --> RO{"Refresh credential"}
  RO -- "Renewed" --> T
  RO -- "Unreachable" --> X["Throw network error, keep session"]
  RO -- "Ended" --> P
  T --> W{"WaaS rejects credential (7202/7203)?"}
  W -- "Yes" --> P

  U["signOut or new auth flow"] --> V["Clear or replace stored session"]
  V --> N
```
