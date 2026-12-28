package xyz.nekobyte.nekobox.ui.compose

import android.view.animation.OvershootInterpolator
import androidx.compose.animation.core.EaseOutExpo
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.ktx.AnimationScaleObserver
import xyz.nekobyte.nekobox.ktx.animationsOn
import kotlin.math.ceil

/**
 * Dragging rows of a lazy list into new places. The row whose key is [dragged] follows the finger by [offset]; it takes
 * the place of the neighbor of [rowType] its middle is over at once ([onMove] with both keys, which the list then lays
 * out), so a drop right after commits the move. Held at an end of the list in view, the list scrolls frame by frame, the
 * row passing the rows that scroll under it, until it is no longer at an end.
 */
@Stable
class ListReorder internal constructor(
    private val list: LazyListState,
    private val scope: CoroutineScope,
    private val rowType: Any,
    private val onMove: (Long, Long) -> Unit,
) {
    var dragged by mutableStateOf<Any?>(null)
        private set
    var offset by mutableFloatStateOf(0f)
        private set
    private var following: Job? = null

    // The layout a move was made in: until the list lays the move out, its places are the old ones.
    private var movedIn: LazyListLayoutInfo? = null

    /** The row [key] is picked up. */
    fun start(key: Any) {
        dragged = key
        offset = 0f
        movedIn = null
    }

    /** The row is let go, or the gesture ended otherwise. */
    fun stop() {
        dragged = null
        offset = 0f
    }

    fun dragBy(by: Float) {
        offset += by
        cross()
        if (following?.isActive == true) return
        following = scope.launch {
            while (dragged != null) {
                withFrameNanos {}
                // A move waits for its layout before anything is measured against it.
                if (list.layoutInfo === movedIn || cross()) continue
                if (!scrollAtEdge()) break
            }
        }
    }

    // The dragged row takes the place of the neighbor its middle is over. False when it did not move.
    private fun cross(): Boolean {
        val layout = list.layoutInfo
        if (layout === movedIn) return false
        val current = layout.visibleItemsInfo.firstOrNull { it.key == dragged } ?: return false
        val middle = current.offset + offset + current.size / 2
        val target = layout.visibleItemsInfo.firstOrNull { it.key != dragged && it.contentType == rowType && middle >= it.offset && middle < it.offset + it.size } ?: return false
        // The list keeps its first item in place: moving that one would carry the view with it.
        val firstIndex = list.firstVisibleItemIndex
        val firstOffset = list.firstVisibleItemScrollOffset
        onMove(current.key as Long, target.key as Long)
        if (current.index == firstIndex || target.index == firstIndex) scope.launch { list.scrollToItem(firstIndex, firstOffset) }
        offset += current.offset - if (target.index > current.index) target.offset + target.size - current.size else target.offset
        movedIn = layout
        return true
    }

    // At an end of the list in view, the list scrolls toward the dragged row. False when it did not scroll.
    private fun scrollAtEdge(): Boolean {
        val layout = list.layoutInfo
        val current = layout.visibleItemsInfo.firstOrNull { it.key == dragged } ?: return false
        val top = current.offset + offset
        val start = layout.viewportStartOffset + layout.beforeContentPadding
        val end = layout.viewportEndOffset - layout.afterContentPadding
        val edge = when {
            top < start -> top - start
            top + current.size > end -> top + current.size - end
            else -> 0f
        }
        if (edge == 0f) return false
        val scrolled = list.dispatchRawDelta(edge.coerceIn(-MAX_EDGE_SCROLL, MAX_EDGE_SCROLL))
        offset += scrolled
        return scrolled != 0f
    }
}

/** The row [reorder] drags, lifted above the others and moved by the finger. */
fun Modifier.lifted(reorder: ListReorder): Modifier = zIndex(1f).graphicsLayer { translationY = reorder.offset }

/** A [ListReorder] for [list], whose movable rows have the content type [rowType] and Long keys. */
@Composable
fun rememberListReorder(list: LazyListState, rowType: Any, onMove: (Long, Long) -> Unit): ListReorder {
    val scope = rememberCoroutineScope()
    val move by rememberUpdatedState(onMove)
    return remember(list) { ListReorder(list, scope, rowType) { id, to -> move(id, to) } }
}

/**
 * A card of a list, drawn as Home's profile cards are: an outline over the surface; [lit], a thicker outline in the
 * primary color over a faint tint of it, faded in after [delay] ms. While [breathing], as while work is under way for
 * it, the lit outline fades slowly to faint and back; with animations off it holds at the faint end. [onClick], read
 * out as [onClickLabel], taps it; the card gives a little under the finger, as the check button does.
 */
@Composable
fun HighlightCard(
    modifier: Modifier = Modifier,
    lit: Boolean = false,
    delay: Int = 0,
    breathing: Boolean = false,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    content: @Composable () -> Unit,
) {
    val light = animateFloatAsState(if (lit) 1f else 0f, tween(LIGHT, delay, EaseOutExpo), label = "lit")
    val strength = if (breathing) breath() else null
    val colors = MaterialTheme.colorScheme
    val litFill = lerp(colors.surface, colors.primary, TINT)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val squeeze = animateFloatAsState(if (pressed) PRESSED else 1f, if (pressed) tween(100) else tween(240) { OVERSHOOT.getInterpolation(it) }, label = "squeeze")
    Box(
        modifier.fillMaxWidth()
            .graphicsLayer {
                scaleX = squeeze.value
                scaleY = squeeze.value
            }
            // The light is read here alone: while it changes, the card is drawn again, not composed.
            .drawWithContent {
                val lightNow = light.value
                val corner = CARD_CORNER.toPx()
                drawRoundRect(lerp(colors.surface, litFill, lightNow), cornerRadius = CornerRadius(corner))
                drawContent()
                // As Modifier.border draws it: whole pixels, inside the edge.
                val stroke = ceil((1 + lightNow).dp.toPx())
                drawRoundRect(
                    lerp(colors.outlineVariant, colors.primary, lightNow * (strength?.value ?: 1f)),
                    Offset(stroke / 2, stroke / 2),
                    Size(size.width - stroke, size.height - stroke),
                    CornerRadius(corner - stroke / 2),
                    Stroke(stroke),
                )
            }
            .then(if (onClick != null) Modifier.clip(CARD_SHAPE).clickable(interaction, ripple(), onClickLabel = onClickLabel, onClick = onClick) else Modifier),
    ) { content() }
}

// How strong a breathing outline is now: full to faint and back, one way in BREATH ms. It holds while another screen
// covers this one, whose composition lives on.
@Composable
private fun breath(): State<Float>? {
    val context = LocalContext.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var enabled by remember(context) { mutableStateOf(context.animationsOn()) }
    DisposableEffect(context) {
        val observer = AnimationScaleObserver(context) { enabled = it }
        observer.attach()
        onDispose { observer.detach() }
    }
    if (!enabled) return remember { mutableFloatStateOf(FAINT) }
    if (lifecycle != Lifecycle.State.RESUMED) return null
    val breath = rememberInfiniteTransition(label = "breath")
    return breath.animateFloat(1f, FAINT, infiniteRepeatable(tween(BREATH), RepeatMode.Reverse), label = "strength")
}

private val CARD_CORNER = 10.dp
private val CARD_SHAPE = RoundedCornerShape(CARD_CORNER)
private const val PRESSED = 0.98f
private val OVERSHOOT = OvershootInterpolator()
private const val LIGHT = 220
private const val TINT = 26 / 255f
private const val BREATH = 900

/** How strong a breathing outline is at its faint end, where it holds with animations off. */
const val FAINT = 0.3f
private const val MAX_EDGE_SCROLL = 40f
