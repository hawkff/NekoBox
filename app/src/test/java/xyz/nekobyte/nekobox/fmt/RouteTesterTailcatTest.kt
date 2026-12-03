package xyz.nekobyte.nekobox.fmt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean

/**
 * The Route tester against Tailcat's boundary, one test per case of ConfigBuilderTailcatTest with the same profiles,
 * apps and UIDs: for each, the tester gives the outcome libcore's TestTailcatBoundary checks in the generated config.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RouteTesterTailcatTest {
    // test.shared runs under test.ssh's UID; test.missing is not installed.
    private val packages = mapOf("test.ssh" to 10001, "test.other" to 10002, "test.term" to 10003, "test.shared" to 10001)

    // Stands in for the core: sites by name, and the FakeIP ranges the tester asks about.
    private val core = { json: String, host: String ->
        when {
            "198.18.0.0/30" in json -> host in setOf("198.18.0.0", "198.18.0.1", "198.18.0.2", "198.18.0.3")
            "198.18.0.0/15" in json -> host.startsWith("198.18.") || host.startsWith("198.19.") || ("fc00::/18" in json && host.startsWith("fc00:"))
            "fc00::/126" in json -> host in setOf("fc00::", "fc00::1", "fc00::2", "fc00::3")
            "ip_is_private" in json -> host.startsWith("fc00:") || host.startsWith("192.168.")
            else -> json.contains("\"$host\"")
        }
    }
    private val mac = 1L
    private val office = 2L

    private fun bean(vararg apps: String, exitNode: Boolean = false, key: Boolean = false) = TailcatBean().apply {
        this.apps = apps.toList()
        this.exitNode = exitNode
        if (key) {
            clientPrivateKey = "privkey:" + "1".repeat(64)
            clientPublicKey = "nodekey:" + "2".repeat(64)
        }
    }

    @Before
    fun setUp() {
        // The rule DNS check words its refusal with the app's strings.
        ConfigBuilderTestEnv.reset()
    }

    private fun tester(
        vararg profiles: Pair<Long, TailcatBean>,
        vpn: Boolean = true,
        globalMode: Boolean = false,
        bypassLan: Boolean = false,
        perAppPackages: Set<String>? = null,
        fullConfig: Boolean = false,
        fakeDns: Boolean = false,
        ipv6Only: Boolean = false,
        ipv6: Boolean = true,
        remoteDns: String = "https://resolver.example/dns-query",
    ) = RouteTester(
        RouteSettings(
            vpn = vpn,
            globalMode = globalMode,
            bypassLan = bypassLan,
            perAppPackages = perAppPackages,
            tailcat = RouteTester.tailcatTargets(profiles.toList(), packages),
            packageUids = packages,
            fullConfig = fullConfig,
            fakeDns = fakeDns,
            ipv6Only = ipv6Only,
            ipv6 = ipv6,
            remoteDns = remoteDns,
        ),
        core,
    )

    private fun RouteTester.server(app: String?, rules: List<RuleEntity> = emptyList()) = test(rules, RouteProbe(TailcatBean.SERVER_NAME, 22, app)).decision

    private fun allowed(id: Long) = RouteDecision.TailcatName(TailcatOutcome.Allowed(id))
    private fun notListed(vararg ids: Long) = RouteDecision.TailcatName(TailcatOutcome.NotListed(ids.toList()))

    // ConfigBuilderTailcatTest.oneProfile_answersAndPermitsOnlyItsApps, also ipv6Only_answersAaaaAndRoutesTheRange.
    @Test
    fun oneProfile_answersOnlyItsApps() {
        val tester = tester(mac to bean("test.ssh"))
        assertEquals(allowed(mac), tester.server("test.ssh"))
        assertEquals(allowed(mac), tester.server("test.shared"))
        assertEquals(notListed(mac), tester.server("test.other"))
        assertEquals(notListed(mac), tester.server("test.term"))
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.OnlyItsApps(listOf(mac))), tester.server(null))
        // Every other name under the suffix is refused, also for its apps.
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.Reserved), tester.test(emptyList(), RouteProbe("x.tailcat", 22, "test.ssh")).decision)
        // An app alone: server.tailcat's answer for it comes with the rest.
        assertEquals(TailcatOutcome.Allowed(mac), tester.test(emptyList(), RouteProbe(packageName = "test.ssh")).server)
        assertEquals(TailcatOutcome.NotListed(listOf(mac)), tester.test(emptyList(), RouteProbe(packageName = "test.other")).server)
        // An app the per-app settings keep out of the VPN never reaches it.
        val outside = RouteTester(
            RouteSettings(perAppPackages = setOf("test.ssh"), tailcat = RouteTester.tailcatTargets(listOf(mac to bean("test.ssh")), packages), packageUids = packages),
            core,
        ).test(emptyList(), RouteProbe(packageName = "test.ssh"))
        assertEquals(RouteDecision.AppOutsideVpn, outside.decision)
        assertNull(outside.server)
    }

    // ConfigBuilderTailcatTest.twoProfiles_fakeIpOn_shareTheUsersFakeIpServer.
    @Test
    fun twoProfiles_eachAnswersItsOwnApps() {
        val tester = tester(mac to bean("test.ssh"), office to bean("test.term", "test.missing"))
        assertEquals(allowed(mac), tester.server("test.ssh"))
        assertEquals(allowed(office), tester.server("test.term"))
        assertEquals(notListed(mac, office), tester.server("test.other"))
    }

    // ConfigBuilderTailcatTest.globalMode_keepsTheBoundaryAheadOfTheCatchAll.
    @Test
    fun globalMode_keepsTheBoundaryAhead() {
        val tester = tester(mac to bean("test.ssh"), globalMode = true)
        assertEquals(allowed(mac), tester.server("test.ssh"))
        assertEquals(notListed(mac), tester.server("test.other"))
        assertEquals(RouteDecision.GlobalMode, tester.test(emptyList(), RouteProbe("example.com")).decision)
    }

    // ConfigBuilderTailcatTest.proxyOnlyMode_runsNothingAndRefusesTheNames.
    @Test
    fun proxyOnlyMode_refusesTheNamesAndTheRules() {
        val tester = tester(mac to bean("test.ssh", exitNode = true), vpn = false)
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.NeedsVpn), tester.server(null))
        val rule = RuleEntity(enabled = true, domains = "exit.example", outbound = mac)
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.NeedsVpn), tester.test(listOf(rule), RouteProbe("exit.example")).decision)
    }

    // ConfigBuilderTailcatTest.beforeAndroid10_vpnRunsNothingAndRefusesTheNames.
    @Test
    @Config(sdk = [28])
    fun beforeAndroid10_refusesTheNamesAndTheRules() {
        val tester = tester(mac to bean("test.ssh", exitNode = true))
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.Reserved), tester.server("test.ssh"))
        val rule = RuleEntity(enabled = true, domains = "exit.example", outbound = mac)
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.NotRunning(mac)), tester.test(listOf(rule), RouteProbe("exit.example", packageName = "test.ssh")).decision)
    }

    // ConfigBuilderTailcatTest.profileWithoutApps_stillReservesTheNames.
    @Test
    fun profileWithoutApps_stillReservesTheNames() {
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.Reserved), tester(mac to bean()).server("test.ssh"))
        // Without a Tailcat profile the names are no one's: the rules decide.
        assertEquals(RouteDecision.Proxy, tester().server("test.ssh"))
    }

    // ConfigBuilderTailcatTest.exitRules_sendOnlyListedAppsAndRefuseTheRest ("exit-rules" in libcore).
    @Test
    fun exitRules_sendOnlyListedAppsAndRefuseTheRest() {
        val tester = tester(mac to bean("test.ssh", "test.term", exitNode = true))
        val rules = listOf(
            RuleEntity(name = "all", enabled = true, domains = "exit.example", outbound = mac),
            RuleEntity(name = "some", enabled = true, packages = setOf("test.ssh", "test.other"), domains = "some.example", outbound = mac),
            RuleEntity(name = "none", enabled = true, packages = setOf("test.other"), domains = "none.example", outbound = mac),
        )
        fun at(host: String, app: String?) = tester.test(rules, RouteProbe(host, 443, app)).decision
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.Allowed(mac)), at("exit.example", "test.ssh"))
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.Allowed(mac)), at("exit.example", "test.term"))
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.NotListed(listOf(mac))), at("exit.example", "test.other"))
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.OnlyItsApps(listOf(mac))), at("exit.example", null))
        assertEquals(RouteDecision.Rule(1, TailcatOutcome.Allowed(mac)), at("some.example", "test.ssh"))
        assertEquals(RouteDecision.Rule(1, TailcatOutcome.NotListed(listOf(mac))), at("some.example", "test.other"))
        // A rule that names apps is about those apps alone: others go on to the next rules.
        assertEquals(RouteDecision.Proxy, at("some.example", "test.term"))
        assertEquals(RouteDecision.Rule(2, TailcatOutcome.NotListed(listOf(mac))), at("none.example", "test.other"))
        assertEquals(RouteDecision.Proxy, at("none.example", "test.ssh"))
    }

    // ConfigBuilderTailcatTest.exitRules_refusedWholeWithoutExitNodeOrWithCustomJson: without an exit node the rule is a
    // reject; with custom JSON it is a reject of whatever the merged conditions catch, which the phone can't evaluate.
    @Test
    fun exitRules_refusedWholeWithoutExitNode_cantTellWithCustomJson() {
        val tester = tester(mac to bean("test.ssh"), office to bean("test.term", exitNode = true))
        val off = RuleEntity(enabled = true, domains = "off.example", outbound = mac)
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.ExitOff(mac)), tester.test(listOf(off), RouteProbe("off.example", 443, "test.ssh")).decision)
        val custom = RuleEntity(enabled = true, domains = "custom.example", outbound = office, config = """{"port":[443]}""")
        for (port in listOf(443, 80)) {
            val answer = tester.test(listOf(custom), RouteProbe("custom.example", port, "test.term"))
            assertEquals(RouteVerdict.Unknown(RouteUnknown.CustomJson), answer.verdicts[0])
            // No decision is drawn from it: the walk goes on, and the screen counts it as a rule that might catch it.
            assertEquals(RouteDecision.Proxy, answer.decision)
        }
    }

    // ConfigBuilderTailcatTest.perRuleDns_throughTheProfileOnlyForItsApps and aRuleWhoseDnsCannotBeRouted_isOnlyARefusal.
    @Test
    fun perRuleDns_routableOrRefused() {
        val tester = tester(mac to bean("test.ssh", exitNode = true))
        val dns = RuleEntity(enabled = true, domains = "exit.example", outbound = mac, dnsThroughOutbound = true)
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.Allowed(mac)), tester.test(listOf(dns), RouteProbe("exit.example", 443, "test.ssh")).decision)
        val port = dns.copy(port = "443")
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.Unavailable), tester.test(listOf(port), RouteProbe("exit.example", 443, "test.ssh")).decision)
        // Without a DNS server of its own the rule takes the first remote one, which can't be sent through a profile
        // when it is the system's.
        val local = tester(mac to bean("test.ssh", exitNode = true), remoteDns = "local")
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.Unavailable), local.test(listOf(dns), RouteProbe("exit.example", 443, "test.ssh")).decision)
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.Allowed(mac)), local.test(listOf(dns.copy(dnsServer = "https://dns.example/dns-query")), RouteProbe("exit.example", 443, "test.ssh")).decision)
    }

    // The builder matches a rule's apps by UID: test.shared runs under test.ssh's UID, so a rule for test.ssh takes it.
    @Test
    fun anAppOnlyExitRuleTakesEveryPackageOfItsUid() {
        val tester = tester(mac to bean("test.ssh", exitNode = true))
        val rule = RuleEntity(enabled = true, packages = setOf("test.ssh"), outbound = mac)
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.Allowed(mac)), tester.test(listOf(rule), RouteProbe(packageName = "test.shared")).decision)
        assertEquals(RouteDecision.Proxy, tester.test(listOf(rule), RouteProbe(packageName = "test.term")).decision)
        // An app rule to another target too.
        val bypass = RuleEntity(enabled = true, packages = setOf("test.ssh"), outbound = -1)
        assertEquals(RouteDecision.Rule(0), tester.test(listOf(bypass), RouteProbe(packageName = "test.shared")).decision)
    }

    // ConfigBuilderTailcatTest.fullCustomConfig_runsWithoutTailcatAndSaysSo: no boundary is generated.
    @Test
    fun aFullCustomConfigHasNoBoundaryToTell() {
        val tester = tester(mac to bean("test.ssh", exitNode = true), fullConfig = true)
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.FullConfig), tester.server("test.ssh"))
        val rule = RuleEntity(enabled = true, domains = "exit.example", outbound = mac)
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.FullConfig), tester.test(listOf(rule), RouteProbe("exit.example", 443, "test.ssh")).decision)
        assertEquals(TailcatOutcome.FullConfig, tester.test(emptyList(), RouteProbe(packageName = "test.ssh")).server)
        assertFalse(TailcatOutcome.FullConfig.decided)
    }

    // Exceptions before shortcuts: the FakeIP range the VPN routes beside Bypass LAN, and a full custom config, which
    // has no DNS rule of its own for server.tailcat.
    @Test
    fun boundaryExceptionsComeBeforeTheShortcuts() {
        val v6 = tester(mac to bean("test.ssh"), ipv6Only = true, bypassLan = true)
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.FakeAddress), v6.test(emptyList(), RouteProbe("fc00::1", 22)).decision)
        assertEquals(RouteDecision.LocalOutsideVpn, v6.test(emptyList(), RouteProbe("fc00::9", 22)).decision)
        // Outside IPv6-only mode the VPN does not route that range: Bypass LAN leaves it out, FakeIP on or not.
        val prefer = tester(mac to bean("test.ssh"), fakeDns = true, bypassLan = true)
        assertEquals(RouteDecision.LocalOutsideVpn, prefer.test(emptyList(), RouteProbe("fc00::1", 22)).decision)
        // Without Bypass LAN it is in the VPN, and FakeIP's.
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.FakeAddress), tester(mac to bean("test.ssh"), fakeDns = true).test(emptyList(), RouteProbe("fc00::1", 22)).decision)
        // With IPv6 off the VPN has no IPv6 route, and FakeIP gives out no IPv6 address.
        val noV6 = tester(mac to bean("test.ssh"), fakeDns = true, ipv6 = false)
        assertEquals(RouteDecision.Proxy, noV6.test(emptyList(), RouteProbe("fc00::1", 22)).decision)
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.FakeAddress), noV6.test(emptyList(), RouteProbe("198.18.5.5", 22)).decision)
        val full = tester(mac to bean("test.ssh"), fullConfig = true)
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.FullConfig), full.test(emptyList(), RouteProbe(TailcatBean.SERVER_NAME, 53)).decision)
        assertEquals(RouteDecision.Dns, tester(mac to bean("test.ssh")).test(emptyList(), RouteProbe(TailcatBean.SERVER_NAME, 53)).decision)
    }

    // Custom JSON can replace the apps too ({"user_id":[]} drops them): checked before the proxy-mode app shortcut.
    @Test
    fun customJsonIsCheckedBeforeAnyShortcut() {
        val rule = RuleEntity(enabled = true, packages = setOf("test.ssh"), domains = "exit.example", outbound = -1, config = """{"user_id":[]}""")
        val answer = tester(mac to bean("test.ssh"), vpn = false).test(listOf(rule), RouteProbe("exit.example", 443))
        assertEquals(RouteVerdict.Unknown(RouteUnknown.CustomJson), answer.verdicts[0])
    }

    // Android keeps an app out of the VPN by UID: test.shared is test.ssh to it.
    @Test
    fun thePerAppVpnListGoesByUid() {
        val tester = tester(mac to bean("test.ssh"), perAppPackages = setOf("test.ssh"))
        val answer = tester.test(emptyList(), RouteProbe(TailcatBean.SERVER_NAME, 22, "test.shared"))
        assertEquals(RouteDecision.AppOutsideVpn, answer.decision)
        // Another UID is in the VPN and meets the boundary.
        assertEquals(notListed(mac), tester.test(emptyList(), RouteProbe(TailcatBean.SERVER_NAME, 22, "test.term")).decision)
    }

    // libcore's boundary walk restores the reserved address to server.tailcat before any rule; which name an address
    // stands for, only the running core knows.
    @Test
    fun aFakeIpAddressCannotBeToldApart() {
        val off = tester(mac to bean("test.ssh"))
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.FakeAddress), off.test(emptyList(), RouteProbe("198.18.0.1", 22, "test.ssh")).decision)
        // With FakeIP off only Tailcat's four addresses are fake; the rest of the range is an address like any other.
        assertEquals(RouteDecision.Proxy, off.test(emptyList(), RouteProbe("198.18.5.5", 22)).decision)
        val on = tester(mac to bean("test.ssh"), fakeDns = true)
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.FakeAddress), on.test(emptyList(), RouteProbe("198.18.5.5", 22)).decision)
        // FakeIP off gives Tailcat one family: IPv4, or IPv6 in IPv6-only mode.
        assertEquals(RouteDecision.Proxy, off.test(emptyList(), RouteProbe("fc00::1", 22)).decision)
        val v6 = tester(mac to bean("test.ssh"), ipv6Only = true)
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.FakeAddress), v6.test(emptyList(), RouteProbe("fc00::1", 22)).decision)
        assertEquals(RouteDecision.Proxy, v6.test(emptyList(), RouteProbe("198.18.0.1", 22)).decision)
        // Without a running profile and with FakeIP off there is no fake address.
        assertEquals(RouteDecision.Proxy, tester(mac to bean()).test(emptyList(), RouteProbe("198.18.0.1", 22)).decision)
    }

    // ConfigBuilderTailcatTest.appInTwoLists_isDroppedFromBoth ("app-in-two-lists" in libcore).
    @Test
    fun appInTwoLists_isDroppedFromBoth() {
        val tester = tester(mac to bean("test.ssh"), office to bean("test.shared", "test.term"))
        assertEquals(notListed(office), tester.server("test.ssh"))
        assertEquals(notListed(office), tester.server("test.shared"))
        assertEquals(allowed(office), tester.server("test.term"))
        // Mac has no app left: a rule to it refuses everything it catches.
        val rule = RuleEntity(enabled = true, domains = "exit.example", outbound = mac)
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.NotRunning(mac)), tester.test(listOf(rule), RouteProbe("exit.example", 443, "test.ssh")).decision)
    }

    // ConfigBuilderTailcatTest.oneKeyInTwoProfiles_runsOnce: the copy keeps its rule, but only the first runs the key.
    @Test
    fun oneKeyInTwoProfiles_bothAllowedTheCopySaysWhoRunsTheKey() {
        val tester = tester(mac to bean("test.ssh", key = true), office to bean("test.term", key = true))
        assertEquals(allowed(mac), tester.server("test.ssh"))
        assertEquals(RouteDecision.TailcatName(TailcatOutcome.Allowed(office, sharedKeyWith = mac)), tester.server("test.term"))
    }

    // ConfigBuilderTailcatTest.aBroadEarlierUserRuleCannotWidenTheBoundary ("broad-user-rule" in libcore).
    @Test
    fun aBroadUserRuleCannotWidenTheBoundary() {
        val tester = tester(mac to bean("test.ssh"))
        val everything = listOf(RuleEntity(enabled = true, network = "tcp", outbound = -1))
        assertEquals(allowed(mac), tester.server("test.ssh", everything))
        assertEquals(notListed(mac), tester.server("test.other", everything))
        assertNull(tester.test(everything, RouteProbe(TailcatBean.SERVER_NAME, 22, "test.other")).verdicts[0])
    }
}
