package xyz.nekobyte.nekobox.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.ui.Destination.Diagnostics
import xyz.nekobyte.nekobox.ui.Destination.Home
import xyz.nekobyte.nekobox.ui.Destination.Logs

/**
 * The main window's screens on their way out stop drawing only once their fade has brought them to nothing
 * (rememberFadedOut), with the window's own transitions: not when a second Back hands an unfinished fade on.
 */
@RunWith(AndroidJUnit4::class)
class DestinationFadeDeviceTest {
    @get:Rule
    val compose = createComposeRule()

    private val stack = mutableStateListOf<Destination>(Home, Diagnostics, Logs)
    private val faded = HashMap<Destination, State<Boolean>>()

    @Test
    fun aScreenStopsDrawingOnlyOnceItsFadeEndsEvenThroughTwoQuickBacks() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            // Black under the screens: only Logs puts red on the screen.
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                NavDisplay(
                    stack,
                    transitionSpec = { forward(initialState.key, targetState.key, false) },
                    popTransitionSpec = { backward(initialState.key, targetState.key, false) },
                    predictivePopTransitionSpec = { backward(initialState.key, targetState.key, false) },
                ) { destination ->
                    NavEntry(destination, contentKey = destination) {
                        val out = rememberFadedOut().also { faded[destination] = it }
                        Box(Modifier.fillMaxSize().drawWithContent { if (!out.value) drawContent() }.background(COLORS.getValue(destination)))
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        assertTrue("Logs does not show", red() > 200)

        // One Back: Logs slides and fades out over 150 ms, Diagnostics comes in over 220 ms. Past Logs' fade it is not
        // drawn, before Diagnostics is all in.
        compose.runOnIdle { stack.removeAt(stack.lastIndex) }
        compose.mainClock.advanceTimeBy(180)
        assertTrue("Logs, faded out, is still drawn", faded.getValue(Logs).value)
        compose.mainClock.advanceTimeBy(1_000)

        // Logs again, then two quick Backs: the second comes 50 ms into Logs' fade.
        compose.runOnIdle { stack.add(Logs) }
        compose.mainClock.advanceTimeBy(1_000)
        compose.runOnIdle { stack.removeAt(stack.lastIndex) }
        compose.mainClock.advanceTimeBy(50)
        compose.runOnIdle { stack.removeAt(stack.lastIndex) }
        compose.mainClock.advanceTimeBy(32)
        assertFalse("Logs, half faded, stopped drawing after the second Back", faded.getValue(Logs).value)
        assertTrue("Logs, half faded, does not show after the second Back", red() > 32)

        // Settled on Home.
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(listOf(Home), stack.toList())
        val home = center()
        assertTrue("Home does not show whole: ${Integer.toHexString(home)}", android.graphics.Color.blue(home) > 200 && android.graphics.Color.red(home) < 32)
    }

    private fun center(): Int = compose.onRoot().captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false).let { it.getPixel(it.width / 2, it.height / 2) }

    private fun red() = android.graphics.Color.red(center())

    private companion object {
        val COLORS = mapOf(Home to Color.Blue, Diagnostics to Color.Green, Logs to Color.Red)
    }
}
