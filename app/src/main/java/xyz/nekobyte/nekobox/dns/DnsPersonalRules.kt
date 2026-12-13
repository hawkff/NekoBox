package xyz.nekobyte.nekobox.dns

import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.utils.PackageCache

internal data class DnsRulePair(val allow: String = "", val deny: String = "") {
    override fun toString() = "DnsRulePair"
}

internal fun decodeAppRules(raw: String?): Map<String, DnsRulePair> {
    if (raw == null) return emptyMap()
    val json = JSONObject(raw)
    return json.keys().asSequence().associateWith { pkg ->
        require(PackageCache.isPackageName(pkg))
        val pair = json.getJSONObject(pkg)
        DnsRulePair(pair.getString("allow"), pair.getString("deny"))
    }
}

internal fun encodeAppRules(rules: Map<String, DnsRulePair>): String? {
    if (rules.isEmpty()) return null
    val json = JSONObject()
    for ((name, pair) in rules) json.put(name, JSONObject().put("allow", pair.allow).put("deny", pair.deny))
    return json.toString()
}

// A socket identifies one UID, not which member of a shared UID made the call. Merge those rules
// once at session startup. A block wins a tie at the same scope; the core handles specificity.
internal fun dnsAppPolicies(pairs: Map<String, DnsRulePair>, installed: Map<Int, Set<String>>): JSONObject {
    val policies = JSONObject()
    if (pairs.isEmpty()) return policies
    for ((uid, packages) in installed) {
        if (uid % 100_000 !in 10_000..19_999) continue
        val shared = packages.mapNotNull { pairs[it] }
        if (shared.isEmpty()) continue
        val deny = shared.flatMap { it.deny.lines() }.filterTo(mutableSetOf()) { it.isNotBlank() }
        val allow = shared.flatMap { it.allow.lines() }.filterTo(mutableSetOf()) { it.isNotBlank() && it !in deny }
        policies.put(uid.toString(), JSONObject().put("packages", JSONArray(packages)).put("allow", JSONArray(allow)).put("deny", JSONArray(deny)))
    }
    return policies
}
