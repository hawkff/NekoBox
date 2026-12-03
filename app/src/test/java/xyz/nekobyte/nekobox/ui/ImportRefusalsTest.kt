package xyz.nekobyte.nekobox.ui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIngest

class ImportRefusalsTest {
    @Test
    fun aConfirmedImportShowsItsRefusalsAndNothingElse() = runBlocking {
        val shown = mutableListOf<String>()
        assertNull(storeOrExplain({ shown += it }) { throw TailcatIngest.Refused("This is not a Tailcat address.") })
        assertEquals(listOf("This is not a Tailcat address."), shown)

        assertEquals(3, storeOrExplain({ shown += it }) { 3 })
        // A group a restore deleted or changed before the profiles were written.
        assertNull(storeOrExplain({ shown += it }) { throw ProfileManager.TargetGroupChanged() })
        assertEquals("The group was deleted or changed before the profiles were added", shown.last())
        // Other failures keep their own handling; their text may hold what was imported.
        assertThrows(IllegalStateException::class.java) { runBlocking { storeOrExplain({ shown += it }) { error("tcSECRET") } } }
        assertEquals(2, shown.size)
    }
}
