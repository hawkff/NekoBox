package xyz.nekobyte.nekobox.fmt

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.SingBoxOptions.CustomSingBoxOption
import xyz.nekobyte.nekobox.SingBoxOptions.Endpoint
import xyz.nekobyte.nekobox.SingBoxOptions.SingBoxOption
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.proxy.config.ConfigBean

private val blockedDialOptions = setOf("detour", "bind_interface", "inet4_bind_address", "inet6_bind_address", "netns", "protect_path")
internal val tunnelEndpointTypes = setOf("openvpn-client", "openconnect", "ikev2-client", "sstp-client", "masque-client", "masque")
internal val nativeXrayTypes = setOf("xray-vless", "xray-vmess", "xray-trojan", "xray-xdrive")

internal fun openConnectHost(server: String) = (if ("://" in server) server else "https://$server").toHttpUrlOrNull()
    ?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null }?.host

internal fun ConfigBean.outboundJson() = if (type == 2) NativeXray.convert(config.orEmpty()) else config.orEmpty()

// The editor checks common mistakes before saving. The core validates protocol options and credentials.
internal fun validTunnelProfile(text: String): Boolean {
    // Leave ordinary sing-box drafts to the existing editor and core parser.
    val json = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return true
    val type = json["type"]?.takeIf { it.isJsonPrimitive }?.asString ?: return true
    if (type !in tunnelEndpointTypes && type != "trusttunnel") return type !in nativeXrayTypes && type != "auto-selector"
    return runCatching { validTunnelFields(type, json) }.getOrDefault(false)
}

private fun validTunnelFields(type: String, json: JsonObject): Boolean {
    fun present(key: String) = json[key]?.let { it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString.isNotBlank() } == true
    if (!present("server") || json["system"]?.asBoolean == true) return false
    if (json.keySet().any { it in blockedDialOptions }) return false
    if (json.has("server_port") && json["server_port"].asString.toIntOrNull() !in 1..65535) return false
    val tls = json.getAsJsonObject("tls")
    if (tls?.get("insecure")?.asBoolean == true || tls?.get("enabled")?.asBoolean == false || tls?.keySet()?.any { it.endsWith("_path") } == true) return false
    val login = present("username") && present("password")
    return when (type) {
        "openconnect" -> openConnectHost(json["server"].asString) != null && json["flavor"]?.asString in setOf("fortinet", "f5", "pulse")
        "openvpn-client" -> json.has("server_port") && (tls?.has("certificate") == true || tls?.has("peer_fingerprint") == true)
        "ikev2-client" -> login
        "sstp-client", "trusttunnel" -> login && tls?.get("enabled")?.asBoolean == true && (type != "trusttunnel" || json.has("server_port"))
        "masque-client" -> (!json.has("version") || json["version"].asInt == 3) && (!json.has("protocol") || json["protocol"].asString == "connect-ip")
        "masque" -> present("private_key") && json.has("address") && tls?.get("enabled")?.asBoolean == true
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
    val kind = raw["type"] as? String
    if (kind !in tunnelEndpointTypes && kind != "trusttunnel") return option
    require(validTunnelProfile(text) && customOutboundJson.isNullOrBlank()) { app.getString(R.string.client_endpoint_invalid) }
    if (kind == "trusttunnel") return option
    require(first) { app.getString(R.string.client_endpoint_first) }
    return Endpoint().apply { _hack_config_map.putAll(raw) }
}
