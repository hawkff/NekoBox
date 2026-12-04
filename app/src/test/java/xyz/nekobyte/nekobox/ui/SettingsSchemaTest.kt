package xyz.nekobyte.nekobox.ui

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R

/** Every row of the Settings files reads as a row the screen draws, with what its kind needs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SettingsSchemaTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun everyRowHasAKindAndWhatItNeeds() {
        assertTrue(SettingsPages.registered(context).all { it.kind == SettingKind.PAGE && it.icon != 0 && it.summary != null })
        for (file in SettingsPages.byKey.values) {
            for (item in readSettingsSchema(context, file)) {
                assertTrue("${item.title}: a page holds no pages", item.kind != SettingKind.PAGE)
                assertTrue("a row without title", item.title.isNotEmpty())
                if (item.kind == SettingKind.CATEGORY) continue
                assertTrue("${item.title} without key", item.key != null)
                if (item.kind == SettingKind.CHOICE || item.kind == SettingKind.MTU) {
                    assertTrue("${item.key} without entries", item.entries.isNotEmpty())
                    assertEquals("${item.key}'s values", item.entries.size, item.values.size)
                    item.entrySummaries?.let { assertEquals("${item.key}'s entry summaries", item.entries.size, it.size) }
                    item.default?.let { assertTrue("${item.key}'s default $it is not offered", it in item.values) }
                }
            }
        }
    }

    @Test
    fun rowsReadTheirAttributes() {
        val appearance = readSettingsSchema(context, R.xml.settings_appearance).associateBy { it.key }
        assertEquals(SettingKind.THEME, appearance.getValue("appTheme").kind)
        assertEquals(context.getString(R.string.theme), appearance.getValue("appTheme").title)
        with(appearance.getValue("glassOpacity")) {
            assertEquals(SettingKind.CHOICE, kind)
            assertEquals("liquidGlass", dependency)
            assertEquals("50", default)
            assertTrue(showsValue)
        }
        val protection = readSettingsSchema(context, R.xml.settings_protection)
        val notes = protection.single { it.key == "protectionNotes" }
        assertEquals(false, notes.selectable)
        assertEquals(false, protection.single { it.key == "gpsSpoofingRemove" }.visible)
        // A category's rows follow it.
        assertEquals(SettingKind.CATEGORY, protection[protection.indexOfFirst { it.key == "gpsSpoofing" } - 1].kind)
        val dns = readSettingsSchema(context, R.xml.settings_dns).single { it.key == "dnsHosts" }
        assertEquals(context.getString(R.string.dns_hosts_dialog_message), dns.dialogMessage)
    }
}
