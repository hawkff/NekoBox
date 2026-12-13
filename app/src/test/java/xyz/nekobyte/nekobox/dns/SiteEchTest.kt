package xyz.nekobyte.nekobox.dns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import xyz.nekobyte.nekobox.R

class SiteEchTest {
    private val config = "AEb+DQBCAAAgACAHo3y8FCCTyLdV3BsQ6Gy0JjdK0WqoU+0L38CyuG0cfAAMAAEAAQABAAIAAQADAAtleGFtcGxlLmNvbQAA"

    @Test
    fun onlyAValidConfigCountsAndSvcbDoesNotImplyHttps() {
        val https = siteEchOutcome("configs", "AAE=\n$config", true, 0)
        assertEquals(SiteEchOutcome(R.string.site_ech_https, 0), https)
        assertFalse(https.toString().contains(config))
        assertEquals(SiteEchOutcome(R.string.site_ech_svcb, 30), siteEchOutcome("configs", config, false, 30))
        for (invalid in listOf("", "AAE=", "AQIDBA==\n${config.dropLast(4)}")) {
            assertEquals(SiteEchOutcome(R.string.site_ech_malformed), siteEchOutcome("configs", invalid, true, 100))
        }
    }

    @Test
    fun emptyBlockedAndFailedRepliesDoNotClaimAbsence() {
        for ((status, message) in mapOf(
            "absent" to R.string.site_ech_absent,
            "empty" to R.string.site_ech_empty,
            "blocked" to R.string.site_ech_blocked,
            "missing" to R.string.site_ech_missing,
            "disabled" to R.string.site_ech_disabled,
            "invalid" to R.string.site_ech_invalid,
            "failed" to R.string.site_ech_failed,
            "unknown" to R.string.site_ech_failed,
        )) {
            assertEquals(SiteEchOutcome(message), siteEchOutcome(status, config, true, 300))
        }
    }
}
