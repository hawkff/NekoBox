package xyz.nekobyte.nekobox.dns

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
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
    const val KEEP_PROTECTION = "dnsKeepProtection"
    const val ENDPOINT = "dnsLocalEndpoint"
    const val SECONDARY = "dnsLocalSecondary"
    const val APP_RULES = "dnsFilterAppRules"
    const val ENABLED = "dnsFilterEnabled"
    const val CNAME = "dnsFilterCname"
    const val ALLOW = "dnsFilterAllow"
    const val DENY = "dnsFilterDeny"
    const val APPS = "dnsFilterApps"
    const val HISTORY = "dnsFilterHistory"
    const val SOURCES = "dnsFilterSources"
    const val BUILTIN = "dnsFilterBuiltin"
    const val DNS_ONLY_CONSENT = "dnsOnlyConsent"
    const val CAPTIVE_PORTAL = "dnsCaptivePortal"

    // Includes local file references, private list URLs and approvals which must not transfer on restore.
    val deviceOnly = setOf(MODE, KEEP_PROTECTION, ENDPOINT, SECONDARY, APP_RULES, ENABLED, CNAME, ALLOW, DENY, APPS, HISTORY, SOURCES, BUILTIN, DNS_ONLY_CONSENT, CAPTIVE_PORTAL) + DnsResolverEch.keys

    private val store get() = DataStore.configurationStore
    val keepProtection get() = store.getString(KEEP_PROTECTION) == DnsMode.FULL_LOCAL.name

    // Publish consent only once the service can read it, with the resolver the user chose.
    suspend fun setKeepProtection(enabled: Boolean) {
        val expected = store.getStrings(listOf(MODE, ENDPOINT, Key.SERVICE_MODE))
        if (enabled) {
            check((expected[MODE] ?: DnsMode.PROFILE.name) == DnsMode.PROFILE.name)
            check((expected[Key.SERVICE_MODE] ?: Key.MODE_VPN) == Key.MODE_VPN)
            check(decodeEndpoint(expected[ENDPOINT])?.let(::validStandaloneEndpoint) == true)
        }
        check(store.putStringsIf(expected, mapOf(KEEP_PROTECTION to DnsMode.FULL_LOCAL.name.takeIf { enabled })))
    }

    // A handoff belongs to the running VPN only. Neither a cold start nor a reboot may select direct traffic.
    private val protection = MutableStateFlow(false)
    val protectionState = protection.asStateFlow()
    var protectingLocally: Boolean
        get() = protection.value
        set(value) {
            protection.value = value
        }

    val selectedMode get() = store.getString(MODE)?.let { saved -> DnsMode.entries.firstOrNull { it.name == saved } } ?: DnsMode.PROFILE
    val mode get() = if (protectingLocally) DnsMode.FULL_LOCAL else selectedMode
    val modes = combine(store.flow(MODE) { selectedMode }, protectionState) { selected, active -> if (active) DnsMode.FULL_LOCAL else selected }
    val local get() = mode != DnsMode.PROFILE
    val dnsOnlyConsent get() = store.getString(DNS_ONLY_CONSENT) == DnsMode.DNS_ONLY.name
    val canEnableKillSwitch get() = mode != DnsMode.DNS_ONLY || dnsOnlyConsent

    // The exception is attached to one mode. Never change the VPN kill switch to run DNS only.
    suspend fun selectMode(target: DnsMode, allowUnprotected: Boolean) {
        val consent = target.name.takeIf { target == DnsMode.DNS_ONLY && allowUnprotected }
        val expected = store.getStrings(listOf(MODE, ENDPOINT, SECONDARY, Key.SERVICE_MODE))
        check(target == DnsMode.PROFILE || (expected[Key.SERVICE_MODE] ?: Key.MODE_VPN) == Key.MODE_VPN)
        check(store.putStringsIf(expected, mapOf(MODE to target.name, DNS_ONLY_CONSENT to consent)))
    }

    suspend fun selectServiceMode(target: String): Boolean {
        val expected = store.getStrings(listOf(MODE, Key.SERVICE_MODE))
        if (target != Key.MODE_VPN && (protectingLocally || (expected[MODE] ?: DnsMode.PROFILE.name) != DnsMode.PROFILE.name)) return false
        return store.putStringsIf(expected, mapOf(Key.SERVICE_MODE to target))
    }

    fun decodeEndpoint(value: String?) = value?.let { raw ->
        runCatching {
            JSONObject(raw).let {
                fun optional(name: String) = if (it.has(name)) it.getString(name) else null
                val relay = optional("relay")
                val url = if (it.has("odohTarget")) {
                    require(!relay.isNullOrBlank() && !it.has("url"))
                    it.getString("odohTarget")
                } else {
                    it.getString("url")
                }
                DnsEndpoint(url, it.getString("bootstrap"), relay, optional("relayBootstrap"))
            }
        }.getOrNull()
    }

    private fun DnsEndpoint.encode(): String {
        require(validStandaloneEndpoint(this))
        // Older versions must reject a relay endpoint, not contact its HTTPS target directly.
        val addressKey = if (oblivious) "odohTarget" else "url"
        return JSONObject().put(addressKey, url).put("bootstrap", bootstrap).put("relay", relay).put("relayBootstrap", relayBootstrap).toString()
    }

    var endpoint: DnsEndpoint?
        get() = decodeEndpoint(store.getString(ENDPOINT))
        set(value) {
            val raw = value?.encode()
            if (value == null || value == secondary) {
                store.putStrings(mapOf(ENDPOINT to raw, SECONDARY to null))
            } else {
                store.putString(ENDPOINT, raw)
            }
        }

    var secondary: DnsEndpoint?
        get() = decodeEndpoint(store.getString(SECONDARY))
        set(value) {
            require(value == null || value != endpoint)
            store.putString(SECONDARY, value?.encode())
        }

    fun appRules() = decodeAppRules(store.getString(APP_RULES))

    fun rulesFor(packageName: String?): DnsRulePair {
        if (packageName != null) return appRules()[packageName] ?: DnsRulePair()
        val values = store.getStrings(listOf(ALLOW, DENY))
        return DnsRulePair(values[ALLOW].orEmpty(), values[DENY].orEmpty())
    }

    // Save both tabs or neither. Don't overwrite a newer draft from another window.
    suspend fun saveRules(packageName: String?, expected: DnsRulePair, rules: DnsRulePair) = withContext(NonCancellable + Dispatchers.IO) {
        val before = store.getStrings(listOf(ALLOW, DENY, APP_RULES))
        val values = if (packageName == null) {
            if (expected != DnsRulePair(before[ALLOW].orEmpty(), before[DENY].orEmpty())) return@withContext false
            mapOf(ALLOW to rules.allow, DENY to rules.deny)
        } else {
            require(PackageCache.isPackageName(packageName))
            val pairs = decodeAppRules(before[APP_RULES]).toMutableMap()
            if (expected != (pairs[packageName] ?: DnsRulePair())) return@withContext false
            if (rules == DnsRulePair()) pairs.remove(packageName) else pairs[packageName] = rules
            mapOf(APP_RULES to encodeAppRules(pairs))
        }
        // Leave headroom for JSON expansion, hosts and the native policy's two MiB limit.
        require((before + values).values.sumOf { it?.length ?: 0 } <= 512 * 1024)
        store.putStringsIf(before, values).also { if (it) changed() }
    }

    var enabled by store.boolean(ENABLED)
    var cname by store.boolean(CNAME) { true }
    var builtin by store.boolean(BUILTIN) { true }
    var history by store.boolean(HISTORY)

    // Opt-in: system DNS of the underlying network while it reports an unvalidated captive portal.
    var captivePortal by store.boolean(CAPTIVE_PORTAL)
    var allow by store.string(ALLOW)
    var deny by store.string(DENY)
    var apps by store.string(APPS)

    fun changed() = ServiceReload.changed()

    // Called off the main thread. Resolve package names at runtime, never grant a persisted UID.
    fun policyJson(
        sources: List<DnsSource>? = null,
        fallback: Boolean = false,
        degraded: (() -> Unit)? = null,
    ): String {
        val standalone = local
        if (!standalone && (!enabled || DataStore.serviceMode != Key.MODE_VPN)) return ""
        val names = apps.lines().filter { it.isNotBlank() }.toSet()
        val exemptions = JSONObject()
        val pairs = appRules()
        if (names.isNotEmpty() || pairs.isNotEmpty()) PackageCache.awaitLoadSync()
        val packages = PackageCache.uidMap
        if (names.isNotEmpty()) {
            for ((uid, shared) in packages) {
                if (uid >= 10_000 && shared.any { it in names }) exemptions.put(uid.toString(), JSONArray(shared))
            }
        }
        val baseline = builtin
        val lists = JSONArray()
        for (source in sources ?: DnsSources.policySources()) {
            if (!source.enabled) continue
            val file = DnsSources.file(source)
            if (!file.isFile) {
                // Use the built-in baseline only if it was explicitly left enabled.
                check(baseline && degraded != null) { "DNS filter list unavailable" }
                degraded()
                continue
            }
            if (!file.name.endsWith(source.digest)) degraded?.invoke()
            lists.put(JSONObject().put("id", source.id).put("path", file.absolutePath).put("rewrites", source.rewrites))
        }
        fun lines(value: String) = JSONArray(value.lines().map { it.trim() }.filter { it.isNotBlank() })
        val personal = rulesFor(null)
        return JSONObject().put("builtin", baseline).put("cname", cname).put("standalone", standalone)
            .put("fallback", standalone && fallback)
            .put("captive", standalone && captivePortal && Build.VERSION.SDK_INT >= 29)
            .put("appRules", dnsAppPolicies(pairs, packages))
            // Only the collector can start recording, after checking the matching encrypted store.
            .put("history", false)
            .put("allow", lines(personal.allow)).put("deny", lines(personal.deny)).put("sources", lists)
            .put("exemptApps", exemptions)
            .put("hosts", if (standalone) JSONArray() else JSONArray(parseDnsHosts(DataStore.dnsHosts).keys))
            .toString()
    }
}
