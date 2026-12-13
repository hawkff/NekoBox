package xyz.nekobyte.nekobox.api

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import libcore.Libcore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import xyz.nekobyte.nekobox.BootReceiver
import xyz.nekobyte.nekobox.GroupLayout
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.LocationSpoofing
import xyz.nekobyte.nekobox.bg.LocationTurnOffReceiver
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.bg.parseMockCoordinates
import xyz.nekobyte.nekobox.database.DEFAULT_HTTP_PROXY_BYPASS
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.ui.SettingsPages
import xyz.nekobyte.nekobox.ui.WebDAVEndpoint
import xyz.nekobyte.nekobox.ui.applyHideFromRecentApps
import xyz.nekobyte.nekobox.utils.Theme

internal class ApiSettings(private val context: Context, private val serviceState: () -> BaseService.State) {
    private data class Setting(val type: String, val default: Any, val values: List<String> = emptyList())

    private val settings by lazy {
        val result = linkedMapOf<String, Setting>()
        for (file in SettingsPages.files) {
            context.resources.getXml(file).use { xml ->
                while (xml.next() != XmlPullParser.END_DOCUMENT) {
                    if (xml.eventType != XmlPullParser.START_TAG) continue
                    val namespace = "http://schemas.android.com/apk/res-auto"
                    val key = xml.getAttributeValue(namespace, "key") ?: continue
                    val tag = xml.name.substringAfterLast('.')
                    if (tag in setOf("Preference", "PreferenceScreen", "PreferenceCategory")) continue
                    val default = xml.getAttributeValue(namespace, "defaultValue")
                    val type = when (tag) {
                        "SwitchPreference", "TwoTargetSwitchPreference" -> "boolean"
                        "ThemePickerPreference" -> "integer"
                        else -> "string"
                    }
                    val valuesId = xml.getAttributeResourceValue(namespace, "entryValues", 0)
                    val values = if (valuesId != 0 && tag != "MTUPreference") context.resources.getStringArray(valuesId).toList() else emptyList()
                    result[key] = Setting(
                        type,
                        when (type) {
                            "boolean" -> default == "true"
                            "integer" -> 0
                            else -> default.orEmpty()
                        },
                        values,
                    )
                }
            }
        }
        // These controls live outside the global preference screen.
        result[Key.ENABLE_DNS_ROUTING] = Setting("boolean", false)
        result[Key.MIXED_PORT] = Setting("string", DataStore.mixedPort.toString())
        result[Key.HTTP_PROXY_BYPASS] = Setting("string", DEFAULT_HTTP_PROXY_BYPASS)
        result[Key.BYPASS_MODE] = Setting("boolean", true)
        result[Key.INDIVIDUAL] = Setting("string", "")
        result[Key.GLOBAL_MODE] = Setting("boolean", false)
        // Cards, two columns or the compact list; compact is what a new install shows.
        result[Key.GROUP_LAYOUT_MODE] = Setting("string", GroupLayout.COMPACT.toString(), listOf(GroupLayout.CARDS, GroupLayout.TWO_COLUMNS, GroupLayout.COMPACT).map(Int::toString))
        result[Key.CONNECTION_TEST_TIMEOUT] = Setting("integer", 3000)
        result["connectionTestConcurrent"] = Setting("integer", 5)
        result[Key.LOG_BUF_SIZE] = Setting("integer", 0)
        result[Key.NEBULA_ENABLED] = Setting("boolean", false)
        result[Key.NEBULA_CONFIG] = Setting("string", "")
        result[Key.WEBDAV_SERVER] = Setting("string", "")
        result[Key.WEBDAV_USERNAME] = Setting("string", "")
        result[Key.WEBDAV_PASSWORD] = Setting("string", "")
        result[Key.WEBDAV_PATH] = Setting("string", "NekoBox")
        result
    }

    fun describe() = JSONObject().apply {
        settings.forEach { (key, setting) ->
            put(key, JSONObject().put("type", setting.type).put("default", setting.default).put("values", JSONArray(setting.values)))
        }
    }

    fun get(includeSecrets: Boolean) = JSONObject().apply {
        val store = DataStore.configurationStore
        settings.forEach { (key, setting) ->
            // WebDAV credentials and the Nebula config's private key.
            if (!includeSecrets && (key.startsWith("webdav") || key == Key.NEBULA_CONFIG)) {
                put(key, JSONObject.NULL)
            } else {
                put(
                    key,
                    when (setting.type) {
                        "boolean" -> store.getBoolean(key, setting.default as Boolean)

                        // The theme it applies: unset, a retired or an unknown id read as their theme.
                        "integer" -> if (key == Key.APP_THEME) DataStore.appTheme else store.getInt(key, setting.default as Int)

                        else -> store.getString(key, setting.default as String)
                    },
                )
            }
        }
    }

    suspend fun patch(changes: JSONObject, confirm: Boolean) {
        requireApi(changes.length() > 0, "values must not be empty")
        changes.keysSet().forEach { key -> validate(key, changes.get(key), confirm) }
        if (changes.optBoolean(Key.KILL_SWITCH)) requireApi(DnsSettings.canEnableKillSwitch, "Switch out of DNS only before enabling the kill switch")
        if (changes.has(Key.SERVICE_MODE)) {
            val state = serviceState()
            if (state == BaseService.State.Idle) reject("service_unavailable", "The service connection is not ready")
            if (state != BaseService.State.Stopped) reject("service_running", "Stop the service before changing serviceMode")
            requireApi(DnsSettings.selectServiceMode(changes.getString(Key.SERVICE_MODE)), "Select profile mode in DNS first")
        }
        val store = DataStore.configurationStore
        // The WebDAV server, folder and login of one patch are saved together: no reader pairs one server with another login.
        if (changes.has(Key.KILL_SWITCH) && !changes.getBoolean(Key.KILL_SWITCH)) store.remove(DnsSettings.DNS_ONLY_CONSENT)
        val webdav = changes.keysSet().filter { it in WebDAVEndpoint.KEYS }
        store.putStrings(webdav.associateWith { changes.getString(it) })
        changes.keysSet().forEach { key ->
            if (key in webdav || key == Key.SERVICE_MODE) return@forEach
            // The tabs' layout goes as the menu sets it, in turn with the menu's changes, so Favorites keeps the layout it
            // shows while it holds a favorite.
            if (key == Key.GROUP_LAYOUT_MODE) return@forEach withContext(DataStore.layoutChanges) { DataStore.setTabsLayout(changes.getString(key).toInt()) }
            when {
                settings.getValue(key).type == "boolean" -> store.putBoolean(key, changes.getBoolean(key))

                // A retired id is stored as the theme it applies.
                key == Key.APP_THEME -> store.putInt(key, Theme.current(changes.getInt(key)))

                settings.getValue(key).type == "integer" -> store.putInt(key, changes.getInt(key))

                // Not between the Split tunneling screen's read and write of the list.
                key == Key.INDIVIDUAL -> synchronized(DataStore.individualLock) { store.putString(key, changes.getString(key)) }

                else -> store.putString(key, changes.getString(key))
            }
        }
        store.awaitWrites()
        if (changes.has(Key.HIDE_FROM_RECENT_APPS)) {
            withContext(Dispatchers.Main) { context.applyHideFromRecentApps(changes.getBoolean(Key.HIDE_FROM_RECENT_APPS)) }
        }
        if (changes.has(Key.NETWORK_AUTOMATION)) NetworkAutomation.onSwitched(context, changes.getBoolean(Key.NETWORK_AUTOMATION))
        if (changes.has(Key.PERSIST_ACROSS_REBOOT)) BootReceiver.enabled = BootReceiver.wanted
        if (changes.has(Key.GPS_SPOOFING) && !changes.getBoolean(Key.GPS_SPOOFING)) {
            context.sendBroadcast(Intent(context, LocationTurnOffReceiver::class.java))
        }
        store.awaitWrites()
    }

    private fun validate(key: String, value: Any, confirm: Boolean) {
        val setting = settings[key] ?: reject("invalid_parameters", "Unknown or protected setting")
        when (setting.type) {
            "boolean" -> requireApi(value is Boolean, "$key must be a boolean")
            "integer" -> requireApi(value is Int, "$key must be a 32-bit integer")
            else -> requireApi(value is String && value.length <= 1_048_576, "$key must be a string")
        }
        if (setting.values.isNotEmpty()) requireApi(value in setting.values, "$key is not an allowed choice")
        val unsafeEnables = setOf(Key.ALLOW_ACCESS, Key.APPEND_HTTP_PROXY, Key.GLOBAL_ALLOW_INSECURE, Key.ALLOW_INSECURE_ON_REQUEST, Key.GPS_SPOOFING, Key.TRUST_USER_CERTIFICATES)
        if (key in unsafeEnables && value == true && !confirm) reject("confirmation_required", "Enabling $key requires confirm=true")
        when (key) {
            Key.MIXED_PORT -> requireApi((value as String).toIntOrNull() in 1024..65535, "mixedPort must be 1024..65535")

            Key.MTU -> requireApi((value as String).toIntOrNull() in 576..65535, "mtu must be 576..65535")

            Key.APP_THEME -> requireApi(value as Int in 0..Theme.LAST, "Unknown theme")

            Key.CONNECTION_TEST_TIMEOUT -> requireApi(value as Int in 100..60_000, "connectionTestTimeout must be 100..60000")

            "connectionTestConcurrent" -> requireApi(value as Int in 1..32, "connectionTestConcurrent must be 1..32")

            Key.LOG_BUF_SIZE -> requireApi(value as Int in 0..16_384, "logBufSize must be 0..16384")

            Key.RULES_UPDATE_INTERVAL -> requireApi((value as String).toIntOrNull() in 0..8760, "rulesUpdateInterval must be 0..8760")

            Key.GPS_COORDINATES -> requireApi(runCatching { parseMockCoordinates(value as String) }.isSuccess, "Invalid coordinates")

            Key.GPS_LOOKUP_URL -> {
                val url = (value as String).toHttpUrlOrNull()
                requireApi(url != null && url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null, "A credential-free HTTPS URL is required")
            }

            Key.GPS_SPOOFING -> if (value == true) {
                if (!LocationSpoofing.supported(context) || !LocationSpoofing.mockLocationAllowed(context) ||
                    !LocationSpoofing.notificationsAllowed(context) || LocationSpoofing.mayRemain(context)
                ) {
                    reject("permission_required", "Mock-location authorization and notifications are required, with no stale simulated location")
                }
            }

            // The check the Nebula screen runs on import; a blank config switches the network off.
            Key.NEBULA_CONFIG -> if ((value as String).isNotBlank()) {
                runCatching { Libcore.readNebulaConfig(value) }.onFailure { reject("invalid_parameters", "nebulaConfig: ${it.message}") }
            }

            // It can replace every root the core trusts.
            Key.GLOBAL_CUSTOM_CONFIG -> if ((value as String).isNotBlank()) {
                if (!confirm) reject("confirmation_required", "A non-blank globalCustomConfig requires confirm=true")
                requireApi(runCatching { JSONObject(value) }.isSuccess, "globalCustomConfig must contain a JSON object")
            }
        }
    }
}
