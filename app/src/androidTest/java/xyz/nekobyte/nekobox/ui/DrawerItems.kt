package xyz.nekobyte.nekobox.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag

/** One item of the drawer as TalkBack reads it: its label, and whether it is the screen on show. */
data class DrawerItem(val label: String, val selected: Boolean)

/** The drawer's items from top to bottom, once they are built (the drawer opened, or start-up settled). */
fun SemanticsNodeInteractionsProvider.drawerItems() = onAllNodes(
    hasAnyAncestor(hasTestTag(DRAWER)) and hasClickAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected),
).fetchSemanticsNodes().sortedBy { it.boundsInRoot.top }.map {
    DrawerItem(it.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" "), it.config[SemanticsProperties.Selected])
}
