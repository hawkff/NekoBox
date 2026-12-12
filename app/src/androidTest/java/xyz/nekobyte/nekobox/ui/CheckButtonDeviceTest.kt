package xyz.nekobyte.nekobox.ui

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
import xyz.nekobyte.nekobox.net.NatBehavior
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.min

/** The check button is a centered capsule, three quarters wide up to 400 dp, that becomes a round spinner while a check runs. */
@RunWith(AndroidJUnit4::class)
class CheckButtonDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val stun = NatTest.stun

    @After
    fun tearDown() {
        NatTest.stun = stun
    }

    private fun button() = compose.onNodeWithTag(CHECK_BUTTON)

    @Test
    fun theCapsuleIsThreeQuartersOfTheWidthUpTo400Dp() {
        ActivityScenario.launch(StunActivity::class.java).use { scenario ->
            val density = context.resources.displayMetrics.density
            // On either side of the limit.
            for (dp in listOf(320, 800)) {
                scenario.onActivity {
                    it.setContent {
                        NekoTheme { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Box(Modifier.requiredWidth(dp.dp)) { CheckButton(false, "Check", R.drawable.ic_nat, {}) } } }
                    }
                }
                compose.waitForIdle()
                // Its size and place as laid out: at 800 dp the row is wider than the window, which clips its bounds.
                val node = button().fetchSemanticsNode()
                val expected = min(dp * 3 / 4f, 400f) * density
                assertEquals("$dp dp", expected, node.size.width.toFloat(), 1.5f)
                assertEquals("$dp dp", 56 * density, node.size.height.toFloat(), 1.5f)
                // Centered in its row, which is centered in the window.
                assertEquals("$dp dp", compose.onRoot().fetchSemanticsNode().size.width / 2f, node.positionInRoot.x + node.size.width / 2f, 1.5f)
            }
        }
    }

    @Test
    fun aLongRetryLabelWrapsInsideTheCapsule() {
        val retry = "Проверить снова"
        val running = mutableStateOf(false)
        ActivityScenario.launch(StunActivity::class.java).use { scenario ->
            scenario.onActivity {
                it.setContent {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                        NekoTheme { Box(Modifier.requiredWidth(328.dp)) { CheckButton(running.value, retry, R.drawable.ic_nat, { running.value = true }) } }
                    }
                }
            }
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNode(hasText(retry), useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val text = layouts.single()
            assertTrue(text.lineCount > 1 && !text.hasVisualOverflow)
            val expanded = button().fetchSemanticsNode().size
            val circle = 56f * context.resources.displayMetrics.density
            assertTrue(expanded.height >= text.size.height && expanded.height > circle)
            compose.mainClock.autoAdvance = false
            try {
                button().performClick()
                compose.mainClock.advanceTimeBy(112)
                val shrinking = button().fetchSemanticsNode().size
                val progress = (expanded.width - shrinking.width) / (expanded.width - circle)
                assertTrue(progress > 0f && progress < 1f)
                assertEquals(expanded.height + (circle - expanded.height) * progress, shrinking.height.toFloat(), 1.5f)
                compose.mainClock.advanceTimeBy(300)
                assertEquals(circle, button().fetchSemanticsNode().size.height.toFloat(), 1.5f)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test
    fun aShortLabelGrowsBackToTheWrappedRetryHeight() {
        val checking = "Проверка…"
        val retry = "Проверить снова"
        val label = mutableStateOf("Проверить")
        ActivityScenario.launch(StunActivity::class.java).use { scenario ->
            scenario.onActivity {
                it.setContent {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                        NekoTheme { Box(Modifier.requiredWidth(360.dp)) { CheckButton(label.value == checking, label.value, R.drawable.ic_nat, { label.value = checking }) } }
                    }
                }
            }
            val initial = button().fetchSemanticsNode().size
            button().performClick()
            compose.waitForIdle()
            val circle = button().assert(hasContentDescription(checking)).fetchSemanticsNode().size
            compose.mainClock.autoAdvance = false
            try {
                compose.runOnIdle { label.value = retry }
                compose.mainClock.advanceTimeBy(128)
                val growing = button().assert(hasContentDescription(retry)).fetchSemanticsNode().size
                compose.mainClock.advanceTimeBy(300)
                val expanded = button().assert(hasText(retry)).fetchSemanticsNode().size
                assertTrue(expanded.height > initial.height)
                val progress = (growing.width - circle.width).toFloat() / (expanded.width - circle.width)
                assertTrue(progress > 0f && progress < 1f)
                assertEquals(circle.height + (expanded.height - circle.height) * progress, growing.height.toFloat(), 1.5f)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test
    fun theCapsuleDrawsInWhileTheCheckRunsAndGrowsBack() {
        val release = CountDownLatch(1)
        NatTest.stun = {
            release.await(60, TimeUnit.SECONDS)
            StunResult().apply {
                mapping = NatBehavior.ENDPOINT_INDEPENDENT
                filtering = NatBehavior.ENDPOINT_INDEPENDENT
                publicAddress = "192.0.2.7:40000"
            }
        }
        ActivityScenario.launch(StunActivity::class.java).use {
            val label = context.getString(R.string.connection_check_start)
            button().assert(hasText(label)).assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick))
            val idle = button().fetchSemanticsNode().boundsInRoot
            assertTrue(idle.width > idle.height)

            button().performClick()
            compose.waitForIdle()
            val running = context.getString(R.string.check_running)
            // A circle that says what runs, cannot be tapped twice and spins.
            button().assert(hasContentDescription(running)).assertIsNotEnabled()
            val round = button().fetchSemanticsNode().boundsInRoot
            assertEquals(round.height, round.width, 1.5f)
            assertTrue(compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())

            release.countDown()
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(CHECK_BUTTON) and hasText(context.getString(R.string.check_again))).fetchSemanticsNodes().isNotEmpty() }
            button().assertIsEnabled()
            val back = button().fetchSemanticsNode().boundsInRoot
            assertEquals(idle.width, back.width, 1.5f)
            assertTrue(compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        }
    }
}
