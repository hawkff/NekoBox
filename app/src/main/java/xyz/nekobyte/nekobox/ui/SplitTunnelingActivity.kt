package xyz.nekobyte.nekobox.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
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
import xyz.nekobyte.nekobox.ui.compose.DETAILS_IN
import xyz.nekobyte.nekobox.ui.compose.DETAILS_OUT
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.ui.compose.copiedAppList
import xyz.nekobyte.nekobox.ui.compose.pastedAppList
import xyz.nekobyte.nekobox.ui.compose.toggleOnMenuKey
import xyz.nekobyte.nekobox.utils.NGUtil
import xyz.nekobyte.nekobox.utils.PackageCache

/**
 * Split tunneling: the switch in the top bar turns it on or off, the mode (two radio rows, each saying what it means)
 * says whether only the chosen apps use the VPN or the chosen apps skip it, and the list chooses them
 * (DataStore.proxyApps, bypass and individual). Each change is saved at once; while the VPN runs it applies with Apply.
 */
class SplitTunnelingActivity : ThemedActivity() {
    companion object {
        /** Opens the screen: every row and link that leads to split tunneling comes here. */
        fun open(context: Context) = context.startActivity(Intent(context, SplitTunnelingActivity::class.java))
    }

    private val selection = AppSelection({ DataStore.individual }, DataStore.individualLock) { DataStore.individual = it }
    private val menu = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setComposeContent { NekoTheme { Screen() } }
    }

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
            // Beside the switch a long title (Russian's) takes two lines and then shrinks, rather than being cut off.
            titleContent = {
                val style = MaterialTheme.typography.titleLarge
                Text(
                    title,
                    style = style.copy(lineHeight = 1.2.em),
                    maxLines = 2,
                    autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = style.fontSize),
                )
            },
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
            Column(Modifier.fillMaxSize()) {
                PinnedApplyBar(padding.calculateTopPadding())
                AppPicker(selection, appsOnly = false, contentPadding = padding) {
                    item(key = "mode") {
                        val count = selection.selectedCount
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            if (!on) {
                                Text(
                                    stringResource(R.string.split_tunneling_disabled),
                                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            Column(Modifier.selectableGroup()) {
                                ModeRow(!bypass, R.string.split_tunneling_only_chosen, if (count == 0) R.string.split_tunneling_only_none else R.string.split_tunneling_only_chosen_summary) { DataStore.bypass = false }
                                ModeRow(bypass, R.string.split_tunneling_skip_chosen, if (count == 0) R.string.split_tunneling_skip_none else R.string.split_tunneling_skip_chosen_summary) { DataStore.bypass = true }
                            }
                            Text(
                                stringResource(R.string.split_tunneling_selected, count),
                                Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp).semantics { heading() },
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.titleSmall,
                            )
                        }
                    }
                }
            }
        }
        if (autoSelecting) {
            ConfirmDialog(stringResource(R.string.confirm), stringResource(R.string.auto_select_proxy_apps_message), stringResource(R.string.yes), { autoSelecting = false }, ::autoSelect)
        }
    }

    @Composable
    private fun ModeRow(selected: Boolean, label: Int, meaning: Int, onSelect: () -> Unit) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = onSelect).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected, null)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
                if (selected) Text(stringResource(meaning), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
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

/**
 * Apply under the top bar of a screen in its own window, above the list that follows it in a column: it takes its room
 * from the list as it opens. [top] is the room the list keeps for a bar it scrolls beneath, which this one stays clear of.
 */
@Composable
internal fun ThemedActivity.PinnedApplyBar(top: Dp) {
    AnimatedVisibility(rememberApplyOffered(), Modifier.zIndex(1f).offset(y = top), enter = DETAILS_IN, exit = DETAILS_OUT) {
        ApplyReloadBar(Modifier.testTag(APPLY_BAR)) {
            if (!isFinishing && !isDestroyed) snackbar(R.string.service_failed).show()
        }
    }
}
