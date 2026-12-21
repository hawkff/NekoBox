package xyz.nekobyte.nekobox.fmt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.SingBoxOptions
import xyz.nekobyte.nekobox.SingBoxOptions.RuleSet
import xyz.nekobyte.nekobox.SingBoxOptions.Rule_DefaultOptions
import xyz.nekobyte.nekobox.TrafficSniffing
import xyz.nekobyte.nekobox.checkEmpty
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.utils.PackageCache

// Keep only match criteria when replacing the action. The core rejects options from another action.
private val routeActionKeys = setOf(
    "action", "outbound", "override_address", "override_port", "network_strategy", "fallback_delay",
    "udp_disable_domain_unmapping", "udp_connect", "udp_timeout", "tls_fragment", "tls_fragment_fallback_delay",
    "tls_record_fragment", "tls_spoof", "tls_spoof_method", "method", "no_drop",
    "sniffer", "timeout", "override_destination", "server", "strategy", "disable_cache",
    "disable_optimistic_cache", "rewrite_ttl", "client_subnet",
)

// The core's decoder matches keys ignoring case, with the Unicode folds of ASCII letters: K (Kelvin) and ſ (long s).
private fun coreKey(key: String) = key.replace('ſ', 's').lowercase()

/**
 * Adds the enabled routing rules that go direct or block to a standalone FULL_LOCAL [config], in their order, after its
 * DNS interception and before its direct final. The tunnel has no proxy: rules to the proxy or a profile, and their
 * DNS settings, do not apply, and Global mode applies no rule, as it does for profiles.
 */
internal suspend fun localFirewallConfig(config: String): String = withContext(Dispatchers.IO) {
    if (DataStore.globalMode) return@withContext config
    val rules = ProfileDatabase.rulesDao.enabledRules().filter { it.outbound == -1L || it.outbound == -2L }
    if (rules.isEmpty()) return@withContext config
    val packageUids = if (rules.any { it.packages.isNotEmpty() }) {
        PackageCache.awaitLoadSync()
        PackageCache.packageMap
    } else {
        emptyMap()
    }
    localFirewallConfig(config, rules, packageUids)
}

private fun localFirewallConfig(config: String, rules: List<RuleEntity>, packageUids: Map<String, Int>): String {
    val local = rules.mapNotNull { rule ->
        val uids = rule.appUids(packageUids)
        // Dropping an unresolved app condition would turn an app rule into a broader rule.
        if (rule.packages.isNotEmpty() && uids.isEmpty()) {
            buildNotice(NekoBox.application.getString(R.string.route_apps_unavailable, rule.displayName()))
            return@mapNotNull null
        }
        val ruleSets = mutableListOf<RuleSet>()
        val match = Rule_DefaultOptions().apply { matchUserRule(rule, uids, ruleSets) }
        if (match.checkEmpty()) return@mapNotNull null
        // The core fetches remote rule sets itself, outside the tunnel.
        require(ruleSets.all { it.type != "remote" || it.url?.toHttpUrlOrNull()?.isHttps == true }) {
            NekoBox.application.getString(R.string.local_rule_set_https, rule.displayName())
        }
        val tree = JSONObject(SingBoxOptions.toJsonTree(match).toString())
        tree.keys().asSequence().toList().filter { coreKey(it) in routeActionKeys }.forEach { tree.remove(it) }
        if (rule.outbound == -2L) tree.put("action", "reject") else tree.put("outbound", TAG_DIRECT)
        tree to ruleSets
    }
    if (local.isEmpty()) return config
    val root = JSONObject(config)
    val route = root.getJSONObject("route")
    val routeRules = route.getJSONArray("rules")
    val head = (0 until routeRules.length()).indexOfFirst { routeRules.getJSONObject(it).optString("action") == "hijack-dns" } + 1
    val inserted = buildList {
        // Routing only: the connection keeps the address the app dialed.
        if (DataStore.trafficSniffing != TrafficSniffing.OFF) add(JSONObject().put("action", "sniff"))
        addAll(local.map { it.first })
    }
    val merged = JSONArray()
    for (i in 0 until head) merged.put(routeRules.get(i))
    inserted.forEach { merged.put(it) }
    for (i in head until routeRules.length()) merged.put(routeRules.get(i))
    route.put("rules", merged)

    val ruleSets = local.flatMap { it.second }.distinctBy { it.tag }
    if (ruleSets.isNotEmpty()) {
        val declared = route.optJSONArray("rule_set") ?: JSONArray().also { route.put("rule_set", it) }
        ruleSets.forEach { declared.put(JSONObject(SingBoxOptions.toJsonTree(it).toString())) }
    }
    if (ruleSets.any { it.type == "remote" }) {
        // With two resolvers the core cannot infer the resolver for the rule-set HTTP client.
        route.put("default_domain_resolver", root.getJSONObject("dns").getString("final"))
        // A rule set kept from an earlier start lets the tunnel start without fetching it again.
        val experimental = root.optJSONObject("experimental") ?: JSONObject().also { root.put("experimental", it) }
        experimental.put("cache_file", JSONObject().put("enabled", true).put("path", CORE_CACHE_FILE))
    }
    // Domain rules match connections to addresses the tunnel's own resolver answered with.
    root.getJSONObject("dns").put("reverse_mapping", true)
    return root.toString()
}
