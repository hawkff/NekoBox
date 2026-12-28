package xyz.nekobyte.nekobox.fmt

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.v2ray.StandardV2RayBean
import xyz.nekobyte.nekobox.fmt.wireguard.BaseWireGuardBean
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.isIpAddress
import xyz.nekobyte.nekobox.ui.ServerCountries
import java.util.Locale

/** An automatic group's own members first, then the members of each backup, never its backups. */
@Parcelize
internal data class SelectionPolicy(
    val backups: List<Long> = emptyList(),
    val countries: Set<String> = emptySet(),
    val balance: Boolean = false,
) : Parcelable {
    val filtered get() = countries.isNotEmpty()

    /** On the builder's worker thread. An empty result is not permission to use the original group. */
    fun tiers(group: ProxyGroup, lookup: (Long) -> ProxyGroup? = ProfileDatabase.groupDao::getById): List<List<ProxyEntity>> {
        val tiers = (listOf(group.id) + backups).distinct().mapNotNull { id ->
            val source = lookup(id)?.takeIf(::eligible) ?: return@mapNotNull null
            if (filtered && (source.frontProxy > 0 || source.landingProxy > 0)) return@mapNotNull null
            ProfileDatabase.proxyDao.getByGroup(id).filter { it.canBuild() && it.isSelectable() }.ifEmpty { null }
        }
        if (!filtered) return tiers

        // A name can resolve elsewhere on the next dial. Never rely on cached answers, flags or an
        // address that a chain, custom outbound or overlay can replace. Read GeoIP afresh in one batch.
        val addresses = mutableMapOf<Long, String>()
        for (tier in tiers) {
            for (profile in tier) {
                if (profile.type == ProxyEntity.TYPE_CHAIN || profile.type == ProxyEntity.TYPE_CONFIG || profile.type == ProxyEntity.TYPE_TAILSCALE) continue
                val bean = profile.requireBean()
                if (!bean.customOutboundJson.isNullOrBlank() || !bean.customConfigJson.isNullOrBlank()) continue
                if (bean is BaseWireGuardBean && !bean.extraPeers.isNullOrBlank()) continue
                if (bean is StandardV2RayBean && !bean.xhttpExtra.isNullOrBlank()) continue
                val ip = bean.serverAddress ?: continue
                if (ip.isIpAddress() && '\n' !in ip && '\r' !in ip) addresses[profile.id] = ip
            }
        }
        if (addresses.isEmpty()) return emptyList()
        val codes = try {
            ServerCountries.lookup(addresses.values.joinToString("\n")).split('\n')
        } catch (e: Exception) {
            Logs.w(e)
            return emptyList()
        }
        if (codes.size != addresses.size) return emptyList()
        val allowed = addresses.keys.filterIndexedTo(hashSetOf()) { index, _ -> codes[index].length == 2 && codes[index].uppercase() in countries }
        return tiers.mapNotNull { tier -> tier.filter { it.id in allowed }.ifEmpty { null } }
    }

    fun json(): JSONObject = JSONObject().put("backups", JSONArray(backups)).put("countries", JSONArray(countries)).put("balance", balance)

    // A restore can reuse the same IDs for different groups. Keep its stamp local, even on a
    // group with no policy, so an editor opened before the restore cannot save over it.
    fun encoded(generation: String? = null): String? = if (generation == null && this == SelectionPolicy()) null else json().put("generation", generation).toString()

    companion object {
        val countryCodes by lazy { Locale.getISOCountries().toSet() }

        fun eligible(group: ProxyGroup) = group.type == GroupType.BASIC || group.type == GroupType.SUBSCRIPTION

        fun load(group: ProxyGroup): SelectionPolicy? = if (group.isSelector && group.autoSelect) stored(group) else null

        fun stored(group: ProxyGroup): SelectionPolicy? = group.selectionPolicy?.let { decode(JSONObject(it)) }?.takeUnless { it == SelectionPolicy() }

        fun generation(group: ProxyGroup): String? = group.selectionPolicy?.let { JSONObject(it).optString("generation").ifEmpty { null } }

        fun decode(json: JSONObject): SelectionPolicy {
            val ids = json.getJSONArray("backups")
            val backups = List(ids.length()) { ids.get(it).toString().toLong() }
            require(backups.all { it > 0L } && backups.distinct().size == backups.size)
            val codes = json.getJSONArray("countries")
            val countries = List(codes.length()) { codes.get(it) as String }.toSet()
            require(countries.isEmpty() || countryCodes.containsAll(countries))
            return SelectionPolicy(backups, countries, json.get("balance") as Boolean)
        }
    }
}
