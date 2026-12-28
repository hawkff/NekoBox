package xyz.nekobyte.nekobox.fmt

import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.dns.DnsEchRole
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsResolverEch
import xyz.nekobyte.nekobox.dns.validStandaloneEndpoint
import xyz.nekobyte.nekobox.ktx.app
import java.net.URI

/** Dedicated virtual addresses, independent of the profile tunnel, FakeIP and overlay routes. */
internal object StandaloneDnsConfig {
    const val CLIENT4 = "192.0.2.1"
    const val SERVER4 = "192.0.2.2"
    const val CLIENT6 = "fd96:3a35:f5ab::1"
    const val SERVER6 = "fd96:3a35:f5ab::2"
    const val MTU = 1500

    fun routes(mode: DnsMode) = when (mode) {
        DnsMode.DNS_ONLY -> listOf(SERVER4 to 32, SERVER6 to 128)
        DnsMode.FULL_LOCAL -> listOf("0.0.0.0" to 0, "::" to 0)
        DnsMode.PROFILE -> error("Not a local tunnel")
    }

    private fun encryptedServer(tag: String, endpoint: DnsEndpoint, binding: DnsResolverEch.Binding?): JSONObject {
        require(validStandaloneEndpoint(endpoint))
        // DNSCrypt sends no server name, and ODoH reaches its target only through the relay's TLS.
        if (endpoint.dnsCrypt || endpoint.oblivious) require(binding == null)
        if (endpoint.dnsCrypt) return JSONObject().put("tag", tag).put("type", "dnscrypt").put("stamp", endpoint.url)
        val relay = endpoint.relay
        if (relay != null) return obliviousServer(tag, endpoint, URI(relay))
        val uri = URI(endpoint.url)
        val type = uri.scheme.lowercase()
        require(type == "https" || type == "tls")
        require(uri.rawQuery == null && uri.rawFragment == null && uri.rawUserInfo == null)
        val name = requireNotNull(uri.host).removeSurrounding("[", "]")
        return JSONObject().apply {
            put("tag", tag)
            put("type", type)
            put("server", endpoint.bootstrap)
            if (uri.port != -1) put("server_port", uri.port)
            val tls = JSONObject().put("enabled", true).put("server_name", name)
            if (binding != null) tls.put("ech", JSONObject().put("enabled", true).put("config", JSONArray(echPem(binding.config))))
            put("tls", tls)
            if (type == "https") {
                // sing-box adds the non-default port to Host, but dials only the literal server.
                put("headers", JSONObject().put("Host", name))
                put("path", uri.rawPath.ifEmpty { "/dns-query" })
            }
        }
    }

    private fun obliviousServer(tag: String, endpoint: DnsEndpoint, relay: URI): JSONObject {
        val target = URI(endpoint.url)
        fun tls(uri: URI) = JSONObject().put("enabled", true).put("server_name", requireNotNull(uri.host).removeSurrounding("[", "]"))
        return JSONObject().apply {
            put("tag", tag)
            put("type", "odoh")
            put("server", requireNotNull(endpoint.relayBootstrap))
            if (relay.port != -1) put("server_port", relay.port)
            put("tls", tls(relay))
            put("path", relay.rawPath.ifEmpty { "/" })
            put("target", JSONObject().put("server", endpoint.bootstrap).put("path", target.rawPath.ifEmpty { "/dns-query" }).put("tls", tls(target)))
        }
    }

    fun build(mode: DnsMode, endpoint: DnsEndpoint, secondary: DnsEndpoint? = null, ech: Map<String, String?> = emptyMap()): String {
        require(mode != DnsMode.PROFILE)
        val primaryEch = DnsResolverEch.binding(DnsEchRole.PRIMARY, endpoint.url, ech[DnsEchRole.PRIMARY.key], endpoint.bootstrap)
        val servers = JSONArray().put(encryptedServer("encrypted", endpoint, primaryEch))
        if (secondary != null) {
            val secondaryEch = DnsResolverEch.binding(DnsEchRole.SECONDARY, secondary.url, ech[DnsEchRole.SECONDARY.key], secondary.bootstrap)
            require(primaryEch == null || secondaryEch != null) { app.getString(R.string.dns_ech_fallback) }
            servers.put(encryptedServer("encrypted-secondary", secondary, secondaryEch))
        }
        val tun = JSONObject().apply {
            put("type", "tun")
            put("tag", "tun-in")
            put("stack", "gvisor")
            put("mtu", MTU)
            put("address", JSONArray().put("$CLIENT4/30").put("$CLIENT6/126"))
        }
        val rules = JSONArray()
        if (mode == DnsMode.FULL_LOCAL) {
            // A socket bound to the previous profile can outlive the handoff to this direct tunnel.
            val sources = JSONArray().put("${VpnService.PRIVATE_VLAN4_CLIENT}/32").put("${VpnService.PRIVATE_VLAN6_CLIENT}/128")
            rules.put(JSONObject().put("source_ip_cidr", sources).put("action", "reject"))
        }
        rules.put(JSONObject().put("port", 53).put("action", "hijack-dns"))
        if (mode == DnsMode.DNS_ONLY) rules.put(JSONObject().put("action", "reject"))
        return JSONObject().apply {
            put("log", JSONObject().put("disabled", true))
            put("inbounds", JSONArray().put(tun))
            put("dns", JSONObject().put("servers", servers).put("final", "encrypted"))
            put("outbounds", JSONArray().put(JSONObject().put("type", "direct").put("tag", "direct")))
            put("route", JSONObject().put("auto_detect_interface", true).put("find_process", true).put("rules", rules).put("final", "direct"))
        }.toString()
    }
}
