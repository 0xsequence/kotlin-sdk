package technology.polygon.omswallet.session

import technology.polygon.omswallet.NO_ACTIVE_SESSION_MESSAGE
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletOperation
import technology.polygon.omswallet.OMSWalletSessionException
import technology.polygon.omswallet.OMSWalletStorageException
import technology.polygon.omswallet.internal.generated.waas.WaasApi
import technology.polygon.omswallet.models.Wallet
import technology.polygon.omswallet.models.WalletType
import technology.polygon.omswallet.session.KeySlot
import technology.polygon.omswallet.session.Login
import technology.polygon.omswallet.session.OMSWalletSessionSnapshot
import technology.polygon.omswallet.session.SessionChangedException
import technology.polygon.omswallet.session.SessionEnd
import technology.polygon.omswallet.session.SessionOwner
import technology.polygon.omswallet.session.SessionState
import technology.polygon.omswallet.session.isExpired
import technology.polygon.omswallet.utils.OMSWalletIsoTimestamps
import technology.polygon.omswallet.waas.SignedRequestAuthorization
import technology.polygon.omswallet.wallet.WalletClient
import technology.polygon.omswallet.wallet.WalletRequestSigner

/**
 * The credential whose turns a request of [owner] takes: its sign-in's key, read before queueing,
 * or "" before a sign-in creates one.
 */
internal fun WalletClient.signingCredentialId(owner: SessionOwner): String {
    val login =
        when (owner) {
            is Login -> owner
            is SessionState -> owner.login
        }
    return existingKeyId(login?.slot ?: KeySlot.Session).orEmpty()
}

internal fun WalletClient.existingKeyId(slot: KeySlot): String? = runCatching { holder.key(slot).existingCredentialId() }.getOrNull()

/** Ends the current sign-in and deletes its record, failing when a part of it could not be deleted. */
internal fun WalletClient.endSessionLocked(
    operation: OMSWalletOperation? = null,
    how: SessionEnd = SessionEnd.Cleared,
) {
    holder.end(how)?.let { failure ->
        throw OMSWalletStorageException(
            operation = operation,
            message = "Failed to clear all wallet session data",
            cause = failure,
        )
    }
}

/** Ends the sign-in of [owner] if it is still the current one, ignoring what cannot be cleaned up. */
internal fun WalletClient.endIfCurrent(owner: SessionOwner) {
    holder.locked {
        if (holder.isCurrent(owner)) holder.end(endOf(holder.state.login))
    }
}

/** How the SDK ends [login] by itself: what replaced a key the signer no longer holds is left alone. */
internal fun WalletClient.endOf(login: Login?): SessionEnd {
    val keyId = login?.keyId ?: return SessionEnd.Cleared
    return if (existingKeyId(login.slot) == keyId) SessionEnd.Cleared else SessionEnd.Replaced
}

internal suspend fun WalletClient.requireActiveWalletSession(
    operation: OMSWalletOperation?,
    requireCredential: Boolean = true,
): SessionState.Active {
    val called = holder.locked { holder.state }
    settleExpiry(operation, called)
    return holder.locked {
        if (holder.state.snapshot() == null) throw OMSWalletSessionException(operation = operation)
        if (holder.state !== called) throw SessionChangedException()
        val active =
            called as? SessionState.Active
                ?: throw OMSWalletSessionException(
                    operation = operation,
                    message = "No wallet selected. Call selectWallet or createAndSelectWallet on the pending selection.",
                )
        if (requireCredential) requireActiveCredentialLocked(active)
        active
    }
}

/** The verified sign-in of [called], still current, with or without a wallet. */
internal suspend fun WalletClient.requireWalletSelectionOrActiveSession(
    called: SessionState = holder.locked { holder.state },
): SessionState {
    settleExpiry(operation = null, called)
    holder.locked {
        if (holder.state.snapshot() == null) error(NO_ACTIVE_SESSION_MESSAGE)
        if (holder.state !== called) throw SessionChangedException()
        if (called is SessionState.SigningIn) throw OMSWalletSessionException()
        requireActiveCredentialLocked(called)
    }
    return called
}

internal fun WalletClient.requireActiveCredentialLocked(state: SessionState) {
    val login = checkNotNull(state.login)
    val key = holder.key(login.slot)
    val keyId = key.existingCredentialId()
    if (keyId == null || keyId != login.keyId || key.signingAlgorithm != login.keyType) {
        endSessionWithMismatchedSignerLocked(state, keyId)
    }
}

/**
 * Ends a session whose signer no longer holds its key and throws. It ended on its own when its
 * stored record is still its own while the signer holds no key (an expiry or a rejection elsewhere
 * cleared the key) or its expiry passed: it ends as expired, keeping the record, and throws
 * `SessionExpired`. Otherwise another sign-in replaced its key: what still names the old key is
 * deleted and it throws `SessionMissing`.
 */
internal fun WalletClient.endSessionWithMismatchedSignerLocked(
    state: SessionState,
    keyId: String?,
): Nothing {
    val snapshot = state.snapshot()
    if (state is SessionState.Active && snapshot != null && endedOnItsOwnLocked(snapshot, keyId)) {
        val now = runtime.now()
        val expiredAt = if (snapshot.isExpired(now)) null else OMSWalletIsoTimestamps.formatEpochMillis(now)
        if (expireSessionLocked(state, expiredAt)) {
            throw OMSWalletSessionException(
                code = OMSWalletErrorCode.SessionExpired,
                message = "Wallet session expired",
            )
        }
    }
    endIfCurrent(state)
    throw OMSWalletSessionException()
}

/**
 * Whether a session whose signer no longer holds its key ended on its own: its stored record is
 * still its own while the signer holds no key (an expiry or a rejection elsewhere cleared it), or
 * its expiry passed. Otherwise another sign-in replaced its key.
 */
internal fun WalletClient.endedOnItsOwnLocked(
    snapshot: OMSWalletSessionSnapshot,
    signerAddress: String?,
): Boolean {
    if (snapshot.isExpired(runtime.now())) return true
    if (signerAddress != null) return false
    val stored = runCatching { holder.storedSnapshot() }.getOrNull()
    return stored != null && stored.signerAddress == snapshot.signerAddress
}

/**
 * Signs a request of [owner]. The nonce and signature are made outside the lifecycle lock, which
 * the main-thread getters take, and the request is refused if [owner] was left meanwhile.
 */
internal fun WalletClient.authorizeSignedRequest(
    owner: SessionOwner,
    allowCredentialCreation: Boolean,
    endpoint: String,
    body: String,
): SignedRequestAuthorization {
    val (key, credentialId, usesSessionCredential) =
        holder.locked {
            holder.requireCurrent(owner)
            val state = holder.state
            val login = checkNotNull(state.login)
            val key = holder.key(login.slot)
            val snapshot = state.snapshot()
            val expectedKeyId = snapshot?.signerAddress
            val keyId =
                if (allowCredentialCreation && snapshot == null) {
                    key.credentialId()
                } else {
                    key.existingCredentialId()
                }
            if (
                keyId == null ||
                (!expectedKeyId.isNullOrBlank() && expectedKeyId != keyId) ||
                (snapshot?.signerKeyType != null && snapshot.signerKeyType != key.signingAlgorithm)
            ) {
                endSessionWithMismatchedSignerLocked(state, keyId)
            }
            // Sign-in requests run before WaaS has verified the credential.
            Triple(key, keyId, login.grant != null)
        }
    val header =
        runCatching {
            // The nonce is stored before it is used; a failed write is the device's storage, not the session.
            val nonce =
                try {
                    key.nextNonce()
                } catch (throwable: Exception) {
                    throw OMSWalletStorageException(message = "Failed to persist the request nonce", cause = throwable)
                }
            val preimage =
                WalletRequestSigner.buildWalletRequestPreimage(
                    endpoint = endpoint,
                    nonce = nonce,
                    scope = projectId,
                    payload = body,
                    requestPathPrefix = WaasApi.basePath,
                )
            WalletRequestSigner.buildWalletSignatureHeader(
                signingAlgorithm = key.signingAlgorithm,
                scope = projectId,
                credentialId = credentialId,
                nonce = nonce,
                signature = key.sign(preimage),
            )
        }
    // Checked before a signing failure is reported: an ended session's key is already gone.
    holder.locked { holder.requireCurrent(owner) }
    return SignedRequestAuthorization(header.getOrThrow(), usesSessionCredential, credentialId)
}

internal val SessionState.Active.walletId: String get() = wallet.id

internal val SessionState.Active.walletAddress: String get() = wallet.address

/** Rejects the operation before any request when the stored wallet type differs. */
internal fun SessionState.Active.requireWalletType(type: WalletType) {
    require(wallet.type == type) { "An active ${type.label} wallet is required" }
}

internal val WalletType.label: String
    get() =
        when (this) {
            WalletType.Ethereum -> "Ethereum"
            WalletType.Solana -> "Solana"
            WalletType.Tron -> "Tron"
            WalletType.UNKNOWN_DEFAULT -> wireValue
        }
