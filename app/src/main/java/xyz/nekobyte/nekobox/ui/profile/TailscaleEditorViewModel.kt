package xyz.nekobyte.nekobox.ui.profile

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.database.TailscaleTarget
import xyz.nekobyte.nekobox.fmt.tailscale.resetTailscaleIdentity

/**
 * The Tailscale editor's node and its Reset identity, both outliving a recreation of the editor: [target] lives in the
 * saved state, and a reset runs in this model's scope and moves [target] to the new marker itself, so an editor
 * recreated at any moment, even while a reset is under way, saves and deletes the node under its newest marker.
 */
class TailscaleEditorViewModel(private val state: SavedStateHandle) : ViewModel() {
    /** The node the draft was loaded from, under its current marker; null until the draft is loaded. */
    var target: TailscaleTarget?
        get() = state[TARGET]
        set(value) {
            state[TARGET] = value
        }

    /** What became of a reset, for the editor on screen to show once ([consumed]); null when there is nothing to show. */
    sealed interface ResetOutcome {
        data class Done(val marker: String) : ResetOutcome

        data class Failed(val error: Exception) : ResetOutcome
    }

    private val outcome = MutableStateFlow<ResetOutcome?>(null)
    val resets: StateFlow<ResetOutcome?> get() = outcome

    fun consumed() {
        outcome.value = null
    }

    /** Resets the identity of [target], only while the row under its id is still that node, and moves [target] on. */
    fun resetIdentity() {
        val node = target ?: return
        viewModelScope.launch {
            outcome.value = try {
                val marker = withContext(Dispatchers.IO) { reset(node) }
                // Set here, not by the editor: it may be gone and recreated meanwhile.
                target = node.copy(marker = marker)
                ResetOutcome.Done(marker)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ResetOutcome.Failed(e)
            }
        }
    }

    companion object {
        private const val TARGET = "tailscaleTarget"

        /** Resets a node's identity for the editor: the node's new marker. */
        internal var reset: (TailscaleTarget) -> String = { resetTailscaleIdentity(it.id, it) }
    }
}
