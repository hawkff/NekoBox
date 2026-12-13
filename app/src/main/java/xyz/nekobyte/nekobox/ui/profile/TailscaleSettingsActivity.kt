package xyz.nekobyte.nekobox.ui.profile

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.viewModels
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.bg.proto.LeaseBusyException
import xyz.nekobyte.nekobox.bg.proto.TAILSCALE_LOGIN_TIMEOUT_MS
import xyz.nekobyte.nekobox.bg.proto.TailscaleAccess
import xyz.nekobyte.nekobox.bg.proto.TailscaleLoginDeclined
import xyz.nekobyte.nekobox.bg.proto.TailscaleLoginPending
import xyz.nekobyte.nekobox.bg.proto.TailscalePeer
import xyz.nekobyte.nekobox.bg.proto.TailscalePeersInstance
import xyz.nekobyte.nekobox.bg.proto.parseTailscalePeers
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.TailscaleTarget
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.buildConfig
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleAmneziaWG
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.TailscaleLoginLink
import xyz.nekobyte.nekobox.ui.TailscaleStatusActivity
import xyz.nekobyte.nekobox.ui.compose.EditorRow
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity.ProfileIdArg
import xyz.nekobyte.nekobox.ui.compose.ProfileField
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val LOGIN_URL = Regex("https?://\\S+")

private const val EXIT_NODE = "exitNode"

class TailscaleSettingsActivity :
    ProfileEditorActivity<TailscaleBean>(R.xml.tailscale_preferences),
    NekoBoxConnection.Callback {

    override fun createBean() = TailscaleBean()

    override fun fields(bean: TailscaleBean) = listOf(
        textField("name", TailscaleBean::name),
        textField("authKey", TailscaleBean::authKey, secret = true),
        textField("controlUrl", TailscaleBean::controlUrl),
        textField("hostname", TailscaleBean::hostname),
        // Its JSON can carry a header protection key.
        textField("amneziaWG", TailscaleBean::amneziaWG, secret = true, lines = 3),
        textField(EXIT_NODE, TailscaleBean::exitNode),
        switchField("exitNodeAllowLanAccess", TailscaleBean::exitNodeAllowLanAccess),
        switchField("acceptRoutes", TailscaleBean::acceptRoutes),
        switchField("onlyTcp443", TailscaleBean::onlyTcp443),
    )

    // The node's settings and its routing are both everyday ones.
    override val foldedCategories = emptySet<String>()

    override fun sentence(values: Map<String, String>): String? = null

    override val customRows = setOf("tailscaleStatus", "resetIdentity", "exitNodePicker")

    override fun problem(key: String, values: Map<String, String>) = if (key == "amneziaWG") {
        // The parser's message can quote the input, a secret: the error says only that it does not read.
        runCatching { TailscaleAmneziaWG.parse(values[key].orEmpty()) }.exceptionOrNull()?.let { getString(R.string.tailscale_amnezia_wg_unreadable) }
    } else {
        null
    }

    // Peers come from the running service when it drives this profile (a node has one identity),
    // so the screen keeps a service connection like the share screen does.
    private val connection = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_TAILSCALE_SETTINGS)

    @Volatile
    private var pickingExitNode = false

    private var baseline: TailscaleEditorBaseline? = null

    // The node as the draft was first loaded from it, under its newest marker; it outlives a recreation of the editor.
    private val editor by viewModels<TailscaleEditorViewModel>()
    override val tailscaleTarget get() = editor.target

    override fun deleteConfirmed(target: ProfileIdArg) = editor.deleteNode()

    private val saveMutex = Mutex()

    override fun onCreate(savedInstanceState: Bundle?) {
        savedInstanceState?.getString("tailscaleIdentity")?.let { identity ->
            baseline = TailscaleEditorBaseline(
                identity,
                savedInstanceState.getString("tailscaleExit").orEmpty(),
                savedInstanceState.getBoolean("tailscaleExitEdited"),
            )
        }
        super.onCreate(savedInstanceState)
        connection.connect(this, this)
        // How a deletion ended, acted on by whichever editor is on screen when it comes, also one recreated meanwhile.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                editor.deletions.filterNotNull().collect { outcome ->
                    editor.deletionConsumed()
                    when (outcome) {
                        TailscaleEditorViewModel.DeleteOutcome.Deleted -> finish()

                        TailscaleEditorViewModel.DeleteOutcome.DeletedIncomplete -> {
                            // The node is gone, so the editor closes; with no window left to hold a snackbar, a toast.
                            Toast.makeText(this@TailscaleSettingsActivity, R.string.tailscale_remove_failed, Toast.LENGTH_LONG).show()
                            finish()
                        }

                        is TailscaleEditorViewModel.DeleteOutcome.Refused -> snackbar(outcome.message).show()
                    }
                }
            }
        }
        // While a reset or a deletion is under way, neither is offered.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                editor.busy.collect { busy = it }
            }
        }
        // A reset's outcome, shown by whichever editor is on screen when it comes, also one recreated meanwhile.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                editor.resets.filterNotNull().collect { outcome ->
                    editor.consumed()
                    when (outcome) {
                        is TailscaleEditorViewModel.ResetOutcome.Done -> {
                            baseline = baseline?.copy(identity = outcome.marker)
                            Toast.makeText(this@TailscaleSettingsActivity, R.string.tailscale_reset_identity_done, Toast.LENGTH_SHORT).show()
                        }

                        is TailscaleEditorViewModel.ResetOutcome.Incomplete -> {
                            baseline = baseline?.copy(identity = outcome.marker)
                            Toast.makeText(this@TailscaleSettingsActivity, outcome.error.readableMessage, Toast.LENGTH_LONG).show()
                        }

                        is TailscaleEditorViewModel.ResetOutcome.Failed -> Toast.makeText(
                            this@TailscaleSettingsActivity,
                            if (outcome.error.message?.contains("tailscale:conflict") == true) getString(R.string.tailscale_editor_conflict) else outcome.error.readableMessage,
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        baseline?.let {
            outState.putString("tailscaleIdentity", it.identity)
            outState.putString("tailscaleExit", it.exit)
            outState.putBoolean("tailscaleExitEdited", it.exitEdited)
        }
        super.onSaveInstanceState(outState)
    }

    // The node's exit node as stored now, while the form leaves it as it was: another change of it (the status screen's,
    // the local API's) is not undone by a save of the rest.
    override fun onResume() {
        super.onResume()
        if (editingId == 0L) return
        lifecycleScope.launch {
            val current = withContext(Dispatchers.IO) {
                runCatching { ProfileDatabase.proxyDao.getById(editingId) }.getOrNull()
            } ?: return@launch
            // The shown exit and its baseline move together, on the loaded draft.
            afterLoad { takeStoredExit(current.uuid, current.tailscaleBean?.exitNode.orEmpty()) }
        }
    }

    // An exit edited here keeps the baseline it was edited from: a save then refuses a change made meanwhile.
    private fun takeStoredExit(identity: String, exit: String) {
        val old = baseline ?: return
        if (edited(EXIT_NODE)) return
        val refreshed = old.refreshed(identity, exit)
        if (old == refreshed) return
        baseline = refreshed
        refresh(EXIT_NODE, refreshed.exit)
    }

    // Into the node the draft was loaded from, under its lease: a node a core runs, also as a chain's hop, or another one
    // put under its id meanwhile, is not saved. An exit node the form did not change is saved only as stored.
    override suspend fun updateStored(kind: String, values: Map<String, String>, original: Map<String, String>, fields: List<ProfileField<TailscaleBean>>): String? = saveMutex.withLock {
        try {
            val (node, expected) = onMainDispatcher { checkNotNull(editor.target) to checkNotNull(baseline) }
            val exitEdited = values[EXIT_NODE] != original[EXIT_NODE]
            // Only what the form changed goes over the node as stored now, in the leased save's transaction; a setting
            // changed both here and there to different values refuses the save.
            val changed = fields.filter { !it.same(values[it.key], original[it.key]) }
            val saved = withContext(Dispatchers.IO) {
                ProfileManager.saveTailscaleNode(node, expected.exit, exitEdited) { current ->
                    val there = fields.associate { it.key to it.read(current) }
                    if (changed.any { !it.same(there[it.key], original[it.key]) && !it.same(there[it.key], values[it.key]) }) {
                        null
                    } else {
                        current.clone().apply { for (field in changed) field.write(this, values.getValue(field.key)) }
                    }
                }
            }
            if (!DnsSettings.local && editingId == DataStore.selectedProxy) NekoBox.stopService()
            ProfileManager.postUpdate(saved)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            getString(
                if (e is LeaseBusyException) {
                    R.string.tailscale_node_in_use
                } else if (e.message?.contains("tailscale:conflict") == true) {
                    R.string.tailscale_editor_conflict
                } else {
                    R.string.tailscale_editor_save_failed
                },
            )
        }
    }

    override fun onDestroy() {
        connection.disconnect(this)
        super.onDestroy()
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {}

    override fun onServiceConnected(service: INekoBoxService) {}

    // After the end of the process, the node as first loaded, kept in the saved state, not the row as it is now.
    override fun loaded(bean: TailscaleBean) {
        val entity = storedProfile ?: return
        if (baseline == null) baseline = TailscaleEditorBaseline(entity.uuid, bean.exitNode.orEmpty())
        if (editor.target == null) editor.target = TailscaleTarget(entity.id, entity.groupId, entity.uuid)
    }

    @Composable
    override fun CustomRow(item: SettingItem, values: Map<String, String>) {
        val key = item.key
        val stored = editingId != 0L
        val modifier = Modifier.padding(top = 8.dp).testTag(key.orEmpty())
        when (key) {
            "tailscaleStatus" -> EditorRow(item.title, item.summary.orEmpty(), ::openStatus.takeUnless { saveRunning }, modifier)

            // The node identity lives under the profile id, so a profile that has not been saved yet has nothing to reset;
            // while a reset or a deletion is under way, it is not offered.
            "resetIdentity" -> if (stored) EditorRow(item.title, item.summary.orEmpty(), ::askToResetIdentity.takeUnless { busy || saveRunning }, modifier)

            "exitNodePicker" -> EditorRow(item.title, item.summary.orEmpty(), ::pickExitNode.takeUnless { saveRunning }, modifier)
        }
    }

    private fun openStatus() {
        val id = editingId
        if (id == 0L) {
            snackbar(R.string.tailscale_save_first).show()
        } else {
            startActivity(Intent(this, TailscaleStatusActivity::class.java).putExtra(TailscaleStatusActivity.EXTRA_PROFILE_ID, id))
        }
    }

    private fun askToResetIdentity() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.tailscale_reset_identity)
            .setMessage(R.string.tailscale_reset_identity_sum)
            .setPositiveButton(R.string.yes) { _, _ -> resetIdentity() }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    private fun pickExitNode() {
        val profileId = editingId
        if (profileId == 0L) {
            Toast.makeText(this, R.string.tailscale_save_first, Toast.LENGTH_SHORT).show()
            return
        }
        if (pickingExitNode) return
        pickingExitNode = true
        Toast.makeText(this, R.string.tailscale_exit_node_pick_loading, Toast.LENGTH_SHORT).show()
        // Scoped to the editor: leaving it cancels the query, and a probe node closes once its
        // readiness wait returns.
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val entity = ProfileDatabase.proxyDao.getById(profileId) ?: error(getString(R.string.tailscale_save_first))
                val prepared = buildConfig(entity, forTest = true)
                val peers = try {
                    loadPeers(entity, prepared)
                } catch (e: TailscaleLoginPending) {
                    // The running service owns the node: offer the page, then poll it for the result.
                    if (!onMainDispatcher { askToOpenLogin(e.url) }) throw TailscaleLoginDeclined()
                    awaitPeersAfterLogin(entity, prepared)
                }
                onMainDispatcher { showExitNodes(peers.filter { it.exitNode }) }
            } catch (_: TailscaleLoginDeclined) {
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onMainDispatcher { Toast.makeText(this@TailscaleSettingsActivity, R.string.tailscale_status_error, Toast.LENGTH_LONG).show() }
            } finally {
                pickingExitNode = false
            }
        }
    }

    private suspend fun awaitPeersAfterLogin(entity: ProxyEntity, prepared: ConfigBuildResult): List<TailscalePeer> {
        val deadline = SystemClock.elapsedRealtime() + TAILSCALE_LOGIN_TIMEOUT_MS
        while (true) {
            try {
                return loadPeers(entity, prepared)
            } catch (e: TailscaleLoginPending) {
                if (SystemClock.elapsedRealtime() > deadline) throw e
            }
            delay(2_000)
        }
    }

    // Offers the interactive login page; true when the user opened it.
    private suspend fun askToOpenLogin(url: String): Boolean = suspendCancellableCoroutine { continuation ->
        if (!continuation.isActive) return@suspendCancellableCoroutine
        if (isFinishing || isDestroyed) {
            continuation.resume(false)
            return@suspendCancellableCoroutine
        }
        val link = TailscaleLoginLink.parse(url)
        if (link == null) {
            Toast.makeText(this, R.string.tailscale_status_login_invalid, Toast.LENGTH_LONG).show()
            continuation.resume(false)
            return@suspendCancellableCoroutine
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.tailscale_login_required)
            .setMessage(
                getString(R.string.tailscale_status_login_origin, link.origin) + "\n\n" +
                    getString(R.string.tailscale_status_login_warning) +
                    if (link.isHttp) "\n\n" + getString(R.string.tailscale_login_http_warning) else "",
            )
            .setPositiveButton(R.string.tailscale_login_open) { _, _ ->
                if (continuation.isActive) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, link.url.toUri()))
                        Toast.makeText(this, R.string.tailscale_login_waiting, Toast.LENGTH_LONG).show()
                        continuation.resume(true)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> if (continuation.isActive) continuation.resume(false) }
            .setOnCancelListener { if (continuation.isActive) continuation.resume(false) }
            .show()
        continuation.invokeOnCancellation { runOnUiThread { dialog.dismiss() } }
    }

    // Through the service when it drives this node, otherwise a short-lived node on the saved
    // profile; refused while the service runs any node the probe would start (a group front or
    // landing node included).
    private suspend fun loadPeers(entity: ProxyEntity, prepared: ConfigBuildResult): List<TailscalePeer> {
        val nodes = prepared.tailscaleEndpoints.keys
        val viaService = { service: INekoBoxService ->
            try {
                parseTailscalePeers(service.tailscalePeers(entity.id))
            } catch (e: IllegalStateException) {
                // The service reports a pending login as an error carrying the URL.
                throw LOGIN_URL.find(e.readableMessage)?.let { TailscaleLoginPending(it.value) } ?: e
            }
        }
        return TailscaleAccess.run({ connection.service }, nodes, viaService) {
            TailscalePeersInstance(entity, prepared).listPeers { url -> onMainDispatcher { askToOpenLogin(url) } }
        }
    }

    private fun showExitNodes(peers: List<TailscalePeer>) {
        if (isFinishing || isDestroyed) return
        if (peers.isEmpty()) {
            Toast.makeText(this, R.string.tailscale_exit_node_pick_none, Toast.LENGTH_LONG).show()
            return
        }
        val labels = peers.map { peer ->
            val address = peer.ips.firstOrNull { !it.contains(':') } ?: peer.ips.firstOrNull() ?: ""
            buildString {
                append(peer.name)
                if (address.isNotEmpty()) append("  ").append(address)
                if (!peer.online) append("  (").append(getString(R.string.tailscale_exit_node_pick_offline)).append(')')
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.tailscale_exit_node_pick)
            .setItems(labels.toTypedArray()) { _, index ->
                try {
                    edit(EXIT_NODE, peers[index].exitNodeAddress())
                } catch (e: IllegalStateException) {
                    Toast.makeText(this, e.readableMessage, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun resetIdentity() {
        // A running core may hold the directory open and write the current identity back;
        // the profile may also be in use as a chain hop or rule outbound, so check the service, not the selection.
        if (DataStore.serviceState.ownsTailscaleState) {
            Toast.makeText(this, R.string.tailscale_reset_identity_running, Toast.LENGTH_SHORT).show()
            return
        }
        // Only the node this editor loaded: a replacement put under its id meanwhile is not reset.
        editor.resetIdentity()
    }
}
