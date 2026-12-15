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
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.dns.DnsSettings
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

    @Test
    @Config(sdk = [35])
    fun dnsSearchIncludesEveryProfileSettingOnceAndTheNewSectionsWithoutAddingApiKeys() {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(R.xml.settings_dns in SettingsPages.files)
        assertEquals(DNS_PAGE, find("dns", Locale.ENGLISH).first())
        val profile = readSettingsSchema(context, R.xml.settings_dns).mapNotNull { it.key }
        val sections = listOf(DnsSettings.MODE, DnsSettings.ENDPOINT, RESOLVER_ECH, SITE_ECH, DnsSettings.ENABLED, DnsSettings.HISTORY)
        val keys = readSettingsSearchEntries(context).filter { it.pageKey == DNS_PAGE }.mapNotNull { it.key }
        assertEquals((profile + sections).sorted(), keys.sorted())
        assertTrue(profile.none { it in sections })
        assertEquals(Key.REMOTE_DNS, find("remote dns", Locale.ENGLISH).first())
        assertEquals(RESOLVER_ECH, find("ech resolvers", Locale.ENGLISH).first())
        assertEquals(SITE_ECH, find("site ech", Locale.ENGLISH).first())
        assertEquals(DnsSettings.ENDPOINT, find("standalone dns", Locale.ENGLISH).first())
        assertEquals(DnsSettings.ENABLED, find("dns filtering", Locale.ENGLISH).first())
    }

    // A screen of its own, not a page: found by its row, opened through it.
    @Test
    @Config(sdk = [35])
    fun localApiIsFoundByItsRow() = assertEquals(LOCAL_API, find("local api", Locale.ENGLISH).first())

    @Test
    @Config(sdk = [35])
    fun splitTunnelingFindsItsRowFirstAndRoutingOptionsTheirPage() {
        assertEquals(Key.PROXY_APPS, find("split tunneling", Locale.ENGLISH).first())
        assertEquals(ROUTING_OPTIONS, find("routing options", Locale.ENGLISH).first())
        assertEquals(Key.BYPASS_LAN, find("bypass lan", Locale.ENGLISH).first())
    }

    @Test
    @Config(sdk = [35], qualifiers = "ru")
    fun splitTunnelingFindsItsRowInRussian() {
        assertEquals(Key.PROXY_APPS, find("раздельное туннелирование", Locale.forLanguageTag("ru")).first())
        assertEquals(ROUTING_OPTIONS, find("маршрутизация", Locale.forLanguageTag("ru")).first())
    }

    // Split tunneling is found once, as its hub row: not again as a setting of Routing options, whose file holds it.
    @Test
    @Config(sdk = [35])
    fun splitTunnelingAndRoutingHaveOneDestinationEach() {
        val entries = readSettingsSearchEntries(RuntimeEnvironment.getApplication())
        assertEquals(listOf(SettingsSearchEntry(Key.PROXY_APPS, "Split tunneling", null, "Split tunneling", "Which apps use the VPN?")), entries.filter { Key.PROXY_APPS in listOf(it.key, it.pageKey) })
        assertEquals(ROUTING_OPTIONS, find("routing", Locale.ENGLISH).first())
    }

    @Test
    @Config(sdk = [35])
    fun splitTunnelingFollowsConnectionAndDrawerScreensStayOffTheHub() {
        val keys = SettingsPages.hubRows(RuntimeEnvironment.getApplication()).map { it.key }
        val connection = keys.indexOf("screen_connection")
        assertEquals(Key.PROXY_APPS, keys[connection + 1])
        assertEquals(Key.BLOCKED_APPS, keys[connection + 2])
        assertEquals(Key.BLOCKED_APPS, find("blocked apps", Locale.ENGLISH).first())
        assertEquals(LOCAL_API, keys[keys.indexOf("screen_advanced") - 1])
        assertFalse(ROUTING_OPTIONS in keys)
        assertFalse(DNS_PAGE in keys)
    }
}
