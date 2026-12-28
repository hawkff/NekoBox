package xyz.nekobyte.nekobox.fmt

import android.os.Build
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import libcore.Libcore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.nekobyte.nekobox.*
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.SingBoxOptions.*
import xyz.nekobyte.nekobox.TrafficSniffing
import xyz.nekobyte.nekobox.aidl.LocalProxy
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyEntity.Companion.TYPE_CONFIG
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult.IndexEntity
import xyz.nekobyte.nekobox.fmt.amneziawg.AmneziaWGBean
import xyz.nekobyte.nekobox.fmt.amneziawg.buildSingBoxOutboundAmneziaWGBean
import xyz.nekobyte.nekobox.fmt.hysteria.HysteriaBean
import xyz.nekobyte.nekobox.fmt.hysteria.buildSingBoxOutboundHysteriaBean
import xyz.nekobyte.nekobox.fmt.internal.chainHops
import xyz.nekobyte.nekobox.fmt.juicity.JuicityBean
import xyz.nekobyte.nekobox.fmt.juicity.buildSingBoxOutboundJuicityBean
import xyz.nekobyte.nekobox.fmt.mieru.MieruBean
import xyz.nekobyte.nekobox.fmt.naive.NaiveBean
import xyz.nekobyte.nekobox.fmt.shadowsocks.ShadowsocksBean
import xyz.nekobyte.nekobox.fmt.shadowsocks.buildSingBoxOutboundShadowsocksBean
import xyz.nekobyte.nekobox.fmt.shadowsocksr.ShadowsocksRBean
import xyz.nekobyte.nekobox.fmt.shadowsocksr.buildSingBoxOutboundShadowsocksRBean
import xyz.nekobyte.nekobox.fmt.snell.SnellBean
import xyz.nekobyte.nekobox.fmt.snell.buildSingBoxOutboundSnellBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.socks.buildSingBoxOutboundSocksBean
import xyz.nekobyte.nekobox.fmt.ssh.SSHBean
import xyz.nekobyte.nekobox.fmt.ssh.buildSingBoxOutboundSSHBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.fmt.tailscale.buildSingBoxEndpointTailscaleBean
import xyz.nekobyte.nekobox.fmt.tuic.TuicBean
import xyz.nekobyte.nekobox.fmt.tuic.buildSingBoxOutboundTuicBean
import xyz.nekobyte.nekobox.fmt.v2ray.StandardV2RayBean
import xyz.nekobyte.nekobox.fmt.wireguard.BaseWireGuardBean
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardBean
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardDnsMode
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardIdentities
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardProfileDns
import xyz.nekobyte.nekobox.fmt.wireguard.buildSingBoxOutboundWireguardBean
import xyz.nekobyte.nekobox.fmt.wireguard.wireGuardIdentities
import xyz.nekobyte.nekobox.fmt.wireguard.wireGuardProfileDns
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.isIpAddress
import xyz.nekobyte.nekobox.ktx.mkPort
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.runOnMainDispatcher
import xyz.nekobyte.nekobox.ktx.unwrapIPV6Host
import xyz.nekobyte.nekobox.proxy.anytls.AnyTLSBean
import xyz.nekobyte.nekobox.proxy.anytls.buildSingBoxOutboundAnyTLSBean
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.proxy.shadowtls.ShadowTLSBean
import xyz.nekobyte.nekobox.proxy.shadowtls.buildSingBoxOutboundShadowTLSBean
import xyz.nekobyte.nekobox.utils.JavaUtil.gson
import xyz.nekobyte.nekobox.utils.PackageCache
import xyz.nekobyte.nekobox.utils.Telemetry
import xyz.nekobyte.nekobox.utils.Util
import xyz.nekobyte.nekobox.utils.listByLineOrComma
import java.net.IDN
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

private fun sanitizeDnsEntry(value: String): String = value.filterNot { it.isISOControl() }.trim()

/** The remote DNS servers of the settings, as a config takes them; the Route tester reads them here too. */
internal fun remoteDnsServers() = DataStore.remoteDns.split("\n")
    .mapNotNull { dns -> sanitizeDnsEntry(dns).takeIf { it.isNotBlank() && !it.startsWith("#") } }

// Validate a hosts address token strictly enough for sing-box's netip-based
// parser: the app-wide isIpAddress() regex is looser (it allows IPv4 leading
// zeros and malformed IPv6 forms) and one bad value would fail the whole config
// load. Embedded-IPv4 IPv6 forms (::ffff:1.2.3.4) are not supported; write the
// plain IPv4 address instead. Returns the address, or null when not usable.
internal fun parseHostsAddress(token: String): String? {
    val value = token.unwrapIPV6Host()
    if (!value.isIpAddress()) return null
    if (value.contains(':')) {
        // Pure-hex IPv6 (the regex rejects embedded IPv4 forms). Reject the empty
        // groups Go's netip parser refuses but the app regex tolerates: more than
        // one "::" (a ":::" run counts twice via overlap), a bare leading or
        // trailing ":", and more than 7 explicit groups alongside "::" (without
        // "::" the regex already enforces exactly 8).
        if (value.indexOf("::") != value.lastIndexOf("::")) return null
        if (value.startsWith(":") && !value.startsWith("::")) return null
        if (value.endsWith(":") && !value.endsWith("::")) return null
        if (value.contains("::") && value.split(':').count { it.isNotEmpty() } > 7) return null
    } else {
        // IPv4: reject leading zeros, which Go's netip parser refuses.
        if (value.split('.').any { it.length > 1 && it.startsWith('0') }) return null
    }
    return value
}

internal fun parseHostsDomain(token: String): String? {
    var domain = sanitizeDnsEntry(token).removeSuffix(".")
    if (domain.isEmpty()) return null
    // Internationalized domains: convert to punycode, which is what arrives in
    // actual DNS queries and what sing-box matches against.
    if (domain.any { it.code >= 0x80 }) {
        domain = try {
            IDN.toASCII(domain)
        } catch (_: IllegalArgumentException) {
            return null
        }
    }
    domain = domain.lowercase()
    if (domain.isEmpty() || domain.isIpAddress() || domain.length > 253) return null
    val labels = domain.split('.')
    if (labels.any { it.isEmpty() || it.length > 63 }) return null
    // Underscore is permitted: it is common in DNS names (service labels) even
    // though it is invalid in strict hostnames.
    if (labels.any { label ->
            label.startsWith('-') ||
                label.endsWith('-') ||
                label.any { !(it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_') }
        }
    ) {
        return null
    }
    return domain
}

// Token separator for hosts entries: ASCII whitespace plus NBSP, which pasted web
// content often contains and which neither Java's \s (ASCII-only) nor the
// ISO-control sanitization covers.
private val hostsSeparator = "[\\s\u00A0]+".toRegex()

// Parse the user DNS hosts rewrite list: one "domain ip [ip ...]" entry per line,
// separated by any whitespace. Blank lines, comments (#) and malformed lines are
// ignored instead of failing the config build. Non-IP tokens after the domain are
// dropped, and IPv6 addresses may be written with or without brackets.
internal fun parseDnsHosts(value: String): Map<String, List<String>> {
    val hosts = linkedMapOf<String, MutableList<String>>()
    value.lineSequence().forEach { line ->
        val tokens = line.split(hostsSeparator)
            .map { sanitizeDnsEntry(it) }
            .filter { it.isNotEmpty() }
        if (tokens.size < 2 || tokens.first().startsWith("#")) return@forEach
        val domain = parseHostsDomain(tokens.first()) ?: return@forEach
        val addresses = tokens.drop(1)
            .takeWhile { !it.startsWith("#") }
            .mapNotNull { parseHostsAddress(it) }
        if (addresses.isEmpty()) return@forEach
        hosts.getOrPut(domain) { mutableListOf() }.addAll(addresses)
    }
    return hosts.mapValues { (_, addresses) -> addresses.distinct() }
}

// The generated outbounds already contain the normalized server names, including those from Xray JSON.
private class HopServers(val outbound: SingBoxOption, val server: String?, val download: String?, val nativeSplit: Boolean)

const val TAG_MIXED = "mixed-in"

const val TAG_PROXY = "proxy"
const val TAG_DIRECT = "direct"
const val TAG_BYPASS = "bypass"
const val TAG_BLOCK = "block"
const val TAG_NEBULA = "nebula"
const val TAG_DNS_HOSTS = "dns-hosts"

const val LOCALHOST = "127.0.0.1"

// Relative to the core's working directory; profile and standalone tunnels share it, never at the same time.
internal const val CORE_CACHE_FILE = "../cache/cache.db"

// server.tailcat's FakeIP range in IPv6-only mode with FakeIP off, which the VPN must route.
private const val TAILCAT_FAKEIP6_ONLY = "fc00::/126"

// Outbounds whose TLS handshake the core cannot split: QUIC carries its own, and naive refuses the option.
private val UNFRAGMENTED_TLS_TYPES = setOf("hysteria", "hysteria2", "tuic", "juicity", "naive")

// Xray types are assigned only after validation, never by a custom outbound. Tailcat has its own builder.
private val coreOutboundTypes = setOf(
    "direct", "block", "selector", "urltest", "socks", "http", "shadowsocks", "shadowsocksr",
    "vmess", "trojan", "tor", "ssh", "shadowtls", "vless", "anytls", "snell",
    "tuic", "hysteria2", "juicity", "wireguard", "amneziawg", "trusttunnel",
)

/**
 * The core builds a `tailcat` outbound only while this switch is on. [apply] turns it on in every build, since Tailcat
 * profiles build one; outside debug builds [requireNoTailcatOutside] keeps every other one out. Applied once at core
 * init, before any config is built.
 */
internal object TailcatOutboundSwitch {
    // JVM tests have no core.
    @VisibleForTesting
    internal var native: (Boolean) -> Unit = { Libcore.setTailcatOutboundEnabled(it) }

    fun apply() = native(true)
}

/**
 * Outside debug builds, refuses a `tailcat` type among the root outbounds or endpoints that is not one of [generated],
 * the outbounds the builder made for Tailcat profiles, exactly as made: full custom configs and custom JSON merges can
 * bring others past the per-hop type check. Keys match ignoring case, as the core's decoder matches them; other fields
 * are data.
 */
internal fun requireNoTailcatOutside(debug: Boolean, config: JsonElement, generated: List<JsonElement> = emptyList()) {
    if (debug || !config.isJsonObject) return
    fun JsonObject.member(name: String) = entrySet().filter { (key, _) -> key.equals(name, ignoreCase = true) }.map { it.value }
    val typed = config.asJsonObject.let { it.member("outbounds") + it.member("endpoints") }
        .filter { it.isJsonArray }.flatMap { it.asJsonArray }.filter { it.isJsonObject }
    val tailcat = typed.any { item ->
        item !in generated && item.asJsonObject.member("type").any { it.isJsonPrimitive && it.asString.equals("tailcat", ignoreCase = true) }
    }
    require(!tailcat) { NekoBox.application.getString(R.string.tailcat_outbound_hand_written) }
}

internal fun buildNotice(text: String) = runOnMainDispatcher { Toast.makeText(NekoBox.application, text, Toast.LENGTH_LONG).show() }

/** The UIDs of [RuleEntity.packages] that are installed; empty for a rule without apps. */
internal fun RuleEntity.appUids(packageUids: Map<String, Int>): List<Int> = packages.map {
    packageUids[it]?.takeIf { uid -> uid >= 1000 }
}.toHashSet().filterNotNull()

/** The `from:to` ranges and the single ports of a rule; an entry that is neither is dropped. */
private fun splitPorts(entries: String): Pair<List<String>, List<Int>> {
    val (ranges, ports) = entries.listByLineOrComma().partition { it.contains(":") }
    return ranges to ports.mapNotNull { it.toIntOrNull() }
}

/**
 * Sets the match conditions of a user [rule] for its app [uids], custom JSON included, as profile configs and the
 * standalone full local tunnel both route them. Adds the rule sets it names to [ruleSets] and returns the tags of the
 * remote ones that match by domain.
 */
internal fun Rule_DefaultOptions.matchUserRule(rule: RuleEntity, uids: List<Int>, ruleSets: MutableList<RuleSet>): List<String> {
    if (uids.isNotEmpty()) user_id = uids
    if (rule.domains.isNotBlank()) makeSingBoxRule(rule.domains.listByLineOrComma(), false)
    if (rule.ip.isNotBlank()) makeSingBoxRule(rule.ip.listByLineOrComma(), true)
    rule_set?.let { generateRuleSet(it, ruleSets) }
    val domainRuleSets = mutableListOf<String>()
    if (rule.ruleset.isNotBlank()) {
        val combinedRuleSets = rule_set.orEmpty().toMutableList()
        rule.ruleset.listByLineOrComma().forEach { origUrl ->
            val (url, isIPRuleset) = processRulesetUrl(origUrl)
            val tag = generateRemoteRuleSet(url, ruleSets, DataStore.rulesUpdateInterval)
            if (!isIPRuleset) domainRuleSets.add(tag)
            combinedRuleSets.add(tag)
        }
        rule_set = combinedRuleSets.takeIf { it.isNotEmpty() }
    }
    if (rule.port.isNotBlank()) {
        val (ranges, ports) = splitPorts(rule.port)
        port = ports
        port_range = ranges
    }
    if (rule.sourcePort.isNotBlank()) {
        val (ranges, ports) = splitPorts(rule.sourcePort)
        source_port = ports
        source_port_range = ranges
    }
    if (rule.network.isNotBlank()) {
        network = listOf(rule.network)
    }
    if (rule.source.isNotBlank()) {
        source_ip_cidr = rule.source.listByLineOrComma()
    }
    if (rule.protocol.isNotBlank()) {
        protocol = rule.protocol.listByLineOrComma()
    }
    _hack_custom_config = rule.config
    return domainRuleSets
}

// Every Tailcat profile by id; archives kept under its type id are not ones.
internal fun storedTailcatProfiles() = ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILCAT))
    .filter { it.requireBean() is TailcatBean }.sortedBy { it.id }

// IANA STUN/TURN ports (plain and TLS) plus Google's 19302-19309 STUN/TURN range. Only
// the fallback for what the STUN sniffer cannot see: TURN over TCP or TLS.
val WEBRTC_STUN_PORTS = listOf(3478, 3479, 5349, 5350)
const val WEBRTC_STUN_PORT_RANGE = "19302:19309"

class ConfigBuildResult(
    var config: String,
    var externalIndex: List<IndexEntity>,
    var mainEntId: Long,
    var trafficMap: Map<String, List<ProxyEntity>>,
    var profileTagMap: Map<Long, String>,
    val selectorGroupId: Long,
    // Per-port credentials for authenticated local SOCKS loopbacks of external
    // plugins (e.g. naive). Android does not isolate 127.0.0.1 per app, so an
    // unauthenticated plugin SOCKS listener could be reached by any local app and
    // leak the egress IP (issue #1166). The plugin listens with these creds and the
    // sing-box socks outbound dials with them.
    val localProxyCredentials: Map<Int, Pair<String, String>> = emptyMap(),
    // True when the selector group is driven by sing-box urltest instead of the user.
    val autoSelect: Boolean = false,
    // Tailscale profile id -> its endpoint in this config, for readiness waits and peer queries.
    val tailscaleEndpoints: Map<Long, TailscaleEndpoint> = emptyMap(),
    // Profile id -> the Tailscale profiles among its hops (group front/landing included).
    val profileTailscaleNodes: Map<Long, Set<Long>> = emptyMap(),
    // WireGuard/AmneziaWG profile id -> its outbounds. A profile that is a hop of several chains
    // runs once per chain, each instance with its own handshakes.
    val wireguardInstances: Map<Long, List<WireGuardInstance>> = emptyMap(),
    // The config joins the Nebula network; full custom configs run as written, without it.
    val nebula: Boolean = false,
    // The local mixed inbound the config runs, for the app's own requests, or null without one: VPN mode leaves it
    // out unless a setting asks for it, and custom JSON can remove it.
    val localProxy: LocalProxy? = null,
    // Tailcat profile id -> what the service must start for it. stdinConfig holds the address and key: memory only.
    val tailcatSidecars: Map<Long, TailcatSidecar> = emptyMap(),
    // Networks the VPN must route besides its usual ones (the IPv6 FakeIP range in IPv6-only mode).
    val vpnRoutes: List<String> = emptyList(),
    // Package -> the UID the Tailcat permits were built with, null for one not installed then; a change makes the
    // config stale (TailcatConfig.grantsStale).
    val tailcatUids: Map<String, Int?> = emptyMap(),
    // The WireGuard sessions of the config as it runs, which its core leases for its life.
    val wireGuardIdentities: WireGuardIdentities = WireGuardIdentities.NONE,
    // Profile id -> its path as built, for every profile the config runs on its own tag; none in a full custom config.
    val paths: Map<Long, PathSnapshot> = emptyMap(),
    val advancedSelection: Boolean = false,
    val engineSummaries: Map<Long, String> = emptyMap(),
) {
    data class IndexEntity(var chain: LinkedHashMap<Int, ProxyEntity>)

    // socket: the sidecar's listener, relative to noBackupFilesDir. identity: the lease name, null without a saved key.
    class TailcatSidecar(val tag: String, val socket: String, val stdinConfig: String, val identity: String?)

    data class TailscaleEndpoint(val tag: String, val waitForExitNode: Boolean)

    // ownerProfileId: the profile whose chain built this outbound.
    data class WireGuardInstance(val tag: String, val ownerProfileId: Long)

    /**
     * A profile's path as this config was built with it: [fingerprint], the digest of its hops in the order they are
     * dialed, each with its saved settings, a dot, and the digest of the path as it runs: every hop's outbound after
     * all custom JSON was merged in, with the DNS server that resolves its server's name, and the WireGuard sessions
     * of the outbounds; null when that cannot be told, also when the tag a test dials for the profile does not lead
     * to the path, or, in a test's config, when its default route or route rules were changed by custom JSON.
     * [tags]: the outbounds of the path, its entry hop first, a hop another path built first included. A full custom
     * config is one path through its [defaultRoute], fingerprinted as written, its outbounds unknown.
     */
    class PathSnapshot(val fingerprint: String?, val tags: List<String>, val defaultRoute: Boolean = false)

    /**
     * The WireGuard and AmneziaWG outbounds on the path of [profileId]; null when the config does not tell which ones
     * the path takes, as a full custom config does not, nor one whose path cannot be read for its fingerprint.
     */
    fun wireGuardPath(profileId: Long): List<WireGuardInstance>? = paths[profileId]?.takeUnless { it.defaultRoute || it.fingerprint == null }?.tags?.distinct()?.filter { it in wireGuardIdentities.byTag }?.map { WireGuardInstance(it, profileId) }
}

private val resolverFields = listOf("domain_resolver", "xray_download_resolver")

private fun String.isAscii() = all { it.code < 128 }

private fun sha256Hex(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

// What a path's fingerprint is made of before the config is finished.
private class PathParts(val entity: ProxyEntity, val hops: List<ProxyEntity>, val tags: List<String>) {
    // [byDefault]: the config is a test's, which takes the core's default route rather than the dialed tag.
    fun snapshot(identities: WireGuardIdentities, config: ConfigIndex, dialed: String?, plugins: Map<String, String?>, byDefault: Boolean): ConfigBuildResult.PathSnapshot {
        val effective = effectivePath(config, tags, plugins)
        val routed = !byDefault || (config.routeFinal == dialed && config.routeRulesAsBuilt)
        if (identities.unknown || effective == null || !dialsEntry(config, dialed) || !routed) return ConfigBuildResult.PathSnapshot(null, tags)
        // The saved settings, then the path as it runs: when only the path differs, a reconnect would not change it.
        val settings = MessageDigest.getInstance("SHA-256")
        val path = MessageDigest.getInstance("SHA-256")
        fun MessageDigest.add(text: String) = update((text + "\n").toByteArray())
        fun add(profile: ProxyEntity) {
            val bean = profile.requireBean()
            settings.add("${profile.id} ${bean.javaClass.name} ${Base64.getEncoder().encodeToString(bean.settings())}")
        }
        hops.forEach(::add)
        settings.add("root")
        add(entity)
        path.add(effective)
        tags.mapNotNull { identities.byTag[it] }.flatten().sorted().forEach { path.add(it) }
        fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }
        return ConfigBuildResult.PathSnapshot("${settings.hex()}.${path.hex()}", tags)
    }

    // Whether the tag a test dials for the profile is the path's entry hop, or a selector that can only pick it, as a
    // group's alias for a profile that shares its outbound is: custom JSON could point the alias anywhere else.
    private fun dialsEntry(config: ConfigIndex, dialed: String?): Boolean {
        val entry = tags.firstOrNull() ?: return false
        if (dialed == entry) return true
        // The core matches names regardless of case, so a name in other letters could stand in for one read here.
        val alias = config.outbounds[dialed]?.takeIf { it.keySet().all { name -> name == name.lowercase() && name.isAscii() } } ?: return false
        fun text(element: JsonElement?) = (element as? JsonPrimitive)?.takeIf { it.isString }?.asString
        val members = alias["outbounds"] as? JsonArray ?: return false
        val default = alias["default"]?.takeUnless { it.isJsonNull }
        return text(alias["type"]) == "selector" && members.size() == 1 && text(members[0]) == entry && (default == null || text(default) == entry)
    }
}

private fun objects(element: JsonElement?) = (element as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()

// A tag given twice, as custom JSON that adds an outbound may give it, leaves open which one the core takes.
private fun byTag(list: List<JsonObject>) = list.groupBy { (it["tag"] as? JsonPrimitive)?.asString }.mapValues { it.value.singleOrNull() }

/**
 * The entries of a finished config by tag, read once for all its paths, a tag given twice mapped to null, and those
 * of the config as the builder made it, [asBuilt] before custom JSON was merged in, but after each hop's own outbound
 * JSON, whose fields are [hopCustomFields] by tag.
 */
internal class ConfigIndex(config: JsonObject, asBuilt: JsonObject, private val hopCustomFields: Map<String, Set<String>> = emptyMap()) {
    private class Entries(config: JsonObject) {
        val outbounds = byTag(objects(config["outbounds"]) + objects(config["endpoints"]))
        val inbounds = byTag(objects(config["inbounds"]))
        val routeRules: JsonElement? = (config["route"] as? JsonObject)?.get("rules")
    }
    private val entries = Entries(config)
    private val builtEntries = Entries(asBuilt)
    val outbounds = entries.outbounds
    val dnsServers = byTag(objects((config["dns"] as? JsonObject)?.get("servers")))
    val inbounds = entries.inbounds
    val builtOutbounds = builtEntries.outbounds
    val builtInbounds = builtEntries.inbounds

    // Whether the hop with [tag] sets the field [name] itself, in its profile's outbound JSON, which is part of
    // [asBuilt]: its custom outbound or the JSON merged into its outbound. Names without regard to case, as the core.
    fun customized(tag: String, name: String) = hopCustomFields[tag]?.let { "" in it || name in it } == true

    // The outbound the core's default route takes, when the config names one.
    val routeFinal = ((config["route"] as? JsonObject)?.get("final") as? JsonPrimitive)?.takeIf { it.isString }?.asString?.takeIf { routeSpelledOnce(config) }

    // Whether custom JSON left the route rules as the builder made them; a plugin's way on to its server is one.
    val routeRulesAsBuilt = entries.routeRules == builtEntries.routeRules && routeSpelledOnce(config)

    // The core reads names without regard to case: another spelling of the route, its default or its rules could
    // stand in for the one read here. So could a name outside ASCII, which the core folds by Unicode's rules, under
    // which a long s is an s.
    private fun routeSpelledOnce(config: JsonObject): Boolean {
        fun JsonObject.literal(vararg names: String) = keySet().none { (it.lowercase() in names && it != it.lowercase()) || !it.isAscii() }
        return config.literal("route") && (config["route"] as? JsonObject)?.literal("final", "rules") != false
    }

    init {
        built.incrementAndGet()
    }

    companion object {
        // How many were read, for the test that a config is read once and not once per path.
        internal val built = AtomicInteger()
    }
}

/**
 * The outbounds of a path in a finished config, as the core runs them, the same for a test's config and the VPN's:
 * tags left out, a detour named by its hop on the path, and the DNS server that resolves a hop's server name in
 * place of its tag, with every DNS server that one resolves its own name through. The resolver the builder gave a
 * hop differs between the two only by the VPN's server address family and, on a hop dialed through the next one, by
 * whether there is one; such a resolver is the server alone on a hop dialed directly and left out on one dialed
 * through the next. A resolver custom JSON changed keeps all its options. A hop of [plugins] is a SOCKS server on the device at a port and with a login every build makes anew; with
 * those as built it stands for the plugin, named by its hop, and so does the inbound the plugin reaches its server
 * by. Null when the path cannot be read so: a hop missing or given twice, a detour that does not name the next hop, a
 * resolver missing, a plugin's port, login or inbound not as built, a hop's own JSON that sets them or its resolver,
 * or route rules custom JSON changed on a path with a plugin.
 */
internal fun effectivePath(config: ConfigIndex, tags: List<String>, plugins: Map<String, String?> = emptyMap()): String? {
    // A DNS server that resolves its own server's name through another, as one at a hostname does through dns-local,
    // stands with that one's definition in place of its tag, and so on down; null when one is missing, given twice,
    // or names one it was reached through.
    fun dnsServerDefinition(servers: Map<String?, JsonObject?>, tag: String, through: Set<String>): JsonObject? {
        if (tag in through) return null
        val definition = servers[tag]?.deepCopy() ?: return null
        definition.remove("tag")
        val resolver = definition["domain_resolver"] ?: return definition
        val options = resolver as? JsonObject ?: JsonObject().apply { add("server", resolver) }
        val next = (options["server"] as? JsonPrimitive)?.takeIf { it.isString }?.asString ?: return null
        definition.add("domain_resolver", options.deepCopy().apply { add("server", dnsServerDefinition(servers, next, through + tag) ?: return null) })
        return definition
    }
    if (tags.any { it in plugins } && !config.routeRulesAsBuilt) return null
    val outbounds = config.outbounds
    val dnsServers = config.dnsServers
    val path = JsonArray()
    if (tags.distinct().size != tags.size) return null
    for ((index, tag) in tags.withIndex()) {
        val hop = outbounds[tag]?.deepCopy() ?: return null
        hop.remove("tag")
        // Every hop is dialed through the next one, which it names; the last names none, nor does a plugin's, whose
        // plugin reaches its server by a route rule. A detour left out or pointed elsewhere skips a hop.
        val detour = hop.remove("detour")
        val next = tags.getOrNull(index + 1)?.takeUnless { tag in plugins }
        if ((detour as? JsonPrimitive)?.takeIf { it.isString }?.asString != next || (detour == null) != (next == null)) return null
        if (next != null) hop.addProperty("detour", "hop ${index + 1}")
        if (tag in plugins) {
            val built = config.builtOutbounds[tag] ?: return null
            // The plugin listens where the builder told it; a hop's own JSON that moves its server elsewhere is not read.
            for (name in listOf("server", "server_port", "username", "password")) if (config.customized(tag, name) || hop.remove(name) != built[name]) return null
            hop.addProperty("plugin", "hop $index")
            plugins[tag]?.let { mappingTag ->
                val mapping = config.inbounds[mappingTag]?.deepCopy() ?: return null
                for (name in listOf("tag", "listen", "listen_port")) if (mapping.remove(name) != config.builtInbounds[mappingTag]?.get(name)) return null
                hop.add("plugin_server", mapping)
            }
        }
        // A resolver of the hop's own JSON is on both sides and not told from the builder's: its effect is not read.
        for (field in resolverFields) {
            if (config.customized(tag, field)) return null
            val resolver = hop.remove(field) ?: continue
            val built = resolver == config.builtOutbounds[tag]?.get(field)
            if (built && detour != null) continue
            val options = resolver as? JsonObject ?: JsonObject().apply { add("server", resolver) }
            val server = (options["server"] as? JsonPrimitive)?.takeIf { it.isString } ?: return null
            val definition = dnsServerDefinition(dnsServers, server.asString, emptySet()) ?: return null
            hop.add(field, if (built) definition else options.deepCopy().apply { add("server", definition) })
        }
        path.add(hop)
    }
    return path.toString()
}

// Extracted from buildConfig as pure, capture-free helpers.
// Behavior-preserving moves: same inputs -> same outputs.

// buildChain walks hops exit-first: index 0 is the hop that reaches the destination.
private fun resolveChainInternal(entity: ProxyEntity): MutableList<ProxyEntity> = chainHops(entity).asReversed().toMutableList()

private class BuildLookupCache {
    private val groups = HashMap<Long, ProxyGroup?>()
    private val proxies = HashMap<Long, ProxyEntity?>()

    fun group(groupId: Long): ProxyGroup? {
        if (groups.containsKey(groupId)) return groups[groupId]
        return ProfileDatabase.groupDao.getById(groupId).also { groups[groupId] = it }
    }

    fun proxy(proxyId: Long): ProxyEntity? {
        val cached = if (proxies.containsKey(proxyId)) {
            proxies[proxyId]
        } else {
            ProfileDatabase.proxyDao.getById(proxyId).also { proxies[proxyId] = it }
        }
        return cached?.copy()?.putBean(cached.requireBean().clone())
    }
}

private fun resolveChain(entity: ProxyEntity, lookupCache: BuildLookupCache): MutableList<ProxyEntity> {
    val thisGroup = lookupCache.group(entity.groupId)
    fun requiredHop(id: Long?) = id?.takeIf { it > 0 }?.let {
        requireNotNull(lookupCache.proxy(it)) {
            NekoBox.application.getString(R.string.chain_missing_hop, entity.displayName())
        }
    }
    val list = resolveChainInternal(entity)
    requiredHop(thisGroup?.frontProxy)?.let { list.add(it) }
    requiredHop(thisGroup?.landingProxy)?.let { list.add(0, it) }
    // Exit-first, each hop is dialed through the one after it. A proxy from a list of proxies needs the list's first
    // hop right after it wherever it sits, as the profile, a chain's member, or a group's first hop or exit: a VPN's
    // SOCKS5 relay can answer only inside that VPN's WireGuard tunnel. A first hop the path has elsewhere is a circle,
    // which the check below refuses.
    var index = 0
    while (index < list.size) {
        val first = lookupCache.group(list[index].groupId)?.takeIf { it.type == GroupType.PROXIES }?.let { requiredHop(it.frontProxy) }
        if (first != null && list.getOrNull(index + 1)?.id != first.id) {
            val repeated = list.any { it.id == first.id }
            list.add(index + 1, first)
            if (repeated) break
        }
        index++
    }
    // A hop dialed twice would share one outbound tag and loop: the path is refused, naming the hop. A Tailscale
    // node twice gets the Tailscale message when the chain is built.
    val seen = HashSet<Long>()
    val twice = list.firstOrNull { !seen.add(it.id) }?.takeIf { it.requireBean() !is TailscaleBean }
    require(twice == null) { NekoBox.application.getString(R.string.chain_repeated_hop, entity.displayName(), twice?.displayName()) }
    return list
}

private fun genDomainStrategy(noAsIs: Boolean, ipv6Mode: Int): String = when {
    !noAsIs -> ""
    ipv6Mode == IPv6Mode.DISABLE -> "ipv4_only"
    ipv6Mode == IPv6Mode.PREFER -> "prefer_ipv6"
    ipv6Mode == IPv6Mode.ONLY -> "ipv6_only"
    else -> "prefer_ipv4"
}

private fun autoDnsDomainStrategy(s: String, ipv6Mode: Int): String? {
    if (s.isNotEmpty()) {
        return s
    }
    return when (ipv6Mode) {
        IPv6Mode.DISABLE -> "ipv4_only"
        IPv6Mode.ENABLE -> "prefer_ipv4"
        IPv6Mode.PREFER -> "prefer_ipv6"
        IPv6Mode.ONLY -> "ipv6_only"
        else -> null
    }
}

fun buildConfig(
    proxy: ProxyEntity,
    forTest: Boolean = false,
    forExport: Boolean = false,
    reportHosts: List<String> = Telemetry.reportHosts(),
    ipv6Mode: Int = if (forTest) IPv6Mode.ENABLE else DataStore.ipv6Mode,
    bypassLan: Boolean = DataStore.bypassLan,
    engine: String = DataStore.proxyEngine,
): ConfigBuildResult {
    require(proxy.canBuild()) {
        NekoBox.application.getString(if (proxy.isHysteria1()) R.string.hysteria1_retired else R.string.profile_unsupported)
    }
    // Every way of selecting a profile ends here; a test of the profile alone still builds it.
    require(forTest || proxy.isSelectable()) { NekoBox.application.getString(R.string.tailcat_not_selectable) }
    val lookupCache = BuildLookupCache()
    val group = lookupCache.group(proxy.groupId)
    val buildSelector = !forTest && group?.isSelector == true && !forExport
    val policy = if (buildSelector) SelectionPolicy.load(group) else null
    if (proxy.type == TYPE_CONFIG) {
        val bean = proxy.requireBean() as ConfigBean
        if (bean.type == 0) {
            require(policy?.filtered != true) { NekoBox.application.getString(R.string.selection_custom_config) }
            // What the app cannot read it refuses rather than forward unchecked; the core would refuse it too.
            val tree = requireNotNull(runCatching { JsonParser.parseString(bean.config) }.getOrNull()) { "Custom configuration is not valid JSON" }
            requireNoTailcatOutside(BuildConfig.DEBUG, tree)
            // A full config runs as written: nothing could keep Tailcat's boundary in it.
            if (!forTest && storedTailcatProfiles().any { !(it.requireBean() as TailcatBean).apps.isNullOrEmpty() }) {
                buildNotice(NekoBox.application.getString(R.string.tailcat_full_config))
            }
            val tagProxy = proxy.displayName()
            val identities = wireGuardIdentities(bean.config!!)
            return ConfigBuildResult(
                bean.config!!,
                listOf(),
                proxy.id, //
                mapOf(tagProxy to listOf(proxy)), //
                mapOf(proxy.id to tagProxy), //
                -1L,
                // A full config runs as written. One that kept the inbound's tag and asks for no login, as an
                // exported config has it, still takes the app's own requests.
                localProxy = try {
                    localProxyOf(tree.asJsonObject, null)
                } catch (_: RuntimeException) {
                    null
                },
                wireGuardIdentities = identities,
                paths = mapOf(proxy.id to ConfigBuildResult.PathSnapshot(if (identities.unknown) null else "config " + sha256Hex(bean.config!!), emptyList(), defaultRoute = true)),
            )
        }
    }

    // Probes skip the global merge but must choose the same engine as the service.
    val globalCustomConfig = DataStore.globalCustomConfig
    val profileCustomConfig = proxy.requireBean().customConfigJson!!
    val customRoot = globalCustomConfig.isNotBlank() || profileCustomConfig.isNotBlank()
    val fallbackReasons = hashMapOf<String, Int>()
    val trafficMap = HashMap<String, List<ProxyEntity>>()
    val tagMap = HashMap<Long, String>()
    val globalOutbounds = HashMap<Long, String>()
    // Per-port credentials for authenticated external-plugin SOCKS loopbacks (#1166).
    val localProxyCredentials = HashMap<Int, Pair<String, String>>()
    // The Nebula network runs beside whatever profile is selected. Exports leave it out: its config
    // holds this device's key.
    val joinNebula = !forTest && !forExport && DataStore.nebulaEnabled && DataStore.nebulaConfig.isNotBlank()
    val readableNames = mutableSetOf(TAG_DIRECT, TAG_BYPASS, TAG_BLOCK, TAG_MIXED, TAG_PROXY)
    if (joinNebula) readableNames += TAG_NEBULA

    fun readableTag(name_: String, changes: ChainBuildChanges): String {
        var name = name_
        var count = 0
        while (!changes.add(readableNames, name)) {
            count++
            name = "$name_-$count"
        }
        return name
    }

    fun ProxyEntity.resolveChain(): MutableList<ProxyEntity> = resolveChain(this, lookupCache)

    // Global mode ignores the routing rules, so their target profiles are not built either.
    // Read once: a switch made while this config builds must not leave rules without the targets they name.
    val globalMode = !forTest && DataStore.globalMode
    val extraRules = if (forTest || globalMode) listOf() else ProfileDatabase.rulesDao.enabledRules()
    // Every Tailcat profile reserves its names; those whose apps are installed run beside the selected profile, and
    // rules that name one are rewritten rather than built as a chain. A test builds only the profile it tests.
    val tailcatProfiles = if (forTest) emptyList() else storedTailcatProfiles()
    val tailcatById = tailcatProfiles.associateBy { it.id }
    if (forExport) {
        extraRules.firstOrNull { it.outbound in tailcatById }?.let { rule ->
            throw IllegalArgumentException(NekoBox.application.getString(R.string.tailcat_export_dependent, rule.displayName(), tailcatById.getValue(rule.outbound).displayName()))
        }
    }
    val extraProxies =
        if (forTest) {
            mapOf()
        } else {
            ProfileDatabase.proxyDao.getEntities(
                extraRules.mapNotNull { rule ->
                    // An explicit rule can target a profile excluded from an automatic pool, including the starting one.
                    rule.outbound.takeIf { it > 0 && (it != proxy.id || policy != null) && it !in tailcatById }
                }.toHashSet().toList(),
            ).associateBy { it.id }
        }
    require(policy?.filtered != true || !customRoot) { NekoBox.application.getString(R.string.selection_custom_config) }
    // A Tailscale node has one saved identity, so one config can run one instance of a profile.
    // Every selector member would get its own copy of a Tailscale landing proxy (each with a
    // different detour).
    val tailscaleProfiles = hashSetOf<Long>()
    val tailscaleEndpoints = HashMap<Long, ConfigBuildResult.TailscaleEndpoint>()
    val profileTailscaleNodes = HashMap<Long, Set<Long>>()
    val wireguardInstances = LinkedHashMap<Long, MutableList<ConfigBuildResult.WireGuardInstance>>()
    val pathParts = HashMap<Long, PathParts>()
    // Profile DNS of each WireGuard/AmneziaWG outbound, and whether a selected chain built it.
    val profileDnsList = mutableListOf<Pair<Boolean, WireGuardProfileDns>>()
    if (buildSelector) {
        require(group.landingProxy?.let(lookupCache::proxy)?.requireBean() !is TailscaleBean) {
            NekoBox.application.getString(R.string.tailscale_selector_landing)
        }
    }
    val userDNSRuleList = mutableListOf<DNSRule_DefaultOptions>()
    val domainListDNSDirectForce = mutableListOf<String>()
    // Server hosts of the first hops, looked up directly. Hosts, not beans: a bean's hash serializes it.
    val bypassDNSHosts = linkedSetOf<String>()
    // Per-subscription custom resolver (#71). Maps a subscription group's resolver to the
    // exact server hostnames imported from that subscription, so the resolver is used ONLY
    // for those domains.
    val perGroupResolver = HashMap<Long, String>() // groupId -> resolver address
    val perGroupServerHosts = HashMap<Long, MutableSet<String>>() // groupId -> server hosts
    // host -> set of resolver addresses requested for it (across all custom-resolver groups).
    // A host is only routed to a custom resolver when it maps to exactly one resolver; hosts
    // claimed by multiple subscriptions with different resolvers are ambiguous and fall back
    // to the global DNS.
    val hostResolvers = HashMap<String, MutableSet<String>>()
    // Every final-hop server host that does NOT belong to a custom-resolver subscription.
    // If a host appears here too, it is shared with a normal profile, so we must NOT hijack
    // it onto a per-subscription resolver (keep it on the global direct path).
    val nonCustomFinalHosts = hashSetOf<String>()
    val isVPN = DataStore.serviceMode == Key.MODE_VPN
    // The secret of the local port's own user, of this config alone. The service tells the app's own requests the
    // one it runs with; one of them that comes after a stop can reach whatever took the port, and what it gives away
    // then opens nothing any more.
    val ownSecret = DataStore.newSecret()
    // Exported configs run elsewhere: keep their listener on loopback and leave this device's
    // inbound credentials out of them.
    val bind = if (!forTest && !forExport && DataStore.allowAccess) "0.0.0.0" else LOCALHOST
    // Whether the local mixed (SOCKS/HTTP) inbound is present in the final config.
    // In VPN/TUN mode it is omitted unless the user opts in (requireProxyInVPN), shares the
    // connection with other devices (allowAccess) or the system HTTP proxy needs it
    // (appendHttpProxy). See issue #1197 / PR #1154.
    val keepMixedInbound = !forTest && (
        !isVPN ||
            DataStore.requireProxyInVPN ||
            DataStore.allowAccess ||
            (DataStore.appendHttpProxy && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        )
    val remoteDns = remoteDnsServers()
    val directDNS = DataStore.directDns.split("\n")
        .mapNotNull { dns -> sanitizeDnsEntry(dns).takeIf { it.isNotBlank() && !it.startsWith("#") } }
    val dnsHosts = if (forTest) emptyMap() else parseDnsHosts(DataStore.dnsHosts)
    val enableDnsRouting = DataStore.enableDnsRouting
    val useFakeDns = DataStore.enableFakeDns && !forTest
    val sniffing = DataStore.trafficSniffing
    val needSniff = sniffing != TrafficSniffing.OFF
    // The inbounds apps reach. Plugin mapping inbounds are not among them: they forward a plugin's
    // own connection to the user's server, which must not be sniffed and sent somewhere else.
    val appInbounds = listOfNotNull("tun-in".takeIf { isVPN && !forTest }, TAG_MIXED.takeIf { keepMixedInbound })
    val externalIndexMap = ArrayList<IndexEntity>()

    // The fields each hop's own outbound JSON sets, a custom outbound's included, by tag in lower case; "" when that
    // JSON cannot be read.
    val hopCustomFields = HashMap<String, Set<String>>()

    // The outbounds of plugins, by tag, with the inbound a plugin reaches its server by, if it has one.
    val pluginHops = HashMap<String, String?>()

    // Tailcat grants: the UIDs of each profile's apps (TailcatConfig.grants). Only the VPN tells apps apart, and an
    // exported config runs elsewhere: neither runs a Tailcat profile.
    // One reading of the installed packages for the whole build: a reinstall while it runs must not leave the grants,
    // the rules' apps and tailcatUids on different UIDs.
    val packageUids by lazy {
        PackageCache.awaitLoadSync()
        PackageCache.packageMap
    }
    val tailcatUids = LinkedHashMap<String, Int?>()
    val tailcatGrants = LinkedHashMap<Long, List<Int>>()
    val tailcatWithApps = tailcatProfiles.filter { !(it.requireBean() as TailcatBean).apps.isNullOrEmpty() }
    if (tailcatWithApps.isNotEmpty() && !forExport) {
        val unserved = TailcatConfig.unservedReason(isVPN)
        if (unserved != null) {
            buildNotice(NekoBox.application.getString(unserved))
        } else {
            val grants = TailcatConfig.grants(tailcatWithApps.map { it.id to it.requireBean() as TailcatBean }, packageUids)
            tailcatUids.putAll(grants.uids)
            for ((app, first) in grants.conflicts) {
                buildNotice(NekoBox.application.getString(R.string.tailcat_app_conflict, app, tailcatById.getValue(first).displayName()))
            }
            repeat(grants.keyUnusable.size) { buildNotice(NekoBox.application.getString(R.string.tailcat_key_invalid)) }
            tailcatGrants.putAll(grants.byProfile)
        }
    }

    fun genDomainStrategy(noAsIs: Boolean): String = genDomainStrategy(noAsIs, ipv6Mode)

    val routeRules = mutableListOf<Rule>()
    val routeRuleSets = mutableListOf<RuleSet>()
    val dnsServers = mutableListOf<DNSServerOptions>()
    val dnsRules = mutableListOf<DNSRule_DefaultOptions>()
    val outboundHosts = linkedMapOf<String, HopServers>()
    val mappingResolvers = linkedMapOf<Rule_DefaultOptions, String?>()
    val directStrategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy("dns-direct"), ipv6Mode)
    val tailcatSidecars = LinkedHashMap<Long, ConfigBuildResult.TailcatSidecar>()
    // The tags of the Tailcat profiles this config runs, by profile id.
    val tailcatTags = LinkedHashMap<Long, String>()
    // DNS servers of rules to a Tailcat profile -> its tag.
    val tailcatDnsPermits = HashMap<String, String>()
    // How many route and DNS rules lead the config as the boundary needs them.
    var tailcatRouteHead = 0
    // The route rules made of user rules that name a Tailcat profile: the permit and the refusal after it.
    val tailcatExitRules = mutableListOf<Rule>()
    var tailcatDnsHead = 0
    val remoteStrategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy("dns-remote"), ipv6Mode)

    return MyOptions().apply {
        if (!forTest) {
            experimental = ExperimentalOptions().apply {
                cache_file = CacheFile().apply {
                    enabled = true
                    path = CORE_CACHE_FILE
                    store_fakeip = true
                }
            }
        }

        log = LogOptions().apply {
            level = when (DataStore.logLevel) {
                0 -> "panic"
                1 -> "warn"
                2 -> "info"
                3 -> "debug"
                4 -> "trace"
                else -> "info"
            }
        }

        // Android before 9 lacks roots that current servers chain to, the default direct DNS
        // server's among them, so the core uses its own copy of Mozilla's list there. Exported
        // configs run on other devices.
        if (!forExport && Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            _hack_config_map["certificate"] = mapOf("store" to "mozilla")
        }

        val dns = DNSOptions().apply {
            servers = dnsServers
            rules = dnsRules
            strategy = when (val selected = if (forTest) directStrategy else remoteStrategy) {
                "ipv4_only" -> "prefer_ipv4"
                "ipv6_only" -> "prefer_ipv6"
                else -> selected
            }
        }.also { dns = it }

        val inbounds = mutableListOf<Inbound>().also { inbounds = it }

        if (!forTest) {
            if (isVPN) {
                inbounds.add(
                    Inbound_TunOptions().apply {
                        type = "tun"
                        tag = "tun-in"
                        interface_name = "tun0"
                        stack = when (DataStore.tunImplementation) {
                            TunImplementation.GVISOR -> "gvisor"
                            TunImplementation.SYSTEM -> "system"
                            else -> "mixed"
                        }
                        endpoint_independent_nat = true
                        mtu = DataStore.mtu
                        auto_route = true
                        // For exported configs: the core reads it only when it sets the routes up, never with the VPN service's descriptor.
                        strict_route = true
                        when (ipv6Mode) {
                            IPv6Mode.DISABLE -> {
                                address = listOf(VpnService.PRIVATE_VLAN4_CLIENT + "/28")
                            }

                            IPv6Mode.ONLY -> {
                                address = listOf(VpnService.PRIVATE_VLAN6_CLIENT + "/126")
                            }

                            else -> {
                                address = listOf(
                                    VpnService.PRIVATE_VLAN4_CLIENT + "/28",
                                    VpnService.PRIVATE_VLAN6_CLIENT + "/126",
                                )
                            }
                        }
                    },
                )
            }
            // Local mixed (SOCKS/HTTP) inbound. In VPN/TUN mode this port is usually
            // unnecessary and only widens the local attack surface (issue #1197), so it
            // is omitted unless the user opts in (requireProxyInVPN) or the system HTTP
            // proxy needs it (appendHttpProxy routes the device proxy through this port).
            if (keepMixedInbound) {
                inbounds.add(
                    Inbound_MixedOptions().apply {
                        type = "mixed"
                        tag = TAG_MIXED
                        listen = bind
                        listen_port = DataStore.mixedPort
                        if (DataStore.mixedInboundNeedsAuth && !forExport) {
                            users = buildList {
                                add(
                                    User().also { u ->
                                        u.username = Key.MIXED_USERNAME
                                        u.password = ownSecret
                                    },
                                )
                                // Other devices get their own credential, so regenerating it
                                // revokes their access without touching the app's own loopback user.
                                if (DataStore.allowAccess) {
                                    add(
                                        User().also { u ->
                                            u.username = Key.SHARE_USERNAME
                                            u.password = DataStore.shareSecret
                                        },
                                    )
                                }
                            }
                        }
                    },
                )
            }
        }

        val outbounds = mutableListOf<SingBoxOption>().also { outbounds = it }
        // sing-box endpoints (Tailscale) are outbounds with their own top-level array; they
        // keep the chain tag/detour wiring and are referenced by tag like any outbound.
        val endpointList = mutableListOf<SingBoxOption>()

        // init routing object
        val route = RouteOptions().apply {
            auto_detect_interface = true
            override_android_vpn = true
            // Connection diagnostics shows the app behind each connection; the owner lookup is a
            // system call per connection, so it is only paid when the user opted in.
            if (!forTest && DataStore.connectionDiagnostics) find_process = true
            rules = routeRules
            rule_set = routeRuleSets
            default_domain_resolver = dnsResolver("dns-direct", directStrategy)

            // Sniffing and destination resolution are rule actions, first so that every rule after
            // them sees their result. Sniffing reads the site name from a connection's first bytes,
            // so domain rules match connections an app opened by address. Connecting by name also
            // hands that name to the outbound, which dials it, so a proxy server resolves it itself.
            if (needSniff && appInbounds.isNotEmpty()) {
                routeRules.add(
                    Rule_DefaultOptions().apply {
                        inbound = appInbounds
                        action = "sniff"
                        if (sniffing == TrafficSniffing.CONNECT_BY_NAME) override_destination = true
                    },
                )
            }
            // WebRTC leak protection: reject STUN, which ICE uses to discover server-reflexive
            // and relay candidates, so no address is learned through WebRTC. The sniffer catches
            // STUN on any UDP port; the port rule covers TURN over TCP/TLS. Only meaningful in
            // VPN mode, where every UDP packet of a tunneled app passes through here. A stun-only
            // sniff is added when general sniffing is off; sing-box skips TCP streams for it.
            // Scoped to the app-facing inbounds: the plugin mapping inbounds forward to the
            // user's own server, which may itself listen on one of these ports.
            if (!forTest && isVPN && DataStore.webrtcLeakProtection) {
                if (!needSniff) {
                    routeRules.add(
                        Rule_DefaultOptions().apply {
                            inbound = appInbounds
                            action = "sniff"
                            sniffer = listOf("stun")
                        },
                    )
                }
                routeRules.add(
                    Rule_DefaultOptions().apply {
                        inbound = appInbounds
                        protocol = listOf("stun")
                        action = "reject"
                    },
                )
                routeRules.add(
                    Rule_DefaultOptions().apply {
                        inbound = appInbounds
                        port = WEBRTC_STUN_PORTS
                        port_range = listOf(WEBRTC_STUN_PORT_RANGE)
                        action = "reject"
                    },
                )
            }
            // After sniffing, so a name sniffing connects by is resolved on the device too, and IP rules
            // match it: resolve destination means names resolve here, not at the exit server.
            val resolveStrategy = genDomainStrategy(DataStore.resolveDestination)
            if (resolveStrategy.isNotEmpty()) {
                routeRules.add(
                    Rule_DefaultOptions().apply {
                        action = "resolve"
                        strategy = resolveStrategy
                    },
                )
            }
        }.also { route = it }
        // B3: a reserved name only sniffing found, on whatever address, never reaches a user rule.
        val tailcatAfterSniffing = TailcatConfig.reservedRouteRule().takeIf { tailcatProfiles.isNotEmpty() }?.also { routeRules.add(it) }

        // returns outbound tag; selected: the main profile or a selector member, not a rule outbound
        @Suppress("UNCHECKED_CAST")
        fun buildChain(chainId: Long, entity: ProxyEntity, selected: Boolean, changes: ChainBuildChanges): String {
            val profileList = entity.resolveChain()
            // A Tailcat profile is built on its own, only for its apps; nothing may dial through it or reach it by a hop.
            profileList.firstOrNull { it.requireBean() is TailcatBean }?.let {
                throw IllegalArgumentException(NekoBox.application.getString(R.string.tailcat_chain_hop, it.displayName()))
            }
            // Validate before touching the shared lists: a chain skipped halfway would leave
            // outbounds with a detour to a tag that is never created. The first dialed hop is
            // shared through globalOutbounds, so a Tailscale profile already built there is reused.
            val chainTailscaleProfiles = mutableListOf<Long>()
            val chainTailscaleEndpoints = HashMap<Long, ConfigBuildResult.TailscaleEndpoint>()
            profileList.forEachIndexed { index, hop ->
                if (hop.requireBean() !is TailscaleBean) return@forEachIndexed
                if (index == profileList.lastIndex && globalOutbounds.containsKey(hop.id)) return@forEachIndexed
                require(hop.id !in tailscaleProfiles && hop.id !in chainTailscaleProfiles) {
                    NekoBox.application.getString(R.string.tailscale_single_use, hop.displayName())
                }
                chainTailscaleProfiles += hop.id
            }
            // The chain's hops, each once and in the chain's order, and then the profile itself: the service reads a
            // tag's speed from the last profile listed for it, and in a group that picks its server while it runs
            // only the picked profile counts. Told apart by id: hashing a whole profile serializes its settings.
            val chainTraffic = (profileList.filter { it.id != entity.id } + entity).distinctBy { it.id }
            val chainTags = mutableListOf<String>()

            var currentOutbound: SingBoxOption
            lateinit var pastOutbound: SingBoxOption
            lateinit var pastInboundTag: String
            var pastEntity: ProxyEntity? = null
            val externalChainMap = LinkedHashMap<Int, ProxyEntity>()
            externalIndexMap.add(IndexEntity(externalChainMap))
            val chainOutbounds = ArrayList<SingBoxOption>()
            val chainWireGuard = mutableListOf<Pair<Long, ConfigBuildResult.WireGuardInstance>>()
            val chainProfileDns = mutableListOf<WireGuardProfileDns>()

            // chainTagOut: v2ray outbound tag for this chain
            var chainTagOut = ""
            val chainTag = "c-$chainId"
            var muxApplied = false

            val defaultServerDomainStrategy = SingBoxOptionsUtil.domainStrategy("server")

            profileList.forEachIndexed { index, proxyEntity ->
                val bean = proxyEntity.requireBean()
                require(proxyEntity.canBuild()) { NekoBox.application.getString(R.string.profile_unsupported) }

                // tagOut: v2ray outbound tag for a profile
                // profile2 (in) (global)   tag g-(id)
                // profile1                 tag (chainTag)-(id)
                // profile0 (out)           tag (chainTag)-(id) / single: "proxy"
                var tagOut = "$chainTag-${proxyEntity.id}"

                // needGlobal: can only contain one?
                var needGlobal = false

                // first profile set as global
                if (index == profileList.lastIndex) {
                    needGlobal = true
                    tagOut = "g-" + proxyEntity.id
                }

                if (index == 0) {
                    tagOut = readableTag(bean.displayName(), changes)
                }

                // Resolve reuse before linking the previous hop: a standalone profile may
                // already own a readable tag rather than the provisional global tag.
                val reusedGlobalTag = if (needGlobal) globalOutbounds[proxyEntity.id] else null
                if (reusedGlobalTag != null) tagOut = reusedGlobalTag
                chainTags += tagOut

                // chain rules
                if (index > 0) {
                    // chain route/proxy rules
                    if (pastEntity!!.needExternal()) {
                        routeRules.add(
                            Rule_DefaultOptions().apply {
                                inbound = listOf(pastInboundTag)
                                outbound = tagOut
                            },
                        )
                    } else {
                        pastOutbound._hack_config_map["detour"] = tagOut
                    }
                } else {
                    // index == 0 means last profile in chain / not chain
                    chainTagOut = tagOut
                }

                // now tagOut is determined
                if (needGlobal) {
                    if (reusedGlobalTag != null) return@forEachIndexed
                    changes.put(globalOutbounds, proxyEntity.id, tagOut)
                }

                if (proxyEntity.needExternal()) { // externel outbound
                    changes.put(pluginHops, tagOut, null)
                    val localPort = mkPort()
                    externalChainMap[localPort] = proxyEntity
                    currentOutbound = Outbound_SocksOptions().apply {
                        type = "socks"
                        server = LOCALHOST
                        server_port = localPort
                        // Authenticate the local SOCKS loopback for plugins that support
                        // it (naive), so other apps on the device can't use this open
                        // 127.0.0.1 port to leak the egress IP (#1166). The plugin is
                        // configured to listen with the same generated credentials.
                        // Skip for export: the exported naive config (ProxyEntity.
                        // buildNaiveConfig without creds) would otherwise mismatch and
                        // produce a broken standalone config.
                        if ((bean is NaiveBean || bean is MieruBean) && !forExport) {
                            val user = "neko"
                            val pass = UUID.randomUUID().toString().replace("-", "")
                            changes.put(localProxyCredentials, localPort, user to pass)
                            username = user
                            password = pass
                        }
                    }
                } else {
                    // internal outbound

                    currentOutbound = when (bean) {
                        is ConfigBean -> bean.configuredHop(needGlobal, customRoot)

                        is ShadowTLSBean -> // before StandardV2RayBean
                            buildSingBoxOutboundShadowTLSBean(bean)

                        is StandardV2RayBean -> // http/trojan/vmess/vless
                            bean.buildProxyOutbound(engine, customRoot, needGlobal && DataStore.enableTLSFragment, forExport) { reason ->
                                changes.put(fallbackReasons, tagOut, reason)
                            }

                        is HysteriaBean ->
                            buildSingBoxOutboundHysteriaBean(bean)

                        is TuicBean ->
                            buildSingBoxOutboundTuicBean(bean)

                        is JuicityBean ->
                            buildSingBoxOutboundJuicityBean(bean)

                        is SOCKSBean ->
                            buildSingBoxOutboundSocksBean(bean)

                        is ShadowsocksBean ->
                            buildSingBoxOutboundShadowsocksBean(bean)

                        is ShadowsocksRBean ->
                            buildSingBoxOutboundShadowsocksRBean(bean)

                        is WireGuardBean ->
                            buildSingBoxOutboundWireguardBean(bean)

                        is AmneziaWGBean ->
                            buildSingBoxOutboundAmneziaWGBean(bean)

                        is SSHBean ->
                            buildSingBoxOutboundSSHBean(bean)

                        is AnyTLSBean ->
                            buildSingBoxOutboundAnyTLSBean(bean)

                        is SnellBean ->
                            buildSingBoxOutboundSnellBean(bean)

                        is TailscaleBean -> {
                            chainTailscaleEndpoints[proxyEntity.id] =
                                ConfigBuildResult.TailscaleEndpoint(tagOut, bean.exitNode!!.isNotBlank())
                            buildSingBoxEndpointTailscaleBean(bean, proxyEntity.id, proxyEntity.uuid)
                        }

                        else -> throw IllegalStateException("can't reach")
                    }

                    // internal mux
                    if (!muxApplied) {
                        val muxObj = proxyEntity.singMux()
                        if (muxObj?.enabled == true) {
                            muxApplied = true
                            currentOutbound._hack_config_map["multiplex"] = muxObj.asMap()
                        }
                    }

                    // The first hop's TLS handshake is the one a firewall sees. The core splits it into TCP
                    // segments, REALITY's too.
                    if (needGlobal && DataStore.enableTLSFragment) {
                        val tree = SingBoxOptions.toJsonTree(currentOutbound).asJsonObject
                        val stream = tree["xray_stream"] as? JsonObject
                        if (stream != null) {
                            stream.addTlsFragment()
                            stream.xhttpDownload()?.addTlsFragment()
                            currentOutbound._hack_config_map["xray_stream"] = stream
                        }
                        val enabled = tree.get("tls")?.takeIf { it.isJsonObject }?.asJsonObject?.get("enabled")
                        val tlsEnabled = enabled?.isJsonPrimitive == true &&
                            enabled.asJsonPrimitive.isBoolean &&
                            enabled.asBoolean
                        if (tlsEnabled && tree.get("type")?.asString !in UNFRAGMENTED_TLS_TYPES) {
                            currentOutbound._hack_config_map["tls"] = mapOf("fragment" to true)
                        }
                    }
                }

                // internal & external
                currentOutbound.apply {
                    // udp over tcp
                    try {
                        val sUoT = bean.javaClass.getField("sUoT").get(bean)
                        if (sUoT is Boolean && sUoT) {
                            _hack_config_map["udp_over_tcp"] = true
                        }
                    } catch (_: Exception) {
                    }

                    _hack_config_map["tag"] = tagOut

                    if (_hack_custom_config == null) _hack_custom_config = bean.customOutboundJson
                    val ownJson = listOfNotNull((bean as? ConfigBean)?.config, bean.customOutboundJson).filter { it.isNotBlank() }
                    if (ownJson.isNotEmpty()) {
                        // A name outside ASCII may fold to any field: it counts as one that cannot be read.
                        val fields = ownJson.flatMap { json -> runCatching { JsonParser.parseString(json).asJsonObject.keySet().map { it.trim('+').lowercase().takeIf(String::isAscii).orEmpty() } }.getOrDefault(listOf("")) }
                        changes.put(hopCustomFields, tagOut, fields.toSet())
                    }
                }
                if (bean is BaseWireGuardBean) {
                    chainWireGuard += proxyEntity.id to ConfigBuildResult.WireGuardInstance(tagOut, entity.id)
                    if (!forTest) bean.wireGuardProfileDns(proxyEntity.id, tagOut)?.let { chainProfileDns += it }
                }

                // External proxy need a dokodemo-door inbound to forward the traffic
                // For external proxy software, their traffic must goes to v2ray-core to use protected fd.
                bean.finalAddress = bean.serverAddress
                bean.finalPort = bean.serverPort!!
                if (bean.canMapping() && proxyEntity.needExternal()) {
                    val mappingPort = mkPort()
                    bean.finalAddress = LOCALHOST
                    bean.finalPort = mappingPort

                    inbounds.add(
                        Inbound_DirectOptions().apply {
                            type = "direct"
                            listen = LOCALHOST
                            listen_port = mappingPort
                            tag = "$chainTag-mapping-${proxyEntity.id}"
                            changes.put(pluginHops, tagOut, tag)

                            override_address = bean.serverAddress
                            override_port = bean.serverPort

                            pastInboundTag = checkNotNull(tag)

                            // no chain rule and not outbound, so need to set to direct
                            if (index == profileList.lastIndex) {
                                routeRules.add(
                                    Rule_DefaultOptions().apply {
                                        inbound = listOf(pastInboundTag)
                                        action = "resolve"
                                        strategy = if (forTest) null else defaultServerDomainStrategy
                                        changes.put(mappingResolvers, this, bean.serverAddress)
                                    },
                                )
                                routeRules.add(
                                    Rule_DefaultOptions().apply {
                                        inbound = listOf(pastInboundTag)
                                        outbound = TAG_DIRECT
                                    },
                                )
                            }
                        },
                    )
                }

                if (currentOutbound is Endpoint) endpointList.add(currentOutbound) else outbounds.add(currentOutbound)
                chainOutbounds.add(currentOutbound)
                pastOutbound = currentOutbound
                pastEntity = proxyEntity
            }

            // Parse custom JSON before committing the chain, so malformed rule targets can be blocked.
            chainOutbounds.forEachIndexed { index, outbound ->
                val json = SingBoxOptions.toJsonTree(outbound)
                fun stringField(key: String) = json[key]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val port = json["server_port"]
                val type = stringField("type")
                val hop = profileList[index].requireBean()
                val types = when {
                    hop is ConfigBean && hop.type == 2 -> nativeXrayTypes
                    outbound is Outbound && outbound.type in nativeXrayTypes -> setOf(outbound.type)
                    outbound is Endpoint -> tunnelEndpointTypes + setOf("wireguard", "tailscale")
                    else -> coreOutboundTypes
                }
                require(
                    type in types &&
                        (type != "trusttunnel" || (outbound is CustomSingBoxOption && outbound.getBasicMap()["type"] == type)) &&
                        stringField("tag") == outbound._hack_config_map["tag"] &&
                        (!json.has("server") || !stringField("server").isNullOrBlank()) &&
                        (
                            port == null || (
                                port.isJsonPrimitive && port.asJsonPrimitive.isNumber &&
                                    port.asString.toIntOrNull()?.let { it in 1..65535 } == true
                                )
                            ),
                ) { NekoBox.application.getString(R.string.route_proxy_invalid, entity.displayName()) }
                val server = if (hop is ConfigBean) stringField("server") ?: hop.serverAddress else hop.serverAddress
                val host = if (type == "openconnect" && server != null) openConnectHost(server) else server
                val nativeDownload = if (type in nativeXrayTypes) (json["xray_stream"] as? JsonObject)?.xhttpDownload() else null
                val transport = json["transport"] as? JsonObject
                val download = nativeDownload?.get("address") ?: (transport?.get("download") as? JsonObject)?.get("server")
                val downloadHost = (download as? JsonPrimitive)?.takeIf { it.isString }?.asString
                changes.put(outboundHosts, chainTags[index], HopServers(outbound, host, downloadHost, nativeDownload != null))
            }

            // Reused first hops still participate in resolver conflicts. Collect both legs before choosing
            // any resolver so a shared hostname never inherits a different subscription's DNS server.
            val owner = lookupCache.group(entity.groupId)
            val resolver = owner?.takeIf { it.type == GroupType.SUBSCRIPTION }
                ?.subscription?.customDnsResolver?.let(::sanitizeDnsEntry)?.takeIf { it.isNotBlank() }
            fun recordHost(index: Int, host: String?) {
                if (host.isNullOrBlank() || host.isIpAddress()) return
                if (index == profileList.lastIndex) {
                    changes.add(bypassDNSHosts, host)
                } else if (defaultServerDomainStrategy != "") {
                    domainListDNSDirectForce.add("full:$host")
                }
                if (resolver != null && profileList[index].groupId == entity.groupId) {
                    changes.put(perGroupResolver, entity.groupId, resolver)
                    changes.add(perGroupServerHosts, entity.groupId, host)
                    changes.add(hostResolvers, host, resolver)
                } else {
                    changes.add(nonCustomFinalHosts, host)
                }
            }
            chainTags.forEachIndexed { index, tag ->
                val servers = outboundHosts.getValue(tag)
                recordHost(index, servers.server)
                recordHost(index, servers.download)
            }
            trafficMap[chainTagOut] = chainTraffic
            pathParts[entity.id] = PathParts(entity, profileList, chainTags)
            // Reserve only for a chain that built completely; a hop that fails later releases them.
            tailscaleProfiles += chainTailscaleProfiles
            tailscaleEndpoints += chainTailscaleEndpoints
            chainWireGuard.forEach { (profileId, instance) -> wireguardInstances.getOrPut(profileId) { mutableListOf() } += instance }
            chainProfileDns.forEach { profileDnsList += selected to it }
            profileList.filter { it.requireBean() is TailscaleBean }.map { it.id }.toSet()
                .takeIf { it.isNotEmpty() }?.let { profileTailscaleNodes[entity.id] = it }
            return chainTagOut
        }

        // A broken selected profile fails the build. Rules targeting skipped profiles become blocks.
        fun buildChainOrSkip(chainId: Long, entity: ProxyEntity, selected: Boolean): String? {
            // buildChain appends to these as it goes; a hop that fails halfway must not leave an
            // outbound whose detour points at a tag that is never created, or a global tag for it.
            val appended = listOf(outbounds, endpointList, inbounds, routeRules, externalIndexMap, domainListDNSDirectForce).map { it to it.size }
            val changes = ChainBuildChanges()
            return try {
                buildChain(chainId, entity, selected, changes)
            } catch (e: Exception) {
                if (entity.id == proxy.id || e is kotlinx.coroutines.CancellationException) throw e
                for ((list, size) in appended) list.subList(size, list.size).clear()
                changes.rollback()
                if (selected) {
                    runOnMainDispatcher { Toast.makeText(NekoBox.application, e.readableMessage, Toast.LENGTH_LONG).show() }
                } else {
                    // Exception messages can contain credentials; the class and source location do not.
                    Logs.w("Proxy ${entity.id} could not be built: ${e.javaClass.name} at ${e.stackTrace.firstOrNull()}")
                }
                null
            }
        }

        // A group that picks its server takes each tag once, and the app tells that group's members and the profiles
        // of its rules apart by their tags. A chain of one hop is that hop's outbound, under that hop's tag. Of two
        // profiles with one tag, one goes by an alias: a selector of its own with that outbound as its only choice.
        // The suffix keeps an alias clear of the tags hops are given, which end in a number.
        val tagHolders = HashMap<String, ProxyEntity>()

        fun alias(profile: ProxyEntity, tag: String): String {
            val alias = readableTag(profile.displayName() + "-alias", ChainBuildChanges())
            tagHolders[alias] = profile
            outbounds.add(
                Outbound_SelectorOptions().apply {
                    type = "selector"
                    this.tag = alias
                    this.outbounds = listOf(tag)
                },
            )
            return alias
        }

        // A Tailcat profile's outbound, which dials only its sidecar's socket; [sidecar]: the service starts one for it.
        fun buildTailcat(entity: ProxyEntity, sidecar: Boolean): String {
            val bean = entity.requireBean() as TailcatBean
            // Other profiles were given their tags before: one named like this tag keeps it, and this one moves aside.
            // shortcut: a rule value that literally contains this tag still makes the verifier refuse the build; acceptable, it cannot be a hostname.
            val tag = readableTag(TailcatConfig.tag(entity.id), ChainBuildChanges())
            val sockets = TailcatConfig.sockets(entity.id)
            outbounds.add(
                Outbound_TailcatOptions().apply {
                    type = "tailcat"
                    this.tag = tag
                    socket = sockets.socket
                    dns_socket = sockets.dnsSocket
                    dns_server = TailcatConfig.DNS_SERVER
                },
            )
            trafficMap[tag] = listOf(entity)
            tagMap[entity.id] = tag
            tailcatTags[entity.id] = tag
            // A test of the profile while the VPN runs it goes through the VPN's core when the paths match.
            pathParts[entity.id] = PathParts(entity, listOf(entity), listOf(tag))
            if (sidecar) tailcatSidecars[entity.id] = ConfigBuildResult.TailcatSidecar(tag, sockets.socket, TailcatConfig.stdinConfig(bean, sockets), TailcatConfig.identity(bean))
            return tag
        }

        // build outbounds
        if (buildSelector) {
            // A Tailcat profile is no group's choice: it serves its own apps beside whatever the group picks.
            val tiers = policy?.tiers(group, lookupCache::group) ?: listOf(ProfileDatabase.proxyDao.getByGroup(group.id).filter { it.canBuild() && it.isSelectable() })
            if (policy != null) {
                for (tier in tiers) {
                    val source = tier.firstOrNull()?.let { lookupCache.group(it.groupId) } ?: continue
                    require(source.landingProxy.let(lookupCache::proxy)?.requireBean() !is TailscaleBean) {
                        NekoBox.application.getString(R.string.tailscale_selector_landing)
                    }
                }
            }
            tiers.flatten().forEach { member ->
                val tag = buildChainOrSkip(member.id, member, true) ?: return@forEach
                val holder = tagHolders.put(tag, member)
                tagMap[member.id] = when {
                    holder == null -> tag

                    // The server the outbound was built for keeps the tag, whichever of the two came first: a
                    // lookup of that server's address reads the settings of the outbound it names.
                    globalOutbounds[member.id] == tag -> tag.also { tagMap[holder.id] = alias(holder, tag) }

                    else -> alias(member, tag).also { tagHolders[tag] = holder }
                }
            }
            val memberTags = tagMap.values.toList()
            outbounds.add(
                0,
                if (policy != null) {
                    require(memberTags.isNotEmpty()) { NekoBox.application.getString(R.string.selection_no_servers) }
                    val priority = tiers.map { tier -> tier.mapNotNull { tagMap[it.id] } }.filter { it.isNotEmpty() }
                    Outbound_URLTestOptions().apply {
                        type = "auto-selector"
                        tag = TAG_PROXY
                        url = DataStore.connectionTestURL
                        this.outbounds = priority.flatten()
                        _hack_config_map["tiers"] = priority
                        _hack_config_map["balance"] = policy.balance
                    }
                } else if (group.autoSelect) {
                    // sing-box urltest does the health checks, failover and recovery; its defaults
                    // (3 min probe interval, 50 ms tolerance, 30 min idle timeout) already limit
                    // probing and stop the group flapping between near-equal members.
                    Outbound_URLTestOptions().apply {
                        type = "urltest"
                        tag = TAG_PROXY
                        url = DataStore.connectionTestURL
                        this.outbounds = memberTags
                    }
                } else {
                    Outbound_SelectorOptions().apply {
                        type = "selector"
                        tag = TAG_PROXY
                        default_ = tagMap[proxy.id]
                        this.outbounds = memberTags
                        // A switch is a tap on another server: what is open on the server left is closed, and
                        // does not stay there for as long as a download or a call lasts.
                        interrupt_exist_connections = true
                    }
                },
            )
        } else if (proxy.requireBean() is TailcatBean) {
            // Only a test builds one as its profile, alone: the selected profile never is one.
            require(TailcatConfig.keyUsable(proxy.requireBean() as TailcatBean)) { NekoBox.application.getString(R.string.tailcat_key_invalid) }
            buildTailcat(proxy, sidecar = true)
        } else {
            val mainTag = buildChain(0, proxy, true, ChainBuildChanges())
            tagMap[proxy.id] = mainTag
        }
        // build outbounds from route item
        extraProxies.forEach { (key, p) ->
            if (key !in tagMap) buildChainOrSkip(key, p, false)?.let { tagMap[key] = if (buildSelector && tagHolders.putIfAbsent(it, p) != null) alias(p, it) else it }
        }
        // One running copy of a device key: the peer would flip between two. The first profile with it keeps it; the
        // other is built without a sidecar, so its apps are refused.
        val tailcatIdentities = HashMap<String, ProxyEntity>()
        for ((id, _) in tailcatGrants) {
            val profile = tailcatById.getValue(id)
            val first = TailcatConfig.identity(profile.requireBean() as TailcatBean)?.let { tailcatIdentities.putIfAbsent(it, profile) }
            if (first != null) buildNotice(NekoBox.application.getString(R.string.tailcat_key_shared, first.displayName()))
            buildTailcat(profile, sidecar = first == null)
        }

        // Profile DNS for all queries follows the selected profile, which a selector can switch
        // without a rebuild. Listed domains apply wherever their profile carries traffic.
        // Ambiguity fails the build instead of depending on build order.
        val selectedProfileDns = profileDnsList.filter { (selected, dns) -> selected && dns.mode == WireGuardDnsMode.ALL }
            .map { it.second }.distinctBy { it.profileId }
        if (buildSelector) {
            selectedProfileDns.firstOrNull()?.let {
                throw IllegalArgumentException(NekoBox.application.getString(R.string.wireguard_dns_selector, it.name))
            }
        }
        require(selectedProfileDns.size <= 1) {
            NekoBox.application.getString(R.string.wireguard_dns_chain_conflict, selectedProfileDns[0].name, selectedProfileDns[1].name)
        }
        val domainProfileDns = profileDnsList.map { it.second }.filter { it.mode == WireGuardDnsMode.DOMAINS }.distinctBy { it.profileId }
        domainProfileDns.forEachIndexed { index, first ->
            for (second in domainProfileDns.drop(index + 1)) {
                val shared = first.domains.firstOrNull { a -> second.domains.any { b -> a == b || a.endsWith(".$b") || b.endsWith(".$a") } }
                require(shared == null) {
                    NekoBox.application.getString(R.string.wireguard_dns_domain_conflict, first.name, second.name, shared)
                }
            }
        }

        val mainProxyTag = (if (buildSelector) TAG_PROXY else tagMap[proxy.id]) ?: TAG_PROXY
        // Endpoints are not candidates for the core's implicit first-outbound default.
        route.final_ = mainProxyTag

        // Reports go through the proxy, and their names through its DNS, whatever the rules say: a host
        // seen on the local network would tell that this app runs.
        if (!forTest && !forExport && reportHosts.isNotEmpty()) {
            routeRules.add(
                Rule_DefaultOptions().apply {
                    domain = reportHosts
                    outbound = mainProxyTag
                },
            )
            dnsRules.add(
                DNSRule_DefaultOptions().apply {
                    domain = reportHosts
                    server = "dns-remote"
                },
            )
        }

        // Nebula's overlay and unsafe-route networks are its preferred routes.
        if (joinNebula) {
            endpointList.add(
                Endpoint_NebulaOptions().apply {
                    type = "nebula"
                    _hack_config_map["tag"] = TAG_NEBULA
                    config = DataStore.nebulaConfig
                },
            )
        }

        // Tailnet and Nebula destinations (peer addresses, advertised subnets, MagicDNS names) go
        // to the endpoint that knows them, even when another outbound is the final one. The exit
        // node's default route is not a preferred route, so ordinary traffic is unaffected. Added
        // after the user's rules so an explicit block or detour of such an address still wins.
        // A VPN server cannot grant itself routes by advertising a network.
        val endpointTags = endpointList.filter { it is Endpoint_TailscaleOptions || it is Endpoint_NebulaOptions }.map { it._hack_config_map["tag"] as String }
        val tailscaleTags = endpointList.filterIsInstance<Endpoint_TailscaleOptions>().map { it._hack_config_map["tag"] as String }
        fun addTailnetRouteRules() {
            endpointTags.forEach { tag ->
                routeRules.add(
                    Rule_DefaultOptions().apply {
                        _hack_config_map["preferred_by"] = listOf(tag)
                        outbound = tag
                    },
                )
            }
        }

        // check global mode before applying user rules
        if (globalMode) {
            // rule handling in global mode
            addTailnetRouteRules()

            // bypass internal networks (if enabled)
            if (bypassLan) {
                routeRules.add(
                    Rule_DefaultOptions().apply {
                        ip_cidr = listOf(
                            "224.0.0.0/3",
                            "172.16.0.0/12",
                            "127.0.0.0/8",
                            "10.0.0.0/8",
                            "192.168.0.0/16",
                            "169.254.0.0/16",
                            "::1/128",
                            "fc00::/7",
                            "fe80::/10",
                        )
                        outbound = TAG_DIRECT
                    },
                )
            }

            routeRules.add(
                Rule_DefaultOptions().apply {
                    inbound = listOf("tun-in")
                    outbound = mainProxyTag
                },
            )

            if (keepMixedInbound) {
                routeRules.add(
                    Rule_DefaultOptions().apply {
                        inbound = listOf(TAG_MIXED)
                        outbound = mainProxyTag
                    },
                )
            }
        } else {
            // apply user rules
            for (rule in extraRules) {
                if (rule.packages.isNotEmpty()) {
                    if (!isVPN) {
                        runOnMainDispatcher {
                            Toast.makeText(
                                NekoBox.application,
                                NekoBox.application.getString(R.string.route_need_vpn, rule.displayName()),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                }
                // A rule without apps does not wait for the package list, which takes long in a new process.
                val uidList = if (rule.packages.isEmpty()) emptyList() else rule.appUids(packageUids)
                // Dropping an unresolved app condition would turn an app rule into a broader rule.
                if (rule.packages.isNotEmpty() && uidList.isEmpty()) {
                    runOnMainDispatcher {
                        Toast.makeText(
                            NekoBox.application,
                            NekoBox.application.getString(R.string.route_apps_unavailable, rule.displayName()),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    continue
                }
                val targetTag = when (rule.outbound) {
                    0L -> mainProxyTag
                    -1L -> TAG_BYPASS
                    -2L -> TAG_BLOCK
                    else -> tagMap[rule.outbound]
                }
                var unavailable = targetTag == null
                // A rule to a Tailcat profile sends only that profile's apps there, from the tunnel, and refuses the
                // rest of what it matches; [tailcatAllowed] are the UIDs it sends. Refused whole without an exit node,
                // with custom JSON, which can invert or replace conditions, or when the profile does not run.
                val tailcatTarget = tailcatById[rule.outbound]
                val tailcatRefusal = tailcatTarget?.let { target ->
                    when {
                        targetTag == null -> NekoBox.application.getString(R.string.route_proxy_unavailable, rule.displayName())
                        rule.config.isNotBlank() -> NekoBox.application.getString(R.string.tailcat_rule_custom_json, rule.displayName(), target.displayName())
                        (target.requireBean() as TailcatBean).exitNode != true -> NekoBox.application.getString(R.string.tailcat_exit_off, target.displayName())
                        else -> null
                    }
                }
                if (tailcatRefusal != null) unavailable = true
                val tailcatAllowed = tailcatTarget?.takeIf { tailcatRefusal == null }?.let { target ->
                    val granted = tailcatGrants[target.id].orEmpty()
                    if (uidList.any { it !in granted }) {
                        buildNotice(NekoBox.application.getString(R.string.tailcat_rule_refused, rule.displayName(), target.displayName()))
                    }
                    if (uidList.isEmpty()) granted else uidList.filter { it in granted }
                }
                val ruleDnsTag = "dns-rule-${rule.id}"
                if (rule.dnsThroughOutbound && !unavailable && tailcatAllowed?.isEmpty() != true) {
                    try {
                        rule.validateDnsRouting()
                        dnsServers += proxyRuleDnsServer(
                            rule.dnsServer.trim().ifEmpty { remoteDns.firstOrNull().orEmpty() },
                            ruleDnsTag,
                            checkNotNull(targetTag),
                        ).also { if (rule.dnsServer.isBlank()) it.applyRemoteDnsEch(remoteDns.firstOrNull().orEmpty()) }
                        dns.reverse_mapping = true
                    } catch (_: IllegalArgumentException) {
                        unavailable = true
                    }
                }
                val ruleSets = mutableListOf<RuleSet>()

                val ruleObj = Rule_DefaultOptions().apply {
                    val domainRuleSets = matchUserRule(rule, uidList, ruleSets)

                    val dnsRule = DNSRule_DefaultOptions().apply {
                        if (rule.domains.isNotBlank()) makeSingBoxRule(rule.domains.listByLineOrComma())
                        rule_set = (rule_set.orEmpty() + domainRuleSets).distinct().takeIf { it.isNotEmpty() }
                    }
                    val hasDomainCriteria = !dnsRule.checkEmpty()
                    val hasConnectionCriteria = rule.port.isNotBlank() || rule.sourcePort.isNotBlank() ||
                        rule.network.isNotBlank() || rule.source.isNotBlank() ||
                        rule.protocol.isNotBlank() || rule.config.isNotBlank()
                    val isAppOnlyDns = uidList.isNotEmpty() &&
                        rule.domains.isBlank() && rule.ip.isBlank() && rule.ruleset.listByLineOrComma().isEmpty()

                    // DNS cannot infer the later connection's ports, network or protocol.
                    // Custom JSON may invert or replace criteria. Skip these projections rather
                    // than dropping an AND condition. Domain/IP alternatives stay domain-scoped.
                    if ((hasDomainCriteria || isAppOnlyDns) && !hasConnectionCriteria &&
                        (rule.packages.isEmpty() || uidList.isNotEmpty())
                    ) {
                        if (uidList.isNotEmpty()) dnsRule.user_id = uidList
                        when {
                            unavailable -> {
                                dnsRule.action = "predefined"
                                dnsRule.rcode = "REFUSED"
                            }

                            rule.dnsThroughOutbound -> dnsRule.server = ruleDnsTag

                            rule.outbound == -1L -> dnsRule.server = "dns-direct"

                            rule.outbound == 0L -> if (useFakeDns) {
                                dnsRule.server = "dns-fake"
                                dnsRule.inbound = listOf("tun-in")
                                dnsRule.query_type = listOf("A", "AAAA")
                            } else {
                                dnsRule.server = "dns-remote"
                            }

                            rule.outbound == -2L -> {
                                dnsRule.action = "predefined"
                                dnsRule.rcode = "NOERROR"
                            }
                        }
                        if (tailcatAllowed != null && dnsRule.server == ruleDnsTag) {
                            if (tailcatAllowed.isEmpty()) {
                                dnsRule.server = null
                            } else {
                                dnsRule.inbound = listOf(TailcatConfig.TUN_INBOUND)
                                dnsRule.user_id = tailcatAllowed
                                tailcatDnsPermits[ruleDnsTag] = targetTag!!
                            }
                        }
                        if ((enableDnsRouting || rule.dnsThroughOutbound || unavailable) &&
                            (dnsRule.server != null || dnsRule.action != null)
                        ) {
                            userDNSRuleList += dnsRule
                        }
                    }

                    outbound = if (unavailable) TAG_BLOCK else targetTag
                }

                if (!ruleObj.checkEmpty()) {
                    if (unavailable) {
                        runOnMainDispatcher {
                            Toast.makeText(
                                NekoBox.application,
                                tailcatRefusal ?: NekoBox.application.getString(R.string.route_proxy_unavailable, rule.displayName()),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                        // Preserve custom match criteria, but never let a custom action undo the guard.
                        ruleObj._hack_custom_config = SingBoxOptions.toJsonTree(ruleObj).apply {
                            remove("outbound")
                            addProperty("action", "reject")
                        }.toString()
                    }
                    // A rule its DNS check made unavailable is the plain refusal above, with no permit.
                    if (tailcatAllowed != null && !unavailable) {
                        if (tailcatAllowed.isNotEmpty()) {
                            val permit = gson.fromJson(SingBoxOptions.toJsonTree(ruleObj), Rule_DefaultOptions::class.java).apply {
                                inbound = listOf(TailcatConfig.TUN_INBOUND)
                                user_id = tailcatAllowed
                            }
                            routeRules.add(permit)
                            tailcatExitRules.add(permit)
                        }
                        ruleObj.outbound = TAG_BLOCK
                    }
                    if (ruleObj.outbound == TAG_BLOCK) {
                        ruleObj.outbound = null
                        ruleObj.action = "reject"
                    }
                    routeRules.add(ruleObj)
                    if (tailcatTarget != null) tailcatExitRules.add(ruleObj)
                    routeRuleSets.addAll(ruleSets)
                }
            }
            addTailnetRouteRules()
        }

        // deduplicate rule_set tags
        route.rule_set = routeRuleSets.distinctBy { it.tag }

        for (freedom in arrayOf(TAG_DIRECT, TAG_BYPASS)) {
            outbounds.add(
                Outbound().apply {
                    tag = freedom
                    type = "direct"
                },
            )
        }

        // Per-subscription custom resolver (#71): a host is eligible for a dedicated resolver
        // only when it maps to exactly one resolver AND is not shared with any non-custom
        // profile. Otherwise it stays on the global direct DNS path.
        fun isExclusiveCustomHost(host: String): Boolean = hostResolvers[host]?.size == 1 && !nonCustomFinalHosts.contains(host)

        // Bypass Lookup for the first profile
        bypassDNSHosts.forEach { serverAddr ->
            if (!serverAddr.isIpAddress()) {
                // Servers handled by a dedicated per-subscription resolver are kept out of the
                // global direct-DNS force list to avoid conflicting routing (#71). Only do this
                // for hosts exclusive to a single custom-resolver subscription.
                if (!isExclusiveCustomHost(serverAddr)) {
                    domainListDNSDirectForce.add("full:$serverAddr")
                }
            }
        }

        remoteDns.forEach {
            var address = it
            if (address.contains("://")) {
                address = address.substringAfter("://")
            }
            "https://$address".toHttpUrlOrNull()?.apply {
                if (!host.isIpAddress()) {
                    domainListDNSDirectForce.add("full:$host")
                }
            }
        }

        dnsServers.add(dnsServer("local", "dns-local", "dns-local"))
        dnsServers.add(
            profileDnsServer(
                directDNS.firstOrNull() ?: throw Exception("No direct DNS, check your settings!"),
                "dns-direct",
                "dns-local",
            ),
        )
        // Typed DNS servers dial directly unless an explicit proxy detour is set.
        if (!forTest) {
            val profileDns = selectedProfileDns.singleOrNull()
            dnsServers.add(
                if (profileDns != null) {
                    dnsServer(profileDns.server, "dns-remote", "dns-direct", profileDns.tag)
                } else {
                    profileDnsServer(
                        remoteDns.firstOrNull() ?: throw Exception("No remote DNS, check your settings!"),
                        "dns-remote",
                        "dns-direct",
                        mainProxyTag,
                    )
                },
            )
        }

        dns.final_ = if (forTest) "dns-direct" else "dns-remote"

        // dns object user rules
        userDNSRuleList.forEach {
            if (!it.checkEmpty()) dnsRules.add(it)
        }

        // Domains listed for a WireGuard profile's DNS, behind the user's own DNS rules.
        domainProfileDns.forEach { profileDns ->
            val serverTag = "dns-wg-${profileDns.profileId}"
            dnsServers.add(dnsServer(profileDns.server, serverTag, "dns-direct", profileDns.tag))
            dnsRules.add(
                DNSRule_DefaultOptions().apply {
                    domain_suffix = profileDns.domains
                    server = serverTag
                },
            )
        }

        // MagicDNS is also needed by standalone probes. Keep public-name fallback on
        // dns-direct for tests, and service user rules ahead of the preferred rules.
        tailscaleTags.forEachIndexed { index, tag ->
            val serverTag = "dns-tailscale-$index"
            dnsServers.add(
                DNSServerOptions().apply {
                    type = "tailscale"
                    this.tag = serverTag
                    _hack_config_map["endpoint"] = tag
                    _hack_config_map["accept_search_domain"] = true
                },
            )
            dnsRules.add(
                DNSRule_DefaultOptions().apply {
                    _hack_config_map["preferred_by"] = listOf(serverTag)
                    server = serverTag
                },
            )
        }

        if (!forTest) {
            // DNS on port 53 goes to the core's resolver before anything reads the connection. DNS on
            // other ports is left alone: sniffing would find it too, but also mDNS and LLMNR queries,
            // whose local names do not belong at the resolver.
            routeRules.add(
                0,
                Rule_DefaultOptions().apply {
                    port = listOf(53)
                    action = "hijack-dns"
                },
            )
            // B1 for each Tailcat profile that runs, then B2: decided before anything reads the connection, on the
            // name its FakeIP address stands for.
            if (tailcatProfiles.isNotEmpty()) {
                val head: List<Rule> = tailcatGrants.map { (id, uids) -> TailcatConfig.serverRule(tailcatTags.getValue(id), uids) } + TailcatConfig.reservedRouteRule()
                routeRules.addAll(1, head)
                // Through the last rule made of one naming a profile: a refusal custom JSON dropped or moved would let
                // what it refuses reach the rules after it.
                tailcatRouteHead = maxOf(routeRules.indexOfFirst { it === tailcatAfterSniffing }, routeRules.indexOfLast { rule -> tailcatExitRules.any { it === rule } }) + 1
            }
            if (DataStore.bypassLanInCore) {
                routeRules.add(
                    Rule_DefaultOptions().apply {
                        outbound = TAG_BYPASS
                        ip_is_private = true
                    },
                )
            }
            // Multicast that no rule above sent elsewhere is refused: it only works on the local
            // network, never through a proxy. Matched by destination alone; the core requires a rule's
            // source and destination ranges together, and no packet comes from a multicast address.
            routeRules.add(
                Rule_DefaultOptions().apply {
                    ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
                    action = "reject"
                },
            )
            // FakeDNS obj
            if (useFakeDns) {
                dnsServers.add(
                    DNSServerOptions().apply {
                        type = "fakeip"
                        tag = "dns-fake"
                        inet4_range = "198.18.0.0/15"
                        inet6_range = "fc00::/18"
                    },
                )
                dnsRules.add(
                    DNSRule_DefaultOptions().apply {
                        inbound = listOf("tun-in")
                        server = "dns-fake"
                        disable_cache = true
                        query_type = listOf("A", "AAAA")
                    },
                )
            } else if (tailcatGrants.isNotEmpty()) {
                // For server.tailcat alone: four addresses of one family, the least the core takes; other addresses in
                // the usual FakeIP ranges stay what they are.
                dnsServers.add(
                    DNSServerOptions().apply {
                        type = "fakeip"
                        tag = "dns-fake"
                        if (ipv6Mode == IPv6Mode.ONLY) inet6_range = TAILCAT_FAKEIP6_ONLY else inet4_range = "198.18.0.0/30"
                    },
                )
            }
            // User DNS hosts rewrite: a hosts-type server answering A/AAAA from the
            // predefined domain -> IP map. Scope the rule to configured domains only;
            // otherwise sing-box's hosts transport may also consult implicit hosts-file
            // data. Do not use ip_accept_any here: if the user maps only A records,
            // an AAAA query should produce no answer instead of falling through to
            // FakeDNS or remote DNS and bypassing the rewrite.
            // Scoping to A/AAAA keeps other record types (TXT, MX, HTTPS/SVCB) on
            // their normal resolution path, mirroring hosts-file semantics; SVCB
            // answers may therefore still carry upstream address hints.
            // Inserted below the loopback/force-bypass/per-subscription rules added
            // after it, so proxy bootstrap resolution is never hijacked by user
            // entries, and above the user DNS routing rules, so the rewrite wins
            // for its configured domains.
            if (dnsHosts.isNotEmpty()) {
                dnsServers.add(
                    DNSServerOptions().apply {
                        tag = TAG_DNS_HOSTS
                        _hack_config_map["type"] = "hosts"
                        _hack_config_map["predefined"] = dnsHosts
                    },
                )
                dnsRules.add(
                    0,
                    DNSRule_DefaultOptions().apply {
                        makeSingBoxRule(dnsHosts.keys.map { "full:$it" })
                        query_type = listOf("A", "AAAA")
                        server = TAG_DNS_HOSTS
                    },
                )
            }
            // force bypass (always top DNS rule)
            if (domainListDNSDirectForce.isNotEmpty()) {
                dnsRules.add(
                    0,
                    DNSRule_DefaultOptions().apply {
                        makeSingBoxRule(domainListDNSDirectForce.toHashSet().toList())
                        server = "dns-direct"
                    },
                )
            }
        }

        // Per-subscription custom resolver (#71): one DNS server per subscription group,
        // routed directly (TAG_DIRECT) so it never loops through the proxy outbound, and
        // a DNS rule matching ONLY that subscription's server domains. Inserted at the top
        // so it takes precedence over the global direct-DNS force rule above. Hosts shared
        // by multiple subscriptions with different resolvers are ambiguous and are skipped
        // here (they stay on the global direct path).
        perGroupResolver.forEach { (gid, resolver) ->
            val hosts = perGroupServerHosts[gid]
                ?.filter { it.isNotBlank() && isExclusiveCustomHost(it) }
                ?.map { "full:$it" }
            if (hosts.isNullOrEmpty()) return@forEach

            val serverTag = "dns-sub-$gid"
            dnsServers.add(dnsServer(resolver, serverTag, "dns-local"))
            dnsRules.add(
                0,
                DNSRule_DefaultOptions().apply {
                    makeSingBoxRule(hosts)
                    server = serverTag
                },
            )
        }

        fun resolverFor(host: String?): String {
            if (host != null && isExclusiveCustomHost(host)) {
                perGroupServerHosts.entries.firstOrNull { host in it.value }?.let { return "dns-sub-${it.key}" }
            }
            return "dns-direct"
        }
        val strategy = if (forTest) null else SingBoxOptionsUtil.domainStrategy("server")
        val serverStrategy = strategy?.takeIf { it.isNotEmpty() } ?: directStrategy
        outboundHosts.values.forEach { servers ->
            val options = servers.outbound._hack_config_map
            // A chain with as-is resolution must still pass hostnames to its next hop.
            if (options["detour"] == null || !strategy.isNullOrEmpty()) {
                val primary = resolverFor(servers.server)
                val secondary = servers.download?.takeUnless { it.isIpAddress() }?.let(::resolverFor)
                // A sing-box XHTTP transport reuses its dialer. Never send a shared second host to a private resolver.
                val common = when {
                    servers.nativeSplit || secondary == null || secondary == primary -> primary
                    servers.server?.isIpAddress() == true -> secondary
                    else -> "dns-direct"
                }
                options["domain_resolver"] = dnsResolver(common, serverStrategy).asMap()
                if (servers.nativeSplit && secondary != null) {
                    options["xray_download_resolver"] = dnsResolver(secondary, serverStrategy).asMap()
                }
            }
        }
        mappingResolvers.forEach { (rule, host) -> rule.server = resolverFor(host) }

        val finalStrategy = if (forTest) directStrategy else remoteStrategy
        if (finalStrategy == "ipv4_only" || finalStrategy == "ipv6_only") {
            dnsRules.add(DNSRule_DefaultOptions().apply { server = dns.final_ })
        }
        dns.rules = dnsRules.flatMap { rule ->
            val strategy = when {
                rule.server == "dns-fake" -> "ipv4_only"
                rule.server == "dns-direct" || rule.server?.startsWith("dns-sub-") == true -> directStrategy
                rule.server == "dns-remote" || rule.server?.startsWith("dns-wg-") == true || rule.server?.startsWith("dns-rule-") == true -> remoteStrategy
                else -> null
            }
            dnsFamilyRules(rule, strategy)
        }
        // The D block heads the DNS rules after the split by family, which would answer server.tailcat's own family
        // empty in IPv6-only mode.
        if (tailcatProfiles.isNotEmpty()) {
            val head: List<SingBoxOption> = (if (tailcatGrants.isEmpty()) emptyList<DNSRule_DefaultOptions>() else TailcatConfig.serverDnsRules(if (ipv6Mode == IPv6Mode.ONLY) "AAAA" else "A")) + TailcatConfig.reservedDnsRule()
            dns.rules = head + dns.rules!!
            tailcatDnsHead = head.size
        }

        if (endpointList.isNotEmpty()) endpoints = endpointList
    }.let {
        val configTree = SingBoxOptions.toJsonTree(it)
        val built = configTree.asJsonObject.deepCopy()
        // Merged into the finished tree: on the root option it would shift arrays before their items' own settings apply.
        if (!forTest) Util.mergeJsonElement(configTree, globalCustomConfig)
        Util.mergeJsonElement(configTree, profileCustomConfig)
        // The outbounds buildTailcat made, by their tags: a custom outbound of that type is no profile's.
        val tailcatOutbounds = built.getAsJsonArray("outbounds").map { it.asJsonObject }.filter { it["type"]?.asString == "tailcat" && it["tag"]?.asString in tailcatTags.values }
        if (tailcatProfiles.isNotEmpty()) {
            val permits = tailcatGrants.entries.associate { (id, uids) -> tailcatTags.getValue(id) to uids.toSet() }
            TailcatConfig.boundaryBreak(configTree, built, tailcatRouteHead, tailcatDnsHead, tailcatOutbounds, permits, tailcatDnsPermits)?.let { tag ->
                val profile = tailcatTags.entries.firstOrNull { it.value == tag }?.key?.let(tailcatById::get)
                throw IllegalArgumentException(
                    if (profile == null) {
                        NekoBox.application.getString(R.string.tailcat_custom_reserved)
                    } else {
                        NekoBox.application.getString(R.string.tailcat_custom_conflict, profile.displayName())
                    },
                )
            }
        }
        requireNoTailcatOutside(BuildConfig.DEBUG, configTree, tailcatOutbounds)
        val config = SingBoxOptions.treeToJson(configTree)
        val identities = wireGuardIdentities(config)
        if (!forTest && !forExport) {
            pathParts[proxy.id]?.tags?.firstNotNullOfOrNull(fallbackReasons::get)?.let { reason ->
                val app = NekoBox.application
                buildNotice(app.getString(R.string.xray_incompatible, proxy.displayName(), app.getString(reason)))
            }
        }
        val index = ConfigIndex(configTree.asJsonObject, built, hopCustomFields)
        ConfigBuildResult(
            config,
            externalIndexMap,
            proxy.id,
            trafficMap,
            tagMap,
            if (buildSelector) group.id else -1L,
            localProxyCredentials,
            buildSelector && group.autoSelect,
            tailscaleEndpoints,
            profileTailscaleNodes,
            wireguardInstances,
            joinNebula,
            localProxyOf(configTree, ownSecret),
            tailcatSidecars = tailcatSidecars,
            // The IPv6 range of the FakeIP server D1 answers from, which the verifier kept as built.
            vpnRoutes = if (TailcatConfig.routesFakeIp6(tailcatGrants.isNotEmpty(), ipv6Mode == IPv6Mode.ONLY)) {
                built.getAsJsonObject("dns").getAsJsonArray("servers").map { it.asJsonObject }.filter { it["tag"]?.asString == TailcatConfig.FAKE_DNS_SERVER }.mapNotNull { it["inet6_range"]?.asString }
            } else {
                emptyList()
            },
            tailcatUids = tailcatUids,
            advancedSelection = policy != null,
            wireGuardIdentities = identities,
            paths = pathParts.mapValues { (id, parts) -> parts.snapshot(identities, index, tagMap[id], pluginHops, forTest && id == proxy.id) },
            engineSummaries = if (forExport || forTest) {
                emptyMap()
            } else {
                buildMap {
                    pathParts.forEach { (id, parts) -> index.engineSummary(parts.tags, fallbackReasons)?.let { put(id, it) } }
                }
            },
        )
    }
}

// The local mixed inbound in a finished config, as the app's own requests can use it. Read from the config as it will
// run, after custom JSON was merged in: that can remove the inbound, move it or change who may log in. Null when the
// inbound is gone, does not listen in the clear where those requests connect, on 127.0.0.1, or asks for a login
// other than [secret], the one made for this config: a password that custom JSON wrote is the same at every start,
// so one given away after a stop would still open the port.
private fun localProxyOf(config: JsonObject, secret: String?): LocalProxy? {
    // An object as the core reads it, by names without regard to case. Two names that differ in case only leave open
    // which of them counts. So does a name outside ASCII: the core folds names by Unicode's rules, under which a
    // long s is an s.
    fun JsonObject.fields() = entrySet().associate { it.key.lowercase() to it.value }
        .takeIf { it.size == size() && it.keys.all { name -> name.all { char -> char.code < 128 } } }
    fun Map<String, JsonElement>.text(name: String) = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.asString
    val inbounds = (config.fields()?.get("inbounds") as? JsonArray ?: return null).filterIsInstance<JsonObject>().map { it.fields() ?: return null }
    val inbound = inbounds.singleOrNull { it.text("tag") == TAG_MIXED } ?: return null
    val port = (inbound["listen_port"] as? JsonPrimitive)?.takeIf { it.isNumber }?.asInt ?: return null
    if (inbound.text("type") != "mixed" || inbound.text("listen") !in setOf(LOCALHOST, "0.0.0.0") || port !in 1..65535) return null
    // Anything under tls but a plain "enabled": false is taken for TLS.
    val tls = inbound["tls"]?.takeUnless { it.isJsonNull }
    if (tls != null && ((tls as? JsonObject)?.fields()?.get("enabled") as? JsonPrimitive)?.takeIf { it.isBoolean }?.asBoolean != false) return null
    val users = inbound["users"]?.takeUnless { it.isJsonNull } ?: return LocalProxy(port, "", "")
    if (users !is JsonArray) return null
    if (users.size() == 0) return LocalProxy(port, "", "")
    val own = users.map { (it as? JsonObject)?.fields() ?: return null }.filter { it.text("username") == Key.MIXED_USERNAME }
    return if (secret != null && own.size == 1 && own.single().text("password") == secret) LocalProxy(port, Key.MIXED_USERNAME, secret) else null
}
