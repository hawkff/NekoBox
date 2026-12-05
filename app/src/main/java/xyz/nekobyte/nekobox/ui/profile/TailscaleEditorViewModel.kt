package xyz.nekobyte.nekobox.ui.profile

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.proto.LeaseBusyException
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.TailscaleDeleteIncomplete
import xyz.nekobyte.nekobox.database.TailscaleTarget
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleResetIncomplete
import xyz.nekobyte.nekobox.fmt.tailscale.resetTailscaleIdentity
import xyz.nekobyte.nekobox.ktx.Logs

/**
 * The Tailscale editor's node, its Reset identity and its Delete, all outliving a recreation of the editor: [target]
 * lives in the saved state, and a reset or a deletion runs in this model's scope, one at a time ([busy]), so an editor
 * recreated at any moment, even while one is under way, saves and deletes the node under its newest marker and learns
 * how a reset or a deletion ended.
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

    // Runs [block] unless a reset or a deletion is already under way. Called on the main thread.
    private fun singleFlight(block: suspend () -> Unit) {
        if (running.value) return
        running.value = true
        viewModelScope.launch {
            try {
                block()
            } finally {
                running.value = false
            }
        }
    }

    /** Deletes [target], only while the row under its id is still that node and no core holds it. */
    fun deleteNode() {
        val node = target ?: return
        singleFlight {
            deletion.value = try {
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
        }
    }

    /** Resets the identity of [target], only while the row under its id is still that node, and moves [target] on. */
    fun resetIdentity() {
        val node = target ?: return
        singleFlight {
            outcome.value = try {
                val marker = withContext(Dispatchers.IO) { reset(node) }
                // Set here, not by the editor: it may be gone and recreated meanwhile.
                target = node.copy(marker = marker)
                ResetOutcome.Done(marker)
            } catch (e: TailscaleResetIncomplete) {
                // The new marker is committed: the editor goes on with it, so a retry is not refused against the old one.
                target = node.copy(marker = e.marker)
                ResetOutcome.Incomplete(e.marker, e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ResetOutcome.Failed(e)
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
