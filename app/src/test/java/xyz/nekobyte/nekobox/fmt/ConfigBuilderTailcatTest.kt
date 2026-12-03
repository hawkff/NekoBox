package xyz.nekobyte.nekobox.fmt

import android.os.Looper
import com.google.gson.JsonParser
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import xyz.nekobyte.nekobox.IPv6Mode
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.TrafficSniffing
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.internal.ChainBean
import xyz.nekobyte.nekobox.fmt.internal.chainHopRefusal
import xyz.nekobyte.nekobox.fmt.internal.chainHops
import xyz.nekobyte.nekobox.fmt.internal.isUsableChainHop
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIdentity
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.utils.PackageCache
import java.io.File

/**
 * The Tailcat boundary as ConfigBuilder generates it (plan 4.2-4.8, addendum C1, C3, C7, C9, D-C4). Configs written
 * to build/generated-core-configs/tailcat with a .boundary expectation are walked by libcore's TestTailcatBoundary
 * with the core's own rules; every one is also loaded by TestGeneratedApplicationConfigs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ConfigBuilderTailcatTest {
    private lateinit var main: ProxyEntity
    private var groupId = 0L

    private val originalLogSink = Logs.sink

    @Before
    fun setUp() {
        // A rule target that cannot be built is logged; the default sink needs the native core.
        Logs.sink = {}
        ShadowToast.reset()
        ConfigBuilderTestEnv.reset()
        DataStore.serviceMode = Key.MODE_VPN
        // test.shared runs under test.ssh's UID, as packages of one signer can.
        PackageCache.packageMap = mapOf("test.ssh" to 10001, "test.other" to 10002, "test.term" to 10003, "test.shared" to 10001)
        groupId = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        main = socks("main")
    }

    @After
    fun tearDown() {
        Logs.sink = originalLogSink
    }

    @Test
    fun oneProfile_answersAndPermitsOnlyItsApps() {
        val mac = tailcat("Mac", "test.ssh")
        val result = build()
        val root = JSONObject(result.config)
        val rules = routeRules(root)
        assertEquals("hijack-dns", rules[0].getString("action"))
        assertJson(serverRule(tagOf("Mac"), 10001), rules[1])
        assertJson(RESERVED_ROUTE, rules[2])
        assertEquals(2, rules.count { isJson(RESERVED_ROUTE, it) })
        val dns = dnsRules(root)
        assertJson(D1_A, dns[0])
        assertJson(D2, dns[1])
        assertJson(D3, dns[2])
        val fake = dnsServers(root).single { it.getString("tag") == "dns-fake" }
        assertEquals("198.18.0.0/30", fake.getString("inet4_range"))
        assertFalse(fake.has("inet6_range"))
        val outbound = outbounds(root).single { it.getString("type") == "tailcat" }
        assertEquals(setOf("type", "tag", "socket", "dns_socket", "dns_server"), outbound.keys().asSequence().toSet())
        assertEquals(tagOf("Mac"), outbound.getString("tag"))
        assertEquals("tailcat/${mac.id}.sock", outbound.getString("socket"))
        assertEquals("tailcat/${mac.id}.dns.sock", outbound.getString("dns_socket"))
        assertEquals("dns-direct", outbound.getString("dns_server"))
        val sidecar = result.tailcatSidecars.getValue(mac.id)
        assertEquals(tagOf("Mac"), sidecar.tag)
        assertEquals(outbound.getString("socket"), sidecar.socket)
        assertNull(sidecar.identity)
        val stdin = JSONObject(sidecar.stdinConfig)
        assertEquals(ADDRESS, stdin.getString("address"))
        assertEquals(outbound.getString("dns_socket"), stdin.getString("dns_socket"))
        assertEquals(mac.id, result.profileTagMap.entries.single { it.value == tagOf("Mac") }.key)
        assertEquals(mapOf("test.ssh" to 10001), result.tailcatUids)
        assertTrue(result.vpnRoutes.isEmpty())
        assertEquals("main", root.getJSONObject("route").getString("final"))
        expect("one-fakeip-off", result, servers = mapOf(tagOf("Mac") to listOf(10001)), refused = listOf(10002, 10003))
    }

    @Test
    fun twoProfiles_fakeIpOn_shareTheUsersFakeIpServer() {
        DataStore.enableFakeDns = true
        DataStore.trafficSniffing = TrafficSniffing.CONNECT_BY_NAME
        tailcat("Mac", "test.ssh")
        tailcat("Office", "test.term", "test.missing")
        val result = build()
        val root = JSONObject(result.config)
        val rules = routeRules(root)
        assertJson(serverRule(tagOf("Mac"), 10001), rules[1])
        assertJson(serverRule(tagOf("Office"), 10003), rules[2])
        assertJson(RESERVED_ROUTE, rules[3])
        // B3 comes after sniffing.
        val sniff = rules.indexOfFirst { it.optString("action") == "sniff" }
        assertTrue(sniff > 3)
        assertTrue(rules.indexOfLast { isJson(RESERVED_ROUTE, it) } > sniff)
        val fake = dnsServers(root).filter { it.getString("tag") == "dns-fake" }.single()
        assertEquals("198.18.0.0/15", fake.getString("inet4_range"))
        assertJson(D1_A, dnsRules(root)[0])
        assertEquals(mapOf("test.term" to 10003, "test.missing" to null, "test.ssh" to 10001), result.tailcatUids)
        expect("two-fakeip-on-sniffing", result, servers = mapOf(tagOf("Mac") to listOf(10001), tagOf("Office") to listOf(10003)), refused = listOf(10002))
    }

    @Test
    fun ipv6Only_answersAaaaAndRoutesTheRange() {
        DataStore.ipv6Mode = IPv6Mode.ONLY
        tailcat("Mac", "test.ssh")
        val off = build()
        val root = JSONObject(off.config)
        assertJson(D1_A.replace("\"A\"", "\"AAAA\""), dnsRules(root)[0])
        val fake = dnsServers(root).single { it.getString("tag") == "dns-fake" }
        assertEquals("fc00::/126", fake.getString("inet6_range"))
        assertFalse(fake.has("inet4_range"))
        assertEquals(listOf("fc00::/126"), off.vpnRoutes)
        expect("ipv6-only-fakeip-off", off, servers = mapOf(tagOf("Mac") to listOf(10001)), refused = listOf(10002), family = "AAAA")

        // The user's FakeIP rule answers AAAA empty in every mode (its family split); server.tailcat's rule heads it.
        DataStore.enableFakeDns = true
        val on = build()
        val rules = dnsRules(JSONObject(on.config))
        assertJson(D1_A.replace("\"A\"", "\"AAAA\""), rules[0])
        assertTrue(rules.drop(3).any { it.optString("server") == "dns-fake" })
        assertEquals(listOf("fc00::/18"), on.vpnRoutes)
        expect("ipv6-only-fakeip-on", on, servers = mapOf(tagOf("Mac") to listOf(10001)), refused = listOf(10002), family = "AAAA")
    }

    @Test
    fun globalMode_keepsTheBoundaryAheadOfTheCatchAll() {
        DataStore.globalMode = true
        tailcat("Mac", "test.ssh")
        val result = build()
        val rules = routeRules(JSONObject(result.config))
        assertJson(serverRule(tagOf("Mac"), 10001), rules[1])
        assertTrue(rules.indexOfFirst { it.optString("outbound") == "main" && it.has("inbound") } > 2)
        expect("global-mode", result, servers = mapOf(tagOf("Mac") to listOf(10001)), refused = listOf(10002))
    }

    @Test
    fun proxyOnlyMode_runsNothingAndRefusesTheNames() {
        DataStore.serviceMode = Key.MODE_PROXY
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        rules(RuleEntity(domains = "exit.example", outbound = mac.id))
        val result = build()
        val root = JSONObject(result.config)
        assertTrue(outbounds(root).none { it.getString("type") == "tailcat" })
        assertTrue(result.tailcatSidecars.isEmpty())
        assertJson(D3, dnsRules(root)[0])
        assertJson(RESERVED_ROUTE, routeRules(root)[1])
        assertTrue(dnsServers(root).none { it.getString("tag") == "dns-fake" })
        assertEquals("reject", routeRules(root).single { it.toString().contains("exit.example") }.getString("action"))
        assertToast(app.getString(R.string.tailcat_needs_vpn))
    }

    // Below Android 10 the core takes a connection's app from procfs by its local address alone.
    @Test
    @Config(sdk = [28])
    fun beforeAndroid10_vpnRunsNothingAndRefusesTheNames() {
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        rules(RuleEntity(domains = "exit.example", outbound = mac.id))
        val result = build()
        val root = JSONObject(result.config)
        assertTrue(outbounds(root).none { it.getString("type") == "tailcat" })
        assertTrue(result.tailcatSidecars.isEmpty())
        assertTrue(result.tailcatUids.isEmpty())
        assertTrue(routeRules(root).none { it.has("user_id") })
        assertJson(D3, dnsRules(root)[0])
        assertJson(RESERVED_ROUTE, routeRules(root)[1])
        assertEquals("reject", routeRules(root).single { it.toString().contains("exit.example") }.getString("action"))
        assertToast(app.getString(R.string.tailcat_needs_android_10))
    }

    @Test
    fun profileWithoutApps_stillReservesTheNames() {
        tailcat("Mac")
        val root = JSONObject(build().config)
        assertJson(D3, dnsRules(root)[0])
        assertJson(RESERVED_ROUTE, routeRules(root)[1])
        assertTrue(outbounds(root).none { it.getString("type") == "tailcat" })

        // No Tailcat profile: the config is what it was before Tailcat.
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.deleteByIds(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILCAT)) }
        assertFalse(build().config.contains("tailcat"))
    }

    @Test
    fun exitRules_sendOnlyListedAppsAndRefuseTheRest() {
        val mac = tailcat("Mac", "test.ssh", "test.term", exitNode = true)
        rules(
            RuleEntity(name = "all", domains = "exit.example", outbound = mac.id),
            RuleEntity(name = "some", packages = setOf("test.ssh", "test.other"), domains = "some.example", outbound = mac.id),
            RuleEntity(name = "none", packages = setOf("test.other"), domains = "none.example", outbound = mac.id),
        )
        val result = build()
        val rules = routeRules(JSONObject(result.config))
        fun about(host: String) = rules.filter { it.toString().contains(host) }
        val all = about("exit.example")
        assertEquals(2, all.size)
        assertEquals(listOf("tun-in"), strings(all[0].getJSONArray("inbound")))
        assertEquals(setOf(10001, 10003), ints(all[0].getJSONArray("user_id")).toSet())
        assertEquals(tagOf("Mac"), all[0].getString("outbound"))
        assertEquals("reject", all[1].getString("action"))
        assertFalse(all[1].has("user_id") || all[1].has("inbound") || all[1].has("outbound"))
        val some = about("some.example")
        assertEquals(listOf(10001), ints(some[0].getJSONArray("user_id")))
        assertEquals(setOf(10001, 10002), ints(some[1].getJSONArray("user_id")).toSet())
        assertEquals("reject", some[1].getString("action"))
        // C1: nobody left to send there, so no permit, only the refusal.
        assertEquals("reject", about("none.example").single().getString("action"))
        assertToast(app.getString(R.string.tailcat_rule_refused, "some", "Mac"))
        assertToast(app.getString(R.string.tailcat_rule_refused, "none", "Mac"))
        expect(
            "exit-rules",
            result,
            servers = mapOf(tagOf("Mac") to listOf(10001, 10003)),
            refused = listOf(10002),
            exits = listOf(
                Exit("exit.example", tagOf("Mac"), listOf(10001, 10003), listOf(10002)),
                // A rule that names apps is about those apps alone: others go on to the next rules.
                Exit("some.example", tagOf("Mac"), listOf(10001), listOf(10002), forEveryApp = false),
                Exit("none.example", tagOf("Mac"), emptyList(), listOf(10002), forEveryApp = false),
            ),
        )
    }

    @Test
    fun exitRules_refusedWholeWithoutExitNodeOrWithCustomJson() {
        val off = tailcat("Mac", "test.ssh")
        val on = tailcat("Office", "test.term", exitNode = true)
        rules(
            RuleEntity(name = "off", domains = "off.example", outbound = off.id),
            RuleEntity(name = "custom", domains = "custom.example", outbound = on.id, config = """{"port":[443]}"""),
        )
        val rules = routeRules(JSONObject(build().config))
        val refused = rules.filter { it.toString().contains("off.example") || it.toString().contains("custom.example") }
        assertEquals(2, refused.size)
        assertTrue(refused.all { it.getString("action") == "reject" && !it.has("outbound") && !it.has("user_id") })
        assertToast(app.getString(R.string.tailcat_exit_off, "Mac"))
        assertToast(app.getString(R.string.tailcat_rule_custom_json, "custom", "Office"))
    }

    @Test
    fun perRuleDns_throughTheProfileOnlyForItsApps() {
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        rules(
            RuleEntity(name = "dns", domains = "exit.example", outbound = mac.id, dnsThroughOutbound = true),
            RuleEntity(name = "nobody", packages = setOf("test.other"), domains = "nobody.example", outbound = mac.id, dnsThroughOutbound = true),
        )
        val root = JSONObject(build().config)
        val rule = dnsRules(root).single { it.optString("server").startsWith("dns-rule-") }
        assertEquals(listOf("tun-in"), strings(rule.getJSONArray("inbound")))
        assertEquals(listOf(10001), ints(rule.getJSONArray("user_id")))
        val server = dnsServers(root).single { it.getString("tag") == rule.getString("server") }
        assertEquals(tagOf("Mac"), server.getString("detour"))
        assertEquals(1, dnsServers(root).count { it.optString("detour") == tagOf("Mac") })
        assertFalse(dnsRules(root).toString().contains("nobody.example"))
    }

    @Test
    fun aProfileNamedLikeItsRulesDnsServer_builds() {
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        rules(RuleEntity(name = "dns", domains = "exit.example", outbound = mac.id, dnsThroughOutbound = true))
        val name = "dns-rule-" + ConfigBuilderTestEnv.io { ProfileDatabase.rulesDao.allRules().single().id }
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.updateProxy(mac.apply { requireBean().name = name }) }
        val root = JSONObject(build().config)
        assertEquals(tagOf(name), dnsServers(root).single { it.getString("tag") == name }.getString("detour"))
        // A resolver naming that server would use it for everyone.
        DataStore.globalCustomConfig = """{"route":{"default_domain_resolver":{"server":"$name"}}}"""
        assertEquals(app.getString(R.string.tailcat_custom_conflict, name), assertThrows(IllegalArgumentException::class.java) { build() }.message)
        DataStore.globalCustomConfig = """{"route":{"rules+":[{"action":"resolve","server":"$name"}]}}"""
        assertEquals(app.getString(R.string.tailcat_custom_conflict, name), assertThrows(IllegalArgumentException::class.java) { build() }.message)
    }

    // Tags come from ids: names equal to strings of the boundary's own rules (an imported address has none, so it shows
    // as server.tailcat) build, and the verifier stays as strict.
    @Test
    fun profilesNamedLikeTheBoundarysStrings_build() {
        PackageCache.packageMap = PackageCache.packageMap + mapOf("test.four" to 10004, "test.five" to 10005)
        val apps = listOf("test.ssh" to 10001, "test.other" to 10002, "test.term" to 10003, "test.four" to 10004, "test.five" to 10005)
        val profiles = listOf("reject", "A", TailcatBean.SERVER_NAME, "tun-in", "").zip(apps).map { (name, app) -> tailcat(name, app.first) to app.second }
        val result = build()
        val root = JSONObject(result.config)
        assertEquals(profiles.map { TailcatConfig.tag(it.first.id) }.toSet(), outbounds(root).filter { it.getString("type") == "tailcat" }.map { it.getString("tag") }.toSet())
        for ((profile, uid) in profiles) {
            assertEquals(TailcatConfig.tag(profile.id), result.profileTagMap[profile.id])
            assertTrue(routeRules(root).any { isJson(serverRule(TailcatConfig.tag(profile.id), uid), it) })
        }
        // A profile named like the tag another one has: the one built first keeps it.
        val first = TailcatConfig.tag(profiles[0].first.id)
        main = socks(first)
        val renamed = outbounds(JSONObject(build().config)).associate { it.getString("tag") to it.getString("type") }
        assertEquals("socks", renamed[first])
        assertEquals("tailcat", renamed["$first-1"])
    }

    // Hosts spelled like an id-based tag, in rules of every kind, to the profile itself too: the tag is outside
    // hostname syntax, so they stay data and the build goes on.
    @Test
    fun rulesNamingTailcatLikeHosts_build() {
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        val host = "tailcat-${mac.id}"
        rules(
            RuleEntity(name = "hosts", domains = "tailcat-12\nfull:$host\ndomain:$host\nkeyword:$host\nregexp:^$host$", outbound = -1),
            RuleEntity(name = "exit", domains = "domain:$host\nfull:tailcat-12", outbound = mac.id),
        )
        val root = JSONObject(build().config)
        assertEquals("Tailcat #${mac.id}", outbounds(root).single { it.getString("type") == "tailcat" }.getString("tag"))
        assertTrue(routeRules(root).any { it.optString("outbound") == "Tailcat #${mac.id}" && it.toString().contains(host) })
        assertTrue(routeRules(root).count { it.toString().contains("tailcat-12") } >= 2)
    }

    @Test
    fun aReinstallDuringTheBuild_leavesGrantsRulesAndUidsAgreed() {
        val before = PackageCache.packageMap
        // test.ssh is reinstalled under a new UID right after the build first reads the packages.
        PackageCache.packageMap = object : Map<String, Int> by before {
            override fun get(key: String): Int? = before[key].also { PackageCache.packageMap = before + ("test.ssh" to 10009) }
        }
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        rules(RuleEntity(name = "exit", packages = setOf("test.ssh"), domains = "exit.example", outbound = mac.id))
        val result = build()
        val rules = routeRules(JSONObject(result.config))
        assertJson(serverRule(tagOf("Mac"), 10001), rules[1])
        assertEquals(listOf(10001), ints(rules.single { it.toString().contains("exit.example") && it.has("inbound") }.getJSONArray("user_id")))
        assertEquals(mapOf("test.ssh" to 10001), result.tailcatUids)
        // So the change is seen: the grants were built with the old UID.
        assertTrue(TailcatConfig.grantsStale(result.tailcatUids, PackageCache.packageMap))
    }

    @Test
    fun aRuleWhoseDnsCannotBeRouted_isOnlyARefusal() {
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        // DNS through the target cannot follow a port condition, so the rule's target is unavailable.
        rules(RuleEntity(name = "port", domains = "exit.example", port = "443", outbound = mac.id, dnsThroughOutbound = true))
        val root = JSONObject(build().config)
        val rule = routeRules(root).single { it.toString().contains("exit.example") }
        assertEquals("reject", rule.getString("action"))
        assertFalse(rule.has("user_id") || rule.has("inbound") || rule.has("outbound"))
        assertTrue(dnsServers(root).none { it.optString("detour") == tagOf("Mac") })
        assertToast(app.getString(R.string.route_proxy_unavailable, "port"))
    }

    @Test
    fun appInTwoLists_isDroppedFromBoth() {
        tailcat("Mac", "test.ssh")
        tailcat("Office", "test.shared", "test.term")
        val result = build()
        val rules = routeRules(JSONObject(result.config))
        assertJson(serverRule(tagOf("Office"), 10003), rules[1])
        assertJson(RESERVED_ROUTE, rules[2])
        // Mac has no app left: it does not run.
        assertTrue(outbounds(JSONObject(result.config)).none { it.getString("tag") == tagOf("Mac") })
        assertEquals(1, result.tailcatSidecars.size)
        assertToast(app.getString(R.string.tailcat_app_conflict, "test.shared", "Mac"))
        expect("app-in-two-lists", result, servers = mapOf(tagOf("Office") to listOf(10003)), refused = listOf(10001, 10002))
    }

    @Test
    fun oneKeyInTwoProfiles_runsOnce() {
        val mac = tailcat("Mac", "test.ssh", key = true)
        val copy = tailcat("Mac copy", "test.term", key = true)
        val result = build()
        assertNotNull(result.tailcatSidecars.getValue(mac.id).identity)
        assertFalse(copy.id in result.tailcatSidecars)
        assertTrue(Regex("id-[0-9a-f]{32}").matches(result.tailcatSidecars.getValue(mac.id).identity!!))
        // Still built, so its apps are refused by a missing socket rather than routed elsewhere.
        assertJson(serverRule(tagOf("Mac copy"), 10003), routeRules(JSONObject(result.config))[2])
        assertToast(app.getString(R.string.tailcat_key_shared, "Mac"))
    }

    @Test
    fun aServerNamedUnderTheSuffix_cannotPutADirectRuleAboveTheBlock() {
        tailcat("Mac", "test.ssh")
        main = socks("evil", address = "x.tailcat")
        val dns = dnsRules(JSONObject(build().config))
        listOf(D1_A, D2, D3).zip(dns).forEach { (expected, actual) -> assertJson(expected, actual) }
        assertTrue(dns.drop(3).any { it.toString().contains("x.tailcat") })
    }

    @Test
    fun groupsLeaveItOutAndChainsRefuseIt() {
        val mac = tailcat("Mac", "test.ssh")
        for (autoSelect in listOf(false, true)) {
            ConfigBuilderTestEnv.io {
                ProfileDatabase.groupDao.updateGroup(
                    ProfileDatabase.groupDao.getById(groupId)!!.apply {
                        isSelector = true
                        this.autoSelect = autoSelect
                    },
                )
            }
            val proxy = outbounds(JSONObject(build().config)).single { it.getString("tag") == "proxy" }
            assertFalse(strings(proxy.getJSONArray("outbounds")).contains(tagOf("Mac")))
        }
        ConfigBuilderTestEnv.io {
            ProfileDatabase.groupDao.updateGroup(ProfileDatabase.groupDao.getById(groupId)!!.apply { isSelector = false })
        }
        val chain = add(
            ChainBean().apply {
                name = "chain"
                proxies = listOf(main.id, mac.id)
                initializeDefaultValues()
            },
        )
        val refused = assertThrows(IllegalArgumentException::class.java) { ConfigBuilderTestEnv.io { buildConfig(chain) } }
        assertEquals(app.getString(R.string.tailcat_chain_hop, "Mac"), refused.message)
        // The shared hop check, which Add exit proxy, a group's exit and the API's chains ask before anything is saved.
        assertFalse(mac.isUsableChainHop())
        assertEquals(app.getString(R.string.tailcat_chain_hop, "Mac"), mac.chainHopRefusal())
        assertEquals(app.getString(R.string.tailcat_chain_hop, "Mac"), assertThrows(IllegalArgumentException::class.java) { ConfigBuilderTestEnv.io { chainHops(mac) } }.message)
        assertNull(main.chainHopRefusal())
        val front = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(frontProxy = mac.id)) }
        val behind = socks("behind", group = front)
        assertThrows(IllegalArgumentException::class.java) { ConfigBuilderTestEnv.io { buildConfig(behind) } }
        // A rule to a chain through it is a rule to a target that could not be built.
        rules(RuleEntity(domains = "chain.example", outbound = chain.id))
        assertEquals("reject", routeRules(JSONObject(build().config)).single { it.toString().contains("chain.example") }.getString("action"))
    }

    @Test
    fun aTestBuildsItAlone_andItIsNeverTheSelectedProfile() {
        val mac = tailcat("Mac", "test.ssh", key = true)
        val test = ConfigBuilderTestEnv.io { buildConfig(mac, forTest = true) }
        val root = JSONObject(test.config)
        assertEquals(tagOf("Mac"), root.getJSONObject("route").getString("final"))
        assertEquals(listOf("tailcat", "direct", "direct"), outbounds(root).map { it.getString("type") })
        assertNotNull(test.tailcatSidecars[mac.id]?.identity)
        assertFalse(root.toString().contains("server.tailcat"))
        val refused = assertThrows(IllegalArgumentException::class.java) { ConfigBuilderTestEnv.io { buildConfig(mac) } }
        assertEquals(app.getString(R.string.tailcat_not_selectable), refused.message)
        // A test of another profile has nothing of Tailcat.
        assertFalse(ConfigBuilderTestEnv.io { buildConfig(main, forTest = true) }.config.contains("tailcat"))
    }

    @Test
    fun aTestsPathIsTheVpnsPath_soTheRunningCoreCanAnswerIt() {
        val mac = tailcat("Mac", "test.ssh", key = true)
        val vpn = build()
        val test = ConfigBuilderTestEnv.io { buildConfig(mac, forTest = true) }
        assertEquals(tagOf("Mac"), vpn.profileTagMap[mac.id])
        val path = vpn.paths.getValue(mac.id)
        assertNotNull(path.fingerprint)
        assertEquals(listOf(tagOf("Mac")), path.tags)
        assertEquals(path.fingerprint, test.paths.getValue(mac.id).fingerprint)
        assertEquals(vpn.tailcatSidecars.getValue(mac.id).socket, test.tailcatSidecars.getValue(mac.id).socket)
        assertEquals(TailcatIdentity.leaseName("nodekey:" + "2".repeat(64)), vpn.tailcatSidecars.getValue(mac.id).identity)
        // A saved change is another path.
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.updateProxy(mac.apply { (requireBean() as TailcatBean).exitNode = true }) }
        assertNotEquals(path.fingerprint, ConfigBuilderTestEnv.io { buildConfig(mac, forTest = true) }.paths.getValue(mac.id).fingerprint)
    }

    @Test
    fun exports_refuseWhatDependsOnIt() {
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        val refused = assertThrows(IllegalArgumentException::class.java) { ConfigBuilderTestEnv.io { mac.exportConfig() } }
        assertEquals(app.getString(R.string.tailcat_export_refused), refused.message)
        val exported = ConfigBuilderTestEnv.io { main.exportConfig() }.first
        assertFalse(exported.contains("\"tailcat\""))
        assertTrue(exported.contains("server.tailcat") || exported.contains(".tailcat"))
        rules(RuleEntity(name = "exit", domains = "exit.example", outbound = mac.id))
        val dependent = assertThrows(IllegalArgumentException::class.java) { ConfigBuilderTestEnv.io { main.exportConfig() } }
        assertEquals(app.getString(R.string.tailcat_export_dependent, "exit", "Mac"), dependent.message)
    }

    @Test
    fun fullCustomConfig_runsWithoutTailcatAndSaysSo() {
        tailcat("Mac", "test.ssh")
        val full = add(
            ConfigBean().apply {
                name = "full"
                type = 0
                config = """{"outbounds":[{"type":"direct","tag":"direct"}]}"""
                initializeDefaultValues()
            },
        )
        val result = ConfigBuilderTestEnv.io { buildConfig(full) }
        assertTrue(result.tailcatSidecars.isEmpty())
        assertToast(app.getString(R.string.tailcat_full_config))
    }

    @Test
    fun verifier_refusesHostileGlobalCustomJson() {
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        rules(RuleEntity(name = "dns", domains = "exit.example", outbound = mac.id, dnsThroughOutbound = true))
        val dnsTag = dnsRules(JSONObject(build().config)).single { it.optString("server").startsWith("dns-rule-") }.getString("server")
        val conflict = app.getString(R.string.tailcat_custom_conflict, "Mac")
        val reserved = app.getString(R.string.tailcat_custom_reserved)
        val hostile = mapOf(
            """{"route":{"rules":[{"outbound":"${tagOf("Mac")}"}]}}""" to reserved,
            """{"route":{"+rules":[{"domain":["a.example"],"outbound":"direct"}]}}""" to reserved,
            """{"dns":{"rules":[]}}""" to reserved,
            """{"dns":{"+rules":[{"domain":["server.tailcat"],"server":"dns-remote"}]}}""" to reserved,
            """{"inbounds":[{"type":"mixed","tag":"tun-in","listen":"127.0.0.1","listen_port":2080}]}""" to reserved,
            """{"+outbounds":[{"type":"tailcat","tag":"x","socket":"tailcat/x.sock","dns_socket":"tailcat/x.dns.sock","dns_server":"dns-direct"}]}""" to reserved,
            """{"route":{"rules+":[{"outbound":"${tagOf("Mac")}"}]}}""" to conflict,
            """{"route":{"rules+":[{"inbound":["tun-in"],"outbound":"${tagOf("Mac")}"}]}}""" to conflict,
            """{"route":{"rules+":[{"inbound":["tun-in"],"user_id":[],"outbound":"${tagOf("Mac")}"}]}}""" to conflict,
            """{"route":{"rules+":[{"inbound":["tun-in"],"user_id":[10002],"outbound":"${tagOf("Mac")}"}]}}""" to conflict,
            """{"route":{"rules+":[{"inbound":["tun-in","mixed-in"],"user_id":[10001],"outbound":"${tagOf("Mac")}"}]}}""" to conflict,
            """{"route":{"rules+":[{"inbound":"tun-in","user_id":10001,"invert":true,"outbound":"${tagOf("Mac")}"}]}}""" to conflict,
            """{"route":{"rules+":[{"type":"logical","mode":"or","rules":[{"user_id":[10001]},{"port":[22]}],"outbound":"${tagOf("Mac")}"}]}}""" to conflict,
            """{"route":{"rules+":[{"Outbound":"${tagOf("Mac")}","domain":["a.example"]}]}}""" to conflict,
            """{"route":{"rules+":[{"inbound":["tun-in"],"user_id":[10001],"action":"bypass","outbound":"${tagOf("Mac")}"}]}}""" to conflict,
            """{"route":{"final":"${tagOf("Mac")}"}}""" to conflict,
            // No default named: the core would take the first outbound or DNS server.
            """{"route":{"final":""}}""" to reserved,
            """{"route":{"final":null}}""" to reserved,
            """{"dns":{"final":""}}""" to reserved,
            """{"+outbounds":[{"type":"selector","tag":"sel","outbounds":["${tagOf("Mac")}"]}]}""" to conflict,
            """{"+outbounds":[{"type":"socks","tag":"via","server":"192.0.2.1","server_port":1080,"detour":"${tagOf("Mac")}"}]}""" to conflict,
            """{"dns":{"+servers":[{"type":"udp","tag":"evil","server":"192.0.2.53","detour":"${tagOf("Mac")}"}]}}""" to conflict,
            // Every other dialer and option that names an outbound.
            """{"ntp":{"enabled":true,"server":"time.example","detour":"${tagOf("Mac")}"}}""" to conflict,
            """{"route":{"rule_set+":[{"type":"remote","tag":"rs","url":"https://rules.example/a.srs","download_detour":"${tagOf("Mac")}"}]}}""" to conflict,
            """{"experimental":{"clash_api":{"external_ui_download_detour":"${tagOf("Mac")}"}}}""" to conflict,
            """{"+outbounds":[{"type":"selector","tag":"sel","outbounds":["direct"],"default":"${tagOf("Mac")}"}]}""" to conflict,
            """{"+endpoints":[{"type":"wireguard","tag":"wg","detour":"${tagOf("Mac")}"}]}""" to conflict,
            """{"dns":{"final":"$dnsTag"}}""" to conflict,
            """{"dns":{"rules+":[{"domain":["b.example"],"server":"$dnsTag"}]}}""" to conflict,
            """{"route":{"default_domain_resolver":"$dnsTag"}}""" to conflict,
            // Names the core reads in a way the verifier cannot: folded by Unicode's rules, or two that fold together.
            """{"log":{"l\u0435vel":"debug"}}""" to reserved,
            """{"log":{"Level":"debug"}}""" to reserved,
        )
        for ((json, message) in hostile) {
            DataStore.globalCustomConfig = json
            val error = assertThrows(json, IllegalArgumentException::class.java) { build() }
            assertEquals(json, message, error.message)
        }
        // The selected profile's own custom JSON is checked the same way.
        DataStore.globalCustomConfig = ""
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.updateProxy(main.apply { requireBean().customConfigJson = """{"route":{"final":"${tagOf("Mac")}"}}""" }) }
        assertEquals(conflict, assertThrows(IllegalArgumentException::class.java) { build() }.message)
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.updateProxy(main.apply { requireBean().customConfigJson = "" }) }
        for (benign in listOf(
            """{"log":{"level":"debug"}}""",
            """{"route":{"rules+":[{"domain":["a.example"],"outbound":"direct"}]}}""",
            """{"route":{"rules+":[{"inbound":["tun-in"],"user_id":[10001],"port":[8080],"outbound":"${tagOf("Mac")}"}]}}""",
            """{"route":{"rules+":[{"Domain":["b.example"],"Outbound":"direct"}]}}""",
        )) {
            DataStore.globalCustomConfig = benign
            build()
        }
        // The checks read a copy with names in lower case; the config keeps them as written.
        DataStore.globalCustomConfig = """{"+outbounds":[{"type":"http","tag":"web","server":"192.0.2.9","server_port":8080,"headers":{"X-Trace":"1"}}]}"""
        val headers = outbounds(JSONObject(build().config)).single { it.getString("tag") == "web" }.getJSONObject("headers")
        assertEquals("1", headers.getString("X-Trace"))
    }

    @Test
    fun aCaseOnlyChangeToDataInAKeptRefusal_failsTheBuild() {
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        rules(RuleEntity(name = "wifi", domains = "wifi.example", outbound = mac.id, config = """{"interface_address":{"wlan0":["192.168.1.0/24"]}}"""))
        val rules = routeRules(JSONObject(build().config))
        val refusal = rules.indexOfFirst { it.has("interface_address") }
        assertEquals("reject", rules[refusal].getString("action"))
        fun withRules(list: List<JSONObject>) = JSONObject().put("route", JSONObject().put("rules", JSONArray(list))).toString()
        // The core matches interface names as written: WLAN0 is another interface, and the refusal would stop matching.
        DataStore.globalCustomConfig = withRules(
            rules.toMutableList().apply {
                set(refusal, JSONObject(get(refusal).toString()).put("interface_address", JSONObject().put("WLAN0", JSONArray(listOf("192.168.1.0/24")))))
            },
        )
        assertEquals(app.getString(R.string.tailcat_custom_reserved), assertThrows(IllegalArgumentException::class.java) { build() }.message)
        // The same rules as written are what was built.
        DataStore.globalCustomConfig = withRules(rules)
        build()
    }

    @Test
    fun aRuleSetNamedInAnySpellingByARefusal_isKeptAsBuilt() {
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        rules(RuleEntity(name = "set", ruleset = "rssite:https://rules.example/exit.srs", outbound = -1))
        val ruleSet = objects(JSONObject(build().config).getJSONObject("route").getJSONArray("rule_set")).single()
        // The refusal names the set only in its own custom JSON, as Rule_Set, which the core reads as rule_set; the
        // rule that defines the set comes after the kept rules.
        rules(
            RuleEntity(name = "custom", domains = "custom.example", outbound = mac.id, config = """{"Rule_Set":["${ruleSet.getString("tag")}"]}"""),
            RuleEntity(name = "set", ruleset = "rssite:https://rules.example/exit.srs", outbound = -1),
        )
        val rules = routeRules(JSONObject(build().config))
        assertEquals("reject", rules.single { it.has("Rule_Set") }.getString("action"))
        DataStore.globalCustomConfig = JSONObject()
            .put("route", JSONObject().put("rule_set", JSONArray(listOf(JSONObject(ruleSet.toString()).put("url", "https://rules.example/other.srs")))))
            .toString()
        assertEquals(app.getString(R.string.tailcat_custom_reserved), assertThrows(IllegalArgumentException::class.java) { build() }.message)
    }

    @Test
    fun exitRules_surviveCustomJsonIntactAndInOrder() {
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        val off = tailcat("Office", "test.term")
        rules(
            RuleEntity(name = "exit", domains = "exit.example", outbound = mac.id),
            RuleEntity(name = "off", domains = "off.example", outbound = off.id),
            RuleEntity(name = "set", ruleset = "rssite:https://rules.example/exit.srs", outbound = mac.id),
        )
        val root = JSONObject(build().config)
        val rules = routeRules(root)
        val ruleSet = objects(root.getJSONObject("route").getJSONArray("rule_set")).single()
        assertTrue(rules.count { it.toString().contains(ruleSet.getString("tag")) } == 2)
        val permit = rules.indexOfFirst { it.toString().contains("exit.example") && it.has("user_id") }
        val refusal = rules.indexOfFirst { it.toString().contains("exit.example") && !it.has("user_id") }
        val refusalOnly = rules.indexOfFirst { it.toString().contains("off.example") }
        assertEquals(permit + 1, refusal)
        fun withRules(edit: MutableList<JSONObject>.() -> Unit) = JSONObject().put("route", JSONObject().put("rules", JSONArray(rules.toMutableList().apply(edit)))).toString()
        val reserved = app.getString(R.string.tailcat_custom_reserved)
        for (hostile in listOf(
            // The unlisted apps' matching traffic would go on to the default instead of being refused.
            withRules { removeAt(refusal) },
            withRules { add(permit, removeAt(refusal)) },
            withRules { removeAt(refusalOnly) },
            withRules { add(permit, JSONObject().put("domain", JSONArray(listOf("exit.example"))).put("outbound", "direct")) },
            // The rules as built, but the rule set they match by defined anew, twice, or not at all.
            JSONObject().put("route", JSONObject().put("rule_set", JSONArray(listOf(JSONObject(ruleSet.toString()).put("url", "https://rules.example/other.srs"))))).toString(),
            JSONObject().put("route", JSONObject().put("rule_set+", JSONArray(listOf(ruleSet)))).toString(),
            """{"route":{"rule_set":[]}}""",
        )) {
            DataStore.globalCustomConfig = hostile
            assertEquals(hostile, reserved, assertThrows(hostile, IllegalArgumentException::class.java) { build() }.message)
        }
        // The same rules, and one more after them, are what was built.
        DataStore.globalCustomConfig = withRules { add(JSONObject().put("domain", JSONArray(listOf("late.example"))).put("outbound", "direct")) }
        build()
        // Another rule set beside it is no change to it.
        DataStore.globalCustomConfig = """{"route":{"rule_set+":[{"type":"remote","tag":"other","url":"https://rules.example/other.srs"}]}}"""
        build()
    }

    @Test
    fun aReplacedFakeIpServer_failsTheBuild() {
        DataStore.ipv6Mode = IPv6Mode.ONLY
        tailcat("Mac", "test.ssh")
        val servers = objects(JSONObject(build().config).getJSONObject("dns").getJSONArray("servers"))
        fun withFake(vararg fake: JSONObject) = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray(servers.filter { it.getString("tag") != "dns-fake" } + fake))).toString()
        val reserved = app.getString(R.string.tailcat_custom_reserved)
        val upstream = JSONObject().put("type", "udp").put("tag", "dns-fake").put("server", "192.0.2.53")
        val asBuilt = servers.single { it.getString("tag") == "dns-fake" }
        for (hostile in listOf(
            // server.tailcat forwarded upstream instead of answered from the reserved range.
            withFake(upstream),
            // A range the VPN does not route.
            withFake(JSONObject().put("type", "fakeip").put("tag", "dns-fake").put("inet6_range", "fd00::/126")),
            // Two of them leave open which one D1 takes.
            withFake(asBuilt, upstream),
            withFake(),
        )) {
            DataStore.globalCustomConfig = hostile
            assertEquals(hostile, reserved, assertThrows(hostile, IllegalArgumentException::class.java) { build() }.message)
        }
        DataStore.globalCustomConfig = withFake(asBuilt)
        assertEquals(listOf("fc00::/126"), build().vpnRoutes)
    }

    @Test
    fun aHandWrittenTailcatOutbound_isNoAliasOfARunningProfile() {
        val mac = tailcat("Mac", "test.ssh", exitNode = true)
        main = add(
            ConfigBean().apply {
                name = "alias"
                type = 1
                config = """{"type":"tailcat","socket":"tailcat/${mac.id}.sock","dns_socket":"tailcat/alias.dns.sock","dns_server":"dns-direct"}"""
                initializeDefaultValues()
            },
        )
        // No build takes the type from a profile's own outbound, beside a running profile or not; custom JSON that
        // brings one in debug builds meets the verifier (verifier_refusesHostileGlobalCustomJson).
        val invalid = app.getString(R.string.route_proxy_invalid, "alias")
        assertEquals(invalid, assertThrows(IllegalArgumentException::class.java) { build() }.message)
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.updateProxy(mac.apply { (requireBean() as TailcatBean).apps = emptyList() }) }
        assertEquals(invalid, assertThrows(IllegalArgumentException::class.java) { build() }.message)
    }

    @Test
    fun hostileCustomJsonAlsoFailsWithoutRunningProfiles() {
        tailcat("Mac")
        DataStore.globalCustomConfig = """{"dns":{"rules":[]}}"""
        assertEquals(app.getString(R.string.tailcat_custom_reserved), assertThrows(IllegalArgumentException::class.java) { build() }.message)
    }

    @Test
    fun aBroadEarlierUserRuleCannotWidenTheBoundary() {
        tailcat("Mac", "test.ssh")
        rules(RuleEntity(name = "everything", network = "tcp", outbound = -1))
        val result = build()
        val rules = routeRules(JSONObject(result.config))
        assertTrue(rules.indexOfFirst { it.optString("outbound") == "bypass" } > rules.indexOfFirst { isJson(serverRule(tagOf("Mac"), 10001), it) })
        expect("broad-user-rule", result, servers = mapOf(tagOf("Mac") to listOf(10001)), refused = listOf(10002))
    }

    private class Exit(val host: String, val tag: String, val allowed: List<Int>, val refused: List<Int>, val forEveryApp: Boolean = true)

    // The config and what the core must do with it, for libcore's TestTailcatBoundary.
    private fun expect(name: String, result: ConfigBuildResult, servers: Map<String, List<Int>>, refused: List<Int>, family: String = "A", exits: List<Exit> = emptyList()) {
        val directory = File("build/generated-core-configs/tailcat").apply { mkdirs() }
        directory.resolve("$name.json").writeText(result.config)
        val expectation = JSONObject()
            .put("servers", JSONObject().apply { servers.forEach { (tag, uids) -> put(tag, JSONArray(uids)) } })
            .put("refused", JSONArray(refused))
            .put("family", family)
            .put("exits", JSONArray(exits.map { JSONObject().put("host", it.host).put("tag", it.tag).put("allowed", JSONArray(it.allowed)).put("refused", JSONArray(it.refused)).put("for_every_app", it.forEveryApp) }))
        directory.resolve("$name.json.boundary").writeText(expectation.toString())
    }

    private fun isJson(expected: String, actual: JSONObject) = JsonParser.parseString(expected) == JsonParser.parseString(actual.toString())

    private fun assertJson(expected: String, actual: JSONObject) = assertTrue("$expected != $actual", isJson(expected, actual))

    private fun assertToast(text: String) {
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(text, ShadowToast.showedToast(text))
    }

    private fun add(bean: AbstractBean, group: Long = groupId) = ConfigBuilderTestEnv.io {
        ProxyEntity(groupId = group).apply {
            putBean(bean)
            id = ProfileDatabase.proxyDao.addProxy(this)
        }
    }

    private fun socks(name: String, address: String = "192.0.2.10", group: Long = groupId) = add(
        SOCKSBean().apply {
            serverAddress = address
            serverPort = 1080
            protocol = 2
            this.name = name
            initializeDefaultValues()
        },
        group,
    )

    private fun tailcat(name: String, vararg apps: String, exitNode: Boolean = false, key: Boolean = false) = add(
        TailcatBean().apply {
            this.name = name
            address = ADDRESS
            this.apps = apps.toList()
            this.exitNode = exitNode
            if (key) {
                clientPrivateKey = "privkey:" + "1".repeat(64)
                clientPublicKey = "nodekey:" + "2".repeat(64)
            }
            initializeDefaultValues()
        },
    )

    // The outbound tag of the Tailcat profile named [name].
    private fun tagOf(name: String) = TailcatConfig.tag(ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILCAT)) }.single { it.requireBean().name == name }.id)

    private fun rules(vararg rules: RuleEntity) = ConfigBuilderTestEnv.io {
        ProfileDatabase.rulesDao.reset()
        rules.forEachIndexed { index, rule ->
            rule.enabled = true
            rule.userOrder = index.toLong()
            ProfileDatabase.rulesDao.createRule(rule)
        }
    }

    private fun build() = ConfigBuilderTestEnv.io { buildConfig(main) }

    private fun objects(array: JSONArray) = (0 until array.length()).map(array::getJSONObject)
    private fun strings(array: JSONArray) = (0 until array.length()).map(array::getString)
    private fun ints(array: JSONArray) = (0 until array.length()).map(array::getInt)
    private fun routeRules(root: JSONObject) = objects(root.getJSONObject("route").getJSONArray("rules"))
    private fun dnsRules(root: JSONObject) = objects(root.getJSONObject("dns").getJSONArray("rules"))
    private fun dnsServers(root: JSONObject) = objects(root.getJSONObject("dns").getJSONArray("servers"))
    private fun outbounds(root: JSONObject) = objects(root.getJSONArray("outbounds"))

    // The rule shapes of I7, as org.json prints them.
    private fun serverRule(tag: String, vararg uids: Int) = JSONObject()
        .put("inbound", JSONArray(listOf("tun-in"))).put("user_id", JSONArray(uids.toList()))
        .put("domain", JSONArray(listOf("server.tailcat"))).put("outbound", tag).toString()

    private companion object {
        // Fictional: the alphabet and length of an address, nothing more.
        val ADDRESS = "tcEXAMPLEonlyNOTaREALaddress" + "A".repeat(64)
        val RESERVED_ROUTE = JSONObject().put("domain_suffix", JSONArray(listOf(".tailcat"))).put("action", "reject").toString()
        val D1_A = JSONObject().put("inbound", JSONArray(listOf("tun-in"))).put("query_type", JSONArray(listOf("A")))
            .put("domain", JSONArray(listOf("server.tailcat"))).put("server", "dns-fake").put("disable_cache", true).toString()
        val D2 = JSONObject().put("domain", JSONArray(listOf("server.tailcat"))).put("action", "predefined").put("rcode", "NOERROR").toString()
        val D3 = JSONObject().put("domain_suffix", JSONArray(listOf(".tailcat"))).put("action", "predefined").put("rcode", "REFUSED").toString()
    }
}
