package xyz.nekobyte.nekobox.ui.compose

import android.content.Context
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.rememberNestedScrollInteropConnection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.ktx.resolveStyle

/**
 * A drawer screen: its top bar with the drawer button and title, and the content below it. With liquid glass the
 * content fills the screen and scrolls beneath the floating bar, as the View screens did. The content
 * gets the padding that keeps it clear of the bar, the navigation bar and, above that, the shell's [bottomRoom] (the
 * connect button and the stats bar, when they show over this screen); it scrolls into that padding. [pinned] rides
 * under the bar, as part of it, and its panes are glass too: the content's padding keeps clear of it as well.
 * [liveGlass] false keeps the glass flat, as the screens of their own window have it: live glass is for the drawer's
 * screens.
 */
@Composable
fun NekoScaffold(
    title: String,
    onOpenDrawer: () -> Unit,
    bottomRoom: Dp,
    // A back arrow in place of the drawer button, for a page inside the screen or a screen pushed on another
    // ([LocalScreenUp]); [upIcon] draws it otherwise, as an editor's close.
    onUp: (() -> Unit)? = LocalScreenUp.current,
    upIcon: Int = R.drawable.ic_arrow_back,
    upDescription: String = stringResource(androidx.appcompat.R.string.abc_action_bar_up_description),
    // In place of the title, such as a search field.
    titleContent: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.(GlassHost?) -> Unit = {},
    pinned: (@Composable (GlassHost?) -> Unit)? = null,
    liveGlass: Boolean = true,
    content: @Composable (PaddingValues) -> Unit,
) {
    val context = LocalContext.current
    val colors = remember(context) { BarColors.of(context) }
    val barHeight = with(LocalDensity.current) { remember(context) { context.actionBarSize() }.toDp() }
    val top = WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top)
    // The shell lifts the connect button and the stats bar above the navigation bar, so the room comes on top of it.
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + bottomRoom
    // In the main window the shell's glass, which this screen records while it shows; a window of its own makes its own.
    val shell = LocalGlassHost.current
    val glass = if (liveGlass && shell != null) shell else rememberGlassHost(liveGlass)
    // The stats bar slides away while the content scrolls, as it does over the View screens.
    val scrolling = Modifier.nestedScroll(rememberNestedScrollInteropConnection())
    if (glass == null) {
        Column(Modifier.fillMaxSize()) {
            TopBar(title, onOpenDrawer, onUp, upIcon, upDescription, titleContent, actions, colors, null, Modifier.background(colors.container).windowInsetsPadding(top).height(barHeight).testTag(APP_BAR))
            pinned?.invoke(null)
            Box(scrolling.weight(1f)) { content(PaddingValues(bottom = bottom)) }
        }
        return
    }
    val statusBar = top.asPaddingValues().calculateTopPadding()
    val fade = dimensionResource(R.dimen.glass_edge_fade)
    // The bar's panes and the pinned ones lie in the band, which draws their frost with its own.
    val band = remember(glass) { glass.withBandPanes() }
    val bar = @Composable {
        Column(Modifier.fillMaxWidth().glassBand(band, fade).testTag(GLASS_BAR).padding(top = statusBar, bottom = fade)) {
            // Floating, the bar keeps its button's pane off the screen edge.
            TopBar(title, onOpenDrawer, onUp, upIcon, upDescription, titleContent, actions, colors, band, Modifier.height(barHeight).padding(horizontal = 8.dp))
            pinned?.invoke(band)
        }
    }
    val page = @Composable { solid: Dp ->
        Box(scrolling.fillMaxSize().glassContent(glass, reach = solid + fade)) { content(PaddingValues(top = solid, bottom = bottom)) }
    }
    // The bar is measured first, whole however tall the pinned part is, so the content keeps clear of it in the same pass.
    SubcomposeLayout(Modifier.fillMaxSize()) { constraints ->
        val barPlaced = subcompose(GLASS_BAR, bar).single().measure(Constraints(maxWidth = constraints.maxWidth))
        val solid = (barPlaced.height - fade.roundToPx()).toDp()
        val pagePlaced = subcompose(SCREEN_PAGE) { page(solid) }.single().measure(constraints)
        layout(constraints.maxWidth, constraints.maxHeight) {
            pagePlaced.place(0, 0)
            barPlaced.place(0, 0)
        }
    }
}

@Composable
private fun TopBar(
    title: String,
    onOpenDrawer: () -> Unit,
    onUp: (() -> Unit)?,
    upIcon: Int,
    upDescription: String,
    titleContent: (@Composable () -> Unit)?,
    actions: @Composable RowScope.(GlassHost?) -> Unit,
    colors: BarColors,
    glass: GlassHost?,
    modifier: Modifier = Modifier,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (onUp != null) {
            BarButton(upIcon, upDescription, onUp, colors.icon, glass)
        } else {
            BarButton(R.drawable.ic_menu, stringResource(R.string.open_menu), onOpenDrawer, colors.icon, glass)
        }
        Spacer(Modifier.width(4.dp))
        Box(Modifier.weight(1f)) {
            CompositionLocalProvider(LocalContentColor provides colors.title) {
                titleContent?.invoke() ?: Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        CompositionLocalProvider(LocalContentColor provides colors.icon) { actions(glass) }
    }
}

/** A button of the top bar. With liquid glass ([glass]) it is a pane that swells while pressed. */
@Composable
fun BarButton(icon: Int, description: String, onClick: () -> Unit, color: Color = LocalContentColor.current, glass: GlassHost? = null) {
    val interaction = remember { MutableInteractionSource() }
    val pane = if (glass != null) {
        val press by interaction.pressSwell()
        Modifier.glassPane(glass, CircleShape) { press }
    } else {
        Modifier
    }
    Box(
        Modifier.size(56.dp, 48.dp).clickable(interaction, ripple(bounded = false, radius = 24.dp), role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(48.dp).then(pane), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), description, tint = color)
        }
    }
}

/** The app bar's fill and what sits on it, as its View twin gets them through actionBarTheme. */
private class BarColors(val container: Color, val title: Color, val icon: Color) {
    companion object {
        fun of(context: Context): BarColors {
            val bar = ContextThemeWrapper(context, context.resolveStyle(R.attr.actionBarTheme))
            return BarColors(Color(context.getColorAttr(R.attr.appBarBackgroundColor)), Color(bar.getColorAttr(android.R.attr.textColorPrimary)), Color(bar.getColorAttr(R.attr.colorControlNormal)))
        }
    }
}

private fun Context.actionBarSize(): Int {
    val value = TypedValue()
    // The View app bar's height, ?attr/actionBarSize (the Material theme's, not the platform's).
    theme.resolveAttribute(R.attr.actionBarSize, value, true)
    return TypedValue.complexToDimensionPixelSize(value.data, resources.displayMetrics)
}

// The slot of the content under the glass bar.
private const val SCREEN_PAGE = "page"

// The glass buttons and connect orb swell under a finger, then settle more slowly.
@Composable
internal fun MutableInteractionSource.pressSwell(): State<Float> {
    val pressed by collectIsPressedAsState()
    return animateFloatAsState(
        if (pressed) 1f else 0f,
        if (pressed) tween(240, easing = { OVERSHOOT.getInterpolation(it) }) else tween(360, easing = { DECELERATE.getInterpolation(it) }),
        label = "press",
    )
}

private val OVERSHOOT = OvershootInterpolator(2.5f)
private val DECELERATE = DecelerateInterpolator(1.5f)

/** Goes back up from a screen the main window pushed on another, in place of its drawer button; null on the others. */
val LocalScreenUp = staticCompositionLocalOf<(() -> Unit)?> { null }

/** Test tags of the bar: solid without liquid glass, floating glass with it. */
const val APP_BAR = "app_bar"
const val GLASS_BAR = "glass_bar"
