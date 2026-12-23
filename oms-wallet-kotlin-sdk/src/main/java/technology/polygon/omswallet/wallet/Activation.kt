package technology.polygon.omswallet.wallet

import kotlinx.coroutines.flow.toList
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletOperation
import technology.polygon.omswallet.OMSWalletResponseException
import technology.polygon.omswallet.OMSWalletSelectionException
import technology.polygon.omswallet.OMSWalletStorageException
import technology.polygon.omswallet.auth.completeAuth
import technology.polygon.omswallet.internal.generated.waas.ClaimWalletRequest
import technology.polygon.omswallet.internal.generated.waas.CreateWalletRequest
import technology.polygon.omswallet.internal.generated.waas.GetRecipientKeyRequest
import technology.polygon.omswallet.internal.generated.waas.HPKEPayload
import technology.polygon.omswallet.internal.generated.waas.ImportWalletRequest
import technology.polygon.omswallet.internal.generated.waas.KeyFormat
import technology.polygon.omswallet.internal.generated.waas.ListWalletsRequest
import technology.polygon.omswallet.internal.generated.waas.TransportPurpose
import technology.polygon.omswallet.internal.generated.waas.UseWalletRequest
import technology.polygon.omswallet.models.EncryptedWalletImportKeyMaterial
import technology.polygon.omswallet.models.Wallet
import technology.polygon.omswallet.models.WalletImportCipherSuite
import technology.polygon.omswallet.models.WalletImportRecipientKey
import technology.polygon.omswallet.models.WalletType
import technology.polygon.omswallet.session.Login
import technology.polygon.omswallet.session.SessionChange
import technology.polygon.omswallet.session.SessionOwner
import technology.polygon.omswallet.session.SessionState
import technology.polygon.omswallet.session.endIfCurrent
import technology.polygon.omswallet.session.offCallerThread
import technology.polygon.omswallet.session.requireActiveCredentialLocked
import technology.polygon.omswallet.session.requireWalletSelectionOrActiveSession
import technology.polygon.omswallet.session.scheduleSessionExpiryLocked
import technology.polygon.omswallet.session.settleExpiry
import technology.polygon.omswallet.session.walletId
import technology.polygon.omswallet.unconfirmedUnlessRefused
import technology.polygon.omswallet.waas.WalletAuthCompletion
import technology.polygon.omswallet.waas.toModel
import technology.polygon.omswallet.waas.toNetworkFamily
import technology.polygon.omswallet.waas.toWaas
import technology.polygon.omswallet.internal.generated.waas.Page as WaasPage

/** Runs [requestWallet] and makes the wallet it returns the active wallet of [owner]'s sign-in. */
internal suspend fun WalletClient.activateForSession(
    owner: SessionState,
    requestWallet: suspend () -> Wallet,
): WalletActivationResult {
    requireWalletSelectionOrActiveSession(owner)
    return activate(owner, requestWallet())
}

/** Runs [requestWallet] and completes [selection] with the wallet it returns. */
internal suspend fun WalletClient.activateForSelection(
    selection: SessionState.Choosing,
    requestWallet: suspend () -> Wallet,
): WalletActivationResult {
    requirePendingWalletSelection(selection)
    return activate(selection, requestWallet())
}

internal suspend fun WalletClient.activate(
    owner: SessionState,
    wallet: Wallet,
): WalletActivationResult =
    offCallerThread {
        holder.locked {
            holder.requireCurrent(owner)
            persistSelectedWallet(checkNotNull(owner.login), wallet)
        }
    }

internal suspend fun WalletClient.walletImportOwner(walletType: WalletType): SessionState {
    val called = requireWalletSelectionOrActiveSession()
    if (called is SessionState.Choosing) {
        require(called.walletType == walletType) {
            "Pending wallet selection requires a ${called.walletType.wireValue} wallet"
        }
    }
    return called
}

private suspend fun WalletClient.requirePendingWalletSelection(selection: SessionState.Choosing) {
    settleExpiry(OMSWalletOperation.PendingWalletSelection, selection)
    offCallerThread {
        holder.locked {
            try {
                check(holder.state === selection) { "Pending wallet selection is no longer active" }
                requireActiveCredentialLocked(selection)
            } catch (throwable: IllegalStateException) {
                throw OMSWalletSelectionException(
                    code = OMSWalletErrorCode.WalletSelectionStale,
                    operation = OMSWalletOperation.PendingWalletSelection,
                    message = throwable.message ?: "Pending wallet selection is no longer active",
                    cause = throwable,
                )
            }
        }
    }
}

internal suspend fun WalletClient.listWalletsPage(
    cursor: String?,
    owner: SessionOwner,
): Pair<List<Wallet>, String?> =
    waas
        .attested(owner)
        .listWallets(ListWalletsRequest(page = cursor?.let { WaasPage(cursor = it) }))
        .toModel()

internal suspend fun WalletClient.requestImportRecipientKey(
    cipherSuite: WalletImportCipherSuite,
    owner: SessionOwner,
): WalletImportRecipientKey {
    val response =
        waas
            .attested(owner)
            .getRecipientKey(GetRecipientKeyRequest(purpose = TransportPurpose.WalletImport, suite = cipherSuite.toWaas()))
    if (response.keyId.isBlank() || response.publicKey.isBlank()) {
        throw OMSWalletResponseException(message = "Wallet import recipient-key response is incomplete")
    }
    WalletImportBase64.decodeCanonical(response.publicKey, "recipient publicKey")
    return WalletImportRecipientKey(response.keyId, cipherSuite, response.publicKey)
}

internal suspend fun WalletClient.requestImportWallet(
    walletType: WalletType,
    keyMaterial: EncryptedWalletImportKeyMaterial,
    reference: String?,
    owner: SessionOwner,
): Wallet {
    require(keyMaterial.keyId.isNotBlank()) { "keyMaterial.keyId is required" }
    WalletImportCrypto.validateReference(reference)
    WalletImportBase64.decodeCanonical(keyMaterial.encapsulatedKey, "keyMaterial.encapsulatedKey")
    WalletImportBase64.decodeCanonical(keyMaterial.ciphertext, "keyMaterial.ciphertext")
    val request =
        ImportWalletRequest(
            networkFamily = walletType.toNetworkFamily(),
            format = KeyFormat.PrivateKey,
            keyMaterial =
                HPKEPayload(
                    keyId = keyMaterial.keyId,
                    suite = keyMaterial.cipherSuite.toWaas(),
                    encapsulatedKey = keyMaterial.encapsulatedKey,
                    ciphertext = keyMaterial.ciphertext,
                ),
            reference = reference,
        )
    val client = waas.attested(owner)
    return unconfirmedUnlessRefused(walletMayExist("imported")) {
        val wallet = client.importWallet(request).wallet.toModel()
        if (wallet.type != walletType) {
            throw OMSWalletResponseException(message = "Imported wallet network family does not match the request")
        }
        wallet
    }
}

private fun walletMayExist(done: String): String =
    "WaaS may have $done the wallet. Before trying again, list the wallets with listWallets, " +
        "or sign in again if this was a sign-in."

internal suspend fun WalletClient.requestUseWallet(
    walletId: String,
    owner: SessionOwner,
): Wallet =
    waas
        .attested(owner)
        .useWallet(UseWalletRequest(walletId = walletId))
        .wallet
        .toModel()

internal suspend fun WalletClient.requestClaimWallet(
    walletId: String,
    owner: SessionOwner,
): Wallet {
    val client = waas.attested(owner)
    return unconfirmedUnlessRefused(walletMayExist("claimed")) {
        client.claimWallet(ClaimWalletRequest(walletId = walletId)).wallet.toModel()
    }
}

internal suspend fun WalletClient.requestCreateWallet(
    walletType: WalletType,
    reference: String?,
    owner: SessionOwner,
): Wallet {
    val client = waas.attested(owner)
    val request = CreateWalletRequest(networkFamily = walletType.toNetworkFamily(), reference = reference)
    return unconfirmedUnlessRefused(walletMayExist("created")) {
        client.createWallet(request).wallet.toModel()
    }
}

internal fun WalletClient.persistSelectedWallet(
    login: Login,
    wallet: Wallet,
): WalletActivationResult {
    val switching = holder.state is SessionState.Active
    val active = holder.install(SessionState.Active(login, wallet))
    try {
        holder.forgetExpiry()
        try {
            if (switching) holder.update(active.snapshot()) else holder.save(active.snapshot())
        } catch (throwable: Throwable) {
            throw OMSWalletStorageException(
                message = "Failed to persist wallet session",
                cause = throwable,
            )
        }
        scheduleSessionExpiryLocked(active)
        holder.publish(SessionChange.Activation)
        return WalletActivationResult(wallet = wallet)
    } catch (throwable: Throwable) {
        endIfCurrent(active)
        throw throwable
    }
}

internal suspend fun WalletClient.walletsFromAuthResponse(
    completeAuth: WalletAuthCompletion,
    owner: SessionOwner,
): List<Wallet> {
    val next = completeAuth.nextWalletsCursor ?: return completeAuth.wallets
    return completeAuth.wallets + pages(next) { listWalletsPage(it, owner) }.toList().flatten()
}
