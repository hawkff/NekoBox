package xyz.nekobyte.nekobox.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class SettingsSearchTest {
    private val dnsPage = SettingsSearchEntry("screen_dns", "DNS", null, "DNS", "Remote and direct DNS, FakeDNS, hosts")
    private val routingNote = SettingsSearchEntry("screen_route", "Routing", "sniff", "Traffic sniffing", "Reads the DNS name a connection asks for")
    private val remoteDns = SettingsSearchEntry("screen_dns", "DNS", "remoteDns", "Remote DNS", null)
    private val fakeDns = SettingsSearchEntry("screen_dns", "DNS", "enableFakeDns", "Enable FakeDNS", "Answers with fake addresses")
    private val bypassLan = SettingsSearchEntry("screen_route", "Routing", "bypassLan", "Bypass LAN", null)
    private val russianRemoteDns = SettingsSearchEntry("screen_dns", "DNS", "remoteDns", "Удалённый DNS", null)
    private val cafe = SettingsSearchEntry("screen_advanced", "Advanced", "cafe", "Café mode", null)
    private val entries = listOf(dnsPage, routingNote, remoteDns, fakeDns, bypassLan, russianRemoteDns, cafe)

    private fun match(query: String, locale: Locale = Locale.ENGLISH) = matchSettings(entries, query, locale).map { it.key ?: it.pageKey }

    @Test
    fun everyWordMatchesInAnyOrder() {
        // The DNS hub row has "remote" in its summary only, so it comes after.
        assertEquals(listOf("remoteDns", "screen_dns"), match("remote dns"))
        assertEquals(listOf("remoteDns", "screen_dns"), match("DNS   Remote"))
        assertEquals(emptyList<String>(), match("remote lan"))
    }

    @Test
    fun wordsMatchPartsOfWordsInTheTitleSummaryOrPageName() {
        assertEquals(listOf("sniff"), match("snif"))
        assertEquals(listOf("enableFakeDns"), match("fake addr"))
        assertEquals(listOf("bypassLan"), match("routing lan"))
    }

    @Test
    fun accentsAndYoDoNotMatter() {
        assertEquals(listOf("remoteDns"), match("удаленный", Locale.forLanguageTag("ru")))
        assertEquals(listOf("remoteDns"), match("УДАЛЁННЫЙ", Locale.forLanguageTag("ru")))
        assertEquals(listOf("cafe"), match("cafe"))
        assertEquals(listOf("cafe"), match("CAFÉ"))
    }

    // An entry keeps its text as last compared: another language compares it anew.
    @Test
    fun theSameEntryIsSearchedInAnotherLanguage() {
        val title = listOf(SettingsSearchEntry("screen_advanced", "Advanced", "wifi", "WIFI", null))
        assertEquals(1, matchSettings(title, "wifi", Locale.ENGLISH).size)
        // Turkish lowers I to ı, in the query as in the title.
        assertEquals(0, matchSettings(title, "wifi", Locale.forLanguageTag("tr")).size)
        assertEquals(1, matchSettings(title, "WIFI", Locale.forLanguageTag("tr")).size)
    }

    @Test
    fun titleMatchesComeFirstThenTheRestInFileOrder() {
        assertEquals(
            listOf("screen_dns", "remoteDns", "enableFakeDns", "remoteDns", "sniff"),
            match("dns"),
        )
    }

    @Test
    fun aBlankQueryMatchesNothing() {
        assertEquals(emptyList<String>(), match(""))
        assertEquals(emptyList<String>(), match("  \t "))
    }
}
