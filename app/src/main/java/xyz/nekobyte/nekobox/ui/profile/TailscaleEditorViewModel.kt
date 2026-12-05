package xyz.nekobyte.nekobox.ui.profile

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.proto.LeaseBusyException
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.TailscaleDeleteIncomplete
import xyz.nekobyte.nekobox.database.TailscaleTarget
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleResetIncomplete
import xyz.nekobyte.nekobox.fmt.tailscale.resetTailscaleIdentity
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher

/**
 * The Tailscale editor's node, its Reset identity and its Delete, all outliving a recreation of the editor: [target]
 * lives in the saved state, and a reset or a deletion runs one at a time ([busy]) in a job that leaving the editor does
 * not cancel; its outcome reaches this model while it lives. So an editor recreated at any moment, even while one is
 * under way, saves and deletes the node under its newest marker and learns how a reset or a deletion ended, and a
 * deletion confirmed in an editor that is then closed still finishes, the steps after its commit included.
 */
class TailscaleEditorViewModel(private val state: SavedStateHandle) : ViewModel() {
    /** The node the draft was loaded from, under its current marker; null until the draft is loaded. */
    var target: TailscaleTarget?
        get() = state[TARGET]
        set(value) {
            state[TARGET] = value
        }

    private val running = MutableStateFlow(false)

    /** Whether a reset or a deletion is under way: the editor offers neither meanwhile, and a second is ignored. */
    val busy: StateFlow<Boolean> get() = running

    /** What became of a reset, for the editor on screen to show once ([consumed]); null when there is nothing to show. */
    sealed interface ResetOutcome {
        data class Done(val marker: String) : ResetOutcome

        /** The new [marker] is the node's, but recovering its state afterwards failed ([error]). */
        data class Incomplete(val marker: String, val error: Exception) : ResetOutcome

        data class Failed(val error: Exception) : ResetOutcome
    }

    private val outcome = MutableStateFlow<ResetOutcome?>(null)
    val resets: StateFlow<ResetOutcome?> get() = outcome

    fun consumed() {
        outcome.value = null
    }

    /** What became of a deletion, for the editor on screen to act on once ([deletionConsumed]); null for nothing. */
    sealed interface DeleteOutcome {
        data object Deleted : DeleteOutcome

        /** The node is deleted, but a step after it failed: the editor closes and says so. */
        data object DeletedIncomplete : DeleteOutcome

        /** Nothing was deleted, for [message]'s reason: the editor stays open. */
        data class Refused(@StringRes val message: Int) : DeleteOutcome
    }

    private val deletion = MutableStateFlow<DeleteOutcome?>(null)
    val deletions: StateFlow<DeleteOutcome?> get() = deletion

    fun deletionConsumed() {
        deletion.value = null
    }

    // Set when the editor is gone for good: an outcome that comes later has no one to show it.
    private var cleared = false

    override fun onCleared() {
        cleared = true
    }

    // Runs [work] unless a reset or a deletion is already under way. Called on the main thread. Not in this model's
    // scope: leaving the editor must not cut a confirmed deletion or reset short, nor the steps after its commit.
    private fun singleFlight(work: suspend () -> Unit) {
        if (running.value) return
        running.value = true
        runOnDefaultDispatcher {
            try {
                work()
            } finally {
                running.value = false
            }
        }
    }

    // On the main thread, for the editor while this model lives; nothing once it is gone.
    private suspend fun deliver(block: () -> Unit) = withContext(Dispatchers.Main) { if (!cleared) block() }

    /** Deletes [target], only while the row under its id is still that node and no core holds it. */
    fun deleteNode() {
        val node = target ?: return
        singleFlight {
            val result = try {
                if (withContext(Dispatchers.IO) { delete(node) }) DeleteOutcome.Deleted else DeleteOutcome.Refused(R.string.tailscale_changed_meanwhile)
            } catch (e: LeaseBusyException) {
                Logs.w(e)
                DeleteOutcome.Refused(R.string.tailscale_node_in_use)
            } catch (e: TailscaleDeleteIncomplete) {
                Logs.w(e)
                DeleteOutcome.DeletedIncomplete
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                DeleteOutcome.Refused(R.string.tailscale_remove_failed)
            }
            deliver { deletion.value = result }
        }
    }

    /** Resets the identity of [target], only while the row under its id is still that node, and moves [target] on. */
    fun resetIdentity() {
        val node = target ?: return
        singleFlight {
            // The node's marker once the reset committed one, also when recovering its state afterwards failed.
            var marker: String? = null
            val result = try {
                withContext(Dispatchers.IO) { reset(node) }.let {
                    marker = it
                    ResetOutcome.Done(it)
                }
            } catch (e: TailscaleResetIncomplete) {
                // The new marker is committed: the editor goes on with it, so a retry is not refused against the old one.
                marker = e.marker
                ResetOutcome.Incomplete(e.marker, e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ResetOutcome.Failed(e)
            }
            deliver {
                // Set here, not by the editor: it may be gone and recreated meanwhile.
                marker?.let { target = node.copy(marker = it) }
                outcome.value = result
            }
        }
    }

    companion object {
        private const val TARGET = "tailscaleTarget"

        /** Deletes a node for the editor: whether it was still that node and was deleted. */
        internal var delete: suspend (TailscaleTarget) -> Boolean = { ProfileManager.deleteTailscaleNode(it) }

        /** Resets a node's identity for the editor: the node's new marker. */
        internal var reset: (TailscaleTarget) -> String = { resetTailscaleIdentity(it.id, it) }
    }
}
