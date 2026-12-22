# Sample app

An Android sample app for the OMS Wallet Kotlin SDK. It demonstrates:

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
- guest sign-in and linked accounts ([Accounts](#accounts))

## Accounts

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

## Build

The sample app uses additional Google Sign-In / AndroidX Credential Manager
dependencies and therefore compiles with SDK 35. That sample app requirement
does not raise the published SDK artifact's consumer `compileSdk` floor.

```sh
./gradlew :app:assembleDebug
```
