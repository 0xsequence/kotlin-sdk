package technology.polygon.omswallet.wallet

import kotlinx.serialization.Serializable

/**
 * The guest's wallets, by wallet type wire value. A device identity owns at most one wallet per type,
 * and every one is kept: an upgrade links the account to all of them, and a re-auth binds them again.
 */
@Serializable
internal data class GuestAccountRecord(
    val version: Int,
    val projectId: String,
    val walletApiUrl: String,
    val walletIds: Map<String, String> = emptyMap(),
) {
    companion object {
        const val VERSION: Int = 1
    }
}

internal interface GuestAccountStore {
    fun load(): GuestAccountRecord?

    fun save(record: GuestAccountRecord)

    fun clear()
}
