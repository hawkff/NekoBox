package xyz.nekobyte.nekobox.widget

import com.google.android.material.snackbar.Snackbar
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.ThemedActivity

/**
 * @param activity ThemedActivity.
 * //@param view The view to find a parent from.
 * @param undo Callback for undoing removals.
 * @param commit Callback for committing removals.
 * @tparam T Item type.
 */
class UndoSnackbarManager<in T>(
    private val activity: ThemedActivity,
    private val callback: Interface<T>,
) {

    interface Interface<in T> {
        fun undo(actions: List<Pair<Int, T>>)
        fun commit(actions: List<Pair<Int, T>>)
    }

    private val recycleBin = ArrayList<Pair<Int, T>>()
    private val removedCallback = object : Snackbar.Callback() {
        override fun onDismissed(transientBottomBar: Snackbar?, event: Int) {
            if (last === transientBottomBar && event != DISMISS_EVENT_ACTION) {
                last = null
                callback.commit(recycleBin)
                recycleBin.clear()
            }
        }
    }

    private var last: Snackbar? = null

    /** Whether removals wait for their Undo: another snackbar now would take its place and commit them. */
    val waiting get() = last != null

    fun remove(items: Collection<Pair<Int, T>>) {
        recycleBin.addAll(items)
        val count = recycleBin.size
        activity.snackbar(activity.resources.getQuantityString(R.plurals.removed, count, count))
            .apply {
                addCallback(removedCallback)
                setAction(R.string.undo) {
                    last = null
                    callback.undo(recycleBin.reversed())
                    recycleBin.clear()
                }
                last = this
                show()
            }
    }

    fun remove(vararg items: Pair<Int, T>) = remove(items.toList())

    fun flush() = last?.dismiss()

    /** Commits the removals waiting for undo now, instead of when the snackbar has gone. */
    fun commitNow() {
        val snackbar = last ?: return
        last = null
        callback.commit(recycleBin.toList())
        recycleBin.clear()
        snackbar.dismiss()
    }
}
