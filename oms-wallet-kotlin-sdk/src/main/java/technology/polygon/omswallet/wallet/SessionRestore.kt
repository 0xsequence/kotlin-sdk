package technology.polygon.omswallet.wallet

import technology.polygon.omswallet.OMSWalletGuestSessionAuth
import technology.polygon.omswallet.OMSWalletStorageException
import technology.polygon.omswallet.session.Grant
import technology.polygon.omswallet.session.KeySlot
import technology.polygon.omswallet.session.Login
import technology.polygon.omswallet.session.OMSWalletSessionSnapshot
import technology.polygon.omswallet.session.SessionEnd
import technology.polygon.omswallet.session.SessionState
import technology.polygon.omswallet.session.endOf
import technology.polygon.omswallet.session.endSessionLocked
import technology.polygon.omswallet.session.existingKeyId
import technology.polygon.omswallet.session.hasPassedLifetimeCap
import technology.polygon.omswallet.session.isExpired
import technology.polygon.omswallet.session.readExpiryInForeground
import technology.polygon.omswallet.session.scheduleSessionExpiryLocked
import technology.polygon.omswallet.session.toExpiredSession
import technology.polygon.omswallet.storage.InvalidSessionMetadataException

/** A guest session is signed by the guest key; without a guest signer it is not restorable. */
internal fun WalletClient.slotOf(snapshot: OMSWalletSessionSnapshot): KeySlot =
    if (snapshot.guestSigner && runtime.guestKey != null) KeySlot.Guest else KeySlot.Session

internal fun Login.restoreFrom(snapshot: OMSWalletSessionSnapshot) {
    keyId = snapshot.signerAddress
    keyType = snapshot.signerKeyType
    val expiresAt = snapshot.expiresAt?.takeIf(String::isNotBlank) ?: return
    grant = snapshot.auth?.let { Grant(expiresAt, it, snapshot.expiryBounds) }
}

/** Whether the signer still holds the key [snapshot] signed in with; expiry clears the key but keeps the record. */
internal fun WalletClient.signerHoldsKeyOf(snapshot: OMSWalletSessionSnapshot): Boolean =
    !snapshot.signerAddress.isNullOrBlank() && existingKeyId(slotOf(snapshot)).orEmpty() == snapshot.signerAddress

internal fun WalletClient.restorePersistedSession(): Boolean {
    var restored: SessionState.Active? = null
    val isActive =
        holder.locked {
            if (runtime.initialized) return@locked holder.state is SessionState.Active
            if (runtime.pendingDiscard != null) {
                finishInvalidSessionCleanupLocked()
                return@locked false
            }
            val snapshot =
                try {
                    holder.storedSnapshot()
                } catch (throwable: InvalidSessionMetadataException) {
                    discardInvalidSessionLocked(login = null)
                    return@locked false
                } catch (throwable: Throwable) {
                    throw restoreFailure(throwable)
                }
            if (snapshot == null) {
                clearConsumedOidcRedirectAuthLocked()
                runtime.initialized = true
                return@locked false
            }
            val login = Login(slotOf(snapshot)).apply { restoreFrom(snapshot) }
            // A passed expiry may have been extended on WaaS, so the restored session's read decides,
            // unless its lifetime cap has passed too. Without its signing key, an earlier launch already
            // ended it (keeping the record as the sign-in hint), so it is replayed as expired again.
            // A guest session whose key is still here is restored instead: its key signs in again.
            val guestCanContinue =
                snapshot.auth is OMSWalletGuestSessionAuth && login.slot == KeySlot.Guest && signerHoldsKeyOf(snapshot)
            if (snapshot.isExpired(runtime.now()) && !guestCanContinue &&
                (snapshot.hasPassedLifetimeCap(runtime.now()) || !signerHoldsKeyOf(snapshot))
            ) {
                holder.install(SessionState.SigningIn(login))
                holder.end(SessionEnd.Expired(snapshot.toExpiredSession()))
                runtime.initialized = true
                return@locked false
            }
            val key = holder.key(login.slot)
            val existingKeyId =
                try {
                    key.existingCredentialId()
                } catch (throwable: Throwable) {
                    throw restoreFailure(throwable)
                }
            val wallet = snapshot.wallet?.takeIf { it.id.isNotBlank() && it.address.isNotBlank() }
            if (wallet == null ||
                login.grant == null ||
                snapshot.signerAddress.isNullOrBlank() ||
                snapshot.signerKeyType != key.signingAlgorithm ||
                existingKeyId != snapshot.signerAddress
            ) {
                // A fresh Login without a grant: never verified here, so a guest key, the only way
                // back to the guest's wallets, is kept.
                discardInvalidSessionLocked(Login(login.slot).also { it.keyId = login.keyId })
                return@locked false
            }
            holder.forgetExpiry()
            val active = holder.install(SessionState.Active(login, wallet))
            holder.markPublished()
            scheduleSessionExpiryLocked(active)
            clearConsumedOidcRedirectAuthLocked()
            runtime.initialized = true
            restored = active
            true
        }
    // The stored expiry may predate server-side sliding; read the current one.
    restored?.let(::readExpiryInForeground)
    return isActive
}

internal fun WalletClient.restoreFailure(cause: Throwable) =
    OMSWalletStorageException(message = "Failed to restore wallet session", cause = cause)

/** Ends the sign-in of a stored record that cannot be restored; [login] is null for an unreadable one. */
internal fun WalletClient.discardInvalidSessionLocked(login: Login?) {
    runtime.pendingDiscard = login?.let(SessionState::SigningIn) ?: SessionState.SignedOut
    finishInvalidSessionCleanupLocked()
}

/** A failed cleanup is retried by the next client of the scope. */
internal fun WalletClient.finishInvalidSessionCleanupLocked() {
    val discarded = holder.install(checkNotNull(runtime.pendingDiscard))
    endSessionLocked(how = endOf(discarded.login))
    runtime.pendingDiscard = null
    runtime.initialized = true
}

internal fun WalletClient.clearConsumedOidcRedirectAuthLocked() {
    runCatching {
        if (oidcRedirectAuthStore?.load()?.consumed == true) {
            oidcRedirectAuthStore.clear()
        }
    }
}
