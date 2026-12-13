package xyz.nekobyte.nekobox.ui.dns

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DnsFilterRulesTest {
    @Test
    fun unicodeAndAceKeepTheirIdentity() {
        assertNull(dnsFilterDomain("xn--a.example"))
        assertEquals("xn--fa-hia.de", dnsFilterDomain("faß.de"))
        assertEquals("xn--fa-hia.de", dnsFilterDomain("XN--FA-HIA.de"))
        assertEquals("fass.de", dnsFilterDomain("fass.de"))
    }

    @Test
    fun exactAndWildcardAreDistinctAndDuplicatesCollapse() {
        val allowed = parseDnsFilterRules(" Example.org. \r\n\nEXAMPLE.ORG\nпример.рф")
        assertEquals(listOf("example.org", "xn--e1afmkfd.xn--p1ai"), allowed.names.toList())
        assertNull(allowed.conflict(parseDnsFilterRules("*.example.org")))
        assertEquals("example.org", allowed.conflict(parseDnsFilterRules("example.org")))
        assertEquals("xn--e1afmkfd.xn--p1ai", allowed.conflict(parseDnsFilterRules("XN--E1AFMKFD.XN--P1AI.")))
    }

    @Test
    fun contradictoryWildcardsConflictRegardlessOfCaseOrRootDot() {
        val allowed = parseDnsFilterRules("*.Example.org.")
        assertEquals("*.example.org", allowed.conflict(parseDnsFilterRules("*.example.org")))
        assertNull(dnsFilterDomain("*.example.org"))
        assertEquals("example.org", dnsFilterDomain(" Example.ORG. "))
    }

    @Test
    fun invalidRuleReportsItsLineWithoutAcceptingPartialList() {
        for (invalid in listOf(
            "*", "*.", "*. example.org", "a.*.org", "*.*.example.org", "a..b", "a\tb.example",
            "https://example.org", "example.org:443", "127.0.0.1", "::1", "||example.org^", "a".repeat(64) + ".org",
        )) {
            val result = parseDnsFilterRules("ok.org\n\n$invalid\nmore.org")
            assertEquals(invalid, 3, result.invalidLine)
            assertEquals(invalid, emptySet<String>(), result.names)
        }
        assertEquals(DnsFilterRules(emptySet()), parseDnsFilterRules(" \n"))
    }
}
