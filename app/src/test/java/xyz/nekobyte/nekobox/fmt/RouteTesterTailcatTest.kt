package xyz.nekobyte.nekobox.fmt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    private val core = { json: String, host: String -> json.contains("\"$host\"") }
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

    private fun tester(vararg profiles: Pair<Long, TailcatBean>, vpn: Boolean = true, globalMode: Boolean = false) = RouteTester(
        RouteSettings(vpn = vpn, globalMode = globalMode, tailcat = RouteTester.tailcatTargets(profiles.toList(), packages), packageUids = packages),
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

    // ConfigBuilderTailcatTest.exitRules_refusedWholeWithoutExitNodeOrWithCustomJson.
    @Test
    fun exitRules_refusedWholeWithoutExitNode_unknownWithCustomJson() {
        val tester = tester(mac to bean("test.ssh"), office to bean("test.term", exitNode = true))
        val off = RuleEntity(enabled = true, domains = "off.example", outbound = mac)
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.ExitOff(mac)), tester.test(listOf(off), RouteProbe("off.example", 443, "test.ssh")).decision)
        // Custom JSON can change what the rule catches; whatever it catches is refused.
        val custom = RuleEntity(enabled = true, domains = "custom.example", outbound = office, config = """{"port":[443]}""")
        val answer = tester.test(listOf(custom), RouteProbe("custom.example", 443, "test.term"))
        assertEquals(RouteVerdict.Unknown(RouteUnknown.CustomJson), answer.verdicts[0])
        assertEquals(RouteDecision.Proxy, answer.decision)
    }

    // ConfigBuilderTailcatTest.perRuleDns_throughTheProfileOnlyForItsApps and aRuleWhoseDnsCannotBeRouted_isOnlyARefusal.
    @Test
    fun perRuleDns_routableOrRefused() {
        val tester = tester(mac to bean("test.ssh", exitNode = true))
        val dns = RuleEntity(enabled = true, domains = "exit.example", outbound = mac, dnsThroughOutbound = true)
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.Allowed(mac)), tester.test(listOf(dns), RouteProbe("exit.example", 443, "test.ssh")).decision)
        val port = dns.copy(port = "443")
        assertEquals(RouteDecision.Rule(0, TailcatOutcome.Unavailable), tester.test(listOf(port), RouteProbe("exit.example", 443, "test.ssh")).decision)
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

    // ConfigBuilderTailcatTest.oneKeyInTwoProfiles_runsOnce: the copy keeps its rule; its connections fail at the socket.
    @Test
    fun oneKeyInTwoProfiles_bothKeepTheirApps() {
        val tester = tester(mac to bean("test.ssh", key = true), office to bean("test.term", key = true))
        assertEquals(allowed(mac), tester.server("test.ssh"))
        assertEquals(allowed(office), tester.server("test.term"))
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
