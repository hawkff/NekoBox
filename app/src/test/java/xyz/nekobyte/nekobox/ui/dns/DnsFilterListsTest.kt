package xyz.nekobyte.nekobox.ui.dns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.nekobyte.nekobox.dns.DnsSource

class DnsFilterListsTest {
    @Test
    fun allCommunityOptionsRemainSearchableAndReuseDownloadedListsByUrl() {
        val catalog = (1..12).map { "List $it" to "https://lists.example/$it.txt" }
        val saved = DnsSource("one", "Renamed", catalog.first().second, false, 40, 2, 1000L)
        val options = dnsFilterCatalog(catalog, listOf(saved))
        assertEquals(catalog.map { it.first }, options.map { it.name })
        assertSame(saved, options.first().saved)
        assertNull(options.last().saved)
        assertEquals(options.last(), options.single { it.matches("LIST 12") })
        assertEquals(options.first(), options.single { it.matches("/1.TXT") })
        assertFalse(options.any { it.matches("no match") })
    }

    @Test
    fun communityDetailsFollowTheSavedCopyNotAnEarlierGrantForTheSameUrl() {
        val url = "https://lists.example/list"
        val catalog = listOf("Community" to url)
        val trusted = DnsSource("one", "First", url, true, 10, 0, 1000L, rewrites = true)
        val copy = DnsSource("two", "Second", url, true, 10, 0, 1000L)
        assertSame(trusted, dnsFilterCatalog(catalog, listOf(trusted, copy)).single().saved)
        val remaining = dnsFilterCatalog(catalog, listOf(copy)).single().saved
        assertSame(copy, remaining)
        assertFalse(remaining!!.rewrites)
    }

    @Test
    fun pinnedCopiesRemainCustomAndDoNotImplyACommunityKey() {
        val url = "https://lists.example/list?key=private"
        val custom = DnsSource("one", "Custom", url, true, 10, 0, 1000L, verifiedKey = "A".repeat(43) + "=")
        val option = dnsFilterCatalog(listOf("Community" to url), listOf(custom)).single()
        assertNull(option.saved)
        assertFalse(option.toString().contains("private"))
    }

    @Test
    fun requiresHttpsWithoutCredentialsOrFragment() {
        assertTrue(validDnsFilterUrl("https://lists.example:8443/path?variant=base"))
        for (invalid in listOf(
            "", "bad", "https://", "https:///path", "http://lists.example", "file:///lists", "https://user:pass@lists.example",
            "https://lists.example/path#fragment", "https://lists.example/with space", "https://lists.example/\nnext",
        )) {
            assertFalse(invalid, validDnsFilterUrl(invalid))
        }
    }
}
