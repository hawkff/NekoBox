package xyz.nekobyte.nekobox.bg

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.IPv6Mode
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.firewall.FirewallPolicy
import xyz.nekobyte.nekobox.firewall.Installation
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv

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
    fun newSiblingsTriggerARefreshButUnrelatedInstallsDoNot() {
        val blocks = BlockedApps.resolve("reader.app", installed, 10062)
        assertTrue(blocks.affectedBy("new.app", 10060))
        assertTrue(blocks.affectedBy("reader.app", 10063))
        assertTrue(!blocks.affectedBy("new.app", 10061))
    }

    @Test
    fun routingSettingsStayFixedUntilTheNextStart() {
        ConfigBuilderTestEnv.reset()
        DataStore.bypassLan = true
        DataStore.ipv6Mode = IPv6Mode.ENABLE
        DataStore.proxyApps = true
        DataStore.individual = "other.app"
        val routing = VpnRouting(BlockedApps.resolve("reader.app", installed, 10062))
        DataStore.bypassLan = false
        DataStore.ipv6Mode = IPv6Mode.DISABLE
        DataStore.individual = ""
        assertTrue(routing.bypassLan)
        assertEquals(IPv6Mode.ENABLE, routing.ipv6Mode)
        assertEquals("other.app", routing.splitApps)
        assertTrue(!VpnRouting(routing.blocks).bypassLan)
    }

    @Test
    fun killSwitchStillCapturesEverythingWhenThePolicyIsUnreadable() {
        ConfigBuilderTestEnv.reset()
        DataStore.bypassLan = true
        DataStore.proxyApps = true
        DataStore.individual = "other.app"
        val routing = killSwitchRouting { error("unknown policy version") }
        assertTrue(!routing.bypassLan)
        assertEquals(null, routing.splitApps)
    }

    @Test
    fun excludingKnownNonmembersKeepsTheWholeSelectedUidAndNewAppsInTheVpn() {
        val apps = installed.mapValues { Installation(it.value, 1L) }
        val policy = FirewallPolicy(known = apps.mapValues { 1L })
        val blocks = BlockedApps.resolvePolicy("", apps, 10062, policy, false)
        val excluded = blocks.exclusionsForNewApps(setOf("self.app", "reader.app", "missing.app"))
        assertEquals(setOf("android", "other.app"), excluded)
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
