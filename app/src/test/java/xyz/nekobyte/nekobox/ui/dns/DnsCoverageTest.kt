package xyz.nekobyte.nekobox.ui.dns

import org.junit.Assert.assertEquals
import org.junit.Test
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.dns.DnsMode

class DnsCoverageTest {
    @Test
    fun profileKeepsNekoBoxInsideBothKindsOfSplitTunnel() {
        val profile = DnsMode.PROFILE
        assertEquals(listOf("app.one"), splitPackages("app.one\n${BuildConfig.APPLICATION_ID}\napp.one\n\n"))
        assertEquals(R.string.dns_coverage_excluded, splitSummary(profile, split = true, bypass = true, empty = false))
        assertEquals(R.string.dns_coverage_included, splitSummary(profile, split = true, bypass = false, empty = false))
        assertEquals(R.string.split_tunneling_skip_none, splitSummary(profile, split = true, bypass = true, empty = true))
        assertEquals(R.string.split_tunneling_only_none, splitSummary(profile, split = true, bypass = false, empty = true))
    }

    @Test
    fun inactiveAndStandaloneModesIgnoreSavedAppRoutes() {
        assertEquals(R.string.dns_coverage_no_split, splitSummary(DnsMode.PROFILE, split = false, bypass = false, empty = false))
        assertEquals(R.string.dns_coverage_only, splitSummary(DnsMode.DNS_ONLY, split = true, bypass = true, empty = false))
        assertEquals(R.string.dns_coverage_full, splitSummary(DnsMode.FULL_LOCAL, split = true, bypass = false, empty = false))
    }
}
