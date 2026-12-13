package xyz.nekobyte.nekobox.fmt.hysteria

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import xyz.nekobyte.nekobox.SingBoxOptions
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.canonicalEchConfig
import xyz.nekobyte.nekobox.fmt.echPem
import xyz.nekobyte.nekobox.ktx.*
import xyz.nekobyte.nekobox.proxy.config.ConfigBean

fun AbstractBean.isHysteria1(): Boolean = when (this) {
    is HysteriaBean -> protocolVersion == 1
    is ConfigBean -> type == 1 && runCatching { JSONObject(config!!).optString("type") == "hysteria" }.getOrDefault(false)
    else -> false
}

// hysteria2://[auth@]hostname[:port]/?[key=value]&[key=value]...
fun parseHysteria2(url: String): HysteriaBean {
    val link = url
        .replace("hysteria2://", "https://")
        .replace("hy2://", "https://")
        .toHttpUrlOrNull() ?: error("invalid hysteria link $url")
    return HysteriaBean().apply {
        protocolVersion = 2
        serverAddress = link.host
        serverPorts = link.port.toString()
        authPayload = if (link.password.isNotBlank()) {
            link.username + ":" + link.password
        } else {
            link.username
        }
        name = link.fragment

        link.queryParameter("mport")?.also {
            serverPorts = it
        }
        link.queryParameter("sni")?.also {
            sni = it
        }
        link.queryParameter("insecure")?.also {
            allowInsecure = it == "1" || it == "true"
        }
        link.queryParameterPreservingPlus("ech")?.also {
            echConfig = canonicalEchConfig(it)
            enableECH = true
        }
//        link.queryParameter("upmbps")?.also {
//            uploadMbps = it.toIntOrNull() ?: uploadMbps
//        }
//        link.queryParameter("downmbps")?.also {
//            downloadMbps = it.toIntOrNull() ?: downloadMbps
//        }
        link.queryParameter("obfs-password")?.also {
            obfuscation = it
        }
        // obfs type: salamander (default when password present) or gecko.
        link.queryParameter("obfs")?.also {
            hysteria2ObfsType = when (it.lowercase()) {
                "gecko" -> HysteriaBean.OBFS_GECKO
                "salamander" -> HysteriaBean.OBFS_SALAMANDER
                else -> HysteriaBean.OBFS_NONE
            }
        }
        // v2rayN and 3x-ui spell the gecko bounds minPacketSize/maxPacketSize.
        (link.queryParameter("obfs-min-packet-size") ?: link.queryParameter("minPacketSize"))?.toIntOrNull()?.also {
            geckoMinPacketSize = it
        }
        (link.queryParameter("obfs-max-packet-size") ?: link.queryParameter("maxPacketSize"))?.toIntOrNull()?.also {
            geckoMaxPacketSize = it
        }
        // A certificate pin has no counterpart here; without it the link would trust any
        // certificate that insecure=1 lets through, so such a link is refused.
        require(link.queryParameter("pinSHA256").isNullOrBlank()) { "unsupported certificate pin" }
    }
}

fun HysteriaBean.toUri(): String {
    var un = ""
    var pw = ""
    if (protocolVersion == 2) {
        if (authPayload!!.contains(":")) {
            un = authPayload!!.substringBefore(":")
            pw = authPayload!!.substringAfter(":")
        } else {
            un = authPayload!!
        }
    }
    //
    val builder = linkBuilder()
        .host(serverAddress!!)
        .port(getFirstPort(serverPorts!!))
        .username(un)
        .password(pw)
    if (isMultiPort(displayAddress())) {
        builder.addQueryParameter("mport", serverPorts)
    }
    if (name!!.isNotBlank()) {
        builder.encodedFragment(name!!.urlSafe())
    }
    if (allowInsecure!!) {
        builder.addQueryParameter("insecure", "1")
    }
    if (protocolVersion == 1) {
        if (sni!!.isNotBlank()) {
            builder.addQueryParameter("peer", sni)
        }
        if (authPayload!!.isNotBlank()) {
            builder.addQueryParameter("auth", authPayload)
        }
        builder.addQueryParameter("upmbps", "$uploadMbps")
        builder.addQueryParameter("downmbps", "$downloadMbps")
        if (alpn!!.isNotBlank()) {
            builder.addQueryParameter("alpn", alpn)
        }
        if (obfuscation!!.isNotBlank()) {
            builder.addQueryParameter("obfs", "xplus")
            builder.addQueryParameter("obfsParam", obfuscation)
        }
        when (protocol) {
            HysteriaBean.PROTOCOL_FAKETCP -> {
                builder.addQueryParameter("protocol", "faketcp")
            }

            HysteriaBean.PROTOCOL_WECHAT_VIDEO -> {
                builder.addQueryParameter("protocol", "wechat-video")
            }
        }
    } else {
        if (sni!!.isNotBlank()) {
            builder.addQueryParameter("sni", sni)
        }
        if (enableECH == true) {
            builder.addQueryParameter("ech", canonicalEchConfig(echConfig))
        }
        if (obfuscation!!.isNotBlank() && hysteria2ObfsType != HysteriaBean.OBFS_NONE) {
            when (hysteria2ObfsType) {
                HysteriaBean.OBFS_GECKO -> {
                    builder.addQueryParameter("obfs", "gecko")
                    builder.addQueryParameter("obfs-password", obfuscation)
                    builder.addQueryParameter("obfs-min-packet-size", geckoMinPacketSize.toString())
                    builder.addQueryParameter("obfs-max-packet-size", geckoMaxPacketSize.toString())
                }

                else -> {
                    builder.addQueryParameter("obfs", "salamander")
                    builder.addQueryParameter("obfs-password", obfuscation)
                }
            }
        }
    }
    return builder.toLink(if (protocolVersion == 2) "hy2" else "hysteria")
}

/**
 * Parse a Hysteria 2 client config in JSON (or Clash/Mihomo-style) form into a HysteriaBean.
 *
 * Mirrors the official HY2 client config schema and the parseHysteria2(url) field mapping:
 *   server: "host:port"            -> serverAddress / serverPorts
 *   auth: "<string>"               -> authPayload (string type)
 *   tls: { sni, insecure, ech }    -> sni / allowInsecure / explicit ECH config
 *   obfs: { type, salamander|gecko: { password, minPacketSize, maxPacketSize } } -> obfs fields
 *   bandwidth: { up, down }        -> uploadMbps / downloadMbps (Mbps ints when numeric)
 */
fun JSONObject.parseHysteria2Json(): HysteriaBean = HysteriaBean().apply {
    protocolVersion = 2
    val server = optString("server")
    // Only split off a port when there's an explicit one. A bare host or an IPv6 literal
    // without a port must keep the whole string as the address (default port 443),
    // matching parseHysteria2(url)'s HttpUrl behavior.
    val lastColon = server.lastIndexOf(':')
    val portPart = if (lastColon >= 0) server.substring(lastColon + 1) else ""
    if (lastColon >= 0 && portPart.toIntOrNull() != null && !server.endsWith("]")) {
        serverAddress = server.substring(0, lastColon)
        serverPorts = portPart
    } else {
        serverAddress = server
        serverPorts = "443"
    }
    getStr("auth")?.also {
        authPayloadType = HysteriaBean.TYPE_STRING
        authPayload = it
    }
    // tls block (sni / insecure / Hysteria 2.10 ECH config list).
    optJSONObject("tls")?.also { tls ->
        require(tls.getStr("pinSHA256") == null) { "unsupported certificate pin" }
        tls.getStr("sni")?.also { sni = it }
        tls.getBool("insecure")?.also { allowInsecure = it }
        tls.getStr("ech")?.also {
            echConfig = canonicalEchConfig(it)
            enableECH = true
        }
    }
    // obfs block: { type: "salamander"|"gecko", salamander: { password }, gecko: {...} }.
    optJSONObject("obfs")?.also { obfs ->
        when (obfs.getStr("type")?.lowercase()) {
            "gecko" -> {
                hysteria2ObfsType = HysteriaBean.OBFS_GECKO
                obfs.optJSONObject("gecko")?.also { g ->
                    g.getStr("password")?.also { obfuscation = it }
                    g.getIntNya("min_packet_size")?.also { geckoMinPacketSize = it }
                    g.getIntNya("max_packet_size")?.also { geckoMaxPacketSize = it }
                }
            }

            "salamander" -> {
                hysteria2ObfsType = HysteriaBean.OBFS_SALAMANDER
                obfs.optJSONObject("salamander")?.getStr("password")?.also { obfuscation = it }
            }

            else -> hysteria2ObfsType = HysteriaBean.OBFS_NONE
        }
    }
    // bandwidth block: accept a bare integer (Mbps) or a unit-suffixed string ("100 mbps",
    // "1 gbps"), normalizing to Mbps. HY2 configs commonly use the string form.
    optJSONObject("bandwidth")?.also { bw ->
        parseBandwidthMbps(bw, "up")?.also { uploadMbps = it }
        parseBandwidthMbps(bw, "down")?.also { downloadMbps = it }
    }
    name = optString("name").takeIf { it.isNotBlank() }
}

/** Read a HY2 bandwidth value as Mbps: a bare int, or a unit-suffixed string (bps/kbps/mbps/gbps/tbps). */
private fun parseBandwidthMbps(obj: JSONObject, key: String): Int? {
    obj.getIntNya(key)?.let { return it }
    val raw = obj.getStr(key)?.trim()?.lowercase() ?: return null
    val match = Regex("""^(\d+(?:\.\d+)?)\s*([a-z]*)$""").matchEntire(raw) ?: return null
    val value = match.groupValues[1].toDoubleOrNull() ?: return null
    val mbps = when (match.groupValues[2]) {
        "", "mbps", "m" -> value
        "bps", "b" -> value / 1_000_000.0
        "kbps", "k" -> value / 1_000.0
        "gbps", "g" -> value * 1_000.0
        "tbps", "t" -> value * 1_000_000.0
        else -> return null
    }
    return mbps.toInt().coerceAtLeast(0)
}

fun isMultiPort(hyAddr: String): Boolean {
    if (!hyAddr.contains(":")) return false
    val p = hyAddr.substringAfterLast(":")
    if (p.contains("-") || p.contains(",")) return true
    return false
}

fun getFirstPort(portStr: String): Int = portStr.substringBefore(":").substringBefore(",").toIntOrNull() ?: 443

fun buildSingBoxOutboundHysteriaBean(bean: HysteriaBean): SingBoxOptions.SingBoxOption = when (bean.protocolVersion) {
    1 -> error("Hysteria 1 is no longer supported")

    2 -> SingBoxOptions.Outbound_Hysteria2Options().apply {
        type = "hysteria2"
        server = bean.serverAddress
        val port = bean.serverPorts!!.toIntOrNull()
        if (port != null) {
            server_port = port
        } else {
            server_ports = hopPortsToSingboxList(bean.serverPorts!!)
        }
        hop_interval = "${bean.hopInterval}s"
        up_mbps = bean.uploadMbps
        down_mbps = bean.downloadMbps
        if (bean.obfuscation!!.isNotBlank() && bean.hysteria2ObfsType != HysteriaBean.OBFS_NONE) {
            obfs = SingBoxOptions.Hysteria2Obfs().apply {
                when (bean.hysteria2ObfsType) {
                    HysteriaBean.OBFS_GECKO -> {
                        type = "gecko"
                        password = bean.obfuscation
                        // Clamp and order the bounds (1..2048, min <= max);
                        // an inverted or out-of-range pair would otherwise be
                        // rejected by the core at connect time.
                        val min = bean.geckoMinPacketSize?.takeIf { it > 0 }?.coerceIn(1, 2048)
                        val max = bean.geckoMaxPacketSize?.takeIf { it > 0 }?.coerceIn(min ?: 1, 2048)
                        if (min != null) min_packet_size = min
                        if (max != null) max_packet_size = max
                    }

                    else -> {
                        type = "salamander"
                        password = bean.obfuscation
                    }
                }
            }
        }
//            disable_mtu_discovery = bean.disableMtuDiscovery
        password = bean.authPayload
//            if (bean.streamReceiveWindow > 0) {
//                recv_window_conn = bean.streamReceiveWindow.toLong()
//            }
//            if (bean.connectionReceiveWindow > 0) {
//                recv_window_conn = bean.connectionReceiveWindow.toLong()
//            }
        tls = SingBoxOptions.OutboundTLSOptions().apply {
            if (bean.sni!!.isNotBlank()) {
                server_name = bean.sni
            }
            alpn = listOf("h3")
            if (bean.caText!!.isNotBlank()) {
                certificate = bean.caText
            }
            if (bean.enableECH == true) {
                ech = SingBoxOptions.OutboundECHOptions().apply {
                    enabled = true
                    config = echPem(bean.echConfig)
                }
            }
            insecure = bean.allowInsecure!! || DataStore.globalAllowInsecure
            enabled = true
        }
    }

    else -> error("Unsupported Hysteria version: ${bean.protocolVersion}")
}

// The core takes "a:b" ranges only and does not trim them; a single port is the range from it to itself.
fun hopPortsToSingboxList(s: String): List<String> = s.split(",").mapNotNull {
    val item = it.trim()
    // "-443" is a range open at its start, not a negative port.
    val pRange = if (item.isNotEmpty() && item.all { c -> c.isDigit() }) "$item:$item" else item.replace("-", ":")
    pRange.takeIf { pRange.split(":").size == 2 }
}.ifEmpty { error("Hysteria server ports \"$s\" name no port or port range") }
