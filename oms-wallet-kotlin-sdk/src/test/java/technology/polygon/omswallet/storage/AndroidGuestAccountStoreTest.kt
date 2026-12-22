package technology.polygon.omswallet.storage

import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class AndroidGuestAccountStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun loadTellsAMissingOrMalformedRecordFromAReadFailure() {
        val file = folder.root.resolve("guest.json")
        val store = AndroidGuestAccountStore(file)
        assertNull(store.load())

        file.writeText("not a record")
        assertNull(store.load())

        file.delete()
        file.mkdir()
        assertThrows(IOException::class.java) { store.load() }
    }
}
