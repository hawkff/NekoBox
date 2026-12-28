package xyz.nekobyte.nekobox.ui.compose

import android.app.Application
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class FoldsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun closingReclaimsSpaceByTheFadeAndCanReverseWithoutMovingTheTop() {
        val open = mutableStateOf(true)
        compose.setContent {
            Column(Modifier.testTag("fold")) {
                AnimatedVisibility(open.value, enter = DETAILS_IN, exit = DETAILS_OUT) {
                    Spacer(Modifier.size(120.dp).testTag("content"))
                }
            }
        }
        fun height() = compose.onNodeWithTag("fold").fetchSemanticsNode().size.height
        fun top() = compose.onNodeWithTag("content").fetchSemanticsNode().positionInRoot.y
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        val full = height()
        val anchor = top()
        compose.runOnIdle { open.value = false }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(96)
        compose.waitForIdle()
        val closing = height()
        assertTrue("Fold height after 96 ms: $closing of $full", closing in 1 until full / 2)
        assertEquals(anchor, top(), 0f)
        compose.runOnIdle { open.value = true }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(full, height())
        assertEquals(anchor, top(), 0f)
    }
}
