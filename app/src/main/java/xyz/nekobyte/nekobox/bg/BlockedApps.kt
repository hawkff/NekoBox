package xyz.nekobyte.nekobox.bg

import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.firewall.FirewallPolicy
import xyz.nekobyte.nekobox.firewall.FirewallSwitch
import xyz.nekobyte.nekobox.firewall.Installation

/** The VPN builder and the core must use the same settings even if the store changes during startup. */
internal class VpnRouting(val blocks: BlockedApps, holdAll: Boolean = false) {
    val bypassLan = !holdAll && DataStore.bypassLan
    val ipv6Mode = DataStore.ipv6Mode
    val splitApps = if (!holdAll && DataStore.proxyApps) DataStore.individual else null
    val bypass = DataStore.bypass
}

// A corrupt or newer policy must not prevent the bare tunnel from holding traffic.
// A live core still requires a successful policy read in preInit.
internal fun killSwitchRouting(read: () -> BlockedApps) = try {
    VpnRouting(read())
} catch (_: Exception) {
    VpnRouting(BlockedApps.NONE, holdAll = true)
}

/** Package names are durable. Only a running VPN keeps the corresponding Android UIDs. */
internal class BlockedApps private constructor(
    val packages: Set<String>,
    val uids: Set<Int>,
    private val firewall: FirewallPolicy,
    private val watched: Set<Int>,
    private val native: JSONObject,
    val history: Boolean,
    private val snapshot: Map<String, Installation> = emptyMap(),
) {
    val blockNew get() = firewall.known != null
    val captureLan get() = uids.isNotEmpty() || blockNew || firewall.switches.isNotEmpty()
    val needsSignals get() = background || FirewallSwitch.LOCK in firewall.switches || native.has("wifi") || native.has("mobile")
    val background get() = FirewallSwitch.BACKGROUND in firewall.switches

    fun affectedBy(name: String?, uid: Int) = blockNew || name in packages || name in firewall.apps || uid in watched

    fun includeInVpn(individual: MutableSet<String>, bypass: Boolean) {
        if (bypass) individual.removeAll(packages) else individual.addAll(packages)
    }

    // A fixed allowlist would leak newly installed apps. Exclude only nonmembers
    // of the same snapshot used for the policy, so later installs enter the VPN.
    fun exclusionsForNewApps(included: Set<String>): Set<String> {
        val allowed = included.mapNotNullTo(hashSetOf()) { snapshot[it]?.uid }
        return snapshot.filterValues { it.uid !in allowed }.keys
    }

    fun policy(routed: List<String> = emptyList()): String {
        if (native.length() == 0) return ""
        if (routed.isEmpty()) return native.toString()
        return JSONObject(native, native.keys().asSequence().toList().toTypedArray()).put("routed", JSONArray(routed)).toString()
    }

    companion object {
        val NONE = BlockedApps(emptySet(), emptySet(), FirewallPolicy(), emptySet(), JSONObject(), false)

        fun eligible(uid: Int, ownUid: Int) = uid != ownUid && uid % 100_000 in 10_000..19_999

        fun resolve(names: String, installed: Map<String, Int>, ownUid: Int) = resolvePolicy(
            names,
            installed.mapValues { Installation(it.value, 0) },
            ownUid,
            FirewallPolicy(),
            false,
        )

        fun resolvePolicy(
            names: String,
            installed: Map<String, Installation>,
            ownUid: Int,
            firewall: FirewallPolicy,
            history: Boolean,
            now: Long = System.currentTimeMillis(),
        ): BlockedApps {
            val selected = names.lineSequence().filter { it.isNotBlank() }.toSet()
            val policy = JSONObject()
            val forced = mutableSetOf<Int>()
            val packages = mutableSetOf<String>()
            val watched = mutableSetOf<Int>()
            val temporary = JSONObject()
            val trusted = JSONObject()
            val groups = installed.entries.filter { eligible(it.value.uid, ownUid) }.groupBy { it.value.uid }
            for ((uid, siblings) in groups) {
                val shared = siblings.associate { it.toPair() }
                val rule = firewall.ruleFor(shared)
                val blocked = shared.keys.any { it in selected }
                val new = firewall.isNew(shared)
                if (blocked || shared.keys.any { it in firewall.apps }) watched += uid
                if (blocked || new || rule.wifi || rule.mobile || rule.isolate) {
                    forced += uid
                    // Excluding any sibling would exclude this UID from the VPN.
                    packages += shared.keys
                }
                if (blocked) policy.accumulateUid("uids", uid)
                if (new) policy.accumulateUid("newApps", uid)
                if (firewall.known != null && !new) policy.accumulateUid("known", uid)
                if (rule.wifi) policy.accumulateUid("wifi", uid)
                if (rule.mobile) policy.accumulateUid("mobile", uid)
                if (rule.isolate) {
                    policy.accumulateUid("isolated", uid)
                    if (rule.trusted.isNotEmpty()) trusted.put(uid.toString(), JSONArray(rule.trusted))
                }
                if (rule.exempt) policy.accumulateUid("exempt", uid)
                if (rule.temporary(now)) temporary.put(uid.toString(), rule.until)
            }
            if (forced.isEmpty() && firewall.switches.isEmpty() && firewall.known == null && !history) {
                // A saved rule for an uninstalled package still needs the install broadcast.
                return BlockedApps(packages, forced, firewall, watched, JSONObject(), false)
            }
            if (temporary.length() > 0) policy.put("temporary", temporary)
            if (trusted.length() > 0) policy.put("trusted", trusted)
            if (firewall.known != null) {
                policy.put("blockNew", true)
                policy.accumulateUid("known", ownUid)
            }
            if (history) policy.put("history", true)
            for (switch in firewall.switches) policy.put(switch.key, true)
            return BlockedApps(packages, forced, firewall, watched, policy, history, if (firewall.known != null) installed else emptyMap())
        }

        private fun JSONObject.accumulateUid(key: String, uid: Int) {
            (optJSONArray(key) ?: JSONArray().also { put(key, it) }).put(uid)
        }
    }
}
