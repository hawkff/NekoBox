package xyz.nekobyte.nekobox.fmt

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.TrafficSniffing
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.utils.PackageCache
import java.io.File

/**
 * Without a Tailcat profile a VPN config is byte for byte what the builder made before Tailcat profiles existed:
 * golden/no-tailcat-vpn.json was written by this test on the tree before them. Each run writes its config to
 * build/golden-actual for comparison.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ConfigBuilderNoTailcatGoldenTest {
    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        DataStore.serviceMode = Key.MODE_VPN
        DataStore.enableFakeDns = true
        DataStore.trafficSniffing = TrafficSniffing.CONNECT_BY_NAME
        PackageCache.packageMap = mapOf("test.ssh" to 10001)
    }

    private fun socks(group: Long, name: String, address: String) = ProxyEntity(groupId = group).apply {
        putBean(
            SOCKSBean().apply {
                serverAddress = address
                serverPort = 1080
                protocol = 2
                this.name = name
                initializeDefaultValues()
            },
        )
        id = ProfileDatabase.proxyDao.addProxy(this)
    }

    @Test
    fun vpnConfig_isWhatItWasBeforeTailcat() {
        val group = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        val main = ConfigBuilderTestEnv.io { socks(group, "main", "192.0.2.10") }
        // A profile named like the tunnel inbound keeps that name as its tag.
        val tunIn = ConfigBuilderTestEnv.io { socks(group, "tun-in", "192.0.2.11") }
        ConfigBuilderTestEnv.io {
            ProfileDatabase.rulesDao.createRule(RuleEntity(name = "apps", packages = setOf("test.ssh"), domains = "apps.example", outbound = -1, enabled = true, userOrder = 0))
            ProfileDatabase.rulesDao.createRule(RuleEntity(name = "block", domains = "ads.example", outbound = -2, enabled = true, userOrder = 1))
            ProfileDatabase.rulesDao.createRule(RuleEntity(name = "named", domains = "named.example", outbound = tunIn.id, enabled = true, userOrder = 2))
        }
        val config = ConfigBuilderTestEnv.io { buildConfig(main) }.config
        File("build/golden-actual").apply { mkdirs() }.resolve("no-tailcat-vpn.json").writeText(config)
        val golden = javaClass.getResource("/golden/no-tailcat-vpn.json")?.readText()
        assertEquals(golden, config)
    }
}
