package xyz.nekobyte.nekobox.fmt

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.utils.PackageCache

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LocalFirewallRulesTest {
    private val fullLocal by lazy {
        StandaloneDnsConfig.build(DnsMode.FULL_LOCAL, DnsEndpoint("tls://dns.quad9.net", "9.9.9.9"))
    }

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        DataStore.serviceMode = Key.MODE_VPN
        PackageCache.packageMap = mapOf("test.app" to 10001)
    }

    @Test
    fun orderedBlockAndDirectRulesFollowDnsInterceptionWithoutProxies() {
        replaceRules(
            RuleEntity(domains = "ads.example", outbound = -2),
            RuleEntity(domains = "proxied.example", outbound = 0),
            RuleEntity(ip = "192.0.2.0/24", port = "443", outbound = -1),
            RuleEntity(packages = setOf("test.app"), network = "udp", port = "8000:9000", source = "10.0.0.0/8", protocol = "quic", sourcePort = "1024", outbound = -2),
            RuleEntity(domains = "profile.example", outbound = 7),
        )
        val root = local()
        val rules = objects(root.getJSONObject("route").getJSONArray("rules"))
        assertEquals(4, rules.size)
        assertEquals("hijack-dns", rules[0].getString("action"))
        assertEquals("reject", rules[1].getString("action"))
        assertEquals(listOf("ads.example"), values(rules[1].getJSONArray("domain_suffix")))
        assertEquals(TAG_DIRECT, rules[2].getString("outbound"))
        assertFalse(rules[2].has("action"))
        assertEquals(listOf("192.0.2.0/24"), values(rules[2].getJSONArray("ip_cidr")))
        assertEquals(listOf(443), values(rules[2].getJSONArray("port")))
        val app = rules[3]
        assertEquals("reject", app.getString("action"))
        assertEquals(listOf(10001), values(app.getJSONArray("user_id")))
        assertEquals(listOf("udp"), values(app.getJSONArray("network")))
        assertEquals(listOf("8000:9000"), values(app.getJSONArray("port_range")))
        assertEquals(listOf(1024), values(app.getJSONArray("source_port")))
        assertEquals(listOf("10.0.0.0/8"), values(app.getJSONArray("source_ip_cidr")))
        assertEquals(listOf("quic"), values(app.getJSONArray("protocol")))
        assertFalse(root.toString().contains("proxied.example") || root.toString().contains("profile.example"))
        // Nothing of a profile comes with the rules.
        val base = JSONObject(fullLocal)
        assertEquals(base.getJSONArray("outbounds").toString(), root.getJSONArray("outbounds").toString())
        assertEquals(base.getJSONArray("inbounds").toString(), root.getJSONArray("inbounds").toString())
        assertEquals("direct", root.getJSONObject("route").getString("final"))
        assertTrue(root.getJSONObject("dns").getBoolean("reverse_mapping"))
        assertFalse(root.has("experimental"))
    }

    @Test
    fun globalModeProxyRulesAndDisabledRulesLeaveTheTunnelAsBuilt() {
        replaceRules(RuleEntity(domains = "ads.example", outbound = -2))
        DataStore.globalMode = true
        assertEquals(fullLocal, runBlocking { localFirewallConfig(fullLocal) })
        DataStore.globalMode = false
        replaceRules(RuleEntity(domains = "proxied.example", outbound = 0))
        assertEquals(fullLocal, runBlocking { localFirewallConfig(fullLocal) })
        ConfigBuilderTestEnv.io {
            ProfileDatabase.rulesDao.reset()
            ProfileDatabase.rulesDao.createRule(RuleEntity(domains = "ads.example", outbound = -2, enabled = false))
        }
        assertEquals(fullLocal, runBlocking { localFirewallConfig(fullLocal) })
    }

    @Test
    fun unresolvedAppsSkipTheRuleRatherThanBroadeningIt() {
        replaceRules(RuleEntity(packages = setOf("missing.app"), outbound = -2), RuleEntity(packages = setOf("missing.app"), outbound = -1))
        assertEquals(fullLocal, runBlocking { localFirewallConfig(fullLocal) })
    }

    @Test
    fun customJsonKeepsItsCriteriaButNeverItsActions() {
        replaceRules(
            RuleEntity(domains = "bank.example", outbound = -1, config = """{"port":[8443],"OUTBOUND":"proxy","override_addreſs":"203.0.113.1","Action":"reject","udp_connect":true}"""),
            RuleEntity(domains = "ads.example", outbound = -2, config = """{"invert":true,"outbound":"proxy","method":"drop"}"""),
        )
        val rules = objects(local().getJSONObject("route").getJSONArray("rules"))
        val direct = rules[1]
        assertEquals(setOf("domain_suffix", "port", "outbound"), direct.keys().asSequence().toSet())
        assertEquals(TAG_DIRECT, direct.getString("outbound"))
        assertEquals(listOf(8443), values(direct.getJSONArray("port")))
        val block = rules[2]
        assertEquals(setOf("domain_suffix", "invert", "action"), block.keys().asSequence().toSet())
        assertEquals("reject", block.getString("action"))
    }

    @Test
    fun replacingSniffAndResolveActionsPreservesOnlyMatchCriteria() {
        replaceRules(
            RuleEntity(domains = "a.example", outbound = -2, config = """{"action":"sniff","sniffer":["tls"],"timeout":"1s","override_destination":true}"""),
            RuleEntity(network = "udp", outbound = -1, config = """{"action":"resolve","server":"other","strategy":"prefer_ipv4","disable_cache":true,"disable_optimistic_cache":true,"rewrite_ttl":7,"client_subnet":"192.0.2.0/24"}"""),
        )
        val rules = objects(local().getJSONObject("route").getJSONArray("rules"))
        assertEquals(setOf("action", "domain_suffix"), rules[1].keys().asSequence().toSet())
        assertEquals(setOf("network", "outbound"), rules[2].keys().asSequence().toSet())
    }

    @Test
    fun ruleSetsAreDeclaredAndRemoteOnesNeedHttpsAndTheCache() {
        replaceRules(RuleEntity(domains = "geosite:category-ads-all", ruleset = "rssite:https://rules.example/ads.srs", outbound = -2))
        val root = local()
        assertEquals("encrypted", root.getJSONObject("route").getString("default_domain_resolver"))
        val sets = objects(root.getJSONObject("route").getJSONArray("rule_set"))
        assertEquals(listOf("local", "remote"), sets.map { it.getString("type") })
        assertEquals("geosite:category-ads-all", sets[0].getString("path"))
        assertEquals("https://rules.example/ads.srs", sets[1].getString("url"))
        val rule = objects(root.getJSONObject("route").getJSONArray("rules"))[1]
        assertEquals(sets.map { it.getString("tag") }, values(rule.getJSONArray("rule_set")))
        val cache = root.getJSONObject("experimental").getJSONObject("cache_file")
        assertTrue(cache.getBoolean("enabled"))
        assertEquals(CORE_CACHE_FILE, cache.getString("path"))

        replaceRules(RuleEntity(ruleset = "rssite:http://rules.example/ads.srs", outbound = -1))
        assertTrue(runCatching { runBlocking { localFirewallConfig(fullLocal) } }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun sniffingFollowsTheSettingButNeverConnectsByName() {
        replaceRules(RuleEntity(protocol = "bittorrent", outbound = -2))
        assertFalse(objects(local().getJSONObject("route").getJSONArray("rules")).any { it.optString("action") == "sniff" })
        DataStore.trafficSniffing = TrafficSniffing.CONNECT_BY_NAME
        val rules = objects(local().getJSONObject("route").getJSONArray("rules"))
        assertEquals("hijack-dns", rules[0].getString("action"))
        assertEquals("""{"action":"sniff"}""", rules[1].toString())
        assertEquals("reject", rules[2].getString("action"))
    }

    @Test
    fun matchesTheProfileRuleBuiltFromTheSameEntry() {
        val profile = ConfigBuilderTestEnv.io {
            val groupId = ProfileDatabase.groupDao.createGroup(ProxyGroup())
            ProxyEntity(groupId = groupId).putBean(
                SOCKSBean().applyDefaultValues().apply {
                    name = "proxy"
                    serverAddress = "server.example"
                    serverPort = 1080
                },
            ).also { it.id = ProfileDatabase.proxyDao.addProxy(it) }
        }
        val entry = RuleEntity(
            packages = setOf("test.app"),
            domains = "full:a.example\ndomain:b.example\nregexp:^c\\.example$\nkeyword:tracker",
            ip = "geoip:private\n198.51.100.0/24",
            port = "53,8000:9000",
            network = "tcp",
            outbound = -2,
        )
        replaceRules(entry)
        val built = ConfigBuilderTestEnv.io { JSONObject(buildConfig(profile, reportHosts = emptyList()).config) }
        val profileRule = objects(built.getJSONObject("route").getJSONArray("rules")).single { it.has("user_id") }
        val localRule = objects(local().getJSONObject("route").getJSONArray("rules")).single { it.has("user_id") }
        assertEquals(JsonParser.parseString(profileRule.toString()), JsonParser.parseString(localRule.toString()))
    }

    private fun local() = JSONObject(runBlocking { localFirewallConfig(fullLocal) })

    private fun replaceRules(vararg rules: RuleEntity) = ConfigBuilderTestEnv.io {
        ProfileDatabase.rulesDao.reset()
        rules.forEachIndexed { index, rule ->
            rule.enabled = true
            rule.userOrder = index.toLong()
            ProfileDatabase.rulesDao.createRule(rule)
        }
    }

    private fun objects(array: JSONArray) = (0 until array.length()).map(array::getJSONObject)
    private fun values(array: JSONArray) = (0 until array.length()).map(array::get)
}
