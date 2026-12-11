package xyz.nekobyte.nekobox.ui.compose

import androidx.compose.foundation.lazy.grid.LazyGridLayoutInfo
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Dragging cells of a lazy grid into new places, across columns too: [ListReorder] for a grid. The cell whose key is
 * [dragged] follows the finger by [offset]; it takes the place of the cell of [cellType] its middle is over at once
 * ([onMove] with both keys, false when it refuses), so a drop right after commits the move.
 * Held at the top or bottom of the grid in view, the grid scrolls frame by frame.
 */
@Stable
class GridReorder internal constructor(
    private val grid: LazyGridState,
    private val scope: CoroutineScope,
    private val cellType: Any,
    private val onMove: (Long, Long) -> Boolean,
) {
    var dragged by mutableStateOf<Any?>(null)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    private var following: Job? = null
    private var movedIn: LazyGridLayoutInfo? = null

    fun start(key: Any) {
        dragged = key
        offset = Offset.Zero
        movedIn = null
    }

    fun stop() {
        dragged = null
        offset = Offset.Zero
    }

    fun dragBy(by: Offset) {
        offset += by
        cross()
        if (following?.isActive == true) return
        following = scope.launch {
            while (dragged != null) {
                withFrameNanos {}
                if (grid.layoutInfo === movedIn || cross()) continue
                if (!scrollAtEdge()) break
            }
        }
    }

    // The dragged cell takes the place of the cell its middle is over. False when it did not move.
    private fun cross(): Boolean {
        val layout = grid.layoutInfo
        if (layout === movedIn) return false
        val current = layout.visibleItemsInfo.firstOrNull { it.key == dragged } ?: return false
        val middleX = current.offset.x + offset.x + current.size.width / 2
        val middleY = current.offset.y + offset.y + current.size.height / 2
        val target = layout.visibleItemsInfo.firstOrNull {
            it.key != dragged && it.contentType == cellType &&
                middleX >= it.offset.x && middleX < it.offset.x + it.size.width &&
                middleY >= it.offset.y && middleY < it.offset.y + it.size.height
        } ?: return false
        val firstIndex = grid.firstVisibleItemIndex
        val firstOffset = grid.firstVisibleItemScrollOffset
        if (!onMove(current.key as Long, target.key as Long)) return false
        // The grid keeps its first item in place: moving that one would carry the view with it.
        if (current.index == firstIndex || target.index == firstIndex) scope.launch { grid.scrollToItem(firstIndex, firstOffset) }
        // The finger keeps the cell where it is. In one column a cell moved down ends where the target ended (cells can
        // differ in height); otherwise it stands where the target stood.
        val down = target.offset.x == current.offset.x && target.index > current.index
        val landing = if (down) target.offset.y + target.size.height - current.size.height else target.offset.y
        offset += Offset((current.offset.x - target.offset.x).toFloat(), (current.offset.y - landing).toFloat())
        movedIn = layout
        return true
    }

    private fun scrollAtEdge(): Boolean {
        val layout = grid.layoutInfo
        val current = layout.visibleItemsInfo.firstOrNull { it.key == dragged } ?: return false
        val top = current.offset.y + offset.y
        val start = layout.viewportStartOffset + layout.beforeContentPadding
        val end = layout.viewportEndOffset - layout.afterContentPadding
        val edge = when {
            top < start -> top - start
            top + current.size.height > end -> top + current.size.height - end
            else -> 0f
        }
        if (edge == 0f) return false
        val scrolled = grid.dispatchRawDelta(edge.coerceIn(-MAX_EDGE_SCROLL, MAX_EDGE_SCROLL))
        offset += Offset(0f, scrolled)
        return scrolled != 0f
    }
}

/** The cell [reorder] drags, lifted above the others and moved by the finger. */
fun Modifier.lifted(reorder: GridReorder): Modifier = zIndex(1f).graphicsLayer {
    translationX = reorder.offset.x
    translationY = reorder.offset.y
}

/** A [GridReorder] for [grid], whose movable cells have the content type [cellType] and Long keys. */
@Composable
fun rememberGridReorder(grid: LazyGridState, cellType: Any, onMove: (Long, Long) -> Boolean): GridReorder {
    val scope = rememberCoroutineScope()
    val move by rememberUpdatedState(onMove)
    return remember(grid) { GridReorder(grid, scope, cellType) { id, to -> move(id, to) } }
}

private const val MAX_EDGE_SCROLL = 40f
