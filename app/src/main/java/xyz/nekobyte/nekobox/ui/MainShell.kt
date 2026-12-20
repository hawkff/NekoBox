package xyz.nekobyte.nekobox.ui

import android.content.Intent
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.EaseInExpo
import androidx.compose.animation.core.EaseOutExpo
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.scene.rememberNavigationEventState
import androidx.navigation3.scene.rememberSceneState
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.compose.NavigationBackHandler
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.animationsOn
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.ui.compose.LocalGlassHost
import xyz.nekobyte.nekobox.ui.compose.glassSheet
import xyz.nekobyte.nekobox.ui.compose.rememberGlassHost
import xyz.nekobyte.nekobox.widget.glass.Glass
import kotlin.math.abs

/** What Back does, the first that applies: close the drawer, undo the screen's own state, pop the back stack, leave. */
enum class BackStep { DRAWER, SCREEN, POP, LEAVE }

/** What Back does with the drawer open or not, the screen holding state of its own or not, and [stackSize] destinations. */
fun backStepOf(drawerOpen: Boolean, screenHasStep: Boolean, stackSize: Int) = when {
    drawerOpen -> BackStep.DRAWER
    screenHasStep -> BackStep.SCREEN
    stackSize > 1 -> BackStep.POP
    else -> BackStep.LEAVE
}

/**
 * The main window: the drawer over [content], which holds the destinations and the Apply bar, and the connect button and
 * the stats bar ([BottomRoom]) over it. Back runs one step of [BackStep]: the drawer's own handler closes it, the back
 * stack's pops ([Destinations]), the others are here; only one is enabled at a time, so the gesture previews the step
 * that runs. With liquid glass one host serves the window ([LocalGlassHost]): the screen on show records it, and its
 * bars, the connect button, the stats bar and the drawer show it; the drawer reaches over all of it while it is out.
 */
@Composable
internal fun MainShell(shell: MainActivity, content: @Composable () -> Unit) {
    val drawer = shell.drawerState
    val glass = rememberGlassHost()
    remember(glass, drawer) {
        shell.shellGlass = glass
        glass?.frost?.apply {
            recorder = { shell.backStack.last() }
            whole = { drawer.currentValue == DrawerValue.Open || drawer.targetValue == DrawerValue.Open || drawer.isAnimationRunning }
        }
    }
    LaunchedEffect(drawer) {
        shell.drawerMoves.receiveAsFlow().collectLatest { if (it == DrawerValue.Open) drawer.open() else drawer.close() }
    }
    val step = shell.backStep
    val screen = shell.currentScreen()
    val preview = screen?.backPreview
    if (preview != null) {
        NavigationBackHandler(preview, isBackEnabled = step == BackStep.SCREEN) { screen.onBackPressed() }
    } else {
        BackHandler(step == BackStep.SCREEN) { shell.currentScreen()?.onBackPressed() }
    }
    // Where the platform puts the task back itself, it does so with its own Back preview, the launcher's.
    BackHandler(step == BackStep.LEAVE && !shell.leavesByPlatform) { shell.moveTaskToBack(true) }
    ModalNavigationDrawer(
        drawerContent = {
            val context = LocalContext.current
            val sheet = if (glass != null) {
                val tint = remember(context) { Color(Glass.surfaceTint(context)) }
                Modifier.glassSheet(glass, tint)
            } else {
                Modifier
            }
            ModalDrawerSheet(
                drawer,
                sheet.testTag(DRAWER),
                drawerShape = if (glass != null) RectangleShape else DrawerDefaults.shape,
                drawerContainerColor = if (glass != null) Color.Transparent else DrawerDefaults.modalContainerColor,
                // The words of the flat sheet's, over the glass too.
                drawerContentColor = contentColorFor(DrawerDefaults.modalContainerColor),
                drawerTonalElevation = if (glass != null) 0.dp else DrawerDefaults.ModalDrawerElevation,
            ) {
                // Closed, the items stay built but out of reach of TalkBack, as the View drawer's were.
                val hidden = drawer.isClosed && drawer.targetValue == DrawerValue.Closed
                if (shell.drawerBuilt || drawer.targetValue == DrawerValue.Open) DrawerItems(shell, if (hidden) Modifier.clearAndSetSemantics {} else Modifier)
            }
        },
        drawerState = drawer,
        // Material handles closing. Opening must share horizontal drags with the pager and removable rows.
        gesturesEnabled = drawer.isOpen,
    ) {
        Box(Modifier.fillMaxSize().swipeToNavigate(shell, LocalLayoutDirection.current)) {
            CompositionLocalProvider(LocalGlassHost provides glass, content = content)
            BottomRoom(shell.bottomRoom, glass, shell::connectOrStop, Modifier.align(Alignment.BottomCenter))
        }
    }
}

// A drawer destination sits on Home. Only deeper entries and pages inside Settings go back.
private fun MainActivity.swipesBack(screen: ComposeToolbarFragment) = backStack.size > 2 || (screen is SettingsFragment && screen.hasBackStep)

// Decide at down so a pager reaching its first tab can't also trigger navigation.
private fun Modifier.swipeToNavigate(shell: MainActivity, direction: LayoutDirection) = pointerInput(shell, direction) {
    val input = DirectNavigationEventInput()
    val dispatcher = shell.navigationEventDispatcher
    dispatcher.addInput(input)
    try {
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            val screen = shell.currentScreen() ?: return@awaitEachGesture
            if (!screen.canSwipeOpenDrawer || !shell.drawerState.isClosed || shell.drawerState.isAnimationRunning) return@awaitEachGesture
            val back = shell.swipesBack(screen)
            navigationDrag(
                down,
                direction,
                back,
                PointerEventPass.Initial,
                input.takeIf { back && shell.animationsOn() },
                valid = { shell.currentScreen() === screen && screen.canSwipeOpenDrawer && shell.swipesBack(screen) == back && !shell.drawerOpen },
            ) {
                if (back) input.backCompleted() else shell.openDrawer()
            }
        }
    } finally {
        dispatcher.removeInput(input)
    }
}

// Separate windows have no drawer or NavDisplay. Give text fields and other children first claim on a drag.
@Composable
internal fun Modifier.swipeBack(onBack: () -> Unit): Modifier {
    val direction = LocalLayoutDirection.current
    val current by rememberUpdatedState(onBack)
    return pointerInput(direction) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            navigationDrag(down, direction, true, PointerEventPass.Main) { current() }
        }
    }
}

private suspend fun AwaitPointerEventScope.navigationDrag(
    down: PointerInputChange,
    direction: LayoutDirection,
    back: Boolean,
    pass: PointerEventPass,
    input: DirectNavigationEventInput? = null,
    valid: () -> Boolean = { true },
    complete: () -> Unit,
) {
    val rtl = direction == LayoutDirection.Rtl
    val edge = if (rtl) NavigationEvent.EDGE_RIGHT else NavigationEvent.EDGE_LEFT
    val distance = if (back) minOf(144.dp.toPx(), size.width * 0.3f) else minOf(64.dp.toPx(), size.width * 0.2f)
    var dragging = false
    var preview = false
    try {
        while (true) {
            val change = awaitPointerEvent(pass).changes.singleOrNull() ?: return
            if (change.id != down.id || change.isConsumed) return
            val delta = change.position - down.position
            val dx = if (rtl) -delta.x else delta.x
            if (!dragging) {
                if (!change.pressed || change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) return
                if (delta.getDistance() <= viewConfiguration.touchSlop) continue
                if (dx <= abs(delta.y)) return
                dragging = true
                if (input != null) {
                    input.backStarted(NavigationEvent(swipeEdge = edge))
                    preview = true
                }
            }
            change.consume()
            if (!valid()) return
            if (!change.pressed) {
                if (dx >= distance && dx > abs(delta.y)) {
                    preview = false
                    complete()
                }
                return
            }
            input?.backProgressed(NavigationEvent(swipeEdge = edge, progress = (dx / size.width).coerceIn(0f, 1f)))
        }
    } finally {
        // Short drag, reversed drag, extra pointer or Android taking the gesture.
        if (preview) input?.backCancelled()
    }
}

/** The drawer's items in their sections, the screen on show (or the one it is pushed on) selected. */
@Composable
private fun DrawerItems(shell: MainActivity, modifier: Modifier = Modifier) {
    val top = shell.backStack.last()
    val selected = top.parent ?: top
    val context = LocalContext.current
    // As the View drawer: the checked item in the palette's accent over a 16 % fill of it, the others in the text color.
    val accent = remember(context) { Color(context.getColorAttr(R.attr.navSelectedColor)) }
    val text = remember(context) { Color(context.getColorAttr(android.R.attr.textColorPrimary)) }
    val colors = NavigationDrawerItemDefaults.colors(
        selectedContainerColor = accent.copy(alpha = 0.16f),
        selectedIconColor = accent,
        selectedTextColor = accent,
        unselectedIconColor = text,
        unselectedTextColor = text,
    )
    val shape = RoundedCornerShape(dimensionResource(R.dimen.nav_item_corner_radius))

    @Composable
    fun Item(@StringRes label: Int, @DrawableRes icon: Int, isSelected: Boolean, onClick: () -> Unit) = NavigationDrawerItem(
        label = { Text(stringResource(label)) },
        selected = isSelected,
        onClick = onClick,
        modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
        icon = { Icon(painterResource(icon), null) },
        shape = shape,
        colors = colors,
    )

    // The screen on show has its icon filled, where the icon has a filled form.
    @Composable
    fun DestinationItem(destination: Destination, @StringRes label: Int, @DrawableRes icon: Int, @DrawableRes filled: Int = icon) = Item(label, if (destination == selected) filled else icon, destination == selected) { shell.show(destination) }

    @Composable
    fun Heading(@StringRes label: Int) = Text(
        stringResource(label),
        Modifier.padding(start = 28.dp, end = 28.dp, top = 16.dp, bottom = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
    )

    Column(modifier.verticalScroll(rememberScrollState())) {
        Spacer(Modifier.height(12.dp))
        DestinationItem(Destination.Home, R.string.menu_home, R.drawable.ic_home, R.drawable.ic_home_filled)
        DestinationItem(Destination.Proxies, R.string.menu_proxies, R.drawable.ic_vpn_lock)
        DestinationItem(Destination.Groups, R.string.menu_group, R.drawable.ic_lists)
        Item(R.string.menu_route, R.drawable.ic_alt_route, selected == Destination.Routing) { shell.showRouting(options = true) }
        DestinationItem(Destination.Dns, R.string.cag_dns, R.drawable.ic_dns)
        DestinationItem(Destination.Firewall, R.string.firewall_title, R.drawable.ic_security)
        Heading(R.string.drawer_networks)
        DestinationItem(Destination.Tailscale, R.string.tailscale, R.drawable.ic_router, R.drawable.ic_router_filled)
        DestinationItem(Destination.Tailcat, R.string.action_tailcat, R.drawable.ic_computer, R.drawable.ic_computer_filled)
        DestinationItem(Destination.Nebula, R.string.nebula, R.drawable.ic_hub, R.drawable.ic_hub_filled)
        Heading(R.string.menu_tools)
        DestinationItem(Destination.Diagnostics, R.string.diagnostics, R.drawable.ic_build, R.drawable.ic_build_filled)
        // Its own screen, not a destination of the main window.
        Item(R.string.share_connection, R.drawable.ic_share, false) {
            shell.closeDrawer()
            shell.startActivity(Intent(shell, ShareConnectionActivity::class.java))
        }
        DestinationItem(Destination.Backup, R.string.backup, R.drawable.ic_settings_backup_restore)
        HorizontalDivider(Modifier.padding(horizontal = 28.dp, vertical = 8.dp))
        DestinationItem(Destination.Settings, R.string.settings, R.drawable.ic_settings, R.drawable.ic_settings_filled)
        DestinationItem(Destination.About, R.string.menu_about, R.drawable.ic_info, R.drawable.ic_info_filled)
        Spacer(Modifier.height(12.dp))
    }
}

/**
 * The back stack's destinations, each its fragment. A drawer switch fades through, as the View drawer did; a screen
 * pushed on another slides in from the end and back out to it, exits faster than enters. The predictive Back gesture
 * previews the pop that runs.
 */
@Composable
internal fun Destinations(shell: MainActivity) {
    val entries = rememberDecoratedNavEntries(shell.backStack, entryProvider = { destination ->
        NavEntry(destination, contentKey = destination) { DestinationFragment(shell, it) }
    })
    val scenes = rememberSceneState(entries, listOf(SinglePaneSceneStrategy()), onBack = shell::pop)
    val navigation = rememberNavigationEventState(scenes)
    NavigationBackHandler(navigation, isBackEnabled = shell.backStep == BackStep.POP, onBackCompleted = shell::pop)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    NavDisplay(
        scenes,
        navigation,
        transitionSpec = { forward(initialState.key, targetState.key, rtl) },
        popTransitionSpec = { backward(initialState.key, targetState.key, rtl) },
        predictivePopTransitionSpec = {
            if (targetState.key == Destination.Settings || (initialState.key as Destination).parent == targetState.key) {
                settingsSwipe(rtl)
            } else {
                backward(initialState.key, targetState.key, rtl)
            }
        },
    )
}

/**
 * Whether the screen of this NavDisplay entry is on its way out and its fade has brought it to nothing: the fade's
 * alpha as the transition animates it, also when a second Back hands an unfinished fade on.
 */
@Composable
internal fun rememberFadedOut(): State<Boolean> {
    val visibility = LocalNavAnimatedContentScope.current.transition
    return remember(visibility) {
        derivedStateOf {
            // shortcut: found by Compose's label for its built-in fade; were it renamed, the screen just draws on as before.
            visibility.targetState == EnterExitState.PostExit && visibility.animations.any { it.label == BUILT_IN_FADE && it.value == 0f }
        }
    }
}

private const val BUILT_IN_FADE = "Built-in alpha"

internal fun forward(from: Any, to: Any, rtl: Boolean) = if ((to as Destination).parent == from) slide(rtl, back = false) else fadeThrough()

internal fun backward(from: Any, to: Any, rtl: Boolean) = if ((from as Destination).parent == to) slide(rtl, back = true) else fadeThrough()

// The last screen goes quickly, then the next one fades in, settling from slightly small.
private fun fadeThrough(): ContentTransform = (
    fadeIn(tween(FADE_THROUGH_IN, FADE_THROUGH_OUT, EaseOutExpo)) +
        scaleIn(tween(FADE_THROUGH_IN, FADE_THROUGH_OUT, EaseOutExpo), initialScale = 0.92f)
    ) togetherWith fadeOut(tween(FADE_THROUGH_OUT, easing = EaseInExpo))

// Navigation 3 seeks both layers with the finger and animates the remaining distance on release.
internal fun settingsSwipe(rtl: Boolean): ContentTransform {
    val sign = if (rtl) -1 else 1
    val timing = tween<IntOffset>(SWIPE_BACK, easing = LinearEasing)
    return slideInHorizontally(timing) { -sign * it / 6 } togetherWith slideOutHorizontally(timing) { sign * it }
}

internal fun slide(rtl: Boolean, back: Boolean): ContentTransform {
    val direction = (if (rtl) -1 else 1) * (if (back) -1 else 1)
    return (slideInHorizontally(tween(SLIDE_IN)) { direction * it / 8 } + fadeIn(tween(SLIDE_IN))) togetherWith
        (slideOutHorizontally(tween(SLIDE_OUT)) { -direction * it / 8 } + fadeOut(tween(SLIDE_OUT)))
}

/** [destination]'s fragment in its container, which the activity keeps, so a fragment that keeps alive keeps its view. */
@Composable
private fun DestinationFragment(shell: MainActivity, destination: Destination) {
    val container = remember(shell, destination) { shell.containerOf(destination) }
    // The screen records the window's glass beneath its bars (NekoScaffold) while it shows.
    val shellGlass = LocalGlassHost.current
    val glass = remember(shellGlass, destination) { shellGlass?.recordedBy(destination) }
    // On its way out, faded out before the next screen is in: not drawn from then on, where its glass would still be
    // rendered on every frame the next one moves the frost. Back, or a Back gesture let go of, brings it back drawn.
    val faded = rememberFadedOut()
    // A sliding child needs an opaque surface so the page underneath doesn't show through its text.
    val surface = if (destination.parent != null || (shell.backStack.getOrNull(1) == Destination.Settings && destination != Destination.Settings)) {
        Modifier.background(MaterialTheme.colorScheme.background)
    } else {
        Modifier
    }
    CompositionLocalProvider(LocalGlassHost provides glass) {
        AndroidView(
            { context ->
                FrameLayout(context).apply {
                    (container.parent as? FrameLayout)?.removeView(container)
                    addView(container)
                }
            },
            Modifier.fillMaxSize().then(surface).drawWithContent { if (!faded.value) drawContent() },
            onRelease = { it.removeAllViews() },
        )
    }
    // A screen built anew while it shows (MainActivity.show) leaves and comes back as a new one.
    DisposableEffect(shell, destination, shell.hostingOf(destination)) {
        val fragment = shell.attach(destination)
        onDispose { shell.detach(destination, fragment) }
    }
    // Previewed under the top by the Back gesture it is only started; it resumes once it is on top.
    val onTop = shell.backStack.last() == destination
    LaunchedEffect(onTop) { if (onTop) shell.resumeOnTop(destination) }
}

private const val FADE_THROUGH_OUT = 60
private const val FADE_THROUGH_IN = 140
private const val SLIDE_IN = 220
private const val SLIDE_OUT = 150
private const val SWIPE_BACK = 320

/** Test tag of the drawer's sheet. */
const val DRAWER = "drawer"
