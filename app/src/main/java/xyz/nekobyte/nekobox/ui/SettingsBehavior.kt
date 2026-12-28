package xyz.nekobyte.nekobox.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.TrafficSniffing
import xyz.nekobyte.nekobox.bg.AppUpdates
import xyz.nekobyte.nekobox.bg.LocationSpoofing
import xyz.nekobyte.nekobox.bg.LocationTurnOffReceiver
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.bg.parseMockCoordinates
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.remoteRuleSetUpdateInterval
import xyz.nekobyte.nekobox.ui.compose.ChoiceDialog
import xyz.nekobyte.nekobox.ui.compose.ChoiceRow
import xyz.nekobyte.nekobox.ui.compose.ConfirmDialog
import xyz.nekobyte.nekobox.ui.compose.NumberDialog
import xyz.nekobyte.nekobox.ui.compose.SectionHeader
import xyz.nekobyte.nekobox.ui.compose.SettingRow
import xyz.nekobyte.nekobox.ui.compose.SwitchRow
import xyz.nekobyte.nekobox.ui.compose.TextDialog
import xyz.nekobyte.nekobox.ui.compose.TwoTargetSwitchRow
import xyz.nekobyte.nekobox.ui.compose.drawablePainter
import xyz.nekobyte.nekobox.ui.profile.ConfigEditActivity
import xyz.nekobyte.nekobox.utils.AppLocale
import xyz.nekobyte.nekobox.utils.CORE_CRASH_FILE
import xyz.nekobyte.nekobox.utils.Theme
import xyz.nekobyte.nekobox.utils.UI_CRASH_FILE
import java.io.File

/**
 * The value [item] shows: the stored one, or while the store has none, the one the app reads then. Unknown glass styles
 * and proxy engines use the default. Keep the stored value, as it may come from a newer version that offers it.
 */
internal fun settingValue(item: SettingItem): Any? {
    val store = DataStore.configurationStore
    val key = item.key ?: return null
    return when (item.kind) {
        SettingKind.SWITCH, SettingKind.TWO_TARGET_SWITCH -> store.getBoolean(key, item.default == "true")

        SettingKind.THEME -> DataStore.appTheme

        // In full while unset, so that OK on the untouched list saves the list the app uses; the port the app listens on.
        SettingKind.TEXT -> when (key) {
            Key.HTTP_PROXY_BYPASS -> DataStore.httpProxyBypass
            Key.MIXED_PORT -> store.getString(key) ?: DataStore.mixedPort.toString()
            else -> store.getString(key, item.default.orEmpty())
        }

        SettingKind.CHOICE -> store.getString(key, item.default.orEmpty()).let { value ->
            if (key in DEFAULT_ON_UNKNOWN_CHOICE && value !in item.values) item.default.orEmpty() else value
        }

        SettingKind.MTU, SettingKind.URL_TEST, SettingKind.CONFIG -> store.getString(key, item.default.orEmpty())

        else -> null
    }
}

private val DEFAULT_ON_UNKNOWN_CHOICE = setOf(Key.GLASS_OPACITY, Key.GLASS_BLUR, Key.PROXY_ENGINE)

// A change of these reaches the running service once the user applies it.
private val RELOADS = setOf(
    Key.PROXY_ENGINE, Key.TUN_IMPLEMENTATION, Key.MTU, Key.ACQUIRE_WAKE_LOCK, Key.WEBRTC_LEAK_PROTECTION, Key.GPS_COORDINATES, Key.GPS_LOOKUP_URL,
    Key.BYPASS_LAN, Key.BYPASS_LAN_IN_CORE, Key.TRAFFIC_SNIFFING, Key.RESOLVE_DESTINATION, Key.IPV6_MODE,
    Key.REMOTE_DNS, Key.DIRECT_DNS, Key.ENABLE_DNS_ROUTING, Key.ENABLE_FAKEDNS, Key.DNS_HOSTS,
    "domain_strategy_for_remote", "domain_strategy_for_direct", "domain_strategy_for_server",
    Key.MIXED_PORT, Key.APPEND_HTTP_PROXY, Key.HTTP_PROXY_BYPASS, Key.ALLOW_ACCESS,
    Key.GLOBAL_ALLOW_INSECURE, Key.ENABLE_TLS_FRAGMENT,
    Key.PROFILE_TRAFFIC_STATISTICS, Key.SPEED_INTERVAL, Key.SHOW_DIRECT_SPEED,
)

// The theme's colors and the glass layers are set up when an activity starts, and the bottom bar and each list's room
// for it when a screen does: the change is saved, then the activity is recreated.
private val RECREATES = setOf(Key.MATERIAL_YOU, Key.LIQUID_GLASS, Key.GLASS_OPACITY, Key.GLASS_BLUR, Key.SHOW_BOTTOM_BAR)

// Lists, one entry a line: the core reads the resolvers one a line too.
private val MULTILINE_TEXT = setOf(Key.REMOTE_DNS, Key.DIRECT_DNS, Key.DNS_HOSTS, Key.HTTP_PROXY_BYPASS)

// The local proxy's port: up to five digits.
private const val PORT_DIGITS = 5

// Between a setting's key and the dialog that followed its first one, in SettingsBehavior.editing.
private const val STAGE = "/"

// The MTU list's last value, which asks for a number.
private const val MTU_CUSTOM = "custom"

/**
 * What each setting of the Settings screen, and of Routing's options, does besides being saved, by its key: what it asks
 * first, what it changes at once, how it reads and when it shows. Rows come from the Settings files ([SettingItem]);
 * values come from the store as it changes, also from another process or a restore.
 */
internal class SettingsBehavior(private val fragment: Fragment) {
    private val context: Context get() = fragment.requireContext()
    private val store get() = DataStore.configurationStore

    // A dialog over the screen.
    private var dialog by mutableStateOf<(@Composable () -> Unit)?>(null)

    // Bumped when what the system holds may have changed: the screen resumed, a removal answered.
    private var systemReads by mutableIntStateOf(0)

    // Bumped when the app icon changed; the store does not hold it.
    private var iconChanges by mutableIntStateOf(0)

    fun systemChanged() {
        systemReads++
    }

    @Composable
    fun Dialog() {
        dialog?.invoke()
    }

    /**
     * The setting whose dialog is open, if a tap on its row opened it, and after [STAGE] the dialog that followed the first
     * one, if any: the screen keeps it across a recreation.
     */
    var editing: String? = null
        private set

    private fun show(key: String? = null, content: @Composable () -> Unit) {
        dialog = content
        editing = key
    }

    private val dismiss = {
        dialog = null
        editing = null
    }

    /**
     * Opens the dialog of [editing] again after the activity was recreated, through the same code that opened it, so the
     * dialog's own saved state brings back what was typed.
     */
    fun reopen(editing: String) {
        val key = editing.substringBefore(STAGE)
        val stage = editing.substringAfter(STAGE, "")
        val item = SettingsPages.byKey.values.firstNotNullOfOrNull { file -> readSettingsSchema(context, file).firstOrNull { it.key == key } } ?: return
        // The row may have been turned off meanwhile, as Night mode by a dark-only theme: then its dialog stays closed.
        if (!eligible(item)) return
        when {
            stage.isEmpty() -> click(item, settingValue(item))
            item.kind == SettingKind.MTU -> showCustomMtu(item, settingValue(item) as String)
            item.kind == SettingKind.LAUNCHER_ICON -> LauncherIcon.entries.firstOrNull { it.name == stage }?.let { confirmLauncherIcon(key, it) }
        }
    }

    @Composable
    private fun <T> stored(key: String, read: () -> T): T = remember(key) { store.flow(key, read) }.collectAsState(read()).value

    /** Whether [item] shows here: some rows follow another setting or what the system has. */
    @Composable
    fun visible(item: SettingItem): Boolean = when (item.key) {
        Key.GPS_SPOOFING_REMOVE -> mayRemain()

        Key.RULES_GEOSITE_URL, Key.RULES_GEOIP_URL -> stored(Key.RULES_PROVIDER) { DataStore.rulesProvider } == 4

        Key.CHECK_UPDATES -> AppUpdates.checksReleases

        // A row of its own on the Settings hub (SettingsPages.screenRows), not on Routing options.
        Key.PROXY_APPS -> false

        else -> item.visible
    }

    // The record of a simulated location is a file: read off the main thread, the row follows the newest read.
    @Composable
    private fun mayRemain(): Boolean {
        val context = LocalContext.current
        return produceState(false, systemReads) { value = withContext(Dispatchers.Default) { LocationSpoofing.mayRemain(context) } }.value
    }

    /**
     * The page of the hub row [key]: its rows as they show here. A [highlight]ed setting, such as a search result's, comes
     * into view and flashes for a second, then [onHighlighted] runs; one hidden here, as one this Android lacks, is skipped.
     */
    @Composable
    fun Page(key: String, highlight: String?, padding: PaddingValues, onHighlighted: () -> Unit, content: (@Composable () -> Unit)? = null) {
        val context = LocalContext.current
        val items = remember(key) {
            val unavailable = SettingsPages.unavailableKeys()
            readSettingsSchema(context, SettingsPages.byKey.getValue(key)).filter { it.key !in unavailable }
        }
        val shown = items.filter { visible(it) }
        val list = rememberLazyListState()
        var flashing by remember { mutableStateOf<String?>(null) }
        // Keyed, so a row that shows above meanwhile (the simulated-location removal) leaves the flashing one in view.
        LazyColumn(Modifier.fillMaxSize().testTag(SETTINGS_LIST), list, padding) {
            if (content != null) item { content() }
            items(shown, { it.key ?: "category ${it.title}" }) {
                Row(it, it.key != null && it.key == flashing)
                // A link, not a second switch or a duplicate search result.
                if (it.key == Key.SERVICE_MODE) {
                    SettingRow(
                        stringResource(R.string.route_opt_bypass_lan),
                        stringResource(R.string.connection_lan_shortcut),
                        painterResource(R.drawable.ic_alt_route),
                        { (fragment.requireActivity() as MainActivity).openLanSettings() },
                    )
                }
            }
        }
        LaunchedEffect(highlight) {
            flashing = null
            if (highlight == null) return@LaunchedEffect
            if (highlight == key) {
                list.scrollToItem(0)
                onHighlighted()
                return@LaunchedEffect
            }
            val index = shown.indexOfFirst { it.key == highlight }
            if (index < 0) return@LaunchedEffect
            val first = if (shown.getOrNull(index - 1)?.kind == SettingKind.CATEGORY) index - 1 else index
            list.scrollToItem(if (content == null) first else first + 1)
            flashing = highlight
            delay(1000)
            flashing = null
            onHighlighted()
        }
    }

    /** [item]'s row; a two-target row's body runs [onOpen], by default opening the app list. */
    @Composable
    fun Row(item: SettingItem, highlighted: Boolean, onOpen: () -> Unit = ::openAppList) {
        if (item.kind == SettingKind.CATEGORY) return SectionHeader(item.title)
        val key = requireNotNull(item.key) { "Settings row without key: ${item.title}" }
        val icon = if (item.icon != 0) painterResource(item.icon) else null
        val value = stored(key) { settingValue(item) }
        val enabled = enabled(item)
        when (item.kind) {
            SettingKind.SWITCH -> SwitchRow(
                item.title,
                summary(item, value),
                icon,
                value as Boolean,
                { change(item, it) },
                enabled = enabled,
                highlighted = highlighted,
                // Under Dynamic wallpaper colors are on whatever the switch says: it is not shown, and its value is left.
                showSwitch = !(key == Key.MATERIAL_YOU && appTheme() == Theme.DYNAMIC),
            )

            SettingKind.TWO_TARGET_SWITCH -> TwoTargetSwitchRow(
                item.title,
                summary(item, value),
                icon,
                value as Boolean,
                { change(item, it) },
                onOpen,
                stringResource(R.string.split_tunneling_choose_apps),
                highlighted,
            )

            else -> SettingRow(
                item.title,
                summary(item, value),
                icon,
                if (item.selectable) ({ click(item, value) }) else null,
                enabled = enabled,
                highlighted = highlighted,
                content = trailing(item),
            )
        }
    }

    // The settings a row's state follows are observed, so it updates when they change; [eligible] decides.
    @Composable
    private fun enabled(item: SettingItem): Boolean {
        item.dependency?.let { stored(it) { store.getBoolean(it, false) } }
        when (item.key) {
            Key.NIGHT_THEME, Key.MATERIAL_YOU -> appTheme()
            Key.KILL_SWITCH, Key.WEBRTC_LEAK_PROTECTION, Key.GPS_SPOOFING -> vpnMode()
        }
        return eligible(item)
    }

    /** Whether [item] can be changed now; checked when a row is drawn, and again when a dialog reopens or saves. */
    private fun eligible(item: SettingItem): Boolean {
        // A row that depends on a switch is off while the switch is.
        if (item.dependency?.let { store.getBoolean(it, false) } == false) return false
        return when (item.key) {
            // A dark-only theme ignores the night setting.
            Key.NIGHT_THEME -> !Theme.darkOnly(DataStore.appTheme)

            Key.MATERIAL_YOU -> DataStore.appTheme != Theme.DYNAMIC

            Key.KILL_SWITCH, Key.WEBRTC_LEAK_PROTECTION, Key.GPS_SPOOFING -> DataStore.serviceMode == Key.MODE_VPN

            else -> true
        }
    }

    // The theme, followed also when the local API changes it while this screen shows.
    @Composable
    private fun appTheme() = stored(Key.APP_THEME) { DataStore.appTheme }

    @Composable
    private fun vpnMode() = stored(Key.SERVICE_MODE) { DataStore.serviceMode } == Key.MODE_VPN

    @Composable
    private fun summary(item: SettingItem, value: Any?): String? {
        if (item.kind == SettingKind.LAUNCHER_ICON) return launcherIcon()?.let { stringResource(it.label) }.orEmpty()
        when (item.key) {
            Key.NIGHT_THEME -> if (Theme.darkOnly(appTheme())) return stringResource(R.string.night_mode_dark_only)

            Key.MATERIAL_YOU -> if (appTheme() == Theme.DYNAMIC) return stringResource(R.string.material_you_dynamic)

            Key.BYPASS_LAN -> if (!vpnMode()) {
                return stringResource(if (stored(Key.GLOBAL_MODE) { DataStore.globalMode }) R.string.lan_proxy_global else R.string.lan_proxy_only)
            }

            Key.BYPASS_LAN_IN_CORE -> if (stored(Key.GLOBAL_MODE) { DataStore.globalMode }) {
                return stringResource(R.string.lan_fallback_global)
            }

            Key.TRAFFIC_SNIFFING -> {
                val index = item.values.indexOf(value).takeIf { it >= 0 } ?: TrafficSniffing.ROUTING
                return listOfNotNull(item.entries.getOrNull(index), item.entrySummaries?.getOrNull(index)).joinToString("\n")
            }

            Key.RULES_UPDATE_INTERVAL -> return remoteRuleSetUpdateInterval(value as String) ?: stringResource(R.string.ruleset_update_daily)

            Key.MTU -> return value as String

            // The row's question, then which apps use the VPN, counted.
            Key.PROXY_APPS -> {
                val count = stored(Key.INDIVIDUAL) { DataStore.individual }.lines().count { it.isNotBlank() }
                val bypass = stored(Key.BYPASS_MODE) { DataStore.bypass }
                val state = when {
                    value != true -> stringResource(R.string.split_tunneling_off)
                    bypass -> pluralStringResource(R.plurals.split_tunneling_skip, count, count)
                    else -> pluralStringResource(R.plurals.split_tunneling_only, count, count)
                }
                return listOfNotNull(item.summary, state).joinToString("\n")
            }

            // The hosts list can be long: its entries are counted, comment lines left out.
            Key.DNS_HOSTS -> {
                val count = (value as String).lineSequence().map { it.trim() }.count { it.isNotEmpty() && !it.startsWith("#") }
                return if (count == 0) stringResource(R.string.not_set) else pluralStringResource(R.plurals.dns_hosts_lines, count, count)
            }

            Key.LOG_BUF_SIZE -> return stringResource(R.string.log_buffer_size_summary, stored(Key.LOG_BUF_SIZE) { logBufferSize() })

            // A refusal or a pause stays visible here until automation works again.
            Key.NETWORK_AUTOMATION -> {
                val paused = stored(Key.NETWORK_AUTOMATION_PAUSED) { DataStore.automationPaused }
                val blocked = stored(Key.NETWORK_AUTOMATION_BLOCKED) { DataStore.networkAutomationBlocked }
                return stringResource(remember(value, paused, blocked, systemReads) { NetworkAutomation.status() })
            }

            Key.PROTECTION_ALWAYS_ON, Key.PROTECTION_LOCKDOWN, Key.PROTECTION_BATTERY -> return stringResource(protectionSummary(item.key))

            Key.GLOBAL_CUSTOM_CONFIG -> {
                val lines = (value as String).takeIf { it.isNotBlank() }?.split('\n')?.size
                return if (lines == null) stringResource(R.string.not_set) else pluralStringResource(R.plurals.config_lines, lines, lines)
            }
        }
        // A switch's summary is its text, whatever the file asks.
        if (!item.showsValue || value !is String) return item.summary
        return when (item.kind) {
            SettingKind.CHOICE -> item.entries.getOrNull(item.values.indexOf(value))
            else -> value.ifEmpty { stringResource(R.string.not_set) }
        }
    }

    // System state that changes outside the app, read again on every resume (after the user returns from the system's
    // settings).
    @Composable
    private fun protectionSummary(key: String?): Int {
        val vpnMode = vpnMode()
        return remember(key, vpnMode, systemReads) {
            when {
                key == Key.PROTECTION_BATTERY -> if (NekoBox.power.isIgnoringBatteryOptimizations(app.packageName)) {
                    R.string.protection_battery_unrestricted
                } else {
                    R.string.protection_battery_optimized
                }

                !vpnMode -> R.string.protection_proxy_mode

                Build.VERSION.SDK_INT < 29 -> R.string.protection_unknown

                else -> {
                    // isAlwaysOn/isLockdownEnabled answer for the calling app through a static system binder and never
                    // touch the service instance, so a bare VpnService object works from the UI process while the
                    // tunnel is down.
                    val vpn = android.net.VpnService()
                    if (key == Key.PROTECTION_ALWAYS_ON) {
                        if (vpn.isAlwaysOn) R.string.protection_always_on_enabled else R.string.protection_always_on_disabled
                    } else {
                        if (vpn.isLockdownEnabled) R.string.protection_lockdown_enabled else R.string.protection_lockdown_disabled
                    }
                }
            }
        }
    }

    // The icon in use, which a file and the package manager tell: read off the main thread, null until the first read.
    @Composable
    private fun launcherIcon(): LauncherIcon? {
        val context = LocalContext.current
        return produceState<LauncherIcon?>(null, iconChanges) { value = withContext(Dispatchers.IO) { LauncherIcon.current(context) } }.value
    }

    // What ends a row besides a switch: the theme's color, the app icon in use.
    private fun trailing(item: SettingItem): (@Composable () -> Unit)? = when (item.kind) {
        SettingKind.THEME -> {
            { Icon(painterResource(R.drawable.ic_baseline_fiber_manual_record_24), null, Modifier.size(48.dp), MaterialTheme.colorScheme.primary) }
        }

        SettingKind.LAUNCHER_ICON -> {
            {
                // Its room is kept while it is read and drawn.
                Box(Modifier.size(48.dp)) {
                    launcherIcon()?.let { drawablePainter(it.icon, 48.dp) }?.let { Image(it, null, Modifier.fillMaxSize().testTag(LAUNCHER_ICON_IN_USE)) }
                }
            }
        }

        else -> null
    }

    // The core keeps at least 50 KB; 0 means never set.
    private fun logBufferSize() = DataStore.logBufSize.coerceAtLeast(50)

    // ACTION_VPN_SETTINGS is API 24; on 23 the resolve fails and openSystemSettings falls back.
    @SuppressLint("InlinedApi")
    private fun click(item: SettingItem, value: Any?) {
        val title = item.title
        when (item.key) {
            Key.NETWORK_AUTOMATION_RULES -> fragment.startActivity(Intent(context, NetworkAutomationActivity::class.java))

            Key.RULE_SETS -> fragment.startActivity(Intent(context, AssetsActivity::class.java))

            Key.PROTECTION_ALWAYS_ON, Key.PROTECTION_LOCKDOWN -> openSystemSettings(Settings.ACTION_VPN_SETTINGS)

            Key.PROTECTION_BATTERY -> openSystemSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

            Key.GPS_SPOOFING_REMOVE -> askToRemoveSimulatedLocation()

            Key.LOG_BUF_SIZE -> show(item.key) {
                NumberDialog(title, logBufferSize(), 50..16_384, dismiss) {
                    DataStore.logBufSize = it
                    fragment.needRestart()
                }
            }

            "widgetStyle" -> {
                val ids = connectionWidgetIds(context)
                fun edit(id: Int) = fragment.startActivity(widgetEditorIntent(context, id))
                when (ids.size) {
                    0 -> fragment.snackbar(R.string.widget_editor_add_first).show()

                    1 -> edit(ids.single())

                    else -> show(item.key) {
                        val rows = remember { ids.map { widgetChoice(context, it) } }
                        ChoiceDialog(title, rows, -1, dismiss) { edit(ids[it]) }
                    }
                }
            }

            "resetSettings" -> confirmReset()

            Key.CLEAR_CACHE -> MaterialAlertDialogBuilder(context)
                .setTitle(R.string.clear_cache)
                .setMessage(R.string.clear_cache_confirm)
                .setPositiveButton(android.R.string.ok) { _, _ -> clearAppCache() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()

            else -> when (item.kind) {
                SettingKind.CHOICE -> show(item.key) {
                    val rows = item.entries.mapIndexed { index, name -> ChoiceRow(name, item.entrySummaries?.getOrNull(index)) }
                    ChoiceDialog(title, rows, item.values.indexOf(value), dismiss) { change(item, item.values[it]) }
                }

                SettingKind.TEXT -> show(item.key) {
                    TextDialog(
                        title,
                        item.dialogMessage,
                        value as String,
                        dismiss,
                        multiline = item.key in MULTILINE_TEXT,
                        numeric = item.key == Key.MIXED_PORT,
                        maxLength = PORT_DIGITS,
                    ) { change(item, it) }
                }

                // A value not in the list was typed in: its row is Custom, the last one, which asks for any number.
                SettingKind.MTU -> show(item.key) {
                    val rows = item.entries.mapIndexed { index, name -> ChoiceRow(name, item.entrySummaries?.getOrNull(index)) }
                    val checked = item.values.indexOf(value).takeIf { it >= 0 } ?: item.values.lastIndex
                    ChoiceDialog(title, rows, checked, dismiss) { index ->
                        if (item.values[index] != MTU_CUSTOM) return@ChoiceDialog change(item, item.values[index])
                        showCustomMtu(item, value as String)
                    }
                }

                SettingKind.THEME -> show(item.key) { ThemeDialog(title, dismiss, ::pickTheme) }

                SettingKind.LAUNCHER_ICON -> show(item.key) { LauncherIconDialog(requireNotNull(item.key), title) }

                SettingKind.URL_TEST -> show(item.key) { UrlTestDialog(title, dismiss) }

                SettingKind.CONFIG -> fragment.startActivity(
                    Intent(context, ConfigEditActivity::class.java).putExtra("useConfigStore", "1").putExtra("key", item.key),
                )

                else -> Unit
            }
        }
    }

    private fun showCustomMtu(item: SettingItem, value: String) = show("${item.key}$STAGE$MTU_CUSTOM") {
        NumberDialog(item.title, value.toIntOrNull() ?: 1500, 1000..10000, dismiss) { change(item, it.toString()) }
    }

    /** The app icon picker: the icons with their previews; a change asks first. */
    @Composable
    private fun LauncherIconDialog(key: String, title: String) {
        val icons = LauncherIcon.entries
        val current = launcherIcon()
        // Clear until its icon is drawn, so each row keeps the room.
        val rows = icons.map { ChoiceRow(stringResource(it.label), it.summary?.let { summary -> stringResource(summary) }, drawablePainter(it.icon, 48.dp) ?: ColorPainter(Color.Transparent)) }
        ChoiceDialog(title, rows, icons.indexOfFirst { it == current }, dismiss) { index ->
            val picked = icons[index]
            // Picking the icon shown again puts every alias back as it should be.
            if (picked == current) return@ChoiceDialog applyLauncherIcon(picked)
            confirmLauncherIcon(key, picked)
        }
    }

    private fun confirmLauncherIcon(key: String, picked: LauncherIcon) = show("$key$STAGE${picked.name}") {
        ConfirmDialog(
            stringResource(R.string.launcher_icon_change_title),
            stringResource(R.string.launcher_icon_change_message),
            stringResource(R.string.launcher_icon_change),
            dismiss,
        ) { applyLauncherIcon(picked) }
    }

    // Off the main thread: a switch waits for the one under way, or for the reconciliation at start.
    private fun applyLauncherIcon(picked: LauncherIcon) {
        val app = context.applicationContext
        runOnDefaultDispatcher {
            val switched = picked.trySelect(app)
            onMainDispatcher {
                if (!switched && fragment.isAdded) fragment.snackbar(R.string.launcher_icon_change_failed).show()
                iconChanges++
            }
            // Pinned profile shortcuts name the launcher entry they belong to.
            migratePinnedProfileShortcuts(app)
        }
    }

    /** Saves [value] for [item] unless its setting asks first or refuses it, then does what the change needs. */
    fun change(item: SettingItem, value: Any) {
        val key = requireNotNull(item.key)
        // A dialog can outlive its row's eligibility, as a Night mode picker left open while the theme became dark-only.
        if (!eligible(item)) return
        // Picking from a list what is in effect changes nothing: the stored value, or without one what the app reads. A choice
        // can show a value it does not hold (a glass style no picker offers): picking that one saves it. A text confirmed with
        // OK is saved, the shown default too, so a settings backup holds it.
        val inEffect = if (item.kind == SettingKind.CHOICE || item.kind == SettingKind.MTU) store.getString(key) ?: settingValue(item) else store.getString(key)
        if (value is String && value == inEffect) return
        when {
            key == Key.SERVICE_MODE -> runOnDefaultDispatcher {
                val saved = runCatching { DnsSettings.selectServiceMode(value as String) }.getOrDefault(false)
                onMainDispatcher {
                    if (saved && DataStore.serviceState.started) NekoBox.stopService()
                    if (!saved && fragment.isAdded) message(R.string.dns_mode_service_locked)
                }
            }

            key == Key.KILL_SWITCH && value == true && !DnsSettings.canEnableKillSwitch -> message(R.string.dns_mode_protection_locked)

            key == Key.GPS_SPOOFING && value == true -> askToSpoof()

            key == Key.APPEND_HTTP_PROXY && value == true -> MaterialAlertDialogBuilder(context)
                .setTitle(R.string.append_http_proxy_security_title)
                .setMessage(R.string.append_http_proxy_security_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.enable_anyway) { _, _ -> save(key, true) }
                .show()

            // Turning reports on shows what they send first; turning them off needs no question.
            key == Key.HELP_TO_IMPROVE && value == true -> context.helpToImproveDialog()
                .setPositiveButton(R.string.help_to_improve_prompt_allow) { _, _ -> save(key, true) }
                .setNegativeButton(R.string.help_to_improve_prompt_deny, null)
                .show()

            key == Key.GPS_COORDINATES && runCatching { parseMockCoordinates(value as String) }.isFailure -> message(R.string.gps_spoofing_invalid_coordinates)

            key == Key.GPS_LOOKUP_URL && !lookupUrlAllowed(value as String) -> message(R.string.gps_spoofing_invalid_url)

            key == Key.REMOTE_DNS || key == Key.DIRECT_DNS -> save(key, sanitizeDns(value as String))

            // Tabs are valid separators in pasted hosts entries: spaces first, so the control-character sanitizing does
            // not merge the domain and address together.
            key == Key.DNS_HOSTS -> save(key, sanitizeDns((value as String).replace('\t', ' ')))

            else -> save(key, value)
        }
    }

    private fun lookupUrlAllowed(value: String): Boolean {
        val url = value.toHttpUrlOrNull() ?: return false
        return url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null
    }

    private fun sanitizeDns(value: String) = value.lines().joinToString("\n") { line -> line.filterNot { it.isISOControl() }.trim() }

    private fun save(key: String, value: Any) {
        if (key == Key.KILL_SWITCH && value == false) store.remove(DnsSettings.DNS_ONLY_CONSENT)
        if (value is Boolean) store.putBoolean(key, value) else store.putString(key, value as String)
        when (key) {
            Key.NIGHT_THEME -> {
                Theme.currentNightMode = (value as String).toInt()
                // A manual night-mode change takes precedence: no restore after a dark-only theme overrides it later.
                DataStore.nightThemeBeforeDracula = -1
                Theme.applyNightTheme()
            }

            in RECREATES -> ActivityCompat.recreate(fragment.requireActivity())

            Key.APP_LANGUAGE -> AppLocale.apply(value as String)

            Key.HIDE_FROM_RECENT_APPS -> (fragment.activity as? MainActivity)?.applyHideFromRecentApps(value as Boolean)

            Key.NETWORK_AUTOMATION -> {
                NetworkAutomation.onSwitched(context.applicationContext, value as Boolean)
                systemChanged()
            }

            // The switch only toggles, both ways; turning it on with no apps chosen opens the list to pick some. A running
            // VPN takes it on Apply, which ServiceReload offers for every change of the apps that use it.
            Key.PROXY_APPS -> if (value == true) {
                DataStore.dirty = true
                if (DataStore.individual.isBlank()) openAppList()
            }

            // Spoofing stops at once, the VPN staying connected; it starts with the next reload.
            Key.GPS_SPOOFING -> if (value == false) context.sendBroadcast(Intent(context, LocationTurnOffReceiver::class.java)) else ServiceReload.changed()

            Key.TRUST_USER_CERTIFICATES, Key.LOG_LEVEL -> fragment.needRestart()

            in RELOADS -> ServiceReload.changed()
        }
    }

    private fun openAppList() = SplitTunnelingActivity.open(context)

    private fun message(text: Int) {
        MaterialAlertDialogBuilder(context).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
    }

    private fun pickTheme(themeId: Int) {
        if (DataStore.serviceState.started) NekoBox.reloadService()
        val previousTheme = DataStore.appTheme
        // Dark-only themes (Dracula, Dark High Contrast) only look right in night mode: force it on so their dark canvas
        // (values-night) takes effect instead of a washed-out light surface, and remember the night-mode setting before
        // so leaving such a theme restores it.
        val enteringDarkOnly = themeId in Theme.DARK_ONLY_THEMES
        val leavingDarkOnly = previousTheme in Theme.DARK_ONLY_THEMES
        if (enteringDarkOnly) {
            if (!leavingDarkOnly && DataStore.nightTheme != 1) {
                DataStore.nightThemeBeforeDracula = DataStore.nightTheme
                Theme.currentNightMode = 1
                DataStore.nightTheme = 1
                Theme.applyNightTheme()
            }
        } else if (leavingDarkOnly) {
            val restore = DataStore.nightThemeBeforeDracula
            if (restore != -1) {
                DataStore.nightThemeBeforeDracula = -1
                Theme.currentNightMode = restore
                DataStore.nightTheme = restore
                Theme.applyNightTheme()
            }
        }
        DataStore.appTheme = themeId
        Theme.apply(app, themeId)
        fragment.requireActivity().apply {
            Theme.apply(this, themeId)
            ActivityCompat.recreate(this)
        }
    }

    // ACTION_APP_NOTIFICATION_SETTINGS is API 26; on older releases openSystemSettings falls back.
    @SuppressLint("InlinedApi")
    private fun askToSpoof() {
        val context = context
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.gps_spoofing)
            .setNegativeButton(android.R.string.cancel, null)
        when {
            !LocationSpoofing.supported(context) -> dialog.setMessage(R.string.gps_spoofing_unsupported)
                .setNegativeButton(android.R.string.ok, null)

            // Nothing is added while an earlier simulated location may remain, so the switch would show spoofing that
            // cannot run.
            LocationSpoofing.mayRemain(context) -> dialog.setMessage(R.string.gps_spoofing_remove_first)
                .setPositiveButton(R.string.gps_spoofing_remove_action) { _, _ -> askToRemoveSimulatedLocation() }

            !LocationSpoofing.mockLocationAllowed(context) -> dialog.setMessage(R.string.gps_spoofing_setup)
                .setPositiveButton(R.string.settings) { _, _ -> openSystemSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) }

            !LocationSpoofing.notificationsAllowed(context) -> dialog.setMessage(R.string.gps_spoofing_notifications)
                .setPositiveButton(R.string.settings) { _, _ ->
                    openSystemSettings(Settings.ACTION_APP_NOTIFICATION_SETTINGS) {
                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    }
                }

            else -> dialog.setMessage(context.getString(R.string.gps_spoofing_warning, DataStore.gpsLookupUrl))
                .setPositiveButton(R.string.enable_anyway) { _, _ -> save(Key.GPS_SPOOFING, true) }
        }
        dialog.show()
    }

    private fun askToRemoveSimulatedLocation() {
        val context = context
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.gps_spoofing_remove)
            .setNegativeButton(android.R.string.cancel, null)
        // Only the mock location app can remove a test provider.
        if (LocationSpoofing.mockLocationAllowed(context)) {
            dialog.setMessage(context.getString(R.string.gps_spoofing_remove_confirm, LocationSpoofing.standardProviders.joinToString(", ")))
                .setPositiveButton(R.string.gps_spoofing_remove_action) { _, _ -> removeSimulatedLocation() }
        } else {
            dialog.setMessage(R.string.gps_spoofing_remove_setup)
                .setPositiveButton(R.string.settings) { _, _ -> openSystemSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) }
        }
        dialog.show()
    }

    // The background process removes it and turns spoofing off; it reports whether nothing remains.
    private fun removeSimulatedLocation() {
        val context = context
        store.putBoolean(Key.GPS_SPOOFING, false)
        val outcome = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!fragment.isAdded) return
                fragment.snackbar(if (resultCode == Activity.RESULT_OK) R.string.gps_spoofing_removed else R.string.gps_spoofing_remove_failed).show()
                systemChanged()
            }
        }
        context.sendOrderedBroadcast(LocationSpoofing.confirmedRemoval(context), null, outcome, null, Activity.RESULT_CANCELED, null, null)
    }

    private fun openSystemSettings(action: String, extras: Intent.() -> Unit = {}) {
        try {
            fragment.startActivity(Intent(action).apply(extras))
        } catch (_: ActivityNotFoundException) {
            fragment.startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun confirmReset() {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.confirm)
            .setMessage(R.string.reset_settings_message)
            .setNegativeButton(R.string.no, null)
            .setPositiveButton(R.string.yes) { _, _ ->
                // reset() clears the snapshot synchronously but commits the DB wipe on the ordered disk executor: await
                // it before restarting, so the rebirth cannot race ahead of the commit and leave old settings on disk.
                runOnDefaultDispatcher {
                    var ok = false
                    try {
                        DataStore.configurationStore.reset()
                        DataStore.configurationStore.awaitWrites()
                        ok = true
                    } catch (e: Exception) {
                        Logs.w(e)
                    }
                    onMainDispatcher {
                        if (ok && fragment.isAdded) triggerFullRestart(context)
                    }
                }
            }
            .show()
    }

    private fun clearAppCache() {
        try {
            val cacheDir = NekoBox.application.cacheDir
            clearDirFiles(cacheDir, skipFiles = setOf("neko.log"))
            val relativeCache = File(cacheDir.parentFile, "cache")
            if (relativeCache.exists() && relativeCache.isDirectory) clearDirFiles(relativeCache)
            Toast.makeText(context, R.string.clear_cache_success, Toast.LENGTH_SHORT).show()
            ServiceReload.changed()
        } catch (e: Exception) {
            Toast.makeText(context, context.getString(R.string.clear_cache_failed, e.message), Toast.LENGTH_SHORT).show()
            Logs.w(e)
        }
    }

    private fun clearDirFiles(dir: File, skipFiles: Set<String> = emptySet()) {
        val children = dir.list() ?: return
        for (child in children) {
            val childFile = File(dir, child)
            // The core holds these open and writes on: they are emptied in place, as a deleted file would take what is
            // written next with it.
            if (child == "neko.log" || child == CORE_CRASH_FILE || child == UI_CRASH_FILE || child.startsWith("core-stderr")) {
                try {
                    childFile.writeText("")
                    continue
                } catch (e: Exception) {
                    Logs.w(e)
                }
            }
            if (child in skipFiles) continue
            if (childFile.isDirectory) clearDirFiles(childFile, skipFiles) else childFile.delete()
        }
    }
}

/** Test tag of the picture on the App icon row, once it is drawn. */
internal const val LAUNCHER_ICON_IN_USE = "launcher_icon_in_use"
