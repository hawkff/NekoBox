package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.api.ApiUi
import xyz.nekobyte.nekobox.utils.SendLog
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The Logs screen reads the log off the main thread, where a read can wait for whoever writes or trims the file. So
 * a read can come back after a newer one, or after a clear. What it read is not shown then. That a read coming back
 * after the screen was left shows nothing is the view's lifecycle scope's doing, and not checked here.
 */
@RunWith(AndroidJUnit4::class)
class LogReadsDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    /** One read of the log, which comes back with [text] when the test lets it. */
    private class Read(val text: String) {
        val out = CountDownLatch(1)
        val let = CountDownLatch(1)
        val back = CountDownLatch(1)
    }

    // The reads the screen will make, in their order, and all the test made.
    private val reads = LinkedBlockingQueue<Read>()
    private val made = CopyOnWriteArrayList<Read>()

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        LogcatFragment.read = {
            val read = reads.take()
            read.out.countDown()
            read.let.await()
            read.back.countDown()
            read.text.toByteArray()
        }
    }

    @After
    fun tearDown() {
        // A test that failed halfway left reads out: they are let back, so none keeps a thread waiting.
        made.forEach { it.let.countDown() }
        LogcatFragment.read = SendLog::getNekoLog
    }

    private fun next(text: String) = Read(text).also {
        made += it
        reads += it
    }

    // The log's text on screen; empty while the screen says nothing is logged.
    private fun shown(): String = compose.onAllNodes(hasTestTag(LOG_TEXT)).fetchSemanticsNodes().singleOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

    private fun choose(action: Int) = compose.onNodeWithContentDescription(context.getString(action)).performClick()

    private fun open(scenario: ActivityScenario<MainActivity>) {
        runBlocking { ApiUi.navigate("logs") }
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        scenario.onActivity { assertTrue(it.currentScreen() is LogcatFragment) }
    }

    private fun awaitShown(text: String) {
        val deadline = SystemClock.elapsedRealtime() + 40_000
        while (shown() != text) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for the screen to show \"$text\": it shows \"${shown()}\"" }
            SystemClock.sleep(100)
        }
    }

    // The read is let back, and for a while after it the screen still shows what it showed.
    private fun letBackUnshown(late: Read, text: String) {
        late.let.countDown()
        assertTrue(late.back.await(40, TimeUnit.SECONDS))
        repeat(10) {
            compose.waitForIdle()
            assertEquals("what the late read \"${late.text}\" came back with was shown", text, shown())
            SystemClock.sleep(50)
        }
    }

    @Test
    fun aReadThatComesBackLate_isNotShownOverANewerReadOrAClear() {
        val first = next("first")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            assertTrue(first.out.await(40, TimeUnit.SECONDS))

            // A refresh while the first read is out: the newer read is the one shown, whichever comes back last.
            val second = next("second")
            choose(R.string.group_update)
            assertTrue(second.out.await(40, TimeUnit.SECONDS))
            second.let.countDown()
            awaitShown("second")
            letBackUnshown(first, "second")

            // A clear while a read is out: the screen stays empty.
            val third = next("third")
            choose(R.string.group_update)
            assertTrue(third.out.await(40, TimeUnit.SECONDS))
            choose(R.string.clear_logcat)
            awaitShown("")
            letBackUnshown(third, "")
        }
    }

    // Update brings the log back to its end, also when the log did not change since.
    @Test
    fun everyUpdateShowsTheLogFromItsEnd() {
        val text = (1..400).joinToString("\n") { "line $it" }
        next(text).let.countDown()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            fun scroll() = compose.onNodeWithTag(LOG_PAGE).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].let { it.value() to it.maxValue() }
            compose.waitUntil(40_000) { scroll().let { (at, end) -> end > 0f && at == end } }
            val end = scroll().second
            compose.onNodeWithTag(LOG_PAGE).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -end) }
            compose.waitUntil(5_000) { scroll().first == 0f }
            next(text).let.countDown()
            choose(R.string.group_update)
            compose.waitUntil(40_000) { scroll().let { (at, end) -> end > 0f && at == end } }
        }
    }

    // The log is selectable text. A tap or a long press, which selects, leaves the log where it is: it opened at its
    // end, with the room for the bars below it.
    @Test
    fun theLogStaysWhereItIsWhenItIsTouched() {
        next((1..400).joinToString("\n") { "line $it" }).let.countDown()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(scenario)
            fun scroll() = compose.onNodeWithTag(LOG_PAGE).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].let { it.value() to it.maxValue() }
            compose.waitUntil(40_000) { scroll().let { (at, end) -> end > 0f && at == end } }
            val opened = scroll()
            compose.onNodeWithTag(LOG_TEXT).performTouchInput { click(bottomCenter.copy(y = bottom - 40f)) }
            compose.waitForIdle()
            assertEquals("a tap moved the log", opened, scroll())
            compose.onNodeWithTag(LOG_TEXT).performTouchInput { longClick(bottomCenter.copy(y = bottom - 40f)) }
            compose.waitForIdle()
            assertEquals("a long press moved the log", opened, scroll())
        }
    }
}
