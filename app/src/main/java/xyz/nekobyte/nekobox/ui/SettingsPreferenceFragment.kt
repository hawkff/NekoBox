package xyz.nekobyte.nekobox.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.view.doOnNextLayout
import androidx.preference.*
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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
import xyz.nekobyte.nekobox.database.preference.EditTextPreferenceModifiers
import xyz.nekobyte.nekobox.ktx.*
import xyz.nekobyte.nekobox.utils.AppLocale
import xyz.nekobyte.nekobox.utils.CORE_CRASH_FILE
import xyz.nekobyte.nekobox.utils.Theme
import xyz.nekobyte.nekobox.utils.UI_CRASH_FILE
import xyz.nekobyte.nekobox.widget.glass.Glass
import java.io.File

/**
 * The Settings hub, or with [PreferenceFragmentCompat.ARG_PREFERENCE_ROOT] the page of that row, inflated from its own
 * file ([SettingsPages]) so that no page builds the preferences of every page. Every lookup below is null-safe
 * because a page holds just its own preferences.
 */
class SettingsPreferenceFragment : PreferenceFragmentCompat() {

    private var isProxyApps: TwoTargetSwitchPreference? = null

    private var globalCustomConfig: EditConfigPreference? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        listView.layoutManager = FixedLinearLayoutManager(listView)
        if (savedInstanceState == null) arguments?.getString(ARG_HIGHLIGHT_KEY)?.let(::highlight)
    }

    /** Scrolls to the row of [key] and flashes it; a row hidden here, such as one this Android lacks, is skipped. */
    private fun highlight(key: String) {
        if (position(key) == RecyclerView.NO_POSITION) return
        scrollToPreference(key)
        listView.doOnNextLayout {
            // Rows can show above it meanwhile, such as the simulated-location removal on Protection, so look again.
            val position = position(key).takeIf { it != RecyclerView.NO_POSITION } ?: return@doOnNextLayout
            val row = listView.findViewHolderForAdapterPosition(position)?.itemView ?: return@doOnNextLayout
            row.isPressed = true
            row.postDelayed({ row.isPressed = false }, 1000)
        }
    }

    private fun position(key: String) = (listView.adapter as? PreferenceGroup.PreferencePositionCallback)?.getPreferenceAdapterPosition(key) ?: RecyclerView.NO_POSITION

    private val reloadListener = Preference.OnPreferenceChangeListener { _, _ ->
        needReload()
        true
    }

    private fun sanitizeDnsPreferenceValue(value: String): String = value.lines().joinToString("\n") { line ->
        line.filterNot { it.isISOControl() }.trim()
    }

    private fun dnsReloadListener(
        preference: EditTextPreference,
        newValue: Any?,
        preprocess: (String) -> String = { it },
    ): Boolean {
        val rawValue = newValue as? String ?: return reloadListener.onPreferenceChange(preference, newValue)
        val sanitizedValue = sanitizeDnsPreferenceValue(preprocess(rawValue))
        if (sanitizedValue != rawValue) {
            preference.text = sanitizedValue
            needReload()
            return false
        }
        needReload()
        return true
    }

    private val multilineEditText = EditTextPreference.OnBindEditTextListener { editText ->
        editText.inputType = EditorInfo.TYPE_CLASS_TEXT or
            EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE or
            EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        editText.minLines = 4
        editText.maxLines = 12
        editText.setHorizontallyScrolling(false)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.preferenceDataStore = DataStore.configurationStore
        DataStore.initGlobal()
        setPreferencesFromResource(rootKey?.let(SettingsPages.byKey::get) ?: R.xml.global_preferences, null)
        for (key in SettingsPages.unavailableKeys()) findPreference<Preference>(key)?.remove()

        setupAppearance()
        setupConnection()
        setupProtection()
        setupLocationSpoofing()
        setupRoute()
        setupDns()
        setupInbound()
        setupTls()
        setupNotification()
        setupAdvanced()
    }

    private fun setupAppearance() {
        val nightTheme = findPreference<ChoicePreference>(Key.NIGHT_THEME)
        // A dark-only theme ignores the night setting; a theme change recreates this screen.
        if (Theme.darkOnly()) {
            nightTheme?.isEnabled = false
            nightTheme?.summaryProvider = null
            nightTheme?.setSummary(R.string.night_mode_dark_only)
        }
        findPreference<SwitchPreference>(Key.MATERIAL_YOU)?.let { materialYou ->
            if (DataStore.appTheme == Theme.DYNAMIC) {
                // No switch to show, and the stored value is left alone: a checked state shown here would come back
                // after the next theme's recreation and save itself there.
                materialYou.widgetLayoutResource = 0
                materialYou.isEnabled = false
                materialYou.setSummary(R.string.material_you_dynamic)
            }
        }
        findPreference<ThemePickerPreference>(Key.APP_THEME)?.setOnPreferenceChangeListener { _, newTheme ->
            if (DataStore.serviceState.started) {
                NekoBox.reloadService()
            }
            val themeId = newTheme as Int
            val previousTheme = DataStore.appTheme // still the old value at this point
            // Dark-only themes (Dracula, Dark High Contrast) only look right in
            // night mode: force it on so their dark canvas (values-night) takes
            // effect instead of a washed-out light surface. Remember the prior
            // night-mode setting so it can be restored when leaving such a theme.
            val enteringDarkOnly = themeId in Theme.DARK_ONLY_THEMES
            val leavingDarkOnly = previousTheme in Theme.DARK_ONLY_THEMES
            if (enteringDarkOnly) {
                if (!leavingDarkOnly && DataStore.nightTheme != 1) {
                    DataStore.nightThemeBeforeDracula = DataStore.nightTheme
                    Theme.currentNightMode = 1
                    // nightTheme.value persists to configurationStore (same key as
                    // DataStore.nightTheme) and refreshes the picker, so no separate
                    // DataStore.nightTheme write is needed.
                    nightTheme?.value = "1"
                    Theme.applyNightTheme()
                }
            } else if (leavingDarkOnly) {
                // Leaving a dark-only theme: restore the night-mode setting we forced on.
                val restore = DataStore.nightThemeBeforeDracula
                if (restore != -1) {
                    DataStore.nightThemeBeforeDracula = -1
                    Theme.currentNightMode = restore
                    nightTheme?.value = restore.toString()
                    Theme.applyNightTheme()
                }
            }
            Theme.apply(app, themeId)
            requireActivity().apply {
                Theme.apply(this, themeId)
                ActivityCompat.recreate(this)
            }
            true
        }

        nightTheme?.setOnPreferenceChangeListener { _, newTheme ->
            Theme.currentNightMode = (newTheme as String).toInt()
            // A manual night-mode change takes precedence: drop any pending
            // dark-only-theme restore so we don't override the user's choice later.
            DataStore.nightThemeBeforeDracula = -1
            Theme.applyNightTheme()
            true
        }
        // The theme's colors and the glass layers are set up when an activity starts, and the bottom bar and each
        // list's room for it when a screen does; the change is saved before the recreation runs.
        for (key in listOf(Key.MATERIAL_YOU, Key.LIQUID_GLASS, Key.GLASS_OPACITY, Key.GLASS_BLUR, Key.SHOW_BOTTOM_BAR)) {
            findPreference<Preference>(key)?.setOnPreferenceChangeListener { _, _ ->
                ActivityCompat.recreate(requireActivity())
                true
            }
        }
        // A stored glass style no picker offers draws as the default (Glass.setStyle), so its picker shows the default.
        // The stored value is left alone: it may come from a newer version that offers it.
        for ((key, default) in listOf(Key.GLASS_OPACITY to Glass.DEFAULT_OPACITY, Key.GLASS_BLUR to Glass.DEFAULT_BLUR_DP)) {
            findPreference<ChoicePreference>(key)?.takeIf { it.findIndexOfValue(it.value) < 0 }?.apply {
                isPersistent = false
                value = "$default"
                isPersistent = true
            }
        }
        findPreference<ChoicePreference>(Key.APP_LANGUAGE)?.setOnPreferenceChangeListener { _, newValue ->
            AppLocale.apply(newValue as String)
            true
        }
        findPreference<SwitchPreference>(Key.HIDE_FROM_RECENT_APPS)?.setOnPreferenceChangeListener { _, newValue ->
            (activity as? MainActivity)?.applyHideFromRecentApps(newValue as Boolean)
            true
        }
    }

    private fun setupConnection() {
        findPreference<Preference>(Key.SERVICE_MODE)?.setOnPreferenceChangeListener { _, _ ->
            if (DataStore.serviceState.started) NekoBox.stopService()
            true
        }
        findPreference<SwitchPreference>(Key.NETWORK_AUTOMATION)?.setOnPreferenceChangeListener { preference, newValue ->
            NetworkAutomation.onSwitched(preference.context.applicationContext, newValue as Boolean)
            refreshAutomation()
            true
        }
        findPreference<Preference>(Key.NETWORK_AUTOMATION_RULES)?.setOnPreferenceClickListener {
            startActivity(Intent(activity, NetworkAutomationActivity::class.java))
            true
        }
        refreshAutomation()
        for (key in listOf(
            Key.TUN_IMPLEMENTATION,
            Key.MTU,
            Key.ACQUIRE_WAKE_LOCK,
        )) {
            findPreference<Preference>(key)?.onPreferenceChangeListener = reloadListener
        }
    }

    // ACTION_VPN_SETTINGS is API 24; on 23 the resolve fails and openSystemSettings falls back.
    @SuppressLint("InlinedApi")
    private fun setupProtection() {
        val openVpnSettings = Preference.OnPreferenceClickListener {
            openSystemSettings(Settings.ACTION_VPN_SETTINGS)
            true
        }
        findPreference<Preference>(Key.PROTECTION_ALWAYS_ON)?.onPreferenceClickListener = openVpnSettings
        findPreference<Preference>(Key.PROTECTION_LOCKDOWN)?.onPreferenceClickListener = openVpnSettings
        findPreference<Preference>(Key.PROTECTION_BATTERY)?.setOnPreferenceClickListener {
            openSystemSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            true
        }
        findPreference<SwitchPreference>(Key.WEBRTC_LEAK_PROTECTION)?.onPreferenceChangeListener = reloadListener
        refreshProtection()
    }

    // ACTION_APP_NOTIFICATION_SETTINGS is API 26; on older releases openSystemSettings falls back.
    @SuppressLint("InlinedApi")
    private fun setupLocationSpoofing() {
        findPreference<SwitchPreference>(Key.GPS_SPOOFING)?.apply {
            setOnPreferenceChangeListener { _, newValue ->
                val context = requireContext()
                if (newValue == false) {
                    // Stops spoofing at once; the VPN stays connected.
                    context.sendBroadcast(Intent(context, LocationTurnOffReceiver::class.java))
                    return@setOnPreferenceChangeListener true
                }
                val dialog = MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.gps_spoofing)
                    .setNegativeButton(android.R.string.cancel, null)
                when {
                    !LocationSpoofing.supported(context) -> dialog.setMessage(R.string.gps_spoofing_unsupported)
                        .setNegativeButton(android.R.string.ok, null)

                    // Nothing is added while an earlier simulated location may remain, so the switch
                    // would show spoofing that cannot run.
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

                    else -> dialog.setMessage(getString(R.string.gps_spoofing_warning, DataStore.gpsLookupUrl))
                        .setPositiveButton(R.string.enable_anyway) { _, _ ->
                            isChecked = true
                            needReload()
                        }
                }
                dialog.show()
                false
            }
        }
        findPreference<Preference>(Key.GPS_SPOOFING_REMOVE)?.setOnPreferenceClickListener {
            askToRemoveSimulatedLocation()
            true
        }
        findPreference<EditTextPreference>(Key.GPS_COORDINATES)?.setOnPreferenceChangeListener { _, newValue ->
            if (runCatching { parseMockCoordinates(newValue as String) }.isFailure) {
                MaterialAlertDialogBuilder(requireContext()).setMessage(R.string.gps_spoofing_invalid_coordinates)
                    .setPositiveButton(android.R.string.ok, null).show()
                false
            } else {
                needReload()
                true
            }
        }
        findPreference<EditTextPreference>(Key.GPS_LOOKUP_URL)?.setOnPreferenceChangeListener { _, newValue ->
            val url = (newValue as String).toHttpUrlOrNull()
            if (url == null || !url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) {
                MaterialAlertDialogBuilder(requireContext()).setMessage(R.string.gps_spoofing_invalid_url)
                    .setPositiveButton(android.R.string.ok, null).show()
                false
            } else {
                needReload()
                true
            }
        }
    }

    private fun askToRemoveSimulatedLocation() {
        val context = requireContext()
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.gps_spoofing_remove)
            .setNegativeButton(android.R.string.cancel, null)
        // Only the mock location app can remove a test provider.
        if (LocationSpoofing.mockLocationAllowed(context)) {
            dialog.setMessage(getString(R.string.gps_spoofing_remove_confirm, LocationSpoofing.standardProviders.joinToString(", ")))
                .setPositiveButton(R.string.gps_spoofing_remove_action) { _, _ -> removeSimulatedLocation() }
        } else {
            dialog.setMessage(R.string.gps_spoofing_remove_setup)
                .setPositiveButton(R.string.settings) { _, _ -> openSystemSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) }
        }
        dialog.show()
    }

    // The background process removes it and turns spoofing off; it reports whether nothing remains.
    private fun removeSimulatedLocation() {
        val context = requireContext()
        findPreference<SwitchPreference>(Key.GPS_SPOOFING)?.isChecked = false
        val outcome = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!isAdded) return
                snackbar(if (resultCode == Activity.RESULT_OK) R.string.gps_spoofing_removed else R.string.gps_spoofing_remove_failed).show()
                refreshProtection()
            }
        }
        context.sendOrderedBroadcast(LocationSpoofing.confirmedRemoval(context), null, outcome, null, Activity.RESULT_CANCELED, null, null)
    }

    // Summaries reflect system state that changes outside the app, so they are recomputed on
    // every resume (after the user returns from the system settings).
    private var protectionReads = 0

    private fun refreshProtection() {
        val alwaysOn = findPreference<Preference>(Key.PROTECTION_ALWAYS_ON) ?: return
        val lockdown = findPreference<Preference>(Key.PROTECTION_LOCKDOWN) ?: return
        val vpnMode = DataStore.serviceMode == Key.MODE_VPN
        findPreference<Preference>(Key.KILL_SWITCH)?.isEnabled = vpnMode
        findPreference<Preference>(Key.WEBRTC_LEAK_PROTECTION)?.isEnabled = vpnMode
        findPreference<SwitchPreference>(Key.GPS_SPOOFING)?.apply {
            isEnabled = vpnMode
            isChecked = DataStore.gpsSpoofing
        }
        // The record of a simulated location is a file: read off the main thread, the row follows the newest read.
        val context = requireContext()
        val read = ++protectionReads
        runOnDefaultDispatcher {
            val mayRemain = LocationSpoofing.mayRemain(context)
            onMainDispatcher {
                if (isAdded && read == protectionReads) findPreference<Preference>(Key.GPS_SPOOFING_REMOVE)?.isVisible = mayRemain
            }
        }
        when {
            DataStore.serviceMode != Key.MODE_VPN -> {
                alwaysOn.setSummary(R.string.protection_proxy_mode)
                lockdown.setSummary(R.string.protection_proxy_mode)
            }

            Build.VERSION.SDK_INT < 29 -> {
                alwaysOn.setSummary(R.string.protection_unknown)
                lockdown.setSummary(R.string.protection_unknown)
            }

            else -> {
                // isAlwaysOn/isLockdownEnabled answer for the calling app through a static system
                // binder and never touch the service instance, so a bare VpnService object works
                // from the UI process while the tunnel is down.
                val vpn = android.net.VpnService()
                alwaysOn.setSummary(
                    if (vpn.isAlwaysOn) R.string.protection_always_on_enabled else R.string.protection_always_on_disabled,
                )
                lockdown.setSummary(
                    if (vpn.isLockdownEnabled) R.string.protection_lockdown_enabled else R.string.protection_lockdown_disabled,
                )
            }
        }
        findPreference<Preference>(Key.PROTECTION_BATTERY)?.setSummary(
            if (NekoBox.power.isIgnoringBatteryOptimizations(requireContext().packageName)) {
                R.string.protection_battery_unrestricted
            } else {
                R.string.protection_battery_optimized
            },
        )
    }

    // A refusal or a pause stays visible here until automation works again.
    private fun refreshAutomation() {
        findPreference<Preference>(Key.NETWORK_AUTOMATION)?.setSummary(NetworkAutomation.status())
    }

    private fun openSystemSettings(action: String, extras: Intent.() -> Unit = {}) {
        try {
            startActivity(Intent(action).apply(extras))
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun setupRoute() {
        isProxyApps = findPreference<TwoTargetSwitchPreference>(Key.PROXY_APPS)?.apply {
            bodyActionLabel = getString(R.string.split_tunneling_choose_apps)
            setOnPreferenceClickListener {
                startActivity(Intent(activity, AppManagerActivity::class.java))
                true
            }
            // The switch only toggles, both ways; turning it on with no apps chosen opens the list to pick some.
            setOnPreferenceChangeListener { _, newValue ->
                if (newValue as Boolean) {
                    DataStore.dirty = true
                    if (DataStore.individual.isBlank()) startActivity(Intent(activity, AppManagerActivity::class.java))
                }
                true
            }
        }
        for (key in listOf(
            Key.BYPASS_LAN,
            Key.BYPASS_LAN_IN_CORE,
            Key.TRAFFIC_SNIFFING,
            Key.RESOLVE_DESTINATION,
            Key.IPV6_MODE,
        )) {
            findPreference<Preference>(key)?.onPreferenceChangeListener = reloadListener
        }
        // The choice's name alone does not say what it changes, so the summary does.
        findPreference<ChoicePreference>(Key.TRAFFIC_SNIFFING)?.summaryProvider = Preference.SummaryProvider<ChoicePreference> { preference ->
            preference.context.getString(
                when (preference.value?.toIntOrNull()) {
                    TrafficSniffing.OFF -> R.string.traffic_sniffing_off_sum
                    TrafficSniffing.CONNECT_BY_NAME -> R.string.traffic_sniffing_connect_sum
                    else -> R.string.traffic_sniffing_routing_sum
                },
            )
        }

        val rulesGeositeUrl = findPreference<EditTextPreference>(Key.RULES_GEOSITE_URL)
        val rulesGeoipUrl = findPreference<EditTextPreference>(Key.RULES_GEOIP_URL)
        rulesGeositeUrl?.isVisible = DataStore.rulesProvider == 4
        rulesGeoipUrl?.isVisible = DataStore.rulesProvider == 4
        findPreference<ChoicePreference>(Key.RULES_PROVIDER)?.setOnPreferenceChangeListener { _, newValue ->
            val provider = (newValue as String).toInt()
            rulesGeositeUrl?.isVisible = provider == 4
            rulesGeoipUrl?.isVisible = provider == 4
            true
        }
    }

    private fun setupDns() {
        findPreference<EditTextPreference>(Key.REMOTE_DNS)?.let { remoteDns ->
            remoteDns.setOnPreferenceChangeListener { _, newValue -> dnsReloadListener(remoteDns, newValue) }
        }
        findPreference<EditTextPreference>(Key.DIRECT_DNS)?.let { directDns ->
            directDns.setOnPreferenceChangeListener { _, newValue -> dnsReloadListener(directDns, newValue) }
        }
        findPreference<SwitchPreference>(Key.ENABLE_DNS_ROUTING)?.onPreferenceChangeListener = reloadListener
        findPreference<SwitchPreference>(Key.ENABLE_FAKEDNS)?.onPreferenceChangeListener = reloadListener
        findPreference<EditTextPreference>(Key.DNS_HOSTS)?.let { dnsHosts ->
            dnsHosts.setOnBindEditTextListener(multilineEditText)
            // Concise summary: the hosts list can be long and multiline, so show a line
            // count instead of dumping the raw value into the preference row. Comment
            // lines are excluded so the number reflects entries, not text lines.
            dnsHosts.summaryProvider = Preference.SummaryProvider<EditTextPreference> { preference ->
                val count = preference.text.orEmpty()
                    .lineSequence()
                    .map { it.trim() }
                    .count { it.isNotEmpty() && !it.startsWith("#") }
                if (count == 0) {
                    preference.context.getString(R.string.not_set)
                } else {
                    preference.context.resources.getQuantityString(R.plurals.dns_hosts_lines, count, count)
                }
            }
            dnsHosts.setOnPreferenceChangeListener { _, newValue ->
                // Tabs are valid separators in pasted hosts entries; convert them to
                // spaces first so the control-character sanitization does not merge
                // the domain and address tokens together.
                dnsReloadListener(dnsHosts, newValue) { it.replace('\t', ' ') }
            }
        }
    }

    private fun setupInbound() {
        findPreference<EditTextPreference>(Key.MIXED_PORT)?.apply {
            setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
            onPreferenceChangeListener = reloadListener
        }
        findPreference<SwitchPreference>(Key.APPEND_HTTP_PROXY)?.let { appendHttpProxy ->
            appendHttpProxy.setOnPreferenceChangeListener { _, newValue ->
                if (newValue as Boolean) {
                    MaterialAlertDialogBuilder(requireContext()).apply {
                        setTitle(R.string.append_http_proxy_security_title)
                        setMessage(R.string.append_http_proxy_security_message)
                        setNegativeButton(android.R.string.cancel, null)
                        setPositiveButton(R.string.enable_anyway) { _, _ ->
                            appendHttpProxy.isChecked = true
                            needReload()
                        }
                    }.show()
                    false
                } else {
                    needReload()
                    true
                }
            }
        }
        findPreference<EditTextPreference>(Key.HTTP_PROXY_BYPASS)?.apply {
            setOnBindEditTextListener(multilineEditText)
            // Pre-fill with the stored value (or the default when unset) so opening
            // the dialog and tapping OK doesn't overwrite the list with an empty
            // string. Persist the default once so it survives untouched edits.
            text = DataStore.httpProxyBypass
            onPreferenceChangeListener = reloadListener
        }
        findPreference<Preference>(Key.ALLOW_ACCESS)?.onPreferenceChangeListener = reloadListener
    }

    private fun setupTls() {
        findPreference<SwitchPreference>(Key.GLOBAL_ALLOW_INSECURE)?.onPreferenceChangeListener = reloadListener
        findPreference<SwitchPreference>(Key.ENABLE_TLS_FRAGMENT)?.onPreferenceChangeListener = reloadListener
        findPreference<SwitchPreference>(Key.TRUST_USER_CERTIFICATES)?.setOnPreferenceChangeListener { _, _ ->
            needRestart()
            true
        }
    }

    private fun setupNotification() {
        findPreference<SwitchPreference>(Key.PROFILE_TRAFFIC_STATISTICS)?.onPreferenceChangeListener = reloadListener
        findPreference<ChoicePreference>(Key.SPEED_INTERVAL)?.onPreferenceChangeListener = reloadListener
        findPreference<SwitchPreference>(Key.SHOW_DIRECT_SPEED)?.onPreferenceChangeListener = reloadListener
    }

    private fun setupAdvanced() {
        findPreference<SwitchPreference>(Key.CHECK_UPDATES)?.isVisible = AppUpdates.checksReleases
        // Turning reports on shows what they send first; turning them off needs no question.
        findPreference<SwitchPreference>(Key.HELP_TO_IMPROVE)?.apply {
            setOnPreferenceChangeListener { _, newValue ->
                if (newValue == false) return@setOnPreferenceChangeListener true
                requireContext().helpToImproveDialog()
                    .setPositiveButton(R.string.help_to_improve_prompt_allow) { _, _ -> isChecked = true }
                    .setNegativeButton(R.string.help_to_improve_prompt_deny, null)
                    .show()
                false
            }
        }
        findPreference<ChoicePreference>(Key.LOG_LEVEL)?.setOnPreferenceChangeListener { _, _ ->
            needRestart()
            true
        }
        // The core keeps at least 50 KB; 0 means never set.
        findPreference<Preference>(Key.LOG_BUF_SIZE)?.apply {
            fun size() = DataStore.logBufSize.coerceAtLeast(50)
            summary = getString(R.string.log_buffer_size_summary, size())
            setOnPreferenceClickListener {
                numberDialog(requireContext(), title, size(), 50..16_384) {
                    DataStore.logBufSize = it
                    summary = getString(R.string.log_buffer_size_summary, it)
                    needRestart()
                }
                true
            }
        }
        globalCustomConfig = findPreference<EditConfigPreference>(Key.GLOBAL_CUSTOM_CONFIG)?.apply {
            useConfigStore(Key.GLOBAL_CUSTOM_CONFIG)
        }
        // reset to default settings feature
        findPreference<Preference>("resetSettings")?.setOnPreferenceClickListener {
            MaterialAlertDialogBuilder(requireContext()).apply {
                setTitle(R.string.confirm)
                setMessage(R.string.reset_settings_message)
                setNegativeButton(R.string.no, null)
                setPositiveButton(R.string.yes) { _, _ ->
                    // reset() clears the snapshot synchronously but commits the DB wipe on the
                    // ordered disk executor; await it before restarting so the rebirth can't race
                    // ahead of the commit and leave old settings on disk.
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
                            // Only restart if the DB wipe actually committed; otherwise a rebirth
                            // could race ahead of the commit and leave old settings on disk.
                            if (ok && isAdded) triggerFullRestart(requireContext())
                        }
                    }
                }
            }.show()
            true
        }

        // clear cache feature
        findPreference<Preference>(Key.CLEAR_CACHE)?.setOnPreferenceClickListener {
            MaterialAlertDialogBuilder(requireContext()).apply {
                setTitle(R.string.clear_cache)
                setMessage(R.string.clear_cache_confirm)
                setPositiveButton(android.R.string.ok) { _, _ ->
                    clearAppCache()
                }
                setNegativeButton(android.R.string.cancel, null)
            }.show()
            true
        }
    }

    override fun onResume() {
        super.onResume()

        isProxyApps?.isChecked = DataStore.proxyApps
        globalCustomConfig?.notifyChanged()
        refreshProtection()
        refreshAutomation()
    }

    private fun clearAppCache() {
        try {
            val cacheDir = NekoBox.application.cacheDir
            clearDirFiles(cacheDir, skipFiles = setOf("neko.log"))

            val parentDir = cacheDir.parentFile
            val relativeCache = File(parentDir, "cache")
            if (relativeCache.exists() && relativeCache.isDirectory) {
                clearDirFiles(relativeCache)
            }

            Toast.makeText(requireContext(), R.string.clear_cache_success, Toast.LENGTH_SHORT).show()

            Handler(Looper.getMainLooper()).postDelayed({
                needReload()
            }, 500)
        } catch (e: Exception) {
            Toast.makeText(
                requireContext(),
                getString(R.string.clear_cache_failed, e.message),
                Toast.LENGTH_SHORT,
            ).show()
            e.printStackTrace()
        }
    }

    private fun clearDirFiles(dir: File, skipFiles: Set<String> = emptySet()): Boolean {
        if (dir.isDirectory) {
            val children = dir.list() ?: return true

            for (child in children) {
                val childFile = File(dir, child)

                // The core holds these open and writes on: they are emptied in place, as a deleted file would take
                // what is written next with it.
                if (child == "neko.log" || child == CORE_CRASH_FILE || child == UI_CRASH_FILE || child.startsWith("core-stderr")) {
                    try {
                        childFile.writeText("")
                        continue
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }

                if (child in skipFiles) {
                    continue
                }

                if (childFile.isDirectory) {
                    clearDirFiles(childFile, skipFiles)
                } else {
                    childFile.delete()
                }
            }

            return true
        }
        return false
    }

    companion object {
        /** The key of the setting a page opened from a search result scrolls to and highlights. */
        const val ARG_HIGHLIGHT_KEY = "highlight_key"
    }
}
