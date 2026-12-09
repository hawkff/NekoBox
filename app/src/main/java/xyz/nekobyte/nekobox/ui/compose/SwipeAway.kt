package xyz.nekobyte.nekobox.ui.compose

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job

/** While [enabled], a swipe toward the start takes the row away, as Home's rows go. */
@Composable
fun SwipeAway(enabled: Boolean, onSwiped: () -> Unit, modifier: Modifier, content: @Composable () -> Unit) {
    if (!enabled) return Box(modifier) { content() }
    // Toward the start: left, or right in a right-to-left language.
    val toStart = if (LocalLayoutDirection.current == LayoutDirection.Rtl) 1f else -1f
    var width by remember { mutableFloatStateOf(0f) }
    // Set as each move comes, not in a coroutine of its own: one still queued at the release would cancel the release's
    // animation and leave the row half moved and not removed.
    var offset by remember { mutableFloatStateOf(0f) }
    // The release's animation, which a new drag stops: the finger takes the row from where it is.
    var settling by remember { mutableStateOf<Job?>(null) }
    Box(
        modifier
            .onSizeChanged { width = it.width.toFloat() }
            .draggable(
                rememberDraggableState { delta -> offset = (offset + delta).let { if (toStart < 0) it.coerceAtMost(0f) else it.coerceAtLeast(0f) } },
                Orientation.Horizontal,
                onDragStarted = { settling?.cancel() },
                onDragStopped = { velocity ->
                    settling = currentCoroutineContext().job
                    if (offset * toStart > width / 2 || velocity * toStart > SWIPE_VELOCITY) {
                        animate(offset, toStart * width, animationSpec = tween(EXIT_SWIPE)) { value, _ -> offset = value }
                        onSwiped()
                        offset = 0f
                    } else {
                        animate(offset, 0f) { value, _ -> offset = value }
                    }
                },
            )
            .graphicsLayer { translationX = offset },
    ) { content() }
}

private const val SWIPE_VELOCITY = 1500f
private const val EXIT_SWIPE = 150
