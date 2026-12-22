package xyz.nekobyte.nekobox.ui

import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libcore.Libcore
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.alert
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.ui.compose.SwitchRow
import java.text.DateFormat
import java.util.Date

/** One Nebula network, joined alongside the selected profile: its config and whether to join it. */
class NebulaFragment : ComposeToolbarFragment() {
    override val title = R.string.nebula

    private val import = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) lifecycleScope.launch { import(uri) }
    }

    @Composable
    override fun Screen(bottomRoom: Dp) = NekoScaffold(stringResource(title), ::openDrawer, bottomRoom) { padding ->
        val store = DataStore.configurationStore
        val enabled by remember { store.flow(Key.NEBULA_ENABLED) { DataStore.nebulaEnabled } }.collectAsState(DataStore.nebulaEnabled)
        val config by remember { store.flow(Key.NEBULA_CONFIG) { DataStore.nebulaConfig } }.collectAsState(DataStore.nebulaConfig)
        // Reading a config checks its certificates, off the main thread; until the first is read, the screen says nothing of it.
        var reading by remember { mutableStateOf(config.isNotBlank()) }
        val info by produceState<NebulaInfo?>(null, config) {
            value = withContext(Dispatchers.Default) { config.takeIf { it.isNotBlank() }?.let { runCatching { read(it) }.getOrNull() } }
            reading = false
        }
        NebulaScreen(
            padding,
            enabled,
            info,
            onEnabled = {
                DataStore.nebulaEnabled = it
                ServiceReload.changed()
            },
            // YAML has no registered type; the picker shows every file.
            onPickConfig = { import.launch(arrayOf("*/*")) },
            reading = reading,
        )
    }

    private suspend fun import(uri: Uri) {
        val resolver = requireContext().contentResolver
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = ByteArray(MAX_CONFIG_BYTES + 1)
                val size = resolver.openInputStream(uri)!!.use { input ->
                    var read = 0
                    while (read < bytes.size) read += input.read(bytes, read, bytes.size - read).takeIf { it >= 0 } ?: break
                    read
                }
                require(size <= MAX_CONFIG_BYTES) { getString(R.string.nebula_config_too_big) }
                bytes.decodeToString(0, size).also { read(it) }
            }
        }
        if (!isAdded) return
        result.onSuccess {
            DataStore.nebulaConfig = it
            // Importing a config means using it.
            DataStore.nebulaEnabled = true
            ServiceReload.changed()
        }.onFailure {
            alert(it.readableMessage).apply { setTitle(R.string.nebula_config_unusable) }.show()
        }
    }

    companion object {
        // A config with its PKI inline is a few kilobytes; this bounds what is read into memory.
        private const val MAX_CONFIG_BYTES = 256 * 1024

        /** Reads a config for the screen; it throws for one Nebula cannot use. */
        internal var read: (String) -> NebulaInfo = { config ->
            Libcore.readNebulaConfig(config).let { NebulaInfo(it.name, it.addresses.lines().first(), it.expires * 1000, it.networks.lines().filter(String::isNotBlank)) }
        }
    }
}

/** What the Nebula screen shows of a config: its certificate's name, first address and expiry (ms), and the networks it reaches. */
@Immutable
data class NebulaInfo(val name: String, val address: String, val expires: Long, val networks: List<String>)

/**
 * The Nebula screen: whether to join, the config ([info], null when there is none or it does not read; tapping picks a
 * file) and the networks it reaches. While a stored config is still [reading], its line is empty.
 */
@Composable
fun NebulaScreen(padding: PaddingValues, enabled: Boolean, info: NebulaInfo?, onEnabled: (Boolean) -> Unit, onPickConfig: () -> Unit, reading: Boolean = false) {
    Column(Modifier.fillMaxSize().testTag(NEBULA_PAGE).verticalScroll(rememberScrollState()).padding(padding)) {
        SwitchRow(
            stringResource(R.string.nebula_enabled),
            stringResource(R.string.nebula_enabled_summary),
            null,
            enabled,
            onEnabled,
            // A config that stopped reading, such as one set through the API, can still be turned off.
            enabled = info != null || enabled,
        )
        val summary = info?.let {
            stringResource(
                if (it.expires < System.currentTimeMillis()) R.string.nebula_config_expired else R.string.nebula_config_summary,
                it.name,
                it.address,
                remember(it.expires) { DateFormat.getDateInstance().format(Date(it.expires)) },
            )
        } ?: if (reading) "" else stringResource(R.string.nebula_config_none)
        SettingRow(stringResource(R.string.nebula_config), summary, null, onPickConfig)
        if (info != null) SettingRow(stringResource(R.string.nebula_networks), info.networks.joinToString(", "), null, null)
    }
}

/** Test tag of the Nebula page. */
const val NEBULA_PAGE = "nebula_page"
