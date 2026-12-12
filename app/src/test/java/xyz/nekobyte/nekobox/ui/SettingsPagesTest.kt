package xyz.nekobyte.nekobox.ui

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import java.util.Locale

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

    private fun find(query: String, locale: Locale) = matchSettings(readSettingsSearchEntries(RuntimeEnvironment.getApplication()), query, locale).map { it.key ?: it.pageKey }

    // A screen of its own, not a page: found by its row, opened through it.
    @Test
    @Config(sdk = [35])
    fun localApiIsFoundByItsRow() = assertEquals(LOCAL_API, find("local api", Locale.ENGLISH).first())

    @Test
    @Config(sdk = [35])
    fun splitTunnelingFindsItsRowFirstAndRoutingOptionsTheirPage() {
        assertEquals(Key.PROXY_APPS, find("split tunneling", Locale.ENGLISH).first())
        assertEquals(ROUTING_OPTIONS, find("routing options", Locale.ENGLISH).first())
    }

    @Test
    @Config(sdk = [35], qualifiers = "ru")
    fun splitTunnelingFindsItsRowInRussian() {
        assertEquals(Key.PROXY_APPS, find("раздельное туннелирование", Locale.forLanguageTag("ru")).first())
        assertEquals(ROUTING_RULES, find("маршрутизация", Locale.forLanguageTag("ru")).first())
    }

    // Split tunneling is found once, as its hub row: not again as a setting of Routing options, whose file holds it.
    @Test
    @Config(sdk = [35])
    fun splitTunnelingIsFoundOnceAndRoutingBeforeItsOptions() {
        val entries = readSettingsSearchEntries(RuntimeEnvironment.getApplication())
        assertEquals(listOf(SettingsSearchEntry(Key.PROXY_APPS, "Split tunneling", null, "Split tunneling", "Which apps use the VPN?")), entries.filter { Key.PROXY_APPS in listOf(it.key, it.pageKey) })
        assertEquals(listOf(ROUTING_RULES, ROUTING_OPTIONS), find("routing", Locale.ENGLISH).take(2))
    }

    // Which apps use the VPN, then where their traffic goes: both right after Connection.
    @Test
    @Config(sdk = [35])
    fun splitTunnelingAndRoutingFollowConnectionOnTheHub() {
        val keys = SettingsPages.hubRows(RuntimeEnvironment.getApplication()).map { it.key }
        val connection = keys.indexOf("screen_connection")
        assertEquals(listOf(Key.PROXY_APPS, ROUTING_RULES), keys.subList(connection + 1, connection + 3))
        assertEquals(LOCAL_API, keys[keys.indexOf("screen_advanced") - 1])
        assertFalse(ROUTING_OPTIONS in keys)
    }
}
