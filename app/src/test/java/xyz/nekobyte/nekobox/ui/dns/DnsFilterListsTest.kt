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
