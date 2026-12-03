package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardIdentities

/** The service's side of a test through its core. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RunningPathTest {
    private val calls = mutableListOf<String>()
    private val now = 1795700000000L

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
    }

    // Profile 7 runs on its own WireGuard outbound; profile 8 is a selector member behind the shared front hop "front".
    private fun config(fingerprint: String? = "path-7") = ConfigBuildResult(
        "{}",
        emptyList(),
        7,
        emptyMap(),
        mapOf(7L to "wg-7", 8L to "socks-8"),
        -1,
        wireGuardIdentities = WireGuardIdentities(setOf("a-b", "c-d"), false, mapOf("wg-7" to setOf("a-b"), "front" to setOf("c-d"))),
        paths = mapOf(
            7L to ConfigBuildResult.PathSnapshot(fingerprint, listOf("wg-7")),
            8L to ConfigBuildResult.PathSnapshot("path-8", listOf("socks-8", "front")),
        ),
    )

    private open inner class Core : RunningCore {
        override var running = true
        var clock = 0L
        val sent = mutableMapOf<String, Long>()

        override fun awaitTailscaleNodes(profileId: Long) {
            calls += "await $profileId"
        }

        override fun urlTest(tag: String?): TestOutcome {
            calls += "test $tag"
            return TestOutcome(42, "", false)
        }

        override fun wireGuardStatus(tag: String): String {
            calls += "status $tag"
            return """{"peers":[{"publicKey":"k-$tag","endpoint":"192.0.2.1:51820","lastHandshake":0,"rxBytes":0,"txBytes":${sent[tag] ?: 0}}]}"""
        }

        override fun fetchText(tag: String?, link: String): String {
            calls += "fetch $tag $link"
            return "ip=203.0.113.7"
        }

        override fun elapsedRealtime() = clock

        override fun wallClock() = now + clock

        override fun sleep(ms: Long) {
            calls += "sleep $ms"
            clock += ms
        }
    }

    // A test that runs out of time after [elapsed] ms; the dead server's outbound [tag] retries its handshake once
    // the core has looked at the path for HANDSHAKE_RETRY_WINDOW_MS.
    private open inner class DeadServer(private val tag: String, private val elapsed: Long) : Core() {
        override fun urlTest(tag: String?): TestOutcome {
            calls += "test $tag"
            clock += elapsed
            return TestOutcome(0, "Get \"http://10.0.0.1/timeout\": context deadline exceeded", true)
        }

        override fun sleep(ms: Long) {
            super.sleep(ms)
            sent[tag] = 148
        }
    }

    @Test
    fun aMixedPathWaitsForItsTailscaleNodesJustAfterTheConnect() {
        var ready = false
        val core = object : Core() {
            override fun awaitTailscaleNodes(profileId: Long) {
                super.awaitTailscaleNodes(profileId)
                // The node finishes its login and exit selection while the service waits.
                ready = true
            }

            override fun urlTest(tag: String?): TestOutcome {
                check(ready) { "Timeout" }
                return super.urlTest(tag)
            }
        }
        val reply = testRunningPath(config(), core, 7, "path-7", "https://trace.example/")
        assertEquals("tested", reply.getString("result"))
        assertEquals(42, reply.getInt("latencyMs"))
        // The Proxies check reads its answer through the same outbound.
        assertEquals("ip=203.0.113.7", reply.getString("answer"))
        assertEquals(listOf("await 7", "status wg-7", "test wg-7", "fetch wg-7 https://trace.example/"), calls)
    }

    @Test
    fun aFullCustomConfigIsTestedThroughTheDefaultRouteOfTheCoreThatRunsIt() {
        // Its display name is no outbound tag.
        val full = ConfigBuildResult("{}", emptyList(), 5, emptyMap(), mapOf(5L to "My config"), -1, paths = mapOf(5L to ConfigBuildResult.PathSnapshot("config-5", emptyList(), defaultRoute = true)))
        val reply = testRunningPath(full, Core(), 5, "config-5", "https://trace.example/")
        assertEquals("tested", reply.getString("result"))
        assertEquals("ip=203.0.113.7", reply.getString("answer"))
        assertEquals(listOf("await 5", "test null", "fetch null https://trace.example/"), calls)
        assertEquals("other_settings", testRunningPath(full, Core(), 5, "config-6", "").getString("result"))
    }

    @Test
    fun onlyThePathTheCoreRunsIsTestedThroughIt() {
        assertEquals("other_settings", testRunningPath(config(), Core(), 7, "path-8", "").getString("result"))
        // Neither path can be compared: no reconnect makes them so.
        assertEquals("unverifiable", testRunningPath(config(fingerprint = null), Core(), 7, "path-7", "").getString("result"))
        assertEquals("unverifiable", testRunningPath(config(), Core(), 7, "", "").getString("result"))
        assertEquals("not_running", testRunningPath(config(), Core(), 9, "path-7", "").getString("result"))
        // Saved settings the same, the path runs otherwise, as global custom JSON makes it: a reconnect would not
        // change that. Saved settings edited since the start: a reconnect takes them.
        assertEquals("unverifiable", testRunningPath(config(fingerprint = "saved.runs"), Core(), 7, "saved.differs", "").getString("result"))
        assertEquals("other_settings", testRunningPath(config(fingerprint = "saved.runs"), Core(), 7, "edited.runs", "").getString("result"))
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun aCoreThatStopsBeforeItsMissingPathIsAnsweredSaysStoppingNotNotRunning() {
        // Not running lets the caller start a core of its own; a stop or replacement that began meanwhile is not raced.
        val stopped = Core().apply { running = false }
        assertEquals("stopping", testRunningPath(config(), stopped, 9, "path-7", "").getString("result"))
        // A path whose profile has no tag in the config.
        val untagged = ConfigBuildResult("{}", emptyList(), 7, emptyMap(), emptyMap(), -1, paths = mapOf(10L to ConfigBuildResult.PathSnapshot("path-10", listOf("tailcat-10"))))
        assertEquals("not_running", testRunningPath(untagged, Core(), 10, "path-10", "").getString("result"))
        assertEquals("stopping", testRunningPath(untagged, stopped, 10, "path-10", "").getString("result"))
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun aTimeoutOnAServerThatSendsAndHearsNothingIsANoHandshakeFailure() {
        // The test ran out of time after 3 s; the retry window takes the rest of 5.5 s.
        assertEquals("no_handshake", testRunningPath(config(), DeadServer("wg-7", 3_000), 7, "path-7", "").getString("result"))
        assertEquals(2_500L, calls.filter { it.startsWith("sleep") }.sumOf { it.removePrefix("sleep ").toLong() })
    }

    @Test
    fun aSelectorMemberBehindASharedDeadHopGetsTheReasonToo() {
        // The front hop's outbound was built for another member first; it is on this member's path all the same.
        assertEquals("no_handshake", testRunningPath(config(), DeadServer("front", 3_000), 8, "path-8", "").getString("result"))
        assertEquals(listOf("status front"), calls.filter { it.startsWith("status") }.distinct())
    }

    @Test
    fun aStopInTheWindowIsAStopNotATimeout() {
        val stopped = object : DeadServer("wg-7", 3_000) {
            override fun sleep(ms: Long) {
                super.sleep(ms)
                running = false
            }
        }
        assertEquals("stopping", testRunningPath(config(), stopped, 7, "path-7", "").getString("result"))
        // It ends with the stop, not with the window.
        assertEquals(listOf("sleep 250"), calls.filter { it.startsWith("sleep") })
    }

    @Test
    fun aTimeoutWithoutAKnownPathOrBaselineKeepsItsOwnMessage() {
        // The state before the test could not be read: what was sent since cannot be told.
        var reads = 0
        val unread = object : DeadServer("wg-7", 3_000) {
            override fun wireGuardStatus(tag: String): String {
                reads++
                return if (reads == 1) error("device closed") else super.wireGuardStatus(tag)
            }
        }
        val reply = testRunningPath(config(), unread, 7, "path-7", "")
        assertEquals("failed", reply.getString("result"))
        assertEquals("Get \"http://10.0.0.1/timeout\": context deadline exceeded", reply.getString("error"))
        assertEquals(emptyList<String>(), calls.filter { it.startsWith("sleep") })
        // A full custom config does not tell which outbounds a test takes.
        val full = ConfigBuildResult("{}", emptyList(), 5, emptyMap(), emptyMap(), -1, wireGuardIdentities = WireGuardIdentities(setOf("a-b"), false, mapOf("wg-7" to setOf("a-b"))), paths = mapOf(5L to ConfigBuildResult.PathSnapshot("config-5", emptyList(), defaultRoute = true)))
        assertEquals("failed", testRunningPath(full, DeadServer("wg-7", 3_000), 5, "config-5", "").getString("result"))
    }

    @Test
    fun aFailureWithAReasonOfItsOwnKeepsIt() {
        val refused = object : Core() {
            override fun urlTest(tag: String?) = TestOutcome(0, "Get \"http://10.99.0.1/timeout\": destination 10.99.0.1 is outside the allowed IPs", false)
        }
        refused.sent["wg-7"] = 148
        val reply = testRunningPath(config(), refused, 7, "path-7", "")
        assertEquals("failed", reply.getString("result"))
        assertEquals("Get \"http://10.99.0.1/timeout\": destination 10.99.0.1 is outside the allowed IPs", reply.getString("error"))
        assertEquals(emptyList<String>(), calls.filter { it.startsWith("sleep") })
        refused.running = false
        assertEquals("stopping", testRunningPath(config(), refused, 7, "path-7", "").getString("result"))
    }
}
