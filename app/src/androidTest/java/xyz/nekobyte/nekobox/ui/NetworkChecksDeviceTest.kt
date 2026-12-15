package xyz.nekobyte.nekobox.ui

import android.os.SystemClock
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import libcore.StunResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.net.NatBehavior
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Connection check and NAT behavior in Compose: the NAT test shows what the server found, keeps one test across a
 * recreation and refuses an empty server; the connection check says which path it tests and runs to an answer.
 */
@RunWith(AndroidJUnit4::class)
class NetworkChecksDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val stun = NatTest.stun

    @After
    fun tearDown() {
        NatTest.stun = stun
    }

    private fun text(id: Int) = context.getString(id)

    private fun shows(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun button() = compose.onNodeWithTag(CHECK_BUTTON)

    @Test
    fun theNatTestShowsWhatTheServerFoundAndKeepsOneTestAcrossARecreation() {
        val asked = mutableListOf<String>()
        val release = CountDownLatch(1)
        var answer = StunResult().apply {
            mapping = NatBehavior.ENDPOINT_INDEPENDENT
            filtering = NatBehavior.ADDRESS_DEPENDENT
            publicAddress = "192.0.2.7:40000"
        }
        NatTest.stun = { server ->
            synchronized(asked) { asked += server }
            release.await(60, TimeUnit.SECONDS)
            answer
        }
        ActivityScenario.launch(StunActivity::class.java).use { scenario ->
            // The service is stopped here: the test takes the direct connection.
            assertTrue(!DataStore.serviceState.started)
            assertTrue(shows(text(R.string.connection_check_path_direct)))
            compose.onNode(hasSetTextAction()).performTextReplacement(" stun.example.org:3478 ")
            button().performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(CHECK_BUTTON) and hasContentDescription(text(R.string.check_running))).fetchSemanticsNodes().isNotEmpty() }

            // The core's test cannot be stopped: a new screen shows the one under way and starts none.
            scenario.recreate()
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(CHECK_BUTTON) and hasContentDescription(text(R.string.check_running))).fetchSemanticsNodes().isNotEmpty() }
            release.countDown()
            compose.waitUntil(10_000) { shows(text(R.string.nat_type_restricted_cone)) }
            assertEquals(listOf("stun.example.org:3478"), synchronized(asked) { asked.toList() })
            for (finding in listOf(R.string.nat_detail_cone, R.string.nat_mapping, R.string.nat_behavior_endpoint, R.string.nat_filtering, R.string.nat_filtering_address, R.string.connection_check_address)) {
                assertTrue(text(finding), shows(text(finding)))
            }
            assertTrue(shows("192.0.2.7:40000"))
            button().assert(hasText(text(R.string.check_again)))

            // No answer from the server: a warning that says what to try.
            answer = StunResult().apply { problem = NatBehavior.UNREACHABLE }
            button().performClick()
            compose.waitUntil(10_000) { shows(text(R.string.nat_unreachable)) }
            assertTrue(shows(text(R.string.nat_unreachable_detail)))
            assertTrue(!shows(text(R.string.nat_mapping)))
        }
    }

    @Test
    fun wideSwipeDismissesBothStandaloneChecks() {
        for ((screen, tag) in listOf(ConnectionCheckActivity::class.java to ConnectionCheckActivity.CONNECTION_CHECK, StunActivity::class.java to StunActivity.NAT_TEST)) {
            ActivityScenario.launch(screen).use { scenario ->
                compose.onNodeWithTag(tag).performTouchInput { swipeRight(startX = width * 0.3f, endX = width * 0.9f) }
                compose.waitUntil(5_000) { scenario.state == Lifecycle.State.DESTROYED }
            }
        }
    }

    @Test
    fun anEmptyServerIsRefused() {
        val calls = AtomicInteger()
        NatTest.stun = {
            calls.incrementAndGet()
            StunResult()
        }
        ActivityScenario.launch(StunActivity::class.java).use {
            compose.onNode(hasSetTextAction()).performTextReplacement("  ")
            button().performClick()
            compose.waitUntil(5_000) { shows(text(R.string.nat_server_missing)) }
            button().assert(hasText(text(R.string.connection_check_start)))
            assertEquals(0, calls.get())
        }
    }

    // As the exposed dropdown did: typing offers the known servers that match, a tap takes one; any other can be typed.
    @Test
    fun typingOffersTheKnownServersThatMatch() {
        ActivityScenario.launch(StunActivity::class.java).use {
            compose.onNode(hasSetTextAction()).performTextReplacement("nextc")
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("stun.nextcloud.com:3478")).fetchSemanticsNodes().isNotEmpty() }
            assertTrue("a server that does not match is offered", compose.onAllNodes(hasText("stun.voipgate.com:3478")).fetchSemanticsNodes().isEmpty())
            compose.onNode(hasText("stun.nextcloud.com:3478")).performClick()
            compose.onNode(hasSetTextAction()).assert(hasText("stun.nextcloud.com:3478"))
        }
    }

    // The check goes out to the internet: whether it answers or fails, it ends with an answer and Check again.
    @Test
    fun theConnectionCheckSaysWhichPathItTestsAndRunsToAnAnswer() {
        ActivityScenario.launch(ConnectionCheckActivity::class.java).use {
            compose.onNodeWithTag(ConnectionCheckActivity.CONNECTION_CHECK).assertIsDisplayed()
            assertTrue(shows(text(R.string.connection_check_path_direct)))
            button().assert(hasText(text(R.string.connection_check_start)))
            button().performClick()
            val started = SystemClock.elapsedRealtime()
            compose.waitUntil(120_000) { compose.onAllNodes(hasTestTag(CHECK_BUTTON) and hasText(text(R.string.check_again))).fetchSemanticsNodes().isNotEmpty() }
            val failed = listOf(R.string.connection_check_failed, R.string.connection_check_service_error).any { shows(text(it).substringBefore("%")) }
            val answered = compose.onAllNodes(hasTestTag(CHECK_RESULT)).fetchSemanticsNodes().isNotEmpty()
            assertTrue("after ${SystemClock.elapsedRealtime() - started} ms neither findings nor a failure", failed || answered)
            if (answered) {
                // The findings come under their headings, the address lists last.
                compose.onNode(hasText(text(R.string.connection_check_section_lists)) and hasAnyAncestor(hasTestTag(ConnectionCheckActivity.CONNECTION_CHECK))).performScrollTo().assertIsDisplayed()
            }
        }
    }
}
