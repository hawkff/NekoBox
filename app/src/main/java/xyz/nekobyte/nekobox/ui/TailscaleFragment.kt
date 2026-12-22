package xyz.nekobyte.nekobox.ui

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.proto.LeaseBusyException
import xyz.nekobyte.nekobox.bg.proto.TailscaleAccess
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.TailscaleTarget
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.LOADED_IN
import xyz.nekobyte.nekobox.ui.compose.LOADED_OUT
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.profile.TailscaleSettingsActivity

/**
 * Tailscale: one card per node of every group with what it is set to (control server, exit node). What the node does
 * live is on its Status screen, which a tap on the card opens.
 */
class TailscaleFragment : ComposeToolbarFragment() {
    override val title = R.string.tailscale

    @Composable
    override fun Screen(bottomRoom: Dp) {
        val add = stringResource(R.string.tailscale_add_node)
        NekoScaffold(stringResource(title), ::openDrawer, bottomRoom, actions = { glass -> BarButton(R.drawable.ic_add, add, ::addNode, glass = glass) }) { padding ->
            val cards by remember {
                ProfileDatabase.proxyDao.observeByType(ProxyEntity.TYPE_TAILSCALE).map { nodes -> nodes.mapNotNull(::cardOf) }.flowOn(Dispatchers.Default)
            }.collectAsState(null)
            TailscaleScreen(padding, cards, ::onEvent)
        }
    }

    private fun cardOf(node: ProxyEntity): TailscaleCard? {
        val bean = node.tailscaleBean ?: return null
        return TailscaleCard(node.id, node.groupId, node.uuid, node.displayName(), bean.controlUrl?.ifBlank { null } ?: DEFAULT_CONTROL_SERVER, bean.exitNode.orEmpty())
    }

    private fun addNode() = startActivity(Intent(requireContext(), TailscaleSettingsActivity::class.java))

    private fun onEvent(event: TailscaleEvent) {
        when (event) {
            is TailscaleEvent.Status -> startActivity(Intent(requireContext(), TailscaleStatusActivity::class.java).putExtra(TailscaleStatusActivity.EXTRA_PROFILE_ID, event.card.id))

            is TailscaleEvent.Edit -> unlessRunning(event.card) {
                startActivity(Intent(requireContext(), TailscaleSettingsActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_PROFILE_ID, it.id))
            }

            is TailscaleEvent.Remove -> unlessRunning(event.card) { card ->
                // The node as the dialog shows it: only it is deleted on confirmation.
                val target = TailscaleTarget(card.id, card.groupId, card.identity)
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.delete_confirm_prompt)
                    .setMessage(card.name)
                    .setPositiveButton(R.string.delete) { _, _ -> (activity as? MainActivity)?.let { remove(it, target) } }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }

            TailscaleEvent.Add -> addNode()
        }
    }

    // A node the service runs, also as a chain's hop, cannot be edited or removed; while that is not known, neither.
    private fun unlessRunning(card: TailscaleCard, action: (TailscaleCard) -> Unit) {
        val activity = activity as? MainActivity ?: return
        lifecycleScope.launch {
            refusal(activity, card.id)?.let { say(activity, it) } ?: action(card)
        }
    }

    companion object {
        private const val DEFAULT_CONTROL_SERVER = "controlplane.tailscale.com"

        /** Where the screen reaches the service. */
        internal var binder: (MainActivity) -> INekoBoxService? = { it.connection.service }

        // Why the node [id] may not be changed now, null when it may: the service runs it, or has not said whether.
        private suspend fun refusal(activity: MainActivity, id: Long): String? = when (val running = withContext(Dispatchers.IO) { TailscaleAccess.running { binder(activity) } }) {
            TailscaleAccess.Running.Unknown -> activity.getString(R.string.tailscale_service_unknown)
            is TailscaleAccess.Running.Nodes -> if (id in running.ids) activity.getString(R.string.tailscale_node_in_use) else null
            TailscaleAccess.Running.Stopped -> null
        }

        // After the confirmation, in one job not tied to the screen, so leaving it does not stop a removal the user
        // confirmed: the service is asked again, then only the node as its card showed it is deleted, under the lease
        // a core running it would hold.
        private fun remove(activity: MainActivity, target: TailscaleTarget) {
            runOnDefaultDispatcher {
                val message = refusal(activity, target.id) ?: try {
                    if (ProfileManager.deleteTailscaleNode(target)) null else app.getString(R.string.tailscale_changed_meanwhile)
                } catch (e: LeaseBusyException) {
                    Logs.w(e)
                    app.getString(R.string.tailscale_node_in_use)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Such as a node identity that could not be recovered, or a step after the deletion: nothing says the node runs.
                    Logs.w(e)
                    app.getString(R.string.tailscale_remove_failed)
                }
                if (message != null) onMainDispatcher { say(activity, message) }
            }
        }

        private fun say(activity: MainActivity, text: String) {
            if (!activity.isFinishing && !activity.isDestroyed) activity.snackbar(text).show()
        }
    }
}

/** A Tailscale node as its card shows it: what it is set to, [exitNode] empty for none; [identity] is its marker. */
@Immutable
data class TailscaleCard(val id: Long, val groupId: Long, val identity: String, val name: String, val controlServer: String, val exitNode: String)

/** What the Tailscale screen asks its host to do. */
sealed interface TailscaleEvent {
    data class Status(val card: TailscaleCard) : TailscaleEvent
    data class Edit(val card: TailscaleCard) : TailscaleEvent
    data class Remove(val card: TailscaleCard) : TailscaleEvent
    data object Add : TailscaleEvent
}

/** The Tailscale screen: [cards] (null while they load), or a line and Add when there are none. */
@Composable
fun TailscaleScreen(padding: PaddingValues, cards: List<TailscaleCard>?, onEvent: (TailscaleEvent) -> Unit) {
    AnimatedVisibility(cards != null, enter = LOADED_IN, exit = LOADED_OUT) { cards?.let { NodeCards(padding, it, onEvent) } }
}

@Composable
private fun NodeCards(padding: PaddingValues, cards: List<TailscaleCard>, onEvent: (TailscaleEvent) -> Unit) {
    LazyColumn(
        Modifier.fillMaxSize().testTag(TAILSCALE_LIST),
        contentPadding = PaddingValues(start = 16.dp, top = padding.calculateTopPadding() + 8.dp, end = 16.dp, bottom = padding.calculateBottomPadding() + 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (cards.isEmpty()) {
            item {
                Column(Modifier.fillMaxWidth().padding(top = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.tailscale_no_nodes), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    FilledTonalButton({ onEvent(TailscaleEvent.Add) }, Modifier.padding(top = 16.dp)) { Text(stringResource(R.string.tailscale_add_node)) }
                }
            }
        }
        items(cards, key = { it.id }, contentType = { TAILSCALE_CARD }) { NodeCard(it, Modifier.animateItem(), onEvent) }
    }
}

@Composable
private fun NodeCard(card: TailscaleCard, modifier: Modifier, onEvent: (TailscaleEvent) -> Unit) {
    val fill = MaterialTheme.colorScheme.surface
    val edge = MaterialTheme.colorScheme.outlineVariant
    // An outlined card drawn on the canvas, not a Surface: no clipping layer per card, which every scrolled frame, and
    // with liquid glass its recording too, would draw again. The press ripple stays inside the rounded corners.
    Column(
        modifier.fillMaxWidth().testTag(TAILSCALE_CARD)
            .drawWithCache {
                val outline = Path().apply { addOutline(CARD_SHAPE.createOutline(size, layoutDirection, this@drawWithCache)) }
                val stroke = Stroke(2 * 1.dp.toPx())
                onDrawWithContent {
                    clipPath(outline) {
                        drawPath(outline, fill)
                        this@onDrawWithContent.drawContent()
                        // Centered on the edge, half of it shows inside: a 1 dp outline.
                        drawPath(outline, edge, style = stroke)
                    }
                }
            }
            .clickable { onEvent(TailscaleEvent.Status(card)) },
    ) {
        Row(Modifier.padding(start = 16.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(card.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            NodeMenu(card, onEvent)
        }
        NodeLine(R.drawable.ic_dns, card.controlServer)
        NodeLine(R.drawable.ic_public, stringResource(R.string.tailscale_exit_node) + ": " + card.exitNode.ifEmpty { stringResource(R.string.tailscale_status_none) })
        Spacer(Modifier.size(8.dp))
    }
}

@Composable
private fun NodeLine(icon: Int, text: String) {
    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(icon), null, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun NodeMenu(card: TailscaleCard, onEvent: (TailscaleEvent) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more_options)) }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text(stringResource(R.string.edit)) }, {
                open = false
                onEvent(TailscaleEvent.Edit(card))
            })
            DropdownMenuItem({ Text(stringResource(R.string.delete)) }, {
                open = false
                onEvent(TailscaleEvent.Remove(card))
            })
        }
    }
}

private val CARD_SHAPE = RoundedCornerShape(16.dp)

/** Test tags: the list and each node's card. */
const val TAILSCALE_LIST = "tailscale_list"
const val TAILSCALE_CARD = "tailscale_card"
