package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import android.os.RemoteException
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.socks.toUri
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.widget.QRCodeDialog
import java.net.Inet4Address
import java.net.NetworkInterface
import com.google.android.material.R as MaterialR

/**
 * Hands the running proxy to other devices on the local networks: the mixed inbound binds to
 * every IPv4 interface with a dedicated credential. Sharing is the existing allowAccess flag;
 * this screen shows where the proxy is reachable and what to import. The credentials grant
 * access: the password shows only when asked, copies are marked sensitive, and QR codes show in
 * a secure window.
 */
class ShareConnectionActivity :
    ThemedActivity(),
    NekoBoxConnection.Callback {

    private val connection = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_SHARE_CONNECTION)
    private val sync by viewModels<ShareServiceSync>()
    private var applyJob: Job? = null
    private val connect = registerForActivityResult(VpnRequestActivity.StartService()) {
        if (it) {
            sync.onLaunchFailed()
            snackbar(R.string.vpn_permission_denied).show()
        }
    }
    private var refreshVersion = 0

    // What refresh() read; the status and whether the switch may change wait for the profile lookup.
    private var sharing by mutableStateOf(DataStore.allowAccess)
    private var secret by mutableStateOf("")
    private var port by mutableIntStateOf(0)
    private var addresses by mutableStateOf(emptyList<Pair<String, String>>())
    private var status by mutableStateOf("")
    private var switchEnabled by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DnsSettings.local) {
            android.widget.Toast.makeText(this, R.string.dns_mode_return, android.widget.Toast.LENGTH_LONG).show()
            finish()
            return
        }
        setContent {
            NekoTheme {
                NekoScaffold(
                    stringResource(R.string.share_connection),
                    {},
                    0.dp,
                    onUp = ::finish,
                    liveGlass = false,
                ) { padding ->
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(start = 16.dp, end = 16.dp, bottom = 16.dp).testTag(SHARE_CONNECTION),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        SharingCard()
                        AddressesCard()
                        CredentialsCard()
                    }
                }
            }
        }
        connection.connect(this, this)
    }

    @Composable
    private fun Section(content: @Composable ColumnScope.() -> Unit) {
        OutlinedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(16.dp), content = content)
        }
    }

    @Composable
    private fun SharingCard() = Section {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(sharing, switchEnabled, Role.Switch, onValueChange = ::switchSharing).alpha(if (switchEnabled) 1f else DISABLED),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.share_connection), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            Switch(sharing, null, enabled = switchEnabled)
        }
        Text(status, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.share_connection_scope), Modifier.padding(top = 8.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }

    @Composable
    private fun AddressesCard() = Section {
        Text(stringResource(R.string.share_connection_addresses), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.share_connection_addresses_summary), Modifier.padding(top = 4.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        if (addresses.isEmpty()) Text(stringResource(R.string.share_connection_no_address), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
        val name = stringResource(R.string.share_connection_link_name)
        for ((label, address) in addresses) {
            // The address takes the full width: next to the buttons it broke inside the port.
            SelectionContainer(Modifier.padding(top = 8.dp)) { Text("$address:$port\n$label", style = MaterialTheme.typography.bodyMedium) }
            Row(Modifier.fillMaxWidth(), Arrangement.End) {
                TextButton({ showCode(address, name) }) { Text(stringResource(R.string.share_qr_nfc)) }
                TextButton({ copy(link(address, name)) }) { Text(stringResource(R.string.share_connection_copy_link)) }
            }
        }
    }

    @Composable
    private fun CredentialsCard() = Section {
        // Shown only on request, and hidden again whenever the screen is rebuilt: never kept in saved state.
        var shown by remember { mutableStateOf(false) }
        Text(stringResource(R.string.share_connection_credentials), style = MaterialTheme.typography.titleSmall)
        val mono = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
        Text(stringResource(R.string.share_connection_username) + ": " + Key.SHARE_USERNAME, Modifier.padding(top = 8.dp), style = mono)
        Row(verticalAlignment = Alignment.CenterVertically) {
            val password = stringResource(R.string.share_connection_password) + ": "
            // Not selectable: a copy goes only through Export to clipboard, which marks it sensitive.
            Text(password + if (shown) secret else MASK.repeat(secret.length), Modifier.weight(1f).testTag(SHARE_PASSWORD), style = mono)
            IconToggleButton(shown, { shown = it }) {
                Icon(painterResource(if (shown) R.drawable.ic_visibility_off else R.drawable.ic_visibility), stringResource(MaterialR.string.password_toggle_content_description))
            }
        }
        // The buttons wrap to a second line, end-aligned, where they do not fit side by side.
        FlowRow(Modifier.fillMaxWidth(), Arrangement.End) {
            TextButton({ copy("${Key.SHARE_USERNAME}:${DataStore.shareSecret}") }) { Text(stringResource(R.string.action_export_clipboard)) }
            TextButton(::regenerate) { Text(stringResource(R.string.share_connection_regenerate)) }
        }
    }

    private fun switchSharing(checked: Boolean) {
        if (checked == DataStore.allowAccess) return
        DataStore.allowAccess = checked
        // refresh() reads shareSecret and so creates it on first use; that write must be
        // queued before applyToService() waits for writes and the service reads the store.
        refresh()
        applyToService(startIfStopped = checked)
    }

    private fun regenerate() {
        DataStore.regenerateShareSecret()
        refresh()
        applyToService(startIfStopped = false)
        snackbar(R.string.share_connection_regenerated).show()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        connection.disconnect(this)
        super.onDestroy()
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        sync.onState(state)
        // The barrier is only worth paying for when a change can still act on this report.
        if (sync.pending) applyPendingChanges()
        refresh()
    }

    // Binding does not announce the state, and a change made before the bind completed waits for
    // it. The same applies after the service process died and the binding came back.
    override fun onServiceConnected(service: INekoBoxService) {
        val state = try {
            BaseService.State.values()[service.state]
        } catch (_: RemoteException) {
            BaseService.State.Idle
        }
        DataStore.serviceState = state
        stateChanged(state, null, null)
    }

    // The inbound is generated at start: a running service reloads, a stopped one starts when
    // sharing is switched on. The flag lives in the cached store, so wait for the write before
    // the service process reads it.
    private fun applyToService(startIfStopped: Boolean) {
        sync.onChange(DataStore.serviceState, startIfStopped, DataStore.allowAccess)
        applyPendingChanges()
    }

    private fun applyPendingChanges() {
        // A newer change must get its own write barrier; an older waiter must not consume it.
        // Destruction cancels the waiter, while the ViewModel keeps the intent for the next bind.
        applyJob?.cancel()
        applyJob = lifecycleScope.launch {
            try {
                DataStore.configurationStore.awaitWrites()
                act(sync.nextAction(DataStore.serviceState, DataStore.allowAccess))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sync.onLaunchFailed()
                Logs.w(e)
                snackbar(R.string.service_failed).show()
            }
        }
    }

    private fun act(action: ShareServiceSync.Action) {
        when (action) {
            ShareServiceSync.Action.Reload -> NekoBox.reloadService()
            ShareServiceSync.Action.Launch -> connect.launch(null)
            ShareServiceSync.Action.None -> Unit
        }
    }

    private fun refresh() {
        val sharing = DataStore.allowAccess
        val port = DataStore.mixedPort
        this.sharing = sharing
        this.port = port
        secret = DataStore.shareSecret
        addresses = lanAddresses()
        // Only the latest lookup may write the status: an older one finishing late would re-enable
        // the switch from a sharing value that has since changed.
        val version = ++refreshVersion
        runOnDefaultDispatcher {
            val connected = DataStore.serviceState.connected
            val profile = ProfileManager.getProfile(if (connected) DataStore.currentProfile else DataStore.selectedProxy)
            // A full custom config is handed to the core verbatim, so no shared listener is generated.
            val shareable = profile != null && profile.configBean?.type != 0
            val status = when {
                profile == null -> getString(R.string.profile_empty)
                !shareable -> getString(R.string.share_connection_unsupported, profile.displayName())
                !sharing -> getString(R.string.share_connection_off)
                !connected -> getString(R.string.share_connection_waiting)
                else -> getString(R.string.share_connection_on, profile.displayName(), port)
            }
            onMainDispatcher {
                if (version != refreshVersion) return@onMainDispatcher
                this@ShareConnectionActivity.status = status
                // The switch stays disabled until this lookup has run. Turning sharing off must stay
                // possible whatever the current profile is.
                switchEnabled = shareable || DataStore.allowAccess
            }
        }
    }

    private fun link(address: String, name: String) = SOCKSBean().apply {
        serverAddress = address
        serverPort = port
        username = Key.SHARE_USERNAME
        password = DataStore.shareSecret
        this.name = name
        initializeDefaultValues()
    }.toUri()

    // The code carries the password: out of screenshots and Recents, and out of the saved state.
    private fun showCode(address: String, name: String) = QRCodeDialog(link(address, name), "$address:$port", secure = true).show(supportFragmentManager, null)

    private fun copy(text: String) {
        snackbar(if (NekoBox.trySetPrimaryClip(text, sensitive = true)) R.string.copy_success else R.string.copy_failed).show()
    }

    // IPv4 only: the inbound listens on 0.0.0.0. The tun address belongs to this device alone.
    // Whether an address outside the private ranges is reachable depends on the carrier or
    // router in front of it, so the label only says that it is not private.
    // ponytail: interface names are vendor specific, so the label is the raw name.
    private fun lanAddresses(): List<Pair<String, String>> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.name.startsWith("tun") }
            .flatMap { iface ->
                iface.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .filterNot { it.isLinkLocalAddress }
                    .map { address ->
                        val label = if (address.isSiteLocalAddress) iface.name else iface.name + ", " + getString(R.string.share_connection_public)
                        label to address.hostAddress!!
                    }
            }
    }.getOrDefault(emptyList())

    companion object {
        /** Test tags of the screen's content and of the password line. */
        const val SHARE_CONNECTION = "share_connection"
        const val SHARE_PASSWORD = "share_password"

        private const val MASK = "•"
        private const val DISABLED = 0.38f
    }
}
