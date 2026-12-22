package technology.polygon.omswallet.wallet

import org.junit.Assert.assertEquals
import technology.polygon.omswallet.OMSWalletEmailSessionAuth
import technology.polygon.omswallet.OMSWalletOidcSessionAuth
import technology.polygon.omswallet.OMSWalletOidcSessionAuthFlow
import technology.polygon.omswallet.OMSWalletSessionAuth

internal fun emailSessionAuth(email: String = "user@example.com"): OMSWalletEmailSessionAuth = OMSWalletEmailSessionAuth(email = email)

internal fun googleRedirectSessionAuth(email: String? = "user@example.com"): OMSWalletOidcSessionAuth =
    OMSWalletOidcSessionAuth(
        flow = OMSWalletOidcSessionAuthFlow.Redirect,
        issuer = "https://accounts.google.com",
        provider = "google",
        providerLabel = "Google",
        email = email,
    )

internal fun assertEmailSessionAuth(
    auth: OMSWalletSessionAuth?,
    email: String = "user@example.com",
) = assertEquals(OMSWalletEmailSessionAuth(email), auth)

internal fun assertOidcSessionAuth(
    auth: OMSWalletSessionAuth?,
    flow: OMSWalletOidcSessionAuthFlow,
    issuer: String = "https://accounts.google.com",
    provider: String? = "google",
    providerLabel: String? = "Google",
    email: String? = "user@example.com",
) = assertEquals(OMSWalletOidcSessionAuth(flow, issuer, provider, providerLabel, email), auth)
