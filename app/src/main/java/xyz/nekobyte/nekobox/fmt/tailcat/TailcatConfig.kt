package xyz.nekobyte.nekobox.fmt.tailcat

import android.os.Build
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.SingBoxOptions.DNSRule_DefaultOptions
import xyz.nekobyte.nekobox.SingBoxOptions.Rule_DefaultOptions

/**
 * The Tailcat parts of a generated configuration: the sidecar's stdin line and socket names (I1, I3), the rules of the
 * app boundary (I7), and the check that custom JSON left that boundary as built.
 *
 * The boundary is connection authorization by UID. Every app gets the same answer for [TailcatBean.SERVER_NAME]: the
 * reserved FakeIP address for one family ([serverDnsRules]), an empty answer for every other query type, and REFUSED
 * for every other name under [RESERVED_SUFFIX] ([reservedDnsRule]); Android's resolver cache is shared by all apps, so
 * an answer for one app is an answer for all. A connection reaches a Tailcat outbound only from the tunnel inbound and
 * only from a UID of the profile's apps ([serverRule], or a rewritten route rule), and every permit names at least one
 * UID: the core matches everyone on an empty user_id. Everything else under the suffix is rejected
 * ([reservedRouteRule]) before and after sniffing, so no user rule sees such a name.
 */
object TailcatConfig {
    const val TUN_INBOUND = "tun-in"
    const val RESERVED_SUFFIX = ".tailcat"

    // The core's DNS endpoint for the sidecar's own lookups: a direct server that never goes through the DNS rules.
    const val DNS_SERVER = "dns-direct"

    // The FakeIP server D1 answers from.
    const val FAKE_DNS_SERVER = "dns-fake"

    /** Returned by [boundaryBreak] when what custom JSON changed is not one profile's: the reserved rules or the tunnel. */
    const val RESERVED = ""

    /**
     * Why no Tailcat profile serves its apps here, as a string resource; null when they can be served. Only the VPN tells
     * apps apart, and before Android 10 the core finds a connection's app in procfs by its local address alone, which
     * two connections can share.
     */
    fun unservedReason(vpn: Boolean): Int? = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> R.string.tailcat_needs_android_10
        !vpn -> R.string.tailcat_needs_vpn
        else -> null
    }

    class Sockets(val socket: String, val dnsSocket: String)

    // Names directly in tailcat/, as the sidecar and the libcore outbound require (letters, digits, '.', '-', at most
    // 64, not ending in .lock). The same for every build of a profile: a test's path fingerprint must match the VPN's,
    // and each socket's path lock keeps two binders of one name apart.
    fun sockets(profileId: Long) = Sockets("tailcat/$profileId.sock", "tailcat/$profileId.dns.sock")

    /**
     * The outbound tag of profile [profileId], from its id and outside hostname syntax (a space and '#'): a name, or a
     * host a rule matches, could equal a string the boundary's rules or a user rule hold (reject, A, server.tailcat,
     * tun-in, tailcat-12), which the verifier would read as a reference to the profile. The Connections screen shows it.
     */
    fun tag(profileId: Long) = "Tailcat #$profileId"

    /** The sidecar's config line (I1 `run`). It holds the address and the device key: memory only. */
    fun stdinConfig(bean: TailcatBean, sockets: Sockets): String = JsonObject().apply {
        addProperty("v", 1)
        addProperty("address", bean.address.orEmpty())
        addProperty("client_key", bean.clientPrivateKey.orEmpty())
        addProperty("derp_map_url", bean.derpMapUrl.orEmpty())
        addProperty("exit_node", bean.exitNode == true)
        addProperty("exit_dns", bean.exitDns.orEmpty())
        addProperty("socket", sockets.socket)
        addProperty("dns_socket", sockets.dnsSocket)
    }.toString()

    private val PUBLIC_KEY = Regex("nodekey:([0-9a-f]{64})")

    /** Whether the saved key can run: none, or one whose public key ingestion derived. */
    fun keyUsable(bean: TailcatBean) = bean.clientPrivateKey.isNullOrEmpty() || PUBLIC_KEY.matches(bean.clientPublicKey.orEmpty())

    /** The lease name of the saved key ([TailcatIdentity.leaseName]), null without one; only for a [keyUsable] key. */
    fun identity(bean: TailcatBean) = if (bean.clientPrivateKey.isNullOrEmpty()) null else TailcatIdentity.leaseName(bean.clientPublicKey.orEmpty())

    /** The UID a package runs under, as the route rules take it: none below 1000, which no app has. */
    fun appUid(packageMap: Map<String, Int>, packageName: String) = packageMap[packageName]?.takeIf { it >= 1000 }

    /**
     * Whether a config built with [uids] (package -> UID, null when it was not installed) grants anything else now:
     * Android gives a freed UID to the next app it installs, so a running config must be rebuilt when one changed.
     */
    fun grantsStale(uids: Map<String, Int?>, packageMap: Map<String, Int>) = uids.any { (packageName, uid) -> appUid(packageMap, packageName) != uid }

    /** The first of [apps] that [other] lists too, by name or by the UID it runs under, or null. */
    fun sharedApp(apps: Collection<String>, other: Collection<String>, packageMap: Map<String, Int>): String? {
        val uids = other.mapNotNull { appUid(packageMap, it) }.toSet()
        return apps.firstOrNull { it in other || appUid(packageMap, it) in uids }
    }

    /**
     * Who may use which profile. [byProfile]: profile id -> the UIDs it serves, only profiles that serve one. [uids]:
     * package -> the UID read for it, null when not installed. [conflicts]: a package whose UID another profile lists
     * too, dropped from both, with the profile that lists it first. [keyUnusable]: profiles left out for their key.
     */
    class Grants(val byProfile: Map<Long, List<Int>>, val uids: Map<String, Int?>, val conflicts: List<Pair<String, Long>>, val keyUnusable: List<Long>)

    /**
     * The grants of [profiles] (id and bean, in id order) with the UIDs of [packageMap]. A UID in two profiles' lists
     * would leave open which computer server.tailcat is for that app, so it is dropped from both. The config builder
     * and the Route tester both read them here.
     */
    fun grants(profiles: List<Pair<Long, TailcatBean>>, packageMap: Map<String, Int>): Grants {
        val uids = LinkedHashMap<String, Int?>()
        val apps = profiles.associate { (id, bean) -> id to bean.apps.orEmpty() }
        val wanted = apps.mapValues { (_, list) -> list.mapNotNull { app -> appUid(packageMap, app).also { uids[app] = it } }.distinct() }
        val owners = wanted.entries.flatMap { (id, list) -> list.map { it to id } }.groupBy({ it.first }, { it.second })
        val conflicts = owners.filterValues { it.size > 1 }.map { (uid, ids) -> apps.getValue(ids[1]).first { appUid(packageMap, it) == uid } to ids[0] }
        val keyUnusable = profiles.filter { (_, bean) -> !keyUsable(bean) }.map { it.first }
        val byProfile = wanted.filterKeys { it !in keyUnusable }.mapValues { (_, list) -> list.filter { owners.getValue(it).size == 1 } }.filterValues { it.isNotEmpty() }
        return Grants(byProfile, uids, conflicts, keyUnusable)
    }

    /**
     * Whether the VPN routes the IPv6 FakeIP range of server.tailcat itself: only in IPv6-only mode, where the range
     * lies outside 2000::/3, while a profile has grants. The config builder hands it to VpnService then, and the Route
     * tester asks the same.
     */
    fun routesFakeIp6(granted: Boolean, ipv6Only: Boolean) = granted && ipv6Only

    /** B1: the profile's own name, for its apps, from the tunnel. */
    fun serverRule(tag: String, uids: List<Int>) = Rule_DefaultOptions().apply {
        inbound = listOf(TUN_INBOUND)
        user_id = uids
        domain = listOf(TailcatBean.SERVER_NAME)
        outbound = tag
    }

    /** B2 (right after hijack-dns) and B3 (after sniffing and resolving): the rest of the reserved suffix. */
    fun reservedRouteRule() = Rule_DefaultOptions().apply {
        domain_suffix = listOf(RESERVED_SUFFIX)
        action = "reject"
    }

    /** D1 and D2: the reserved FakeIP address in [queryType] (A, or AAAA in IPv6-only mode), every other type empty. */
    fun serverDnsRules(queryType: String) = listOf(
        DNSRule_DefaultOptions().apply {
            inbound = listOf(TUN_INBOUND)
            domain = listOf(TailcatBean.SERVER_NAME)
            query_type = listOf(queryType)
            server = FAKE_DNS_SERVER
            disable_cache = true
        },
        DNSRule_DefaultOptions().apply {
            domain = listOf(TailcatBean.SERVER_NAME)
            action = "predefined"
            rcode = "NOERROR"
        },
    )

    /** D3: no other name under the reserved suffix reaches a resolver. */
    fun reservedDnsRule() = DNSRule_DefaultOptions().apply {
        domain_suffix = listOf(RESERVED_SUFFIX)
        action = "predefined"
        rcode = "REFUSED"
    }

    /**
     * [element] with every name as the core reads it: the core matches names without regard to case, so each is in
     * lower case here. Null when a name is outside ASCII, which the core folds by Unicode's rules, or two names of one
     * object fold together, which leaves open which one the core takes. Every check reads the trees this makes.
     */
    internal fun normalized(element: JsonElement): JsonElement? = when (element) {
        is JsonObject -> JsonObject().also { folded ->
            for ((name, value) in element.entrySet()) {
                if (name.any { it.code >= 128 }) return null
                val lower = name.lowercase()
                if (folded.has(lower)) return null
                folded.add(lower, normalized(value) ?: return null)
            }
        }

        is JsonArray -> JsonArray().also { list -> element.forEach { list.add(normalized(it) ?: return null) } }

        else -> element
    }

    // A member of a tree as written, by the names the core reads, one level each: the original of what [normalized]
    // made, which has one spelling for each.
    private fun JsonElement?.at(vararg names: String): JsonElement? = names.fold(this) { element, name ->
        (element as? JsonObject)?.entrySet()?.firstOrNull { it.key.lowercase() == name }?.value
    }

    // The tag of an item as written, as the core reads it.
    private fun tagOf(item: JsonElement) = normalized(item)?.fields()?.text("tag")

    // An object of a [normalized] tree by its names; null for anything else.
    private fun JsonElement?.fields(): Map<String, JsonElement>? = (this as? JsonObject)?.entrySet()?.associate { it.key to it.value }

    private fun Map<String, JsonElement>.text(name: String) = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.asString

    // A list option, which the core also takes as a single value; null when it is neither.
    private fun listable(element: JsonElement?): List<JsonElement>? = when (element) {
        null, is JsonNull -> emptyList()
        is JsonArray -> element.toList()
        is JsonPrimitive -> listOf(element)
        else -> null
    }

    private fun objects(element: JsonElement?) = listable(element)?.map { it.fields() }

    // A permit as the boundary allows it: a plain rule, not inverted, from the tunnel alone, for some of [uids].
    private fun permits(rule: Map<String, JsonElement>, uids: Set<Int>): Boolean {
        val users = listable(rule["user_id"]) ?: return false
        return (rule["type"] == null || rule.text("type") == "default") &&
            (rule["invert"] == null || rule["invert"] == JsonPrimitive(false)) &&
            (rule["action"] == null || rule.text("action") == "route") &&
            listable(rule["inbound"]) == listOf(JsonPrimitive(TUN_INBOUND)) &&
            users.isNotEmpty() &&
            users.all { (it as? JsonPrimitive)?.takeIf { value -> value.isNumber }?.asDouble?.let { value -> value % 1.0 == 0.0 && value.toInt() in uids } == true }
    }

    private fun JsonObject.each(name: String, action: (JsonObject) -> Unit) = (get(name) as? JsonArray)?.forEach { (it as? JsonObject)?.let(action) }

    private fun strings(element: JsonElement?): Sequence<String> = when (element) {
        is JsonObject -> element.entrySet().asSequence().flatMap { strings(it.value) }
        is JsonArray -> element.asSequence().flatMap { strings(it) }
        is JsonPrimitive -> if (element.isString) sequenceOf(element.asString) else emptySequence()
        else -> emptySequence()
    }

    private val RESOLVERS = setOf("domain_resolver", "default_domain_resolver")

    // Resolvers name DNS servers, wherever they are.
    private fun dropResolvers(element: JsonElement?) {
        when (element) {
            is JsonObject -> {
                element.keySet().filter { it in RESOLVERS }.forEach { element.remove(it) }
                element.entrySet().forEach { dropResolvers(it.value) }
            }

            is JsonArray -> element.forEach { dropResolvers(it) }

            else -> {}
        }
    }

    /**
     * The first Tailcat tag of [permits] that [config], a [normalized] tree, names anywhere but in the outbounds built for it ([generated]),
     * as the outbound of a permit for its UIDs, or as the detour of a DNS server of [dnsPermits] dialed through it: a
     * dialer's detour, a group's member, a default or any other option would send something there past the permits.
     * The fields that name DNS servers, a server's own tag among them, are left out: those are names of another kind.
     */
    private fun tailcatNamedOutside(config: JsonObject, generated: List<JsonObject>, permits: Map<String, Set<Int>>, dnsPermits: Map<String, String>): String? {
        val rest = config.deepCopy()
        for (name in listOf("outbounds", "endpoints")) {
            val list = rest[name] as? JsonArray ?: continue
            rest.add(name, JsonArray().apply { list.filter { item -> generated.none { it == item } }.forEach(::add) })
        }
        val route = rest["route"] as JsonObject
        route.each("rules") { rule ->
            val fields = rule.fields()!!
            val tag = fields.text("outbound")
            if (tag != null && tag in permits && permits(fields, permits.getValue(tag))) rule.remove("outbound")
            // A resolve action's server.
            rule.remove("server")
        }
        val dns = rest["dns"] as JsonObject
        dns.each("servers") { server ->
            val fields = server.fields()!!
            val detour = fields.text("detour")
            if (detour != null && detour in permits && dnsPermits[fields.text("tag")] == detour) server.remove("detour")
            server.remove("tag")
        }
        dns.each("rules") { it.remove("server") }
        dns.remove("final")
        dropResolvers(rest)
        return strings(rest).firstOrNull { it in permits }
    }

    // The rule sets a built rule, or a rule of a logical one, matches by.
    private fun ruleSetTags(rule: JsonElement): List<String> {
        val obj = rule as? JsonObject ?: return emptyList()
        return listable(obj["rule_set"]).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.asString } +
            (obj["rules"] as? JsonArray)?.flatMap { ruleSetTags(it) }.orEmpty()
    }

    // The DNS servers resolvers name anywhere in [element]: a resolver is a server's tag or an object with one, "" for
    // one that names none, null for one that cannot be read.
    private fun resolverServers(element: JsonElement?): Sequence<String?> = when (element) {
        is JsonObject -> element.entrySet().asSequence().flatMap { (key, value) ->
            if (key in RESOLVERS) {
                val server = when (value) {
                    is JsonNull -> JsonPrimitive("")
                    is JsonObject -> value.fields()?.let { it["server"] ?: JsonPrimitive("") }
                    else -> value
                }
                sequenceOf((server as? JsonPrimitive)?.takeIf { it.isString }?.asString)
            } else {
                resolverServers(value)
            }
        }

        is JsonArray -> element.asSequence().flatMap { resolverServers(it) }

        else -> emptySequence()
    }

    /**
     * What custom JSON broke in [finalTree], the finished tree, of the boundary built in [builtTree], the same tree
     * before custom JSON was merged in. Options and items are found in copies [normalized], but what must be as built
     * is compared as written: names of data, such as interface names, are matched by the core as they are. Null
     * when nothing; the Tailcat tag a broken permit or
     * reference concerns; [RESERVED] otherwise, also when a tree cannot be read so. The first [routeHead] route rules (hijack-dns, B1, B2, sniffing and resolving, B3, and through the
     * last permit or refusal made of a user rule that names a Tailcat profile) and [dnsHead] DNS
     * rules (the D block) must be as built, and so must the rule sets those route rules match by and the tunnel
     * inbound. The outbounds of type tailcat are exactly
     * [builtOutbounds], the ones built for Tailcat profiles, each once and as built; while [permits] has any, no other. Every
     * route rule to a Tailcat tag of [permits] (tag -> its UIDs), and every DNS rule to a DNS server of [dnsPermits]
     * (server tag -> the Tailcat tag it is dialed through), must be a permit for some of those UIDs; no other field that
     * names DNS servers may name such a server, and nothing else may name a Tailcat tag ([tailcatNamedOutside]). While [permits]
     * has any, route.final and dns.final are named, and neither is Tailcat's, and [FAKE_DNS_SERVER] is as built.
     */
    fun boundaryBreak(finalTree: JsonObject, builtTree: JsonObject, routeHead: Int, dnsHead: Int, builtOutbounds: List<JsonObject>, permits: Map<String, Set<Int>>, dnsPermits: Map<String, String>): String? {
        val config = normalized(finalTree) as? JsonObject ?: return RESERVED
        // Per-rule and per-hop custom JSON is part of the tree as built, in whatever case it was written.
        val built = normalized(builtTree) as? JsonObject ?: return RESERVED
        val generated = builtOutbounds.map { normalized(it) as? JsonObject ?: return RESERVED }
        val root = config.fields() ?: return RESERVED
        val route = root["route"].fields() ?: return RESERVED
        val dns = root["dns"].fields() ?: return RESERVED
        val builtRoute = built["route"].asJsonObject
        fun headAsBuilt(final: JsonElement?, asBuilt: JsonElement?, size: Int): Boolean {
            val list = final as? JsonArray ?: return false
            val builtList = asBuilt as JsonArray
            return list.size() >= size && (0 until size).all { list[it] == builtList[it] }
        }
        if (!headAsBuilt(finalTree.at("route", "rules"), builtTree.at("route", "rules"), routeHead) || !headAsBuilt(finalTree.at("dns", "rules"), builtTree.at("dns", "rules"), dnsHead)) return RESERVED
        // The rule sets those rules match by are defined apart from them: a changed definition would change what a
        // permit sends or a refusal refuses. Each is defined once and as built.
        val builtSets = listable(builtTree.at("route", "rule_set")).orEmpty()
        val sets = listable(finalTree.at("route", "rule_set")) ?: return RESERVED
        for (tag in (0 until routeHead).flatMap { ruleSetTags(builtRoute["rules"].asJsonArray[it]) }.toSet()) {
            if (sets.filter { tagOf(it) == tag } != builtSets.filter { tagOf(it) == tag }) return RESERVED
        }

        val inbounds = objects(root["inbounds"]) ?: return RESERVED
        if (inbounds.any { it == null }) return RESERVED
        val builtTun = listable(builtTree.at("inbounds")).orEmpty().filter { tagOf(it) == TUN_INBOUND }
        val tun = listable(finalTree.at("inbounds")).orEmpty().filter { tagOf(it) == TUN_INBOUND }
        if (tun != builtTun) return RESERVED

        val items = (objects(root["outbounds"]) ?: return RESERVED) + (objects(root["endpoints"]) ?: return RESERVED)
        if (items.any { it == null }) return RESERVED
        val tailcat = (listable(finalTree.at("outbounds")).orEmpty() + listable(finalTree.at("endpoints")).orEmpty())
            .filter { normalized(it)?.fields()?.text("type")?.equals("tailcat", ignoreCase = true) == true }
        builtOutbounds.firstOrNull { item -> tailcat.count { it == item } != 1 }?.let { return tagOf(it) ?: RESERVED }
        // A hand-written one, which debug builds take, would reach a running sidecar past every permit.
        if (permits.isNotEmpty() && tailcat.size != generated.size) return RESERVED
        permits.keys.firstOrNull { tag -> items.count { it!!.text("tag") == tag } != 1 }?.let { return it }
        // Without a default named the core takes the first outbound and the first DNS server, which can be Tailcat's or
        // one dialed through it: every app's unmatched traffic or lookups would go there.
        if (permits.isNotEmpty()) {
            val routeFinal = route.text("final")
            if (routeFinal.isNullOrEmpty()) return RESERVED
            if (routeFinal in permits) return routeFinal
            val dnsFinal = dns.text("final")
            if (dnsFinal.isNullOrEmpty()) return RESERVED
            dnsPermits[dnsFinal]?.let { return it }
            // D1's server, once and as built: another would forward server.tailcat upstream or answer from a range the
            // VPN does not route.
            val builtFake = listable(builtTree.at("dns", "servers")).orEmpty().filter { tagOf(it) == FAKE_DNS_SERVER }
            val fake = listable(finalTree.at("dns", "servers")).orEmpty().filter { tagOf(it) == FAKE_DNS_SERVER }
            if (builtFake.size != 1 || fake != builtFake) return RESERVED
        }

        if (objects(route["rules"])?.all { it != null } != true || objects(dns["servers"])?.all { it != null } != true) return RESERVED
        tailcatNamedOutside(config, generated, permits, dnsPermits)?.let { return it }
        // What uses a DNS server dialed through a profile: DNS rules and resolve actions by their server, dns.final
        // (checked above) and resolvers anywhere. Only permits for the profile's UIDs may.
        val dnsRules = objects(dns["rules"])?.takeIf { rules -> rules.all { it != null } } ?: return RESERVED
        val servers = objects(dns["servers"])!!
        val routeRules = objects(route["rules"])!!
        val resolved = resolverServers(config).toSet()
        if (dnsPermits.isNotEmpty() && null in resolved) return RESERVED
        for ((serverTag, tag) in dnsPermits) {
            if (servers.count { it!!.text("tag") == serverTag } != 1) return tag
            if (dnsRules.any { it!!.text("server") == serverTag && !permits(it, permits[tag].orEmpty()) }) return tag
            if (routeRules.any { it!!.text("server") == serverTag } || serverTag in resolved) return tag
        }
        return null
    }
}
