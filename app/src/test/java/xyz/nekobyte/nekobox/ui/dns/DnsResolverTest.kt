package xyz.nekobyte.nekobox.ui.dns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DnsResolverTest {
    @Test
    fun selectingAPresetChangesOnlyTheFirstActiveServer() {
        val old = "# note\n\n1.1.1.1\ntls://dns.example\n# last\n"
        val url = "https://resolver.example/dns-query"
        assertEquals("1.1.1.1", firstResolver(old))
        assertEquals("# note\n\n$url\ntls://dns.example\n# last\n", replaceFirstResolver(old, url))
        assertEquals("$url\n# note", replaceFirstResolver("# note", url))
    }

    @Test
    fun multilineProfilesAcceptExistingTransportsAndFlagTheExactInvalidLine() {
        assertNull(invalidResolverLine("# note\nlocal\nhttps://dns.example/dns-query?user=1\nh3://dns.example\n\nquic://dns.example\n[2001:db8::1]:53\n1.1.1.1\nresolver.example:53\nudp://1.1.1.1\ntcp://dns.example\ntls://dns.example"))
        assertEquals(0, invalidResolverLine(" \n# note"))
        for (invalid in listOf("https://", "http://dns.example", "tls://dns.example/path", "local://server", "bad host", "1.1.1.1:99999", "999.1.1.1", "https://user:pass@dns.example")) {
            assertEquals(invalid, 3, invalidResolverLine("\nlocal\n$invalid"))
        }
    }
}
