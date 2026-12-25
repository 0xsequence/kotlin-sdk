package technology.polygon.omswallet.storage

import android.content.Context
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import technology.polygon.omswallet.internal.generated.waas.WebRpcJson
import technology.polygon.omswallet.wallet.GuestAccountRecord
import technology.polygon.omswallet.wallet.GuestAccountStore
import java.io.File
import java.io.IOException

/** Stores the guest's wallet IDs; they are not secret, and the guest key stays in the Keystore. */
internal class AndroidGuestAccountStore(
    private val recordFile: File,
) : GuestAccountStore {
    constructor(context: Context, fileName: String) : this(File(context.noBackupFilesDir, fileName))

    /** Null when there is no record or its content is malformed; a read failure is thrown. */
    override fun load(): GuestAccountRecord? {
        if (!recordFile.exists()) {
            return null
        }
        val content = recordFile.readText()
        return try {
            WebRpcJson.decodeFromString<GuestAccountRecord>(content)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    override fun save(record: GuestAccountRecord) {
        recordFile.parentFile?.mkdirs()
        writeTextAtomically(recordFile, WebRpcJson.encodeToString(record))
    }

    override fun clear() {
        if (recordFile.exists() && !recordFile.delete()) {
            throw IOException("Unable to delete OMS Wallet guest account state")
        }
    }
}
