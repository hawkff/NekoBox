package xyz.nekobyte.nekobox.fmt

import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.validStandaloneEndpoint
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

    private fun encryptedServer(tag: String, endpoint: DnsEndpoint): JSONObject {
        require(validStandaloneEndpoint(endpoint))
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
            put("tls", JSONObject().put("enabled", true).put("server_name", name))
            if (type == "https") {
                // sing-box adds the non-default port to Host, but dials only the literal server.
                put("headers", JSONObject().put("Host", name))
                put("path", uri.rawPath.ifEmpty { "/dns-query" })
            }
        }
    }

    fun build(mode: DnsMode, endpoint: DnsEndpoint, secondary: DnsEndpoint? = null): String {
        require(mode != DnsMode.PROFILE)
        val servers = JSONArray().put(encryptedServer("encrypted", endpoint))
        if (secondary != null) servers.put(encryptedServer("encrypted-secondary", secondary))
        val tun = JSONObject().apply {
            put("type", "tun")
            put("tag", "tun-in")
            put("stack", "gvisor")
            put("mtu", MTU)
            put("address", JSONArray().put("$CLIENT4/30").put("$CLIENT6/126"))
        }
        val rules = JSONArray().put(JSONObject().put("port", 53).put("action", "hijack-dns"))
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
