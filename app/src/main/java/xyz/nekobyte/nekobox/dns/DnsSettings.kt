package xyz.nekobyte.nekobox.dns

import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.parseDnsHosts
import xyz.nekobyte.nekobox.ktx.boolean
import xyz.nekobyte.nekobox.ktx.string
import xyz.nekobyte.nekobox.ui.ServiceReload
import xyz.nekobyte.nekobox.utils.PackageCache

internal enum class DnsMode { PROFILE, DNS_ONLY, FULL_LOCAL }

internal object DnsSettings {
    const val MODE = "dnsFilterMode"
    const val ENDPOINT = "dnsLocalEndpoint"
    const val ENABLED = "dnsFilterEnabled"
    const val CNAME = "dnsFilterCname"
    const val ALLOW = "dnsFilterAllow"
    const val DENY = "dnsFilterDeny"
    const val APPS = "dnsFilterApps"
    const val HISTORY = "dnsFilterHistory"
    const val SOURCES = "dnsFilterSources"
    const val BUILTIN = "dnsFilterBuiltin"
    const val DNS_ONLY_CONSENT = "dnsOnlyConsent"

    // Includes local file references, private list URLs and approvals which must not transfer on restore.
    val deviceOnly = setOf(MODE, ENDPOINT, ENABLED, CNAME, ALLOW, DENY, APPS, HISTORY, SOURCES, BUILTIN, DNS_ONLY_CONSENT)

    private val store get() = DataStore.configurationStore
    val mode get() = store.getString(MODE)?.let { saved -> DnsMode.entries.firstOrNull { it.name == saved } } ?: DnsMode.PROFILE
    val local get() = mode != DnsMode.PROFILE
    val dnsOnlyConsent get() = store.getString(DNS_ONLY_CONSENT) == DnsMode.DNS_ONLY.name
    val canEnableKillSwitch get() = mode != DnsMode.DNS_ONLY || dnsOnlyConsent

    // The exception is attached to one mode. Never change the VPN kill switch to run DNS only.
    suspend fun selectMode(target: DnsMode, allowUnprotected: Boolean) {
        val consent = target.name.takeIf { target == DnsMode.DNS_ONLY && allowUnprotected }
        val expected = store.getStrings(listOf(MODE, ENDPOINT, Key.SERVICE_MODE))
        check(target == DnsMode.PROFILE || (expected[Key.SERVICE_MODE] ?: Key.MODE_VPN) == Key.MODE_VPN)
        check(store.putStringsIf(expected, mapOf(MODE to target.name, DNS_ONLY_CONSENT to consent)))
    }

    suspend fun selectServiceMode(target: String): Boolean {
        val expected = store.getStrings(listOf(MODE, Key.SERVICE_MODE))
        if (target != Key.MODE_VPN && (expected[MODE] ?: DnsMode.PROFILE.name) != DnsMode.PROFILE.name) return false
        return store.putStringsIf(expected, mapOf(Key.SERVICE_MODE to target))
    }

    var endpoint: DnsEndpoint?
        get() = store.getString(ENDPOINT)?.let { raw ->
            runCatching { JSONObject(raw).let { DnsEndpoint(it.getString("url"), it.getString("bootstrap")) } }.getOrNull()
        }
        set(value) {
            require(value == null || validStandaloneEndpoint(value))
            store.putString(ENDPOINT, value?.let { JSONObject().put("url", it.url).put("bootstrap", it.bootstrap).toString() })
        }

    var enabled by store.boolean(ENABLED)
    var cname by store.boolean(CNAME) { true }
    var builtin by store.boolean(BUILTIN) { true }
    var history by store.boolean(HISTORY)
    var allow by store.string(ALLOW)
    var deny by store.string(DENY)
    var apps by store.string(APPS)

    fun changed() = ServiceReload.changed()

    // Called off the main thread. Resolve package names at runtime, never grant a persisted UID.
    fun policyJson(sources: List<DnsSource>? = null): String {
        val standalone = local
        if (!standalone && (!enabled || DataStore.serviceMode != Key.MODE_VPN)) return ""
        val names = apps.lines().filter { it.isNotBlank() }.toSet()
        val exemptions = JSONObject()
        if (names.isNotEmpty()) {
            PackageCache.awaitLoadSync()
            val packages = PackageCache.uidMap
            for ((uid, shared) in packages) {
                if (uid >= 10_000 && shared.any { it in names }) exemptions.put(uid.toString(), JSONArray(shared))
            }
        }
        val lists = JSONArray()
        for (source in sources ?: DnsSources.policySources()) {
            if (!source.enabled) continue
            val file = DnsSources.file(source)
            check(file.isFile) { "DNS filter list unavailable" }
            lists.put(JSONObject().put("id", source.id).put("path", file.absolutePath))
        }
        fun lines(value: String) = JSONArray(value.lines().map { it.trim() }.filter { it.isNotBlank() })
        return JSONObject().put("builtin", builtin).put("cname", cname).put("standalone", standalone)
            // Only the collector can start recording, after checking the matching encrypted store.
            .put("history", false)
            .put("allow", lines(allow)).put("deny", lines(deny)).put("sources", lists)
            .put("exemptApps", exemptions)
            .put("hosts", if (standalone) JSONArray() else JSONArray(parseDnsHosts(DataStore.dnsHosts).keys))
            .toString()
    }
}
