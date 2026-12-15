package xyz.nekobyte.nekobox.bg

import org.json.JSONArray
import org.json.JSONObject

/** Package names are durable. Only a running VPN keeps the corresponding Android UIDs. */
internal class BlockedApps private constructor(val packages: Set<String>, val uids: Set<Int>) {
    fun includeInVpn(individual: MutableSet<String>, bypass: Boolean) {
        if (bypass) individual.removeAll(packages) else individual.addAll(packages)
    }

    fun policy(routed: List<String> = emptyList()): String {
        if (uids.isEmpty()) return ""
        return JSONObject().apply {
            put("uids", JSONArray(uids))
            if (routed.isNotEmpty()) put("routed", JSONArray(routed))
        }.toString()
    }

    companion object {
        val NONE = BlockedApps(emptySet(), emptySet())

        fun eligible(uid: Int, ownUid: Int) = uid != ownUid && uid % 100_000 in 10_000..19_999

        fun resolve(names: String, installed: Map<String, Int>, ownUid: Int): BlockedApps {
            if (names.isBlank()) return NONE
            val selected = names.lineSequence().filter { it.isNotBlank() }.toSet()
            val uids = selected.mapNotNullTo(mutableSetOf()) { installed[it]?.takeIf { uid -> eligible(uid, ownUid) } }
            // A sibling in the VPN bypass list would otherwise exclude the entire UID.
            val packages = installed.filterValues { it in uids }.keys
            return BlockedApps(packages, uids)
        }
    }
}
