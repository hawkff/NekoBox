package xyz.nekobyte.nekobox.ktx

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import xyz.nekobyte.nekobox.database.DataStore

class FixedLinearLayoutManager(val recyclerView: RecyclerView) : LinearLayoutManager(recyclerView.context, RecyclerView.VERTICAL, false) {

    override fun onLayoutChildren(recycler: RecyclerView.Recycler?, state: RecyclerView.State?) {
        try {
            super.onLayoutChildren(recycler, state)
        } catch (ignored: IndexOutOfBoundsException) {
        }
    }

    private var listenerDisabled = false

    override fun scrollVerticallyBy(dx: Int, recycler: RecyclerView.Recycler, state: RecyclerView.State): Int {
        if (!DataStore.showBottomBar) return super.scrollVerticallyBy(dx, recycler, state)

        // Hides the FAB once overscroll at the end leaves it covering the last item.
        val scrollRange = super.scrollVerticallyBy(dx, recycler, state)
        if (listenerDisabled) return scrollRange
        val activity = recyclerView.context as? FabContainer
        if (activity == null) {
            listenerDisabled = true
            return scrollRange
        }

        val overscroll = dx - scrollRange
        if (overscroll > 0) {
            val view =
                (
                    recyclerView.findViewHolderForAdapterPosition(findLastVisibleItemPosition())
                        ?: return scrollRange
                    ).itemView
            val itemLocation = Rect().also { view.getGlobalVisibleRect(it) }
            val fabLocation = Rect().also { activity.fabView.getGlobalVisibleRect(it) }
            if (!itemLocation.contains(fabLocation.left, fabLocation.top) && !itemLocation.contains(
                    fabLocation.right,
                    fabLocation.bottom,
                )
            ) {
                return scrollRange
            }
            if (activity.fabView.isShown) activity.hideFab()
        } else {
            /*val screen = Rect().also { activity.window.decorView.getGlobalVisibleRect(it) }
            val location = Rect().also { activity.stats.getGlobalVisibleRect(it) }
            if (screen.bottom < location.bottom) {
                return scrollRange
            }
            val height = location.bottom - location.top
            val mH = activity.stats.measuredHeight

            if (mH > height) {
                return scrollRange
            }*/

            if (!activity.fabView.isShown) activity.showFab()
        }
        return scrollRange
    }
}

private const val STILL_MS = 500L

/**
 * Runs [step] while the main thread is idle and this view's window has drawn nothing for [STILL_MS], again
 * until it returns false: deferred work in pieces that never land under a scroll, a fling or an animation.
 */
fun View.whenStill(step: () -> Boolean) {
    // An idle handler runs again only once the queue has handled a message, so it posts an empty one to come back.
    val queue = Handler(Looper.myLooper()!!)
    val wake = Runnable {}
    Looper.myQueue().addIdleHandler {
        // A view that is not attached has drawn nothing: its drawing time reads 0.
        val still = SystemClock.uptimeMillis() - drawingTime
        queue.removeCallbacks(wake)
        if (still >= STILL_MS) {
            step().also { if (it) queue.post(wake) }
        } else {
            queue.postDelayed(wake, STILL_MS - still)
            true
        }
    }
}
