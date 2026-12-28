package xyz.nekobyte.nekobox.group

import androidx.annotation.StringRes
import org.json.JSONObject
import xyz.nekobyte.nekobox.Protocols
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.RoutingProfiles
import xyz.nekobyte.nekobox.fmt.AbstractBean

/**
 * An entry a parser refuses on purpose. The message names only what is unsupported, never a value
 * from the source, so the import warning can show it.
 */
class UnsupportedEntryException(reason: String) : IllegalArgumentException(reason)

/** What a parse saw besides the nodes it returned. The parsers fill it entry by entry. */
class ImportReport {
    /** One item per source entry that describes a node but did not import: its protocol, or null when unknown. */
    val failed = mutableListOf<String?>()

    /** Why entries in [failed] were refused, from each [UnsupportedEntryException]. */
    val reasons = linkedSetOf<String>()

    /** Source entries that are not nodes, such as sing-box direct or selector outbounds. */
    var builtin = 0

    /** Source sections that this app never imports. */
    val dropped = linkedSetOf<ImportPreview.Section>()

    /** The source's own routing rules (Xray `routing`, Clash `rules`) as a nameless rules-only profile. */
    var routing: RoutingProfiles.Profile? = null

    // Each Xray config's routing by its rules, with how many configs use it.
    private val xrayRoutings = linkedMapOf<String, Pair<RoutingProfiles.Profile, Int>>()

    /**
     * Counts one Xray config's routing. Panels give an auto-select config other rules than the
     * server configs, so [routing] is the one most configs use, the first of them on a tie.
     */
    fun addXrayRouting(profile: RoutingProfiles.Profile) {
        // Rule names follow each config's own tags, so rules compare by what they match and where they send it.
        val rules = profile.content.optJSONArray("rules")
        val key = (0 until (rules?.length() ?: 0)).joinToString("\n") { JSONObject(rules!!.getJSONObject(it).toString()).apply { remove("name") }.toString() }
        val (first, count) = xrayRoutings[key] ?: (profile to 0)
        xrayRoutings[key] = first to count + 1
        routing = xrayRoutings.values.maxBy { it.second }.first
    }

    /** The format the parser recognized. */
    var format: ImportFormat? = null
}

enum class ImportFormat { LINKS, CLASH, SING_BOX, XRAY_JSON, WIREGUARD }

/** Profiles parsed from a source, with what the parse could not use. */
class ParsedContent(val proxies: List<AbstractBean>, val report: ImportReport)

/**
 * What an import will and will not take from its source: accepted nodes, entries that are not
 * nodes or did not import, and source sections the app never uses. Counts come from the parser's
 * own walk over the source, so every format and layout is counted the same way.
 */
data class ImportPreview(
    /** Accepted nodes by display type, e.g. "VMess" to 8. */
    val accepted: Map<String, Int>,
    /** Source entries that produced no node, by reason. */
    val skipped: Map<Reason, Int>,
    /** Source sections that this app never imports. */
    val dropped: List<Section>,
    /** Protocol of each entry that did not import, or null when unknown. */
    val failed: List<String?> = emptyList(),
    /** Why entries did not import, where a parser said so. */
    val reasons: List<String> = emptyList(),
) {
    enum class Reason { BUILTIN, UNPARSED }

    /** Why an imported profile is a duplicate: the target group has it, or an earlier entry of the import is it. */
    enum class Duplicate { IN_GROUP, IN_IMPORT }

    enum class Section(@param:StringRes val title: Int) {
        PROXY_GROUPS(R.string.import_section_proxy_groups),
        RULES(R.string.import_section_rules),
        RULE_PROVIDERS(R.string.import_section_rule_providers),
        DNS(R.string.import_section_dns),
        INBOUNDS(R.string.import_section_inbounds),
        FRAGMENT(R.string.import_section_fragment),
        NOISE(R.string.import_section_noise),
    }

    val acceptedCount get() = accepted.values.sum()

    // The surrounding sentence supplies its own period.
    val reasonText get() = reasons.joinToString(", ") { it.removeSuffix(".") }

    /** Source entries that describe nodes but did not import. */
    val unparsedCount get() = skipped[Reason.UNPARSED] ?: 0

    /** True when applying only the nodes cannot reproduce what the source configures. */
    val behaviorDiffers get() = dropped.isNotEmpty()

    /** This preview and [other] as one, for an import of several sources such as picked QR codes. */
    operator fun plus(other: ImportPreview) = ImportPreview(
        (accepted.keys + other.accepted.keys).associateWith { (accepted[it] ?: 0) + (other.accepted[it] ?: 0) },
        (skipped.keys + other.skipped.keys).associateWith { (skipped[it] ?: 0) + (other.skipped[it] ?: 0) },
        (dropped + other.dropped).distinct(),
        failed + other.failed,
        (reasons + other.reasons).distinct(),
    )

    companion object {
        /**
         * The [incoming] profiles, by index, that the group's [existing] profiles or an earlier incoming one already
         * hold, compared as Remove duplicates compares them (Protocols.Deduplication). The first copy is not one.
         */
        fun duplicates(existing: List<AbstractBean>, incoming: List<AbstractBean>): Map<Int, Duplicate> {
            val stored = existing.mapTo(HashSet()) { Protocols.Deduplication(it) }
            val seen = HashSet<Protocols.Deduplication>()
            return buildMap {
                incoming.forEachIndexed { index, bean ->
                    val key = Protocols.Deduplication(bean)
                    when {
                        key in stored -> put(index, Duplicate.IN_GROUP)
                        !seen.add(key) -> put(index, Duplicate.IN_IMPORT)
                    }
                }
            }
        }

        fun of(parsed: ParsedContent) = ImportPreview(
            parsed.proxies.groupingBy { ProxyEntity().apply { putBean(it) }.displayType() }.eachCount(),
            mapOf(Reason.BUILTIN to parsed.report.builtin, Reason.UNPARSED to parsed.report.failed.size).filterValues { it > 0 },
            parsed.report.dropped.toList(),
            parsed.report.failed.toList(),
            parsed.report.reasons.toList(),
        )
    }
}
