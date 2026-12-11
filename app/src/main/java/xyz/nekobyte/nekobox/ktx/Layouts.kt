package xyz.nekobyte.nekobox.ktx

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View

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
