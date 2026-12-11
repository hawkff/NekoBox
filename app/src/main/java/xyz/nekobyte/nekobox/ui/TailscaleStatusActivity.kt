package xyz.nekobyte.nekobox.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.compose.ChoiceDialog
import xyz.nekobyte.nekobox.ui.compose.ChoiceRow
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.ui.compose.SectionHeader
import xyz.nekobyte.nekobox.ui.compose.SettingRow

/**
 * What a Tailscale node reports: its state, login, this device, the exit node in use and saved, and its peers, which
 * can be pinged; the exit node can be changed here. The view of the node is live only while the screen shows: it is
 * let go when the screen hides, kept across a recreation, and asked for again when the screen comes back.
 */
class TailscaleStatusActivity : ThemedActivity() {
    companion object {
        const val EXTRA_PROFILE_ID = "profileId"

        /** Test tag of the status list. */
        const val TAILSCALE_STATUS = "tailscale_status"
    }
    private val model by viewModels<TailscaleStatusViewModel>()
    private val browser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { }

    override fun canSwipeBack() = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model.initialize(intent.getLongExtra(EXTRA_PROFILE_ID, 0L))
        setContent {
            NekoTheme {
                // Clear of side cutouts and a side navigation bar, bar and list alike.
                Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                    NekoScaffold(stringResource(R.string.tailscale_status_title), {}, 0.dp, onUp = ::finish, liveGlass = false) { padding ->
                        Status(model.state.collectAsState().value, padding)
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        model.foreground()
    }

    override fun onStop() {
        if (isFinishing) model.session?.close() else model.background(isChangingConfigurations)
        super.onStop()
    }

    internal fun openLogin() {
        val owner = model.session ?: return
        val link = owner.loginLink() ?: return
        confirmTailscaleLogin(this, link) {
            if (isFinishing || isDestroyed || model.session !== owner) return@confirmTailscaleLogin
            val confirmed = owner.openLogin(link) ?: return@confirmTailscaleLogin
            try {
                browser.launch(Intent(Intent.ACTION_VIEW, confirmed.url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: Exception) {
                owner.browserFailed()
            }
        }
    }

    @Composable
    private fun Status(state: TailscaleStatusUiState, padding: PaddingValues) {
        val context = LocalContext.current
        val format = remember(context) { TailscaleStatusFormatting(context) }
        val status = state.status
        val node = status?.node
        val stateText = format.state(state)
        val link = node?.authUrl?.let(TailscaleLoginLink::parse)
        val login = node?.needsLogin == true || !node?.authUrl.isNullOrEmpty()
        // A peer whose ping is asked for, and the exit chooser with its choice to confirm.
        var pinging by remember { mutableStateOf<TailscaleStatusPeer?>(null) }
        // The status as the chooser opened: the saved exit it offers to change.
        var choosing by remember { mutableStateOf<TailscaleStatusEnvelope?>(null) }
        var exit by remember { mutableStateOf<ExitChoice?>(null) }
        val inventory = node?.peers.orEmpty()
        val error = stringResource(R.string.tailscale_status_error)
        LazyColumn(Modifier.fillMaxSize().testTag(TAILSCALE_STATUS), contentPadding = padding) {
            item("state") { SettingRow(model.profileName.ifEmpty { stringResource(R.string.tailscale_status_title) }, stateText, null, null) }
            item("check") { SettingRow(stringResource(R.string.tailscale_status_check), stringResource(R.string.tailscale_status_check_summary), null, { model.session?.check() }, enabled = state.canCheck) }
            if (state.temporary) item("temporary") { SettingRow(stringResource(R.string.tailscale_status_cancel), stringResource(R.string.tailscale_status_temporary), null, { model.session?.cancelSession() }) }
            // The failure gets its own row only when the status line above says something else.
            if (state.failed && stateText != error) item("error") { SettingRow(error, null, null, null) }
            if (login) {
                item("login") {
                    val summary = if (link == null) stringResource(R.string.tailscale_status_login_invalid) else stringResource(R.string.tailscale_status_login_origin, link.origin)
                    SettingRow(stringResource(R.string.tailscale_login_open), summary, null, ::openLogin, enabled = link != null)
                }
                item("loginWarning") { SettingRow(stringResource(R.string.tailscale_status_login_warning), null, null, null) }
            }
            item("self") { SettingRow(stringResource(R.string.tailscale_status_self), node?.self?.let { it.name + "\n" + format.peer(it) } ?: stringResource(R.string.tailscale_status_unknown), null, null) }
            item("currentExit") { SettingRow(stringResource(R.string.tailscale_status_current_exit), format.currentExit(node), null, null) }
            item("savedExit") {
                val saved = status?.let {
                    it.savedExit.ifEmpty { stringResource(R.string.tailscale_status_none) } +
                        if (node?.savedExitDiffers(it.savedExit) == true) "\n" + stringResource(R.string.tailscale_status_exit_mismatch) else ""
                } ?: stringResource(R.string.tailscale_status_unknown)
                SettingRow(stringResource(R.string.tailscale_status_saved_exit), saved, null, null)
            }
            item("exit") {
                val pending = stringResource(R.string.tailscale_status_exit_pending).takeIf { state.pending == "exit" }
                SettingRow(stringResource(R.string.tailscale_status_exit_action), pending, null, { choosing = model.state.value.takeIf { it.canOperate }?.status }, enabled = state.canOperate)
            }
            state.exitOutcome?.let { outcome -> item("exitResult") { SettingRow(stringResource(R.string.tailscale_exit_node), format.exitOutcome(outcome), null, null) } }
            item("ping") {
                val summary = buildList {
                    add(stringResource(if (state.pending == "ping") R.string.tailscale_status_ping_pending else R.string.tailscale_status_ping_summary))
                    addAll(state.samples.map(format::sample))
                }.joinToString("\n")
                SettingRow(stringResource(R.string.tailscale_status_ping), summary, null, null)
            }
            if (state.pending != null) {
                item("cancelRequest") { SettingRow(stringResource(R.string.tailscale_status_cancel_request), stringResource(R.string.tailscale_status_cancel_request_summary), null, { model.session?.cancelRequest() }) }
            }
            item("peers") { SectionHeader(stringResource(R.string.tailscale_status_peers)) }
            item("inventory") {
                val title = when {
                    node?.peersTruncated == true -> stringResource(R.string.tailscale_status_inventory, inventory.size, node.totalPeers)
                    inventory.isEmpty() -> stringResource(R.string.tailscale_status_no_peers)
                    else -> stringResource(R.string.tailscale_status_inventory_complete, inventory.size)
                }
                SettingRow(title, null, null, null)
            }
            items(inventory, { "peer:" + it.id }) { peer ->
                SettingRow(peer.label(), format.peer(peer), null, { pinging = peer }, enabled = state.canOperate)
            }
        }
        pinging?.let { peer ->
            ConfirmDialog(peer.label(), stringResource(R.string.tailscale_status_ping_summary) + "\n\n" + format.peer(peer), stringResource(R.string.tailscale_status_ping), { pinging = null }) {
                model.session?.ping(peer.id)
            }
        }
        choosing?.let { offered -> ExitChooser(offered, { choosing = null }) { exit = it } }
        exit?.let { choice ->
            val message = stringResource(R.string.tailscale_status_exit_confirm, choice.label) + if (choice.peerId.isEmpty()) "\n\n" + stringResource(R.string.tailscale_status_none_warning) else ""
            // The saved exit as the choice was offered: a change since is reported as a conflict.
            ConfirmDialog(stringResource(R.string.tailscale_status_exit_action), message, stringResource(android.R.string.ok), { exit = null }) {
                model.session?.selectExit(choice.peerId, choice.savedExit)
            }
        }
    }

    private fun TailscaleStatusPeer.label() = name.ifEmpty { dnsName.ifEmpty { id } }

    /** An exit node picked: the peer's id (empty for none), its label, and the saved exit it replaces. */
    private class ExitChoice(val peerId: String, val label: String, val savedExit: String)

    // None, or one of the peers that offer to be an exit node.
    @Composable
    private fun ExitChooser(status: TailscaleStatusEnvelope, onDismiss: () -> Unit, onPick: (ExitChoice) -> Unit) {
        val exits = status.node?.peers.orEmpty().filter { it.exitNodeOption }
        val offline = stringResource(R.string.tailscale_status_offline)
        val labels = listOf(stringResource(R.string.tailscale_status_none)) + exits.map {
            it.name.ifEmpty { it.id } + " · " + it.ips.joinToString(", ") + if (!it.online) " · $offline" else ""
        }
        ChoiceDialog(stringResource(R.string.tailscale_status_exit_action), labels.map { ChoiceRow(it) }, -1, onDismiss) { index ->
            onPick(ExitChoice(if (index == 0) "" else exits[index - 1].id, labels[index], status.savedExit))
        }
    }
}
