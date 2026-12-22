package xyz.nekobyte.nekobox.ui

import android.os.SystemClock
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithTag

/**
 * The node of [matcher] on the screen in front: screens kept alive under it (Home under the Proxies screen, screens
 * built ahead) hold nodes of their own that match too.
 */
fun ComposeTestRule.onShownNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
    val all = onAllNodes(matcher)
    return (0 until all.fetchSemanticsNodes().size).map { all[it] }.firstOrNull { it.isDisplayed() } ?: error("no shown node: ${matcher.description}")
}

/** How many nodes of [matcher] the screen in front shows. */
fun ComposeTestRule.countShown(matcher: SemanticsMatcher): Int {
    val all = onAllNodes(matcher)
    return (0 until all.fetchSemanticsNodes().size).count { all[it].isDisplayed() }
}

// The orb waits for a pause in scrolling before growing back; Compose can be idle during that pause.
fun ComposeTestRule.awaitOrb() {
    // The pause runs on the main looper's time, not on the rule's clock.
    SystemClock.sleep(500)
    waitForIdle()
    waitUntil(2_000) {
        val orb = onNodeWithTag(ORB, useUnmergedTree = true).fetchSemanticsNode()
        orb.size.height > 0 && orb.boundsInWindow.height >= orb.size.height - 1f
    }
}
