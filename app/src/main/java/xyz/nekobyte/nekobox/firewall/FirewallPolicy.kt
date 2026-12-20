package xyz.nekobyte.nekobox.firewall

import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.DataStore

internal const val FIREWALL_POLICY = "firewallPolicy"
internal const val TEMPORARY_ACCESS_MS = 15 * 60_000L

internal enum class FirewallSwitch(val key: String) {
    LOCKDOWN("lockdown"),
    LOCK("lock"),
    BACKGROUND("background"),
    UNKNOWN("unknown"),
    STRICT_DNS("strictDns"),
    HTTP("blockHttp"),
    UDP("blockUdp"),
}

internal data class AppPolicy(
    val wifi: Boolean = false,
    val mobile: Boolean = false,
    val isolate: Boolean = false,
    val trusted: Set<String> = emptySet(),
    val exempt: Boolean = false,
    val until: Long = 0,
) {
    fun temporary(now: Long) = until > now && until <= now + TEMPORARY_ACCESS_MS
}

internal data class Installation(val uid: Int, val installedAt: Long)

internal fun installations(pm: PackageManager) = pm.getInstalledPackages(0).mapNotNull { info ->
    info.applicationInfo?.let { info.packageName to Installation(it.uid, info.firstInstallTime) }
}.toMap()

/** A grant belongs to an installation. Reinstalling a package must not restore its exceptions. */
internal data class SavedAppPolicy(val installedAt: Long, val rule: AppPolicy)

internal data class FirewallPolicy(
    val switches: Set<FirewallSwitch> = emptySet(),
    val apps: Map<String, SavedAppPolicy> = emptyMap(),
    val known: Map<String, Long>? = null,
) {
    val watchesApps get() = known != null || apps.isNotEmpty()

    fun isNew(siblings: Map<String, Installation>) = known != null && siblings.any { (name, install) -> known[name] != install.installedAt }

    /** Evaluate shared UIDs once. A new sibling can inherit restrictions but never an exception. */
    fun ruleFor(siblings: Map<String, Installation>): AppPolicy {
        val saved = siblings.keys.mapNotNull(apps::get)
        if (saved.isEmpty()) return AppPolicy()
        val same = siblings.all { (name, install) -> apps[name]?.installedAt == install.installedAt }
        val isolated = saved.filter { it.rule.isolate }
        return AppPolicy(
            wifi = saved.any { it.rule.wifi },
            mobile = saved.any { it.rule.mobile },
            isolate = isolated.isNotEmpty(),
            trusted = if (same) isolated.map { it.rule.trusted }.reduceOrNull(Set<String>::intersect).orEmpty() else emptySet(),
            exempt = same && saved.all { it.rule.exempt },
            until = if (same) saved.minOf { it.rule.until } else 0,
        )
    }

    fun withApp(siblings: Map<String, Installation>, rule: AppPolicy, approve: Boolean): FirewallPolicy {
        val updated = apps.toMutableMap()
        val allowed = known?.toMutableMap()
        for ((name, install) in siblings) {
            if (rule == AppPolicy()) updated.remove(name) else updated[name] = SavedAppPolicy(install.installedAt, rule)
            if (approve) allowed?.put(name, install.installedAt)
        }
        return copy(apps = updated, known = allowed)
    }

    fun encode(): String = JSONObject().apply {
        put("switches", JSONArray(switches.map { it.key }))
        if (known != null) put("known", JSONObject(known))
        val entries = JSONObject()
        for ((name, saved) in apps) {
            val rule = saved.rule
            entries.put(
                name,
                JSONObject().put("install", saved.installedAt).put("wifi", rule.wifi).put("mobile", rule.mobile)
                    .put("isolate", rule.isolate).put("trusted", JSONArray(rule.trusted)).put("exempt", rule.exempt).put("until", rule.until),
            )
        }
        put("apps", entries)
    }.toString()

    companion object {
        fun decode(raw: String?): FirewallPolicy {
            if (raw == null) return FirewallPolicy()
            val json = JSONObject(raw)
            val switches = json.getJSONArray("switches").strings().mapTo(mutableSetOf()) { key -> FirewallSwitch.entries.first { it.key == key } }
            val apps = json.getJSONObject("apps")
            val entries = apps.keys().asSequence().associateWith { key ->
                val entry = apps.getJSONObject(key)
                SavedAppPolicy(
                    entry.getLong("install"),
                    AppPolicy(
                        entry.getBoolean("wifi"),
                        entry.getBoolean("mobile"),
                        entry.getBoolean("isolate"),
                        entry.getJSONArray("trusted").strings(),
                        entry.getBoolean("exempt"),
                        entry.getLong("until"),
                    ),
                )
            }
            val known = if (json.has("known")) json.getJSONObject("known").let { it.keys().asSequence().associateWith(it::getLong) } else null
            return FirewallPolicy(switches, entries, known)
        }

        private fun JSONArray.strings() = (0 until length()).mapTo(linkedSetOf(), ::getString)
    }
}

/** Keep Settings > Blocked apps and the firewall editor on the same list, with one atomic save. */
internal data class FirewallDraft(val raw: String?, val blocked: String?) {
    val policy = FirewallPolicy.decode(raw)
    val denied = blocked.orEmpty().lineSequence().filter { it.isNotBlank() }.toSet()

    suspend fun save(updated: FirewallPolicy, names: Set<String> = denied): Boolean {
        val expected = mapOf(FIREWALL_POLICY to raw, Key.BLOCKED_APPS to blocked)
        val changes = mutableMapOf(FIREWALL_POLICY to updated.encode())
        if (names != denied) changes[Key.BLOCKED_APPS] = names.joinToString("\n")
        return DataStore.configurationStore.putStringsIf(expected, changes)
    }
}
