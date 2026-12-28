package xyz.nekobyte.nekobox.fmt

import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.SingBoxOptions.CustomSingBoxOption
import xyz.nekobyte.nekobox.SingBoxOptions.Endpoint
import xyz.nekobyte.nekobox.SingBoxOptions.SingBoxOption
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.utils.JavaUtil.gson
import xyz.nekobyte.nekobox.utils.Util

private val blockedDialOptions = setOf("detour", "bind_interface", "inet4_bind_address", "inet6_bind_address", "netns", "protect_path")
internal val tunnelEndpointTypes = setOf("openvpn-client", "openconnect", "ikev2-client", "sstp-client", "masque-client", "masque")
internal val nativeXrayTypes = setOf("xray-vless", "xray-vmess", "xray-trojan", "xray-xdrive")

internal fun openConnectHost(server: String) = (if ("://" in server) server else "https://$server").toHttpUrlOrNull()
    ?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null }?.host

internal fun ConfigBean.outboundJson() = if (type == 2) NativeXray.convert(config.orEmpty()) else config.orEmpty()

// The editor checks common mistakes before saving. The core validates protocol options and credentials.
internal fun validTunnelProfile(text: String, customOutboundJson: String? = null): Boolean {
    // Leave ordinary sing-box drafts to the existing editor and core parser.
    val option = CustomSingBoxOption(text)
    val raw = runCatching { option.getBasicMap() }.getOrNull() ?: return true
    val type = raw["type"] as? String ?: return true
    if (type !in tunnelEndpointTypes && type != "trusttunnel") {
        if (type in nativeXrayTypes || type == "auto-selector") return false
        if (customOutboundJson.isNullOrBlank()) return true
        return runCatching { CustomSingBoxOption(customOutboundJson).getBasicMap()["type"] }.getOrNull() != "trusttunnel"
    }
    return option.validateTunnel(type, raw, customOutboundJson)
}

private fun CustomSingBoxOption.validateTunnel(type: String, raw: MutableMap<String, Any?>, custom: String?): Boolean = runCatching {
    if (type == "trusttunnel") {
        // An empty user detour must not replace the next hop assigned by the chain builder.
        if ("detour" in raw) {
            if (raw.remove("detour") != "") return false
            config = gson.toJson(raw)
        }
        _hack_custom_config = ""
        if (!custom.isNullOrBlank()) {
            val overrides = JsonParser.parseString(custom).asJsonObject
            if (overrides.has("detour") && overrides.remove("detour") != JsonPrimitive("")) return false
            if (overrides.size() > 0) {
                val patch = overrides.toString()
                Util.mergeJSON(raw, patch)
                _hack_custom_config = patch
            }
        }
        if (raw["type"] != type || !validTrustTunnelOptions(raw)) return false
    } else if (!custom.isNullOrBlank() || raw.keys.any { it in blockedDialOptions }) {
        return false
    }
    validTunnelFields(type, raw)
}.getOrDefault(false)

// The core matches option names without regard to case. Do not allow a second spelling to bypass a check.
private fun Map<*, *>.canonicalKeys() = keys.all { it is String && it.all { c -> c.code < 128 && !c.isUpperCase() } }

private fun validTrustTunnelOptions(raw: Map<String, Any?>) = raw.all { (key, value) ->
    when (key) {
        "detour", "inet4_bind_address", "inet6_bind_address", "network_strategy" -> false
        "bind_interface", "netns", "protect_path" -> value == ""
        "bind_address_no_port" -> value == false
        "udp_bind_port", "routing_mark" -> value == 0L
        "network_type", "fallback_network_type" -> value is List<*> && value.isEmpty()
        else -> true
    }
}

private fun validTunnelFields(type: String, json: Map<String, Any?>): Boolean {
    fun present(key: String) = !(json[key] as? String).isNullOrBlank()
    if (!json.canonicalKeys() || !present("server") || json.getOrDefault("system", false) != false) return false
    if ("server_port" in json && (json["server_port"] as? Long) !in 1L..65535L) return false
    val tls = json["tls"] as? Map<*, *>
    if ("tls" in json && tls == null) return false
    if (tls != null) {
        if (!tls.canonicalKeys() || ("insecure" in tls && tls["insecure"] != false) || ("enabled" in tls && tls["enabled"] != true)) return false
        if (tls.any { (key, value) -> key.toString().endsWith("_path") && (type != "trusttunnel" || value != "") }) return false
        if (type == "trusttunnel" && "ech" in tls) {
            val ech = tls["ech"] as? Map<*, *> ?: return false
            if (!ech.canonicalKeys() || ("config_path" in ech && ech["config_path"] != "")) return false
        }
    }
    val login = present("username") && present("password")
    return when (type) {
        "openconnect" -> openConnectHost(json["server"] as String) != null && json["flavor"] in setOf("fortinet", "f5", "pulse")

        "openvpn-client" -> "server_port" in json && tls != null && ("certificate" in tls || "peer_fingerprint" in tls)

        "ikev2-client" -> login

        "sstp-client", "trusttunnel" -> login && tls?.get("enabled") == true && (type != "trusttunnel" || "server_port" in json)

        "masque-client" -> {
            val version = json.getOrDefault("version", 0L)
            val protocol = json.getOrDefault("protocol", "")
            (version == 0L || version == 3L) && (protocol == "" || protocol == "connect-ip")
        }

        "masque" -> present("private_key") && "address" in json && tls?.get("enabled") == true

        else -> false
    }
}

internal fun ConfigBean.configuredHop(first: Boolean, customRoot: Boolean): SingBoxOption {
    val text = outboundJson()
    val option = CustomSingBoxOption(text)
    if (type == 2) {
        require(!customRoot && customConfigJson.isNullOrBlank() && customOutboundJson.isNullOrBlank()) { app.getString(R.string.native_xray_invalid) }
        return option
    }
    val raw = option.getBasicMap()
    val kind = raw["type"] as? String ?: return option
    if (kind !in tunnelEndpointTypes && kind != "trusttunnel") return option
    require(option.validateTunnel(kind, raw, customOutboundJson)) { app.getString(R.string.client_endpoint_invalid) }
    if (kind == "trusttunnel") return option
    require(first) { app.getString(R.string.client_endpoint_first) }
    return Endpoint().apply { _hack_config_map.putAll(raw) }
}
