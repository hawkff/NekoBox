package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import kotlin.math.roundToInt

/**
 * Every control a screen reader can act on, on each main screen and in the drawer, has a name to
 * read out and a touch target of at least 48 dp. A failure lists each control with where it is.
 */
@RunWith(AndroidJUnit4::class)
class AccessibleControlsDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun everyControlHasANameAndRoomToTap() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val problems = sortedSetOf<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (screen in SCREENS) {
                scenario.onActivity { it.displayFragmentWithId(screen) }
                settle()
                var drawnInCompose = false
                scenario.onActivity {
                    walk(it.window.decorView, it.resources.getResourceEntryName(screen), problems)
                    drawnInCompose = it.currentScreen()?.view?.let(::holdsCompose) == true
                }
                // Controls drawn in Compose, a whole screen or a part of one, are nodes of its semantics tree, not Views.
                if (drawnInCompose) checkSemantics(instrumentation.targetContext.resources.getResourceEntryName(screen), problems)
            }
            scenario.onActivity { it.binding.drawerLayout.open() }
            settle()
            scenario.onActivity { walk(it.navigation, "drawer", problems) }
        }
        assertTrue(problems.joinToString("\n", prefix = "${problems.size} problems:\n"), problems.isEmpty())
    }

    /** The same checks over a Compose screen's merged semantics: each enabled control has a name and 48 dp to tap. */
    private fun checkSemantics(screen: String, problems: MutableSet<String>) {
        val density = instrumentation.targetContext.resources.displayMetrics.density
        for (node in compose.onAllNodes(hasClickAction() and isEnabled()).fetchSemanticsNodes()) {
            val config = node.config
            val name = (config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }).joinToString(" ").trim()
            val label = config.getOrNull(SemanticsProperties.TestTag) ?: name.ifBlank { "node ${node.id}" }
            if (name.isBlank()) problems += "$screen: $label has no name"
            // A control cut off at the screen's edge reports only its visible part: its size is not judged there.
            if (node.boundsInRoot.width < node.size.width || node.boundsInRoot.height < node.size.height) continue
            // The area a tap answers: Material controls drawn smaller than 48 dp take taps around them.
            val width = (node.touchBoundsInRoot.width / density).roundToInt()
            val height = (node.touchBoundsInRoot.height / density).roundToInt()
            if (width < 48 || height < 48) problems += "$screen: $label is $width x $height dp"
        }
    }

    private fun holdsCompose(view: View): Boolean = view.isShown && (view is AbstractComposeView || (view is ViewGroup && view.children.any(::holdsCompose)))

    private fun settle() {
        instrumentation.waitForIdleSync()
        Thread.sleep(1200)
    }

    private fun walk(view: View, screen: String, problems: MutableSet<String>) {
        if (!view.isShown || view.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) return
        if ((view.isClickable || view.isLongClickable) && view.isEnabled && view.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO) {
            if (spoken(view).isBlank()) problems += "$screen: ${describe(view)} has no name"
            val (width, height) = tapArea(view)
            if (width < 48 || height < 48) problems += "$screen: ${describe(view)} is $width x $height dp"
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i), screen, problems)
    }

    /** The area in dp that a tap on [view] answers: its own, or the larger one an ancestor's TouchDelegate hands it. */
    private fun tapArea(view: View): Pair<Int, Int> {
        var width = view.width
        var height = view.height
        var ancestor = view.parent as? ViewGroup
        while (ancestor != null) {
            val delegate = ancestor.touchDelegate
            if (delegate != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val own = Rect().also { view.getDrawingRect(it) }
                ancestor.offsetDescendantRectToMyCoords(view, own)
                val info = delegate.touchDelegateInfo
                for (i in 0 until info.regionCount) {
                    val area = info.getRegionAt(i).bounds
                    if (area.contains(own)) {
                        width = maxOf(width, area.width())
                        height = maxOf(height, area.height())
                    }
                }
            }
            ancestor = ancestor.parent as? ViewGroup
        }
        val density = view.resources.displayMetrics.density
        return (width / density).roundToInt() to (height / density).roundToInt()
    }

    /** What a screen reader says for [view]: its own name, or for a container the names of what it holds. */
    private fun spoken(view: View): String {
        val info = AccessibilityNodeInfoCompat.obtain()
        ViewCompat.onInitializeAccessibilityNodeInfo(view, info)
        val own = listOfNotNull(info.contentDescription, info.text, (view as? TextView)?.hint).joinToString(" ").trim()
        if (own.isNotEmpty() || view !is ViewGroup) return own
        return (0 until view.childCount).map { view.getChildAt(it) }
            .filter { it.isShown && !it.isClickable && it.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            .joinToString(" ") { spoken(it) }.trim()
    }

    private fun describe(view: View): String {
        val id = if (view.id != View.NO_ID) runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull() else null
        return listOfNotNull(view.javaClass.simpleName, id?.let { "#$it" }).joinToString(" ")
    }

    private companion object {
        val SCREENS = listOf(
            R.id.nav_configuration,
            R.id.nav_group,
            R.id.nav_route,
            R.id.nav_tailscale,
            R.id.nav_tailcat,
            R.id.nav_nebula,
            R.id.nav_settings,
            R.id.nav_logcat,
            R.id.nav_connections,
            R.id.nav_tools,
            R.id.nav_backup,
            R.id.nav_local_api,
            R.id.nav_about,
        )
    }
}
