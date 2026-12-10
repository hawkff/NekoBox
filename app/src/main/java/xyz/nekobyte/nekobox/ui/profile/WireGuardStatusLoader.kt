package xyz.nekobyte.nekobox.ui.profile

import android.content.Context
import android.text.format.DateUtils
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.fmt.wireguard.parseWireGuardServiceStatus
import xyz.nekobyte.nekobox.ktx.byteCount
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.compose.EditorRow

/** Shows the handshake state of the edited WireGuard or AmneziaWG profile while the service runs it. */
internal class WireGuardStatusLoader(private val activity: AppCompatActivity) :
    NekoBoxConnection.Callback,
    DefaultLifecycleObserver {

    private val connection = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_WIREGUARD_STATUS)

    private companion object {
        const val STATUS = "wireguardStatus"
    }

    init {
        activity.lifecycle.addObserver(this)
    }

    override fun onCreate(owner: LifecycleOwner) = connection.connect(activity, this)

    override fun onDestroy(owner: LifecycleOwner) = connection.disconnect(activity)

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {}

    override fun onServiceConnected(service: INekoBoxService) {}

    /** The form's status row, [item], shown for a stored profile only; false for any other item. */
    @Composable
    fun drawRow(item: SettingItem): Boolean {
        if (item.key != STATUS) return false
        val profileId = DataStore.editingId
        if (profileId != 0L) EditorRow(item.title, item.summary.orEmpty(), { show(profileId) }, Modifier.padding(top = 8.dp).testTag(STATUS))
        return true
    }

    private fun show(profileId: Long) {
        activity.lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) { describe(profileId) }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.wireguard_status)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun describe(profileId: Long): String {
        val json = runCatching { connection.service?.wireguardStatus(profileId) }.getOrNull()
        return describeWireGuardStatus(activity, json, System.currentTimeMillis()) { id ->
            ProfileDatabase.proxyDao.getById(id)?.displayName() ?: id.toString()
        }
    }
}

/**
 * Dialog text for a status answer. Not running, not part of the running configuration, an
 * unavailable instance and a peer without a handshake each read differently; a profile that runs
 * in several chains lists every instance under the profile whose chain runs it.
 */
internal fun describeWireGuardStatus(context: Context, json: String?, now: Long, ownerName: (Long) -> String): String {
    val state = json?.let { runCatching { parseWireGuardServiceStatus(it) }.getOrNull() }
    if (state == null || !state.running) return context.getString(R.string.wireguard_status_not_running)
    if (state.instances.isEmpty()) return context.getString(R.string.wireguard_status_not_in_config)
    val labeled = state.instances.size > 1
    return state.instances.joinToString("\n\n") { instance ->
        buildList {
            if (labeled) add(context.getString(R.string.wireguard_status_via, ownerName(instance.ownerProfileId)))
            if (instance.error != null) add(context.getString(R.string.wireguard_status_unavailable))
            for (peer in instance.peers) {
                val handshake = if (peer.lastHandshake == 0L) {
                    context.getString(R.string.wireguard_status_never)
                } else {
                    context.getString(
                        R.string.wireguard_status_handshake,
                        DateUtils.getRelativeTimeSpanString(peer.lastHandshake, now, DateUtils.SECOND_IN_MILLIS),
                    )
                }
                val traffic = context.getString(
                    R.string.wireguard_status_traffic,
                    context.byteCount(peer.rxBytes),
                    context.byteCount(peer.txBytes),
                )
                add("${peer.endpoint.ifEmpty { peer.publicKey }}: $handshake, $traffic")
            }
        }.joinToString("\n")
    }
}
