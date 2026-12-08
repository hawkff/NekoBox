package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ui.compose.AppListMenu
import xyz.nekobyte.nekobox.ui.compose.AppPicker
import xyz.nekobyte.nekobox.ui.compose.AppSelection
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.ui.compose.copiedAppList
import xyz.nekobyte.nekobox.ui.compose.pastedAppList
import xyz.nekobyte.nekobox.ui.compose.toggleOnMenuKey
import xyz.nekobyte.nekobox.utils.NGUtil
import xyz.nekobyte.nekobox.utils.PackageCache

/**
 * Split tunneling: the switch in the top bar turns it on or off, the mode says whether only the chosen apps use the VPN
 * or the chosen apps skip it, and the list chooses them (DataStore.proxyApps, bypass and individual). Each change is
 * saved at once; while the VPN runs it applies with Apply.
 */
class SplitTunnelingActivity : ThemedActivity() {
    companion object {
        /** Opens the screen: every row and link that leads to split tunneling comes here. */
        fun open(context: Context) = context.startActivity(Intent(context, SplitTunnelingActivity::class.java))
    }

    private val selection = AppSelection({ DataStore.individual }) { DataStore.individual = it }
    private val menu = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setComposeContent { NekoTheme { Screen() } }
    }

    // System Back only, as on the other Compose screens.
    override fun canSwipeBack() = false

    override fun onKeyUp(keyCode: Int, event: KeyEvent?) = toggleOnMenuKey(keyCode, menu) || super.onKeyUp(keyCode, event)

    @Composable
    private fun Screen() {
        // As stored, also when the local API changes them while the screen shows; the controls only write.
        val store = DataStore.configurationStore
        val on by remember { store.flow(Key.PROXY_APPS) { DataStore.proxyApps } }.collectAsState(DataStore.proxyApps)
        val bypass by remember { store.flow(Key.BYPASS_MODE) { DataStore.bypass } }.collectAsState(DataStore.bypass)
        LaunchedEffect(Unit) { store.flow(Key.INDIVIDUAL) { DataStore.individual }.collect(selection::show) }
        var autoSelecting by rememberSaveable { mutableStateOf(false) }
        val title = stringResource(R.string.split_tunneling)
        NekoScaffold(
            title,
            onOpenDrawer = {},
            bottomRoom = 0.dp,
            onUp = ::finish,
            liveGlass = false,
            actions = { glass ->
                // In the bar's own colors: on a bar of the theme's primary color the default track would vanish.
                val bar = LocalContentColor.current
                Switch(
                    on,
                    { DataStore.proxyApps = it },
                    Modifier.semantics { contentDescription = title },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.primary,
                        checkedTrackColor = bar,
                        checkedBorderColor = bar,
                        uncheckedThumbColor = bar,
                        uncheckedTrackColor = Color.Transparent,
                        uncheckedBorderColor = bar,
                    ),
                )
                AppListMenu(
                    glass,
                    menu,
                    listOf(
                        R.string.auto_select_proxy_apps to { autoSelecting = true },
                        R.string.invert_selections to selection::invert,
                        R.string.clear_selections to selection::clear,
                        R.string.action_export_clipboard to ::copyList,
                        R.string.action_import to ::pasteList,
                    ),
                )
            },
        ) { padding ->
            // Apply stays in view, under the top bar, while changes are pending and the VPN runs: no message or keyboard at
            // the bottom covers it.
            val pending by SplitTunnelingReload.pending.collectAsState()
            val service by DataStore.serviceStates.collectAsState()
            val offered = pending && service.canStop
            var barHeight by remember { mutableStateOf(0.dp) }
            val top = padding.calculateTopPadding()
            Box(Modifier.fillMaxSize()) {
                AppPicker(
                    selection,
                    appsOnly = false,
                    showSystemAtFirst = true,
                    contentPadding = PaddingValues(top = top + if (offered) barHeight else 0.dp, bottom = padding.calculateBottomPadding()),
                ) {
                    item(key = "mode") {
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                            listOf(false to R.string.split_tunneling_only_chosen, true to R.string.split_tunneling_skip_chosen).forEachIndexed { index, (skips, label) ->
                                SegmentedButton(
                                    bypass == skips,
                                    { DataStore.bypass = skips },
                                    SegmentedButtonDefaults.itemShape(index, 2),
                                ) { Text(stringResource(label)) }
                            }
                        }
                    }
                }
                if (offered) {
                    val density = LocalDensity.current
                    ApplyBar(Modifier.padding(top = top).onSizeChanged { barHeight = with(density) { it.height.toDp() } })
                }
            }
        }
        if (autoSelecting) {
            ConfirmDialog(stringResource(R.string.confirm), stringResource(R.string.auto_select_proxy_apps_message), stringResource(R.string.yes), { autoSelecting = false }, ::autoSelect)
        }
    }

    /** The pending changes and their Apply. */
    @Composable
    private fun ApplyBar(modifier: Modifier) {
        Surface(modifier.fillMaxWidth().testTag(APPLY_BAR).semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 3.dp) {
            Row(Modifier.heightIn(min = 56.dp).padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.need_reload), Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
                TextButton({ SplitTunnelingReload.applyFrom { if (!isFinishing && !isDestroyed) snackbar(R.string.service_failed).show() } }) { Text(stringResource(R.string.apply)) }
            }
        }
    }

    /**
     * Chooses the apps of the bundled list of apps that need the proxy (and the system's UID 1000): those in "only chosen
     * apps" mode, the others when the chosen apps skip the VPN. The VPN takes a UID whole, so a UID that holds one app
     * needing the proxy counts as needing it.
     */
    private fun autoSelect() {
        val apps = selection.apps ?: return
        try {
            val needProxy = NGUtil.readTextFromAssets(app, "proxy_packagename.txt").split("\n").toSet()
            val proxied = PackageCache.installedPackages.mapNotNullTo(HashSet()) { (name, info) ->
                info.applicationInfo?.uid?.takeIf { name in needProxy || it == 1000 }
            }
            val bypass = DataStore.bypass
            selection.replace(apps.filter { (it.uid in proxied) != bypass }.joinToString("\n") { it.packageName })
        } catch (e: Exception) {
            Logs.e(e)
        }
    }

    private fun copyList() {
        snackbar(if (NekoBox.trySetPrimaryClip(copiedAppList(DataStore.bypass, DataStore.individual))) R.string.action_export_msg else R.string.action_export_err).show()
    }

    /** Takes the copied mode and apps. */
    private fun pasteList() {
        val (bypass, packages) = pastedAppList(NekoBox.getClipboardText(), android = true) ?: return snackbar(R.string.action_import_err).show()
        // Before the change: an Apply offered for it takes the message's place.
        snackbar(R.string.action_import_msg).show()
        DataStore.bypass = bypass
        selection.replace(packages)
    }
}

/** Test tag of Split tunneling's Apply bar. */
const val APPLY_BAR = "apply_bar"
