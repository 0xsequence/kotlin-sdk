package technology.polygon.omswallet.auth

import kotlinx.coroutines.flow.flow
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletOAuth2SessionAuth
import technology.polygon.omswallet.OMSWalletOidcSessionAuth
import technology.polygon.omswallet.OMSWalletOidcSessionAuthFlow
import technology.polygon.omswallet.OMSWalletOperation
import technology.polygon.omswallet.OMSWalletRequestException
import technology.polygon.omswallet.OMSWalletSessionAuth
import technology.polygon.omswallet.OMSWalletStorageException
import technology.polygon.omswallet.OMSWalletValidationException
import technology.polygon.omswallet.internal.generated.waas.AuthMode
import technology.polygon.omswallet.internal.generated.waas.AuthPurpose
import technology.polygon.omswallet.internal.generated.waas.IdentityType
import technology.polygon.omswallet.models.WalletType
import technology.polygon.omswallet.session.SessionState
import technology.polygon.omswallet.waas.WalletAuthCompletion
import technology.polygon.omswallet.waas.redirectCommitRequest
import technology.polygon.omswallet.wallet.CustomOidcProviderConfig
import technology.polygon.omswallet.wallet.OAuthIdentityType
import technology.polygon.omswallet.wallet.OidcAuthMode
import technology.polygon.omswallet.wallet.OidcCallbackParams
import technology.polygon.omswallet.wallet.OidcRedirectAuth
import technology.polygon.omswallet.wallet.OidcRedirectAuthResult
import technology.polygon.omswallet.wallet.OidcRedirectAuthStore
import technology.polygon.omswallet.wallet.OmsRelayOidcProvider
import technology.polygon.omswallet.wallet.OmsRelayOidcProviders
import technology.polygon.omswallet.wallet.PendingOidcRedirectAuth
import technology.polygon.omswallet.wallet.StartOidcRedirectAuthResult
import technology.polygon.omswallet.wallet.WalletClient
import technology.polygon.omswallet.wallet.WalletSelectionBehavior
import technology.polygon.omswallet.wallet.usesPkce

internal fun OmsRelayOidcProvider.relayPathComponent(): String =
    when {
        this === OmsRelayOidcProviders.google -> "google"
        this === OmsRelayOidcProviders.apple -> "apple"
        else -> error("Unsupported OMS relay OIDC provider")
    }

internal const val DEFAULT_GOOGLE_OIDC_CLIENT_ID: String =
    "913882656162-7l4ofa0ou2hqo90umlkenhdop1f5inba.apps.googleusercontent.com"

internal const val DEFAULT_APPLE_OIDC_CLIENT_ID: String = "service.oms.polygon.technology"

/** The pending redirect; a record a released version marked as being handled counts as gone. */
internal fun WalletClient.loadPendingOidcRedirectAuth(store: OidcRedirectAuthStore): PendingOidcRedirectAuth? =
    holder.locked {
        store.load()?.takeUnless { it.consumed }
    }

/** Deletes the record of [pending], so this call alone handles its callback; false when it is gone. */
internal fun WalletClient.takeOidcRedirectAuth(
    store: OidcRedirectAuthStore,
    pending: PendingOidcRedirectAuth,
): Boolean =
    holder.locked {
        (loadPendingOidcRedirectAuth(store)?.flowIdentifier == pending.flowIdentifier).also { if (it) store.clear() }
    }

internal fun WalletClient.resolveOidcRedirect(
    provider: OmsRelayOidcProvider,
    omsRelayReturnUri: String,
): ResolvedOidcRedirect {
    require(omsRelayReturnUri.isNotBlank()) { "omsRelayReturnUri must not be blank" }
    val uris =
        OidcRedirectUris(
            oauthRedirectUri = derivedRelayRedirectUri(provider.relayPathComponent()),
            expectedCallbackUri = omsRelayReturnUri,
            stateRedirectUri = omsRelayReturnUri,
        )
    return when (provider.relayPathComponent()) {
        "google" -> {
            ResolvedOidcRedirect(
                issuer = GOOGLE_ISSUER,
                clientId = DEFAULT_GOOGLE_OIDC_CLIENT_ID,
                authorizationUrl = "https://accounts.google.com/o/oauth2/v2/auth",
                providerName = "google",
                providerLabel = "Google",
                scopes = listOf("openid", "email", "profile"),
                providerAuthorizeParams = mapOf("access_type" to "offline", "prompt" to "consent"),
                authMode = OidcAuthMode.AuthCodePKCE,
                identityType = OAuthIdentityType.Oidc,
                uris = uris,
            )
        }

        "apple" -> {
            ResolvedOidcRedirect(
                issuer = APPLE_ISSUER,
                clientId = DEFAULT_APPLE_OIDC_CLIENT_ID,
                authorizationUrl = "https://appleid.apple.com/auth/authorize",
                providerName = "apple",
                providerLabel = "Apple",
                scopes = listOf("openid", "email"),
                providerAuthorizeParams = mapOf("response_mode" to "form_post"),
                authMode = OidcAuthMode.AuthCodePKCE,
                identityType = OAuthIdentityType.Oidc,
                uris = uris,
            )
        }

        else -> {
            error("Unsupported OMS relay OIDC provider")
        }
    }
}

internal fun WalletClient.resolveOidcRedirect(provider: CustomOidcProviderConfig): ResolvedOidcRedirect {
    require(provider.providerRedirectUri.isNotBlank()) { "providerRedirectUri must not be blank" }
    return ResolvedOidcRedirect(
        issuer = provider.issuer,
        clientId = provider.clientId,
        authorizationUrl = provider.authorizationUrl,
        providerName = provider.provider,
        providerLabel = provider.providerLabel,
        scopes = provider.scopes,
        providerAuthorizeParams = provider.authorizeParams,
        authMode = provider.authMode,
        identityType = provider.identityType,
        uris =
            OidcRedirectUris(
                oauthRedirectUri = provider.providerRedirectUri,
                expectedCallbackUri = provider.providerRedirectUri,
                stateRedirectUri = null,
            ),
    )
}

/**
 * Commits a redirect for the sign-in or the link of [owner], saves the record its callback needs
 * and returns the URL to open. [linkWalletIds] is null for a sign-in.
 */
internal suspend fun WalletClient.startRedirect(
    store: OidcRedirectAuthStore,
    redirect: ResolvedOidcRedirect,
    owner: SessionState,
    walletType: WalletType,
    walletSelection: WalletSelectionBehavior?,
    sessionLifetimeSeconds: Long?,
    linkWalletIds: List<String>?,
    loginHint: String?,
    authorizeParams: Map<String, String>,
): StartOidcRedirectAuthResult {
    val commitment =
        commitVerifier(
            owner,
            redirectCommitRequest(
                identityType = RedirectWaasTypes.identityType(redirect.identityType),
                issuer = redirect.issuer,
                clientId = redirect.clientId,
                redirectUri = redirect.uris.oauthRedirectUri,
                authMode = RedirectWaasTypes.authMode(redirect.authMode),
                purpose = linkWalletIds?.let { AuthPurpose.Link },
            ),
        )
    val nonce = oidcNonceGenerator()
    val state = OidcRedirectAuth.encodeState(nonce = nonce, scope = projectId, redirectUri = redirect.uris.stateRedirectUri)
    holder.locked {
        holder.requireCurrent(owner)
        if (owner is SessionState.SigningIn) commitSignInLocked(owner, commitment.challenge, commitment.verifier)
        val key = holder.key(checkNotNull(owner.login).slot)
        val pending =
            PendingOidcRedirectAuth(
                verifier = commitment.verifier,
                challenge = commitment.challenge,
                nonce = nonce,
                authMode = redirect.authMode,
                identityType = redirect.identityType,
                redirectUri = redirect.uris.expectedCallbackUri,
                issuer = redirect.issuer,
                provider = redirect.providerName ?: builtInOidcProviderForIssuer(redirect.issuer),
                providerLabel = redirect.providerLabel ?: builtInOidcProviderLabelForIssuer(redirect.issuer),
                projectId = projectId,
                walletType = walletType.wireValue,
                walletSelection = walletSelection,
                sessionLifetimeSeconds = sessionLifetimeSeconds,
                signerAddress = checkNotNull(key.existingCredentialId()),
                signerKeyType = key.signingAlgorithm,
                linkWalletIds = linkWalletIds,
            )
        try {
            store.save(pending)
        } catch (throwable: Throwable) {
            val purpose = if (linkWalletIds == null) "auth" else "link"
            throw OMSWalletStorageException(
                operation =
                    if (linkWalletIds == null) {
                        OMSWalletOperation.WalletStartOidcRedirectAuth
                    } else {
                        OMSWalletOperation.WalletStartOidcRedirectLink
                    },
                message = "OIDC redirect $purpose state persistence failed",
                cause = throwable,
            )
        }
    }
    return StartOidcRedirectAuthResult(
        authorizationUrl =
            OidcRedirectAuth.buildAuthorizationUrl(
                authorizationUrl = redirect.authorizationUrl,
                clientId = redirect.clientId,
                scopes = redirect.scopes,
                redirectUri = redirect.uris.oauthRedirectUri,
                state = state,
                challenge = commitment.challenge,
                usePkce = redirect.authMode.usesPkce,
                loginHint = loginHintForProvider(redirect.issuer, loginHint),
                authorizeParams = redirect.providerAuthorizeParams + authorizeParams,
            ),
    )
}

/** A pending redirect and the callback URL that answers it. */
internal data class AnsweredRedirect(
    val store: OidcRedirectAuthStore,
    val pending: PendingOidcRedirectAuth,
    val callback: OidcCallbackParams,
)

/**
 * The pending redirect, of a link or of a sign-in, that [callbackUrl] answers; anything else goes
 * to [unanswered]. A malformed escape makes an unrelated link not a callback, and is refused in
 * this redirect's own.
 */
internal inline fun WalletClient.answeredRedirect(
    callbackUrl: String?,
    link: Boolean,
    unanswered: (OidcRedirectAuthResult) -> Nothing,
): AnsweredRedirect {
    val other = OidcRedirectAuthResult.NotOidcRedirectCallback
    if (callbackUrl.isNullOrBlank()) unanswered(other)
    val parsed = runCatching { OidcRedirectAuth.parseCallbackUrl(callbackUrl) }
    if (parsed.getOrNull()?.hasOidcResponse == false) unanswered(other)
    val nothingPending = if (parsed.isSuccess) OidcRedirectAuthResult.NoPendingAuth else other
    val store = oidcRedirectAuthStore ?: unanswered(nothingPending)
    val pending = loadPendingOidcRedirectAuth(store) ?: unanswered(nothingPending)
    // The other purpose's callback is for its own handler.
    if ((pending.linkWalletIds != null) != link) unanswered(other)
    // A URL with a malformed escape in its query does not parse as a URI, so match what precedes it.
    val matchedUrl = if (parsed.isSuccess) callbackUrl else callbackUrl.substringBefore('?')
    if (!OidcRedirectAuth.matchesRedirectUri(matchedUrl, pending.redirectUri)) unanswered(other)
    val callback = parsed.getOrThrow()
    val state = callback.state ?: unanswered(other)
    if (runCatching { OidcRedirectAuth.validateState(state, pending) }.isFailure) unanswered(other)
    return AnsweredRedirect(store, pending, callback)
}

/** The authorization code of [callback], or the provider's failure. */
internal fun WalletClient.authorizationCode(
    callback: OidcCallbackParams,
    operation: OMSWalletOperation,
): String {
    val error = callback.error ?: return requireNotNull(callback.code) { "OIDC callback URL is missing code" }
    if (error == "access_denied" || error == "user_cancelled_authorize") {
        throw OMSWalletRequestException(
            code = OMSWalletErrorCode.SignInCancelled,
            operation = operation,
            retryable = false,
            message = "The sign-in was cancelled.",
        )
    }
    throw OMSWalletValidationException(
        operation = operation,
        message = callback.errorDescription ?: "OIDC provider returned error: $error",
    )
}

internal fun WalletClient.loginHintForProvider(
    issuer: String,
    loginHint: String?,
): String? = loginHint.takeIf { issuer == GOOGLE_ISSUER }

internal fun WalletClient.oidcIdTokenSessionAuth(
    issuer: String,
    provider: String?,
    providerLabel: String?,
    completeAuth: WalletAuthCompletion,
): OMSWalletOidcSessionAuth {
    val resolvedIssuer = completeAuth.identity.iss?.takeIf { it.isNotBlank() } ?: issuer
    return OMSWalletOidcSessionAuth(
        flow = OMSWalletOidcSessionAuthFlow.IdToken,
        issuer = resolvedIssuer,
        provider = provider ?: builtInOidcProviderForIssuer(resolvedIssuer),
        providerLabel = providerLabel ?: builtInOidcProviderLabelForIssuer(resolvedIssuer),
        email = completeAuth.email,
    )
}

internal fun WalletClient.oidcRedirectSessionAuth(
    pending: PendingOidcRedirectAuth,
    completeAuth: WalletAuthCompletion,
): OMSWalletSessionAuth {
    val resolvedIssuer = completeAuth.identity.iss?.takeIf { it.isNotBlank() } ?: pending.issuer
    if (pending.identityType == OAuthIdentityType.OAuth2) {
        return OMSWalletOAuth2SessionAuth(
            issuer = resolvedIssuer,
            provider = pending.provider,
            providerLabel = pending.providerLabel,
            email = completeAuth.email,
        )
    }
    return OMSWalletOidcSessionAuth(
        flow = OMSWalletOidcSessionAuthFlow.Redirect,
        issuer = resolvedIssuer,
        provider = pending.provider ?: builtInOidcProviderForIssuer(resolvedIssuer),
        providerLabel = pending.providerLabel ?: builtInOidcProviderLabelForIssuer(resolvedIssuer),
        email = completeAuth.email,
    )
}

internal fun WalletClient.builtInOidcProviderForIssuer(issuer: String): String? =
    when (issuer) {
        GOOGLE_ISSUER -> "google"
        APPLE_ISSUER -> "apple"
        else -> null
    }

internal fun WalletClient.derivedRelayRedirectUri(relayProvider: String): String =
    "${environment.walletApiUrl.trimEnd('/')}/auth/waas/callback/$relayProvider"

internal fun WalletClient.builtInOidcProviderLabelForIssuer(issuer: String): String? =
    when (issuer) {
        GOOGLE_ISSUER -> "Google"
        APPLE_ISSUER -> "Apple"
        else -> null
    }

/** Redirect auth types on the WaaS wire; an object, not top-level functions, so no public accessor exposes generated types. */
internal object RedirectWaasTypes {
    fun identityType(type: OAuthIdentityType): IdentityType =
        when (type) {
            OAuthIdentityType.Oidc -> IdentityType.OIDC
            OAuthIdentityType.OAuth2 -> IdentityType.OAuth2
        }

    fun authMode(mode: OidcAuthMode): AuthMode =
        when (mode) {
            OidcAuthMode.AuthCode -> AuthMode.AuthCode
            OidcAuthMode.AuthCodePKCE -> AuthMode.AuthCodePKCE
        }
}

/** A WaaS answer to a request signed with the session credential that needs a follow-up. */
internal class ResolvedOidcRedirect(
    val issuer: String,
    val clientId: String,
    val authorizationUrl: String,
    val providerName: String?,
    val providerLabel: String?,
    val scopes: List<String>,
    val providerAuthorizeParams: Map<String, String>,
    val authMode: OidcAuthMode,
    val identityType: OAuthIdentityType,
    val uris: OidcRedirectUris,
)

internal data class OidcRedirectUris(
    val oauthRedirectUri: String,
    val expectedCallbackUri: String,
    val stateRedirectUri: String?,
)

internal fun String.toWalletType(): WalletType = WalletType.entries.firstOrNull { it.wireValue == this } ?: WalletType.UNKNOWN_DEFAULT

internal const val GOOGLE_ISSUER: String = "https://accounts.google.com"

internal const val APPLE_ISSUER: String = "https://appleid.apple.com"
