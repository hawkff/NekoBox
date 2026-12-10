package xyz.nekobyte.nekobox.ui

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Tailscale status in Compose, over a stand-in for the service: the node's state, login origin without its token, a
 * peer's ping and the exit chooser; the node is let go while the screen hides, kept across a recreation, and asked for
 * again when the screen comes back.
 */
@RunWith(AndroidJUnit4::class)
class TailscaleStatusDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val bundled = TailscaleStatusViewModel.transport
    private val service = StandIn()

    // This run's own fixtures.
    private val name = "Status test " + UUID.randomUUID().toString().substring(0, 8)
    private var group = 0L
    private var node = 0L

    @Before
    fun setUp() {
        group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = name, userOrder = 1_000_000L))
        node = ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = group).putBean(
                TailscaleBean().apply {
                    initializeDefaultValues()
                    name = this@TailscaleStatusDeviceTest.name
                },
            ),
        )
        TailscaleStatusViewModel.transport = { service }
    }

    @After
    fun tearDown() {
        TailscaleStatusViewModel.transport = bundled
        ProfileDatabase.proxyDao.deleteAll(group)
        ProfileDatabase.groupDao.deleteById(group)
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    private fun shows(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun row(title: String) = hasText(title) and hasClickAction() and hasAnyAncestor(hasTestTag(TailscaleStatusActivity.TAILSCALE_STATUS))

    private fun scrollTo(title: String) = compose.onNodeWithTag(TailscaleStatusActivity.TAILSCALE_STATUS).performScrollToNode(hasText(title, substring = true))

    @Test
    fun theNodeShowsItsStatePingsAPeerAndChangesItsExit() {
        ActivityScenario.launch<TailscaleStatusActivity>(Intent(context, TailscaleStatusActivity::class.java).putExtra(TailscaleStatusActivity.EXTRA_PROFILE_ID, node)).use {
            compose.waitUntil(10_000) { shows(text(R.string.tailscale_status_backend, "Running")) }
            assertTrue(shows(name))
            // The login link's origin, never the link with its token.
            assertTrue(shows(text(R.string.tailscale_status_login_origin, "https://login.example.test")))
            assertFalse(shows("token=secret"))

            scrollTo("Example peer")
            compose.onNode(row("Example peer")).performClick()
            compose.onNode(hasText(text(R.string.tailscale_status_ping)) and hasAnyAncestor(isDialog())).performClick()
            compose.waitUntil(5_000) { "ping peer-stable" in service.calls }
            val sample = TailscaleStatusFormatting(context).sample(TailscalePingSample("peer-stable", "100.64.0.2", 1, 12.5, "direct", 0, "", false))
            scrollTo(text(R.string.tailscale_status_ping))
            compose.waitUntil(5_000) { shows(sample) }

            // None, after its warning: the saved exit as offered goes along, so a change meanwhile is a conflict.
            scrollTo(text(R.string.tailscale_status_exit_action))
            compose.onNode(row(text(R.string.tailscale_status_exit_action))).performClick()
            compose.onNode(hasText(text(R.string.tailscale_status_none)) and hasAnyAncestor(isDialog())).performClick()
            assertTrue(shows(text(R.string.tailscale_status_none_warning)))
            compose.onNode(hasText(text(android.R.string.ok)) and hasAnyAncestor(isDialog())).performClick()
            compose.waitUntil(5_000) { "exit  100.64.0.2" in service.calls }
            compose.waitUntil(5_000) { shows(text(R.string.tailscale_status_exit_saved)) }
        }
    }

    @Test
    fun theNodeIsLetGoWhileTheScreenHidesAndAskedForAgainWhenItComesBack() {
        ActivityScenario.launch<TailscaleStatusActivity>(Intent(context, TailscaleStatusActivity::class.java).putExtra(TailscaleStatusActivity.EXTRA_PROFILE_ID, node)).use { scenario ->
            compose.waitUntil(10_000) { shows(text(R.string.tailscale_status_backend, "Running")) }
            assertEquals(listOf("connect", "observe"), service.calls.toList())

            // A recreation keeps the view of the node.
            scenario.recreate()
            compose.waitUntil(10_000) { shows(text(R.string.tailscale_status_backend, "Running")) }
            assertEquals(listOf("connect", "observe"), service.calls.toList())

            // Hidden, it lets go; shown again, it asks anew and shows the answer.
            scenario.moveToState(Lifecycle.State.CREATED)
            instrumentation.waitForIdleSync()
            assertEquals(listOf("connect", "observe", "close", "disconnect"), service.calls.toList())
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(10_000) { service.calls.count { it == "observe" } == 2 }
            assertEquals(listOf("connect", "observe", "close", "disconnect", "connect", "observe"), service.calls.toList())
            compose.waitUntil(10_000) { shows(text(R.string.tailscale_status_backend, "Running")) }
        }
        // Closed, it lets go for good.
        assertEquals("disconnect", service.calls.last())
    }

    /** The service, as the status screen reaches it: stopped, observing the node with one peer that offers an exit. */
    private class StandIn : TailscaleStatusTransport {
        val calls = CopyOnWriteArrayList<String>()
        private var listener: TailscaleStatusTransport.Listener? = null
        private var sequence = 0L
        private val main = Handler(Looper.getMainLooper())

        override fun connect(listener: TailscaleStatusTransport.Listener) {
            calls += "connect"
            this.listener = listener
            main.post { listener.connected(BaseService.State.Stopped) }
        }

        override fun disconnect() {
            calls += "disconnect"
            listener = null
        }

        override fun observe(sessionId: Long, profileId: Long, identity: String) {
            calls += "observe"
            val to = listener
            main.post { to?.status(sessionId, ++sequence, status(profileId, identity)) }
        }

        override fun start(sessionId: Long, profileId: Long, identity: String) {
            calls += "start"
        }

        override fun close(sessionId: Long) {
            calls += "close"
        }

        override fun ping(sessionId: Long, requestId: Long, peerId: String) {
            calls += "ping $peerId"
            val to = listener
            main.post {
                to?.result(
                    sessionId,
                    requestId,
                    """{"kind":"ping","done":true,"errorCode":"","message":"","sample":{"peerId":"$peerId","peerIp":"100.64.0.2","sequence":1,""" +
                        """"latencyMs":12.5,"path":"direct","derpRegionId":0,"derpRegionCode":"","error":""}}""",
                )
            }
        }

        override fun selectExit(sessionId: Long, requestId: Long, peerId: String, expectedExit: String) {
            calls += "exit $peerId $expectedExit"
            val to = listener
            main.post { to?.result(sessionId, requestId, """{"kind":"exit","outcome":"applied-and-saved","savedExit":"","errorCode":"","message":""}""") }
        }

        override fun cancel(sessionId: Long, requestId: Long) {
            calls += "cancel"
        }

        private fun status(profileId: Long, identity: String) = """
            {"version":1,"profileId":$profileId,"identity":"$identity","generation":1,
             "source":"none","stage":"observing","savedExit":"100.64.0.2","errorCode":"","message":"",
             "node":{"backendState":"Running","needsLogin":true,"needsApproval":false,
               "authUrl":"https://login.example.test/a?token=secret","keyAuth":false,"self":null,
               "currentExit":{"id":"peer-stable","ip":"100.64.0.2","live":true},
               "peers":[{"id":"peer-stable","name":"Example peer","dnsName":"example.test","ips":["100.64.0.2"],
                 "online":true,"expired":false,"keyExpiry":0,"exitNodeOption":true,"exitNodeSelected":true}],
               "totalPeers":1,"peersTruncated":false}}
        """.trimIndent()
    }
}
