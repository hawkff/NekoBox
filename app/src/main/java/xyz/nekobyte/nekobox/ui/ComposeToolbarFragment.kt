package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.fragment.app.Fragment
import androidx.navigationevent.compose.NavigationEventState
import kotlinx.coroutines.flow.MutableStateFlow
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ui.compose.LocalScreenUp
import xyz.nekobyte.nekobox.ui.compose.NekoTheme

/**
 * A screen of the main window drawn in Compose, a destination of [MainActivity]'s back stack like the View screens. Its
 * bar's button opens the drawer, or goes back up when it was pushed on another screen; Back goes through [MainActivity]
 * as for every screen: an open drawer closes, then the screen's own state ([ScreenBackHandler]) takes it, then the back
 * stack; and its content keeps clear of the connect button and the stats bar while they show over it.
 */
abstract class ComposeToolbarFragment : Fragment() {

    /** The screen's title in its top bar. */
    abstract val title: Int

    /**
     * The screen, its top bar included: [NekoScaffold] with [openDrawer] for the bar's button and [bottomRoom] for what
     * floats over the screen's bottom.
     */
    @Composable
    abstract fun Screen(bottomRoom: Dp)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View = ComposeView(requireContext()).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        // Before Android 11 a view that consumes the window insets ends their dispatch: the drawer after it would get none.
        consumeWindowInsets = false
        val bottomBar = showsBottomBar
        builtWithBottomBar = bottomBar
        // While Home's Apply bar shows, the screen ends above it too.
        val shell = activity as? MainActivity
        val applyBar = shell?.applyBarReach ?: MutableStateFlow(0)
        // Observe what the list actually moved here: the View bridge to the shell loses the consumed distance.
        val scrolls = if (shell == null || !bottomBar) {
            null
        } else {
            object : NestedScrollConnection {
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    if (consumed.y != 0f && shell.currentScreen() === this@ComposeToolbarFragment) {
                        val room = shell.bottomRoom
                        room.orbScroll.onScroll(consumed.y, room.state, applyBar.value > 0)
                    }
                    return Offset.Zero
                }
            }
        }
        setContent {
            NekoTheme {
                // The scaffold keeps the navigation bar clear, and the room on top of it.
                val nav = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                val applyBarRoom = with(LocalDensity.current) { applyBar.collectAsState().value.toDp() } - nav
                val bottomRoom = maxOf(if (bottomBar) dimensionResource(R.dimen.bottom_bar_room) else 0.dp, applyBarRoom)
                val up = if (pushed) ({ (requireActivity() as MainActivity).pop() }) else null
                CompositionLocalProvider(LocalScreenUp provides up) {
                    if (scrolls == null) {
                        Screen(bottomRoom)
                    } else {
                        Box(Modifier.nestedScroll(scrolls), propagateMinConstraints = true) { Screen(bottomRoom) }
                    }
                }
            }
        }
    }

    /** Whether the shell pushed this screen on another (Destination.parent): its bar's button goes back up. */
    val pushed get() = arguments?.getBoolean(PUSHED) == true

    /** A wide swipe can open the drawer or go back on a child screen unless a tab or search owns it. */
    internal open val canSwipeOpenDrawer get() = true

    /** Whether this screen stays, hidden and paused, while another shows, so coming back to it is instant. */
    open val keepsAlive get() = false

    private var builtWithBottomBar: Boolean? = null

    /**
     * Whether the settings this screen reads once, when built, still have the values it was built with. Read when the
     * screen is built: a screen kept alive meanwhile is built anew once they changed.
     */
    open fun current() = builtWithBottomBar.let { it == null || it == showsBottomBar }

    /**
     * Whether the connect button and the stats bar show over this screen: on the drawer's screens while the user wants
     * them there.
     */
    protected open val showsBottomBar get() = DataStore.showBottomBar

    // Steps of screen-local state that Back undoes, newest last; state, so the shell knows ahead what Back will do.
    private class ScreenStep(val preview: NavigationEventState<*>?, val run: () -> Unit)
    private val backSteps = mutableStateListOf<ScreenStep>()
    internal val backPreview get() = backSteps.lastOrNull()?.preview

    /** Whether Back now undoes state of this screen's own ([onBackPressed]) before it leaves; read as Compose state. */
    val hasBackStep get() = backSteps.isNotEmpty()

    fun onBackPressed(): Boolean {
        val step = backSteps.lastOrNull() ?: return false
        step.run()
        return true
    }

    /**
     * While [enabled], Back runs [onBack], such as closing a search or a selection, instead of leaving the screen. Not
     * Compose's BackHandler: [MainActivity] decides in one place what Back does, and so what its gesture previews.
     */
    @Composable
    protected fun ScreenBackHandler(enabled: Boolean, preview: NavigationEventState<*>? = null, onBack: () -> Unit) {
        val current by rememberUpdatedState(onBack)
        DisposableEffect(enabled, preview) {
            val step = ScreenStep(preview) { current() }
            if (enabled) backSteps += step
            onDispose { backSteps -= step }
        }
    }

    protected fun openDrawer() = (requireActivity() as MainActivity).openDrawer()

    companion object {
        /** The argument that marks a screen [pushed]. */
        const val PUSHED = "pushed"
    }
}
