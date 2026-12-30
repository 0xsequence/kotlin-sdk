# AGENTS.md

Instructions for coding agents. `CLAUDE.md` imports this file. It holds only what applies across the repo: rules about
one feature belong beside its code, as a comment or a test.

Android/Kotlin SDK for OMS Wallet. It handles credentials and money movement, so ask before making a public API, security
or release trade-off that the request does not settle. Otherwise state the assumption and carry on.

## Where things are

| Path | What |
|---|---|
| `oms-wallet-kotlin-sdk/` | The SDK. `OMSWallet.kt` is the public entry point, `internal/generated/waas/` the generated WaaS client |
| `oms-wallet-kotlin-sdk-waas-generated/` | Module that compiles and publishes that generated source. The client file itself is in the SDK module |
| `app/`, `trails-actions/` | Sample apps |
| `compatibility-tests/` | Expo consumers, current and oldest supported |
| `docs/` | Error contract, signing vectors and guides. `docs/api.md` is generated |

## Commands

Always use the Gradle wrapper.

| Task | Command |
|---|---|
| One test class | `./gradlew :oms-wallet-kotlin-sdk:testDebugUnitTest --tests '*WalletSigningTest'` |
| SDK unit tests | `./gradlew :oms-wallet-kotlin-sdk:testDebugUnitTest` |
| Style check / fix | `./gradlew ktlintCheck` / `./gradlew ktlintFormat` |
| Sample app | `./gradlew :app:lintDebug :app:assembleDebug` |
| Regenerate `docs/api.md` | `./gradlew generateApiDocs` |
| Regenerate the public API baseline | `./gradlew :oms-wallet-kotlin-sdk:dumpPublicApi` |
| Everything in the main CI job | `./gradlew --build-cache verify` |

Run the smallest check that covers the change, then `verify` for broad or public API changes. Two checks are not in
`verify`:

- **Keystore, credential, nonce or platform session changes:**
  `./gradlew :oms-wallet-kotlin-sdk:connectedDebugAndroidTest`, on a device or emulator. CI does not run it, so say so
  if you couldn't.
- **Kotlin toolchain, dependency or published metadata changes:** `tools/check-expo-compatibility.sh`. CI does run it.

For docs-only edits, check claims against the source; no build needed.

## Rules

- **Generated client.** Never hand-edit `internal/generated/waas/WaasWalletClient.kt`. To refresh it, copy
  `proto/clients/waas.gen.kt` from `0xsequence/waas` and replace the package `io.sequence.waas` with
  `technology.polygon.omswallet.internal.generated.waas`. The SDK also writes the WaaS `Webrpc` header by hand, outside
  that file: search for `waasWebrpcHeaderValue` and update its versions to match.
- **Public API.** Expose SDK models, never generated WaaS types. New public members need KDoc and a group in
  `docs/api-groups.conf`. Update the baseline only for an intended change.
- **If you can't run a generator,** leave its output unchanged and name the command to run. Don't imitate the output by hand: this
  covers `docs/api.md` and the public API baseline.
- **Key material.** Credential private keys stay in Android Keystore. Never persist any key material in app storage.
- **Regression tests** are required for behaviour changes in auth, signing, nonces, sessions, stored data, transactions
  and attestation.
- **Errors.** `code` and `operation` are public contract. Follow the public error rules in [TESTING.md](TESTING.md)
  and keep `docs/error-contracts.md` in step.
- **Request signatures** cover the exact JSON the generated client encodes. The vectors in
  `docs/complete_auth_vectors.md` must keep passing.
- **Android levels.** The library declares `minSdk 24`, but wallet calls need Android 10 (API 29).
- **ktlint exceptions** in `.editorconfig` are deliberate.
- **Publishable keys** in the sample apps are public identifiers, not secrets. Never commit signing keys, publishing
  credentials or `local.properties`.

## Conventions

- Commit messages and PR titles follow Conventional Commits.
- Branch names are plain and descriptive (`fix-login-timeout`), with no agent-name prefix.
- Keep the diff to what was asked.

## Also update

| When this changes… | Also update… |
|---|---|
| Public API or behaviour | `docs/api.md` (generated), the baseline, and `README.md` or the matching guide in `docs/` |
| A breaking change | `MIGRATION.md` |
| React Native SDK's supported minimum | `compatibility-tests/expo-min/` pins and the template pin in `tools/check-expo-compatibility.sh`. `0xPolygon/oms-wallet-react-native-sdk` defines that minimum |
| Test commands | `TESTING.md` |
