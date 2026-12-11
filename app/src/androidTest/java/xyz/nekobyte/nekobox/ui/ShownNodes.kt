package xyz.nekobyte.nekobox.ui

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.ComposeTestRule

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
