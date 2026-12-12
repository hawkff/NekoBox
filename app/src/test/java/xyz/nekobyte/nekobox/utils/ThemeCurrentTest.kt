package xyz.nekobyte.nekobox.utils

import android.app.Application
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
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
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
    fun aStoredRetiredThemeIsRewrittenOnceAndTheOtherLookSettingsStay() {
        store.putInt(Key.APP_THEME, Theme.RETIRED_ACCENTS.first)
        DataStore.nightTheme = 2
        DataStore.nightThemeBeforeDracula = 0
        DataStore.materialYou = true
        val changes = mutableListOf<String>()
        val listener = object : OnPreferenceDataStoreChangeListener {
            override fun onPreferenceDataStoreChanged(store: RoomPreferenceDataStore, key: String) {
                changes += key
            }
        }
        store.registerChangeListener(listener)
        try {
            Theme.migrateStoredTheme()
            Theme.migrateStoredTheme()
        } finally {
            store.unregisterChangeListener(listener)
        }

        assertEquals(listOf(Key.APP_THEME), changes)
        assertEquals(Theme.DYNAMIC, store.getInt(Key.APP_THEME))
        assertEquals(2, DataStore.nightTheme)
        assertEquals(0, DataStore.nightThemeBeforeDracula)
        assertTrue(DataStore.materialYou)
    }

    @Test
    fun anUnsetThemeStaysUnset() {
        store.remove(Key.APP_THEME)
        Theme.migrateStoredTheme()
        assertNull(store.getInt(Key.APP_THEME))
    }
}
