package xyz.nekobyte.nekobox.fmt

import xyz.nekobyte.nekobox.SingBoxOptions
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.makeSingBoxRule
import xyz.nekobyte.nekobox.net.AddressReputation
import xyz.nekobyte.nekobox.utils.listByLineOrComma
import java.net.InetAddress
import java.net.URI

/** What the route tester asks about: a site or an address, with a port when known, or an app; over [network] when known. */
data class RouteProbe(val host: String? = null, val port: Int? = null, val packageName: String? = null, val network: String? = null) {
    val isAddress get() = host != null && (IPV4.matches(host) || ':' in host)

    companion object {
        private val IPV4 = Regex("""((25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(25[0-5]|2[0-4]\d|1?\d?\d)""")
        private val IPV6 = Regex("""[0-9a-f.]*:[0-9a-f:.]*""")
        private val NAME = Regex("""[\p{L}\p{N}_-]+(\.[\p{L}\p{N}_-]+)+""")
        private val BRACKETED = Regex("""\[([^]]+)](?::(\d+))?""")
        private val SCHEME_PORTS = mapOf("https" to "443", "http" to "80")

        /** Reads example.com, example.com:443, 192.0.2.1, [2001:db8::1]:443 or a link; null for anything else. */
        fun parse(text: String): RouteProbe? {
            val input = text.trim()
            if (input.isEmpty() || input.any(Char::isWhitespace)) return null
            if ("://" in input) {
                val uri = runCatching { URI(input) }.getOrNull() ?: return null
                return of(uri.host?.removeSurrounding("[", "]"), uri.port.takeIf { it > 0 }?.toString() ?: SCHEME_PORTS[uri.scheme?.lowercase()])
            }
            BRACKETED.matchEntire(input)?.let { return of(it.groupValues[1], it.groupValues[2]) }
            if (input.count { it == ':' } == 1) return input.split(':').let { (host, port) -> of(host, port) }
            return of(input, null)
        }

        private fun of(host: String?, port: String?): RouteProbe? {
            val name = host?.lowercase()?.removeSuffix(".") ?: return null
            val number = if (port.isNullOrEmpty()) null else port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            if (!IPV4.matches(name) && !IPV6.matches(name) && !NAME.matches(name)) return null
            return RouteProbe(name, number)
        }
    }
}

/** A condition of a rule that the probe leaves open: the rule catches only part of its traffic. */
sealed class RouteCondition {
    data class Ports(val ports: String) : RouteCondition()
    data class Network(val network: String) : RouteCondition()
    data class Protocols(val protocols: List<String>) : RouteCondition()
    data class Apps(val packages: Set<String>) : RouteCondition()
    data class Source(val source: String) : RouteCondition()
    data class SourcePorts(val ports: String) : RouteCondition()

    /** A rule's addresses, asked about a site: the core sees the address the site resolves to. */
    data class Address(val addresses: List<String>) : RouteCondition()

    /** A rule's sites, asked about an address: the core sees the site's name when the app sends it. */
    data class Site(val sites: List<String>) : RouteCondition()

    /** A rule's sites and addresses, asked about an app: only that part of the app's traffic. */
    data class Destination(val sites: List<String>, val addresses: List<String>, val downloaded: Int) : RouteCondition()
}

/** Why a rule can't be judged on the phone. */
sealed class RouteUnknown {
    object CustomJson : RouteUnknown()
    object DownloadedList : RouteUnknown()
    object ListsNotLoaded : RouteUnknown()
    data class Broken(val message: String) : RouteUnknown()
}

/** How one rule treats the probe. */
sealed class RouteVerdict {
    object Catches : RouteVerdict()
    object Passes : RouteVerdict()
    data class CatchesIf(val conditions: List<RouteCondition>) : RouteVerdict()
    data class Unknown(val reason: RouteUnknown) : RouteVerdict()
}

/**
 * How Tailcat's app boundary treats a probe (plan 4.6), as the generated rules do: the reserved names before every
 * rule, and a rule that sends traffic to a Tailcat profile, which sends only that profile's apps and refuses the rest.
 */
sealed class TailcatOutcome {
    /**
     * [profileId] takes the probe's app. [sharedKeyWith]: the profile that runs the same device key, so this one's
     * sidecar does not start and its connections fail.
     */
    data class Allowed(val profileId: Long, val sharedKeyWith: Long? = null) : TailcatOutcome()

    /** The probe names no app: only the apps of [profileIds] go there, the rest is refused. */
    data class OnlyItsApps(val profileIds: List<Long>) : TailcatOutcome()

    /** Refused: the probe's app is not among the apps of [profileIds]. */
    data class NotListed(val profileIds: List<Long>) : TailcatOutcome()

    /** Refused: a name under .tailcat that no profile answers. */
    object Reserved : TailcatOutcome()

    /** Refused: only the VPN tells apps apart. */
    object NeedsVpn : TailcatOutcome()

    /** Refused: [profileId] does not run, as none of its apps can use it. */
    data class NotRunning(val profileId: Long) : TailcatOutcome()

    /** Refused: [profileId] has Exit node off, so only server.tailcat reaches it. */
    data class ExitOff(val profileId: Long) : TailcatOutcome()

    /** Refused: the rule's DNS through the profile cannot be routed. */
    object Unavailable : TailcatOutcome()

    /** Can't tell: a full custom configuration is selected, and it has no Tailcat boundary at all. */
    object FullConfig : TailcatOutcome()

    /** Can't tell: the address is one FakeIP gives out, which stands for whichever name it was given for. */
    object FakeAddress : TailcatOutcome()

    val decided get() = this != FullConfig && this != FakeAddress
    val refused get() = decided && this !is Allowed && this !is OnlyItsApps
}

/**
 * A Tailcat profile as the boundary sees it: the UIDs of the apps it takes (none: it does not run), its exit node, and
 * the profile whose sidecar runs its device key when another does ([TailcatOutcome.Allowed.sharedKeyWith]).
 */
data class TailcatTarget(val uids: Set<Int>, val exitNode: Boolean, val sharedKeyWith: Long? = null)

/** What decides where the probe goes. */
sealed class RouteDecision {
    /** [tailcat]: how the rule, which sends traffic to a Tailcat profile, treats the probe. */
    data class Rule(val index: Int, val tailcat: TailcatOutcome? = null) : RouteDecision()

    /** A reserved name, decided before every rule. */
    data class TailcatName(val outcome: TailcatOutcome) : RouteDecision()

    /** DNS queries go to the app's DNS, whatever the rules say. */
    object Dns : RouteDecision()

    /** The per-app proxy setting leaves the app out of the VPN. */
    object AppOutsideVpn : RouteDecision()

    object BlockedApp : RouteDecision()

    /** Bypass LAN leaves local addresses out of the VPN. */
    object LocalOutsideVpn : RouteDecision()

    /** Global mode skips the rules. */
    object GlobalMode : RouteDecision()

    /** No rule caught it, and local addresses go direct. */
    object LocalNetwork : RouteDecision()

    /** No rule caught it: the selected profile. */
    object Proxy : RouteDecision()
}

/** The settings that act before or after the rules. */
data class RouteSettings(
    val globalMode: Boolean = false,
    val vpn: Boolean = true,
    val bypassLan: Boolean = false,
    val bypassLanInCore: Boolean = false,
    /** The per-app proxy list when it is on: [bypassApps] leaves the listed apps out, else only they go in. */
    val perAppPackages: Set<String>? = null,
    val bypassApps: Boolean = true,
    /** Whether the bundled site and address lists are unpacked; the service unpacks them when it first runs. */
    val listsLoaded: Boolean = true,
    /** Every Tailcat profile by id ([RouteTester.tailcatTargets]); while there is one, the .tailcat names are reserved. */
    val tailcat: Map<Long, TailcatTarget> = emptyMap(),
    /** Package -> UID, one reading for the rules and the grants: the core takes UIDs, and apps of one UID are one. */
    val packageUids: Map<String, Int> = emptyMap(),
    /** The selected profile is a full custom configuration, which runs as written. */
    val fullConfig: Boolean = false,
    /** FakeIP is on (198.18.0.0/15, fc00::/18); off, Tailcat takes 198.18.0.0/30, or fc00::/126 in [ipv6Only], while one runs. */
    val fakeDns: Boolean = false,
    val ipv6Only: Boolean = false,
    /** IPv6 is on (Enable, Prefer or Only); off, the VPN installs no IPv6 route and no IPv6 address is FakeIP's. */
    val ipv6: Boolean = true,
    /** The first remote DNS server, which a rule's DNS goes to when the rule names none. */
    val remoteDns: String = "",
    val blockedApps: Set<String> = emptySet(),
)

/**
 * [verdicts] has one entry per rule, in order: null for a rule that is off or never reached. [server]: for a probe of
 * an app alone, how server.tailcat treats that app, while a Tailcat profile runs.
 */
class RouteAnswer(val verdicts: List<RouteVerdict?>, val decision: RouteDecision, val server: TailcatOutcome? = null)

/**
 * Walks the rules the way the core does, as ConfigBuilder writes them, and says where a probe goes.
 * [matchDestination] matches sites and addresses with the core's own code: it takes a rule's
 * destination conditions as JSON and throws for one the core would refuse.
 */
class RouteTester(private val settings: RouteSettings, private val matchDestination: (json: String, host: String) -> Boolean) {

    fun test(rules: List<RuleEntity>, probe: RouteProbe): RouteAnswer {
        val verdicts = MutableList<RouteVerdict?>(rules.size) { null }
        if (settings.vpn && settings.bypassLan && settings.blockedApps.isNotEmpty() && probe.isAddress && discovery(probe.host!!)) {
            return RouteAnswer(verdicts, RouteDecision.LocalOutsideVpn)
        }
        if (settings.vpn && probe.packageName != null && takesApp(settings.blockedApps, probe.packageName)) {
            return RouteAnswer(verdicts, RouteDecision.BlockedApp)
        }
        val server = if (probe.host == null && probe.packageName != null) serverOutcome(probe.packageName)?.takeIf { it !is TailcatOutcome.Reserved } else null

        // An app the VPN leaves out never reaches the boundary.
        fun answer(decision: RouteDecision) = RouteAnswer(verdicts, decision, server.takeIf { decision != RouteDecision.AppOutsideVpn })
        val local = probe.isAddress && runCatching { matchDestination(PRIVATE, probe.host!!) }.getOrDefault(false)
        val reservedName = settings.tailcat.isNotEmpty() && probe.host?.endsWith(TailcatConfig.RESERVED_SUFFIX) == true
        // A full custom config has no generated DNS rule either: what it does with the name is its own.
        if (probe.port == 53 && !(reservedName && settings.fullConfig)) return answer(RouteDecision.Dns)
        // Android takes apps in or out of the VPN by UID, as the core tells them apart.
        if (settings.vpn && probe.packageName != null && settings.perAppPackages != null &&
            takesApp(settings.perAppPackages, probe.packageName) == settings.bypassApps
        ) {
            return answer(RouteDecision.AppOutsideVpn)
        }
        // The reserved names are decided right after DNS, before global mode and every rule.
        if (reservedName) {
            return answer(
                RouteDecision.TailcatName(
                    when {
                        settings.fullConfig -> TailcatOutcome.FullConfig
                        probe.host == TailcatBean.SERVER_NAME -> serverOutcome(probe.packageName)!!
                        else -> TailcatOutcome.Reserved
                    },
                ),
            )
        }
        // The core gives such an address back its name before any rule; which name, only the running core knows. Bypass
        // LAN leaves a private range out of the VPN unless the VPN routes it, as it does Tailcat's IPv6 range in
        // IPv6-only mode.
        val fake = fakeAddress(probe)
        val routed = TailcatConfig.routesFakeIp6(settings.vpn && settings.tailcat.values.any { it.uids.isNotEmpty() }, settings.ipv6Only)
        if (fake && routed) return answer(RouteDecision.TailcatName(TailcatOutcome.FakeAddress))
        if (settings.vpn && settings.bypassLan && local) return answer(if (settings.blockedApps.isEmpty()) RouteDecision.LocalOutsideVpn else RouteDecision.LocalNetwork)
        if (fake) return answer(RouteDecision.TailcatName(TailcatOutcome.FakeAddress))
        if (settings.globalMode) return answer(if (settings.bypassLan && local) RouteDecision.LocalNetwork else RouteDecision.GlobalMode)
        for ((index, rule) in rules.withIndex()) {
            if (!rule.enabled) continue
            // Custom JSON can replace any condition, the apps too: before any shortcut, such a rule can't be judged.
            if (rule.config.isNotBlank()) {
                verdicts[index] = RouteVerdict.Unknown(RouteUnknown.CustomJson)
                continue
            }
            // Outside the VPN the core can't tell which app a connection comes from, so app rules never match.
            if (!settings.vpn && rule.packages.isNotEmpty()) continue
            val verdict = judge(rule, probe)
            verdicts[index] = verdict
            if (verdict == RouteVerdict.Catches) return answer(RouteDecision.Rule(index, tailcat(rule, probe)))
        }
        return answer(if (settings.bypassLanInCore && local) RouteDecision.LocalNetwork else RouteDecision.Proxy)
    }

    // The same discovery exceptions as BlockedAppRoutes, without resolving names.
    private fun discovery(host: String): Boolean {
        val address = InetAddress.getByAddress(AddressReputation.numeric(host) ?: return false)
        return address.isLinkLocalAddress || address.isMulticastAddress || address.hostAddress == "255.255.255.255"
    }

    private fun uid(packageName: String) = TailcatConfig.appUid(settings.packageUids, packageName)

    // Whether [packages] (a rule's, or the per-app VPN list) take [app]: the core and Android go by UID, so another
    // package of a listed UID is the same app.
    // Without the installed packages (the plain tests), by name.
    private fun takesApp(packages: Set<String>, app: String) = if (settings.packageUids.isEmpty()) {
        app in packages
    } else {
        uid(app)?.let { appUid -> packages.any { uid(it) == appUid } } == true
    }

    // An address of the FakeIP range in use while a Tailcat profile exists: the whole range with FakeIP on, the four
    // addresses Tailcat takes while one runs with it off.
    private fun fakeAddress(probe: RouteProbe): Boolean {
        if (settings.tailcat.isEmpty() || !settings.vpn || !probe.isAddress) return false
        val ranges = when {
            settings.fakeDns -> if (settings.ipv6) FAKE_RANGES else FAKE_RANGE4
            settings.tailcat.values.any { it.uids.isNotEmpty() } -> if (settings.ipv6Only) TAILCAT_FAKE_RANGE6 else TAILCAT_FAKE_RANGE4
            else -> return false
        }
        return runCatching { matchDestination(ranges, probe.host!!) }.getOrDefault(true)
    }

    private fun allowed(id: Long, target: TailcatTarget) = TailcatOutcome.Allowed(id, target.sharedKeyWith)

    // server.tailcat for [packageName], or for any app; null while no Tailcat profile exists.
    private fun serverOutcome(packageName: String?): TailcatOutcome? {
        if (settings.tailcat.isEmpty()) return null
        if (settings.fullConfig) return TailcatOutcome.FullConfig
        if (!settings.vpn) return TailcatOutcome.NeedsVpn
        val running = settings.tailcat.filterValues { it.uids.isNotEmpty() }
        if (running.isEmpty()) return TailcatOutcome.Reserved
        if (packageName == null) return TailcatOutcome.OnlyItsApps(running.keys.toList())
        val uid = uid(packageName)
        return running.entries.firstOrNull { uid in it.value.uids }?.let { allowed(it.key, it.value) } ?: TailcatOutcome.NotListed(running.keys.toList())
    }

    /**
     * How [rule], when it sends traffic to a Tailcat profile and catches [probe], treats it; null for any other rule. As
     * the config builder rewrites it: the profile's apps (those of them the rule names, when it names apps) from the
     * tunnel go there, the rest of what it catches is refused, and all of it without the VPN, the profile running or
     * its exit node.
     */
    fun tailcat(rule: RuleEntity, probe: RouteProbe): TailcatOutcome? {
        val target = settings.tailcat[rule.outbound] ?: return null
        val id = rule.outbound
        if (settings.fullConfig) return TailcatOutcome.FullConfig
        if (!settings.vpn) return TailcatOutcome.NeedsVpn
        if (target.uids.isEmpty()) return TailcatOutcome.NotRunning(id)
        if (!target.exitNode) return TailcatOutcome.ExitOff(id)
        val allowed = if (rule.packages.isEmpty()) target.uids else rule.packages.mapNotNull(::uid).filter { it in target.uids }.toSet()
        // Nobody left to send there: the builder writes the refusal alone, without the rule's DNS.
        if (allowed.isEmpty()) return TailcatOutcome.NotListed(listOf(id))
        // The rule's DNS goes through the profile, to its own server or else the first remote one, as the builder makes it.
        val dnsRoutable = runCatching {
            rule.validateDnsRouting()
            if (rule.dnsThroughOutbound) proxyRuleDnsServer(rule.dnsServer.trim().ifEmpty { settings.remoteDns }, "dns-check", "proxy")
        }.isSuccess
        return when {
            !dnsRoutable -> TailcatOutcome.Unavailable
            probe.packageName == null -> TailcatOutcome.OnlyItsApps(listOf(id))
            uid(probe.packageName) in allowed -> allowed(id, target)
            else -> TailcatOutcome.NotListed(listOf(id))
        }
    }

    /** How [rule] alone treats [probe], whether or not it is on. */
    fun judge(rule: RuleEntity, probe: RouteProbe): RouteVerdict {
        // Custom JSON can replace or invert any condition below.
        if (rule.config.isNotBlank()) return RouteVerdict.Unknown(RouteUnknown.CustomJson)
        val open = mutableListOf<RouteCondition>()
        if (rule.packages.isNotEmpty()) {
            if (probe.packageName == null) {
                open += RouteCondition.Apps(rule.packages)
            } else if (!takesApp(rule.packages, probe.packageName)) {
                return RouteVerdict.Passes
            }
        }
        if (rule.port.isNotBlank()) {
            if (probe.port == null) {
                open += RouteCondition.Ports(rule.port)
            } else if (!portsContain(rule.port, probe.port)) {
                return RouteVerdict.Passes
            }
        }
        if (rule.network.isNotBlank()) {
            if (probe.network == null) {
                open += RouteCondition.Network(rule.network)
            } else if (probe.network != rule.network) {
                return RouteVerdict.Passes
            }
        }
        if (rule.protocol.isNotBlank()) open += RouteCondition.Protocols(rule.protocol.listByLineOrComma())
        if (rule.source.isNotBlank()) open += RouteCondition.Source(rule.source)
        if (rule.sourcePort.isNotBlank()) open += RouteCondition.SourcePorts(rule.sourcePort)

        val sites = rule.domains.listByLineOrComma()
        val addresses = rule.ip.listByLineOrComma()
        val downloaded = rule.ruleset.listByLineOrComma()
        var unknown: RouteUnknown? = null
        val host = probe.host
        if (sites.isNotEmpty() || addresses.isNotEmpty() || downloaded.isNotEmpty()) {
            if (host == null) {
                open += RouteCondition.Destination(sites, addresses, downloaded.size)
            } else if (!settings.listsLoaded && (sites + addresses).any { it.startsWith("geosite:") || (it.startsWith("geoip:") && it != "geoip:private") }) {
                unknown = RouteUnknown.ListsNotLoaded
            } else {
                val matched = try {
                    (sites.isNotEmpty() || addresses.isNotEmpty()) && matchDestination(destinationJson(sites, addresses), host)
                } catch (e: Exception) {
                    return RouteVerdict.Unknown(RouteUnknown.Broken(e.readableMessage))
                }
                when {
                    matched -> Unit
                    downloaded.isNotEmpty() -> unknown = RouteUnknown.DownloadedList
                    !probe.isAddress && addresses.isNotEmpty() -> open += RouteCondition.Address(addresses)
                    probe.isAddress && sites.isNotEmpty() -> open += RouteCondition.Site(sites)
                    else -> return RouteVerdict.Passes
                }
            }
        }
        return when {
            unknown != null -> RouteVerdict.Unknown(unknown)
            open.isNotEmpty() -> RouteVerdict.CatchesIf(open)
            else -> RouteVerdict.Catches
        }
    }

    companion object {
        private const val PRIVATE = """{"ip_is_private":true}"""
        private const val FAKE_RANGES = """{"ip_cidr":["198.18.0.0/15","fc00::/18"]}"""
        private const val FAKE_RANGE4 = """{"ip_cidr":["198.18.0.0/15"]}"""
        private const val TAILCAT_FAKE_RANGE4 = """{"ip_cidr":["198.18.0.0/30"]}"""
        private const val TAILCAT_FAKE_RANGE6 = """{"ip_cidr":["fc00::/126"]}"""

        /**
         * The Tailcat profiles (id and bean, in id order) as the VPN's config builds them with [packageUids]: their grants,
         * and the first of two profiles with one device key, whose sidecar alone runs.
         */
        fun tailcatTargets(profiles: List<Pair<Long, TailcatBean>>, packageUids: Map<String, Int>): Map<Long, TailcatTarget> {
            // Where even the VPN serves no Tailcat profile, as the config builder grants none.
            val grants = if (TailcatConfig.unservedReason(vpn = true) != null) emptyMap() else TailcatConfig.grants(profiles.filter { (_, bean) -> !bean.apps.isNullOrEmpty() }, packageUids).byProfile
            val keys = HashMap<String, Long>()
            return profiles.associate { (id, bean) ->
                val shared = if (id in grants) TailcatConfig.identity(bean)?.let { keys.putIfAbsent(it, id) } else null
                id to TailcatTarget(grants[id].orEmpty().toSet(), bean.exitNode == true, shared)
            }
        }

        /** A rule's destination conditions as JSON, made the way ConfigBuilder makes them for the core. */
        fun destinationJson(sites: List<String>, addresses: List<String>): String {
            val rule = SingBoxOptions.Rule_DefaultOptions().apply {
                if (sites.isNotEmpty()) makeSingBoxRule(sites, false)
                if (addresses.isNotEmpty()) makeSingBoxRule(addresses, true)
            }
            return SingBoxOptions.toJsonTree(rule).toString()
        }

        /** Whether [ports], written as a rule writes them (443, 1000:2000, :1024, 8000:), include [port]. */
        fun portsContain(ports: String, port: Int) = ports.listByLineOrComma().any {
            if (':' in it) {
                val (low, high) = it.split(':', limit = 2)
                port >= (low.toIntOrNull() ?: 0) && port <= (high.toIntOrNull() ?: 65535)
            } else {
                it.toIntOrNull() == port
            }
        }
    }
}
