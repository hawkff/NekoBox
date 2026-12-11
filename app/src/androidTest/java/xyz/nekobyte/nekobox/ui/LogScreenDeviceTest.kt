package xyz.nekobyte.nekobox.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The Logs page at its end follows its end as its room changes, a finger holding it meanwhile included. */
@RunWith(AndroidJUnit4::class)
class LogScreenDeviceTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun aFingerHoldingTheLogAtItsEndDoesNotStopItFollowingTheEnd() {
        var room by mutableStateOf(0.dp)
        val log = AnnotatedString((1..400).joinToString("\n") { "line $it" })
        compose.setContent { LogScreen(PaddingValues(bottom = room), log, 1) }
        compose.waitForIdle()
        assertTrue("opened short of its end", atEnd())
        // A finger holds the page at its end, pushing on past it, while the page's room grows.
        compose.onNodeWithTag(LOG_PAGE).performTouchInput {
            down(center)
            moveBy(Offset(0f, -viewConfiguration.touchSlop * 3))
            moveBy(Offset(0f, -50f))
        }
        room = 200.dp
        compose.waitForIdle()
        // It lets go at rest: no fling.
        compose.onNodeWithTag(LOG_PAGE).performTouchInput {
            advanceEventTime(500)
            up()
        }
        compose.waitForIdle()
        assertTrue("the log stopped short of its end after the finger let go", atEnd())
        room = 400.dp
        compose.waitForIdle()
        assertTrue("the log stopped following its end", atEnd())
    }

    private fun atEnd() = compose.onNodeWithTag(LOG_PAGE).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].let { it.value() == it.maxValue() }
}
