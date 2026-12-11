package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
abstract class ComposeToolbarFragment : ToolbarFragment() {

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
        val applyBar = (activity as? MainActivity)?.applyBarReach ?: MutableStateFlow(0)
        setContent {
            NekoTheme {
                // The scaffold keeps the navigation bar clear, and the room on top of it.
                val nav = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                val applyBarRoom = with(LocalDensity.current) { applyBar.collectAsState().value.toDp() } - nav
                val bottomRoom = maxOf(if (bottomBar) dimensionResource(R.dimen.bottom_bar_room) else 0.dp, applyBarRoom)
                val up = if (pushed) ({ (requireActivity() as MainActivity).pop() }) else null
                CompositionLocalProvider(LocalScreenUp provides up) { Screen(bottomRoom) }
            }
        }
    }

    private var builtWithBottomBar: Boolean? = null

    // Read when the screen is built: a screen kept alive meanwhile is built anew once it changed.
    override fun current() = builtWithBottomBar.let { it == null || it == showsBottomBar }

    /**
     * Whether the connect button and the stats bar show over this screen: on the drawer's screens while the user wants
     * them there.
     */
    protected open val showsBottomBar get() = DataStore.showBottomBar

    // Steps of screen-local state that Back undoes, newest last; state, so the shell knows ahead what Back will do.
    private val backSteps = mutableStateListOf<() -> Unit>()

    override val hasBackStep get() = backSteps.isNotEmpty()

    override fun onBackPressed(): Boolean {
        val step = backSteps.lastOrNull() ?: return false
        step()
        return true
    }

    /**
     * While [enabled], Back runs [onBack], such as closing a search or a selection, instead of leaving the screen. Not
     * Compose's BackHandler: [MainActivity] decides in one place what Back does, and so what its gesture previews.
     */
    @Composable
    protected fun ScreenBackHandler(enabled: Boolean, onBack: () -> Unit) {
        val current by rememberUpdatedState(onBack)
        DisposableEffect(enabled) {
            val step = { current() }
            if (enabled) backSteps += step
            onDispose { backSteps -= step }
        }
    }

    // The View toolbar, glass bars and list padding of ToolbarFragment do not apply: NekoScaffold draws its own.
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) = Unit

    protected fun openDrawer() = (requireActivity() as MainActivity).openDrawer()
}
