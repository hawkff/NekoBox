package xyz.nekobyte.nekobox.ui

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key

// The search lists a setting only where its page shows it.
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SettingsPagesTest {
    private fun searchKeys() = readSettingsSearchEntries(RuntimeEnvironment.getApplication()).mapNotNull { it.key }

    @Test
    @Config(sdk = [35])
    fun theSearchListsWhatTheSystemHas() {
        assertTrue(SettingsPages.unavailableKeys().isEmpty())
        assertTrue(searchKeys().containsAll(listOf(Key.MATERIAL_YOU, Key.WIDGET_MATERIAL_YOU, Key.METERED_NETWORK, Key.GLASS_BLUR)))
    }

    @Test
    @Config(sdk = [28])
    fun theSearchLeavesOutWhatOlderAndroidLacks() {
        val keys = searchKeys()
        for (key in listOf(Key.MATERIAL_YOU, Key.WIDGET_MATERIAL_YOU, Key.METERED_NETWORK, Key.GLASS_BLUR)) assertFalse(key, key in keys)
        assertTrue(Key.APP_THEME in keys)
    }
}
