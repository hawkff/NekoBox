package xyz.nekobyte.nekobox.bg

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class BlockedAppsTest {
    private val installed = mapOf("reader.app" to 10060, "shared.app" to 10060, "other.app" to 10061, "self.app" to 10062, "android" to 1000)

    @Test
    fun anEmptyMissingOrPrivilegedSelectionCannotBecomeACatchAll() {
        for (names in listOf("", "removed.app", "self.app\nandroid")) {
            val blocks = BlockedApps.resolve(names, installed, 10062)
            assertEquals("", blocks.policy(listOf("0.0.0.0/0")))
            assertTrue(blocks.packages.isEmpty())
        }
    }

    @Test
    fun splitTunnelingKeepsEveryBlockedUidInTheVpn() {
        val blocks = BlockedApps.resolve("reader.app\nremoved.app", installed, 10062)
        val skip = mutableSetOf("shared.app", "other.app")
        blocks.includeInVpn(skip, bypass = true)
        assertEquals(setOf("other.app"), skip)
        val only = mutableSetOf("other.app")
        blocks.includeInVpn(only, bypass = false)
        assertEquals(setOf("reader.app", "shared.app", "other.app"), only)
        val policy = JSONObject(blocks.policy(listOf("2000::/3")))
        assertEquals(1, policy.getJSONArray("uids").length())
        assertEquals(10060, policy.getJSONArray("uids").getInt(0))
        assertEquals("2000::/3", policy.getJSONArray("routed").getString(0))
        assertTrue(!blocks.policy().contains("reader.app"))
    }
}
