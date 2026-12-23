# Security model

Wallet API requests are signed with a non-extractable P-256 credential in the Android Keystore. The
session metadata store can restore wallet and session state, but it cannot authorize requests.
The SDK does not follow HTTP redirects, so signed headers go only to the address they were signed
for.

## Attestation

Sign-in (`CommitVerifier` and `CompleteAuth`, including guest sign-in), account linking
(`startEmailLink`, `completeEmailLink`, `linkOidcIdToken`, and the redirect link), listing, selecting,
creating and claiming wallets, and wallet import
verify the AWS Nitro enclave attestation that the wallet API attaches to each response (`X-Attestation-Document`). Its user data is
`Sequence/<version>:<base64 SHA-256>` over the method, path, request body, and response body; version 2
also covers the exact `OMS-Wallet-Signature` header the SDK sent (or an empty line when there is none),
so a relay cannot re-sign a sign-in with its own credential unnoticed. All of these
require version 2; sign-in fails with `OMSWalletAttestationException` before the SDK submits any OTP
or token.

These calls accept only AWS Nitro enclave measurements managed by each OMS
environment. Development uses Nitro debug mode, whose all-zero PCR0 does not identify a specific
enclave image; use only disposable test keys there. Staging and Production accept only the release
measurements shipped by the SDK.

The SDK requires wallet service v1.3.0 or later: it trusts only the v1.3.0 enclave measurements (PCR0)
for Staging and Production, and the attested calls require `Sequence/2` attestations.

## Attestation policy

The `attestationPolicy` constructor parameter of `OMSWallet` selects what must accept the enclave's
measurement (PCR0), for sign-in, account linking, guest sign-in and wallet import alike:

| `attestationPolicy` | Accepts the enclave when |
|---|---|
| `OMSWalletAttestationPolicy.Pinned` (default) | its PCR0 is one of the measurements shipped by the SDK |
| `OMSWalletAttestationPolicy.Council` | enough of the trusted third parties whose public keys ship with the SDK signed that PCR0 for a release: two in Production, one in Staging. The wallet service returns their signatures in the `X-Attestation-Endorsement` response header |
| `OMSWalletAttestationPolicy.Both` | both of the above hold |

Development has no trusted third parties, and this SDK version ships no trusted third party keys
for Production or Staging either, so the `OMSWallet` constructor rejects `Council` and `Both` with
`OMSWalletValidationException`. They never fall back to `Pinned`. `Pinned` does not read the
endorsement header. A missing, malformed or insufficiently signed endorsement under `Council` or
`Both` fails sign-in and wallet import with `OMSWalletAttestationException`
(`OMS_ATTESTATION_VERIFICATION_FAILED`).

## Stored state

Completed wallet-session metadata is restored automatically when `OMSWallet` is
created. Session restore does not store private signing material. Pending email
OTP state is kept in memory. OIDC redirect state is stored only to complete the
browser redirect flow and is cleared when the flow completes, fails, or is
replaced.
