package xyz.nekobyte.nekobox.utils

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.database.preference.PublicDatabase
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ThemeCurrentTest {
    private val store get() = DataStore.configurationStore

    @Before
    fun setup() = ConfigBuilderTestEnv.reset()

    @Test
    fun retiredIdsReadAsTheirSuccessorsAndCurrentOnesAsThemselves() {
        assertEquals(22, Theme.RETIRED_ACCENTS.count())
        for (id in Theme.RETIRED_ACCENTS) assertEquals("id $id", Theme.DYNAMIC, Theme.current(id))
        assertEquals(Theme.DRACULA_M3, Theme.current(Theme.RETIRED_DRACULA))
        for (id in Theme.DYNAMIC..Theme.LAST) assertEquals("id $id", id, Theme.current(id))
        // Unset, or from a newer app: the default, as before.
        for (id in listOf(0, -1, Theme.LAST + 1, Int.MAX_VALUE)) assertEquals("id $id", Theme.DARK_HIGH_CONTRAST, Theme.current(id))
    }

    @Test
    fun theStoredThemeReadsAndIsWrittenAsTheThemeItApplies() {
        store.putInt(Key.APP_THEME, Theme.RETIRED_ACCENTS.last)
        assertEquals(Theme.DYNAMIC, DataStore.appTheme)
        DataStore.appTheme = Theme.RETIRED_DRACULA
        assertEquals(Theme.DRACULA_M3, store.getInt(Key.APP_THEME))
    }

    @Test
    fun aStoredIdOutsideIntsRangeIsUnknownNotTheIdItsLowBitsName() {
        // Its low 32 bits are 27, Nord.
        val wide = (1L shl 32) + Theme.NORD
        assertEquals(Theme.DARK_HIGH_CONTRAST, Theme.current(wide))
        assertEquals(Theme.DRACULA_M3, Theme.current(Theme.RETIRED_DRACULA.toLong()))
        store.putLong(Key.APP_THEME, wide)
        assertEquals(Theme.DARK_HIGH_CONTRAST, DataStore.appTheme)
    }

    @Test
    fun aStoredRetiredThemeIsRewrittenOnceAndTheOtherLookSettingsStay() {
        store.putInt(Key.APP_THEME, Theme.RETIRED_ACCENTS.first)
        DataStore.nightTheme = 2
        DataStore.nightThemeBeforeDracula = 0
        DataStore.materialYou = true
        migrate()
        assertEquals(Theme.DYNAMIC.toLong(), row()?.long)
        assertEquals(Theme.DYNAMIC, store.getInt(Key.APP_THEME))
        // Already current: the row stays as it is.
        val before = row()!!.value
        migrate()
        assertArrayEquals(before, row()!!.value)
        assertEquals(2, DataStore.nightTheme)
        assertEquals(0, DataStore.nightThemeBeforeDracula)
        assertTrue(DataStore.materialYou)
    }

    @Test
    fun aThemeTheOtherProcessStoredSinceTheReadStays() {
        store.putInt(Key.APP_THEME, Theme.RETIRED_ACCENTS.first)
        val read = ConfigBuilderTestEnv.io {
            runBlocking { store.awaitWrites() }
            PublicDatabase.kvPairDao[Key.APP_THEME]
        }
        // Written after the read, as the other process may.
        ConfigBuilderTestEnv.io { PublicDatabase.kvPairDao.put(KeyValuePair(Key.APP_THEME).put(Theme.AMOLED.toLong())) }
        ConfigBuilderTestEnv.io { Theme.migrateStoredTheme(read) }
        assertEquals(Theme.AMOLED.toLong(), row()?.long)
        assertEquals(Theme.AMOLED, DataStore.appTheme)
    }

    @Test
    fun anUnsetThemeStaysUnset() {
        store.remove(Key.APP_THEME)
        migrate()
        assertNull(row())
        assertNull(store.getInt(Key.APP_THEME))
    }

    // As at start, off the main thread, after the writes made so far.
    private fun migrate() = ConfigBuilderTestEnv.io {
        runBlocking { store.awaitWrites() }
        Theme.migrateStoredTheme()
    }

    private fun row() = ConfigBuilderTestEnv.io {
        runBlocking { store.awaitWrites() }
        PublicDatabase.kvPairDao[Key.APP_THEME]
    }
}
