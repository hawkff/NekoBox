package xyz.nekobyte.nekobox.fmt

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.SingBoxOptions.Outbound
import xyz.nekobyte.nekobox.SingBoxOptions.OutboundUTLSOptions
import xyz.nekobyte.nekobox.SingBoxOptions.Outbound_VLESSOptions
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.trojan.TrojanBean
import xyz.nekobyte.nekobox.fmt.v2ray.StandardV2RayBean
import xyz.nekobyte.nekobox.fmt.v2ray.VMessBean
import xyz.nekobyte.nekobox.fmt.v2ray.XhttpExtraConverter
import xyz.nekobyte.nekobox.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import xyz.nekobyte.nekobox.fmt.v2ray.hasCertificateChecks
import xyz.nekobyte.nekobox.fmt.v2ray.isTLS
import xyz.nekobyte.nekobox.fmt.v2ray.tlsFragmentMask
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.utils.listByLineOrComma

private val xrayProtocols = setOf("vless", "vmess", "trojan")
private val vmessCiphers = setOf("auto", "aes-128-gcm", "chacha20-poly1305")

internal val StandardV2RayBean.nativeGrpc
    get() = type == "grpc" && (!grpcAuthority.isNullOrBlank() || grpcMultiMode == true || path.orEmpty().startsWith('/'))

// Select once, before dialing. A failed connection must never retry on another engine.
internal fun StandardV2RayBean.buildProxyOutbound(
    defaultEngine: String,
    customRoot: Boolean,
    fragment: Boolean,
    forExport: Boolean,
    onFallback: (Int) -> Unit,
): Outbound {
    val policy = proxyEngine.orEmpty().ifEmpty { defaultEngine }
    fun singBox(): Outbound {
        require(!nativeGrpc) { app.getString(R.string.engine_grpc_required) }
        return buildSingBoxOutboundStandardV2RayBean(this)
    }
    if (forExport || (this !is VMessBean && this !is TrojanBean)) return singBox()
    val flow = if (isVLESS) encryption.orEmpty().takeUnless { it == "auto" }.orEmpty() else ""
    val encrypted = isVLESS && !vlessEncryption.isNullOrBlank() && vlessEncryption != "none"
    val automatic = flow.isNotEmpty() || encrypted || !realityPubKey.isNullOrBlank() || type in setOf("xhttp", "splithttp", "grpc")
    when (policy) {
        Key.ENGINE_AUTO -> if (!automatic) return singBox()
        Key.ENGINE_XRAY, Key.ENGINE_XRAY_ONLY -> Unit
        else -> return singBox()
    }
    fun fallback(reason: Int): Outbound {
        require(policy != Key.ENGINE_XRAY_ONLY) { app.getString(R.string.xray_required, displayName(), app.getString(reason)) }
        require(!nativeGrpc) { app.getString(R.string.engine_grpc_conflict, app.getString(reason)) }
        onFallback(reason)
        return singBox()
    }
    if (customRoot || !customConfigJson.isNullOrBlank() || !customOutboundJson.isNullOrBlank()) return fallback(R.string.engine_custom)
    if (type == "quic") return fallback(R.string.engine_transport)
    if (enableMux == true) return fallback(R.string.engine_mux)
    if (packetEncoding == 1) return fallback(R.string.engine_packetaddr)
    if (this is TrojanBean && password.isNullOrEmpty()) return fallback(R.string.engine_account)
    if (this is VMessBean) {
        if (uuid.isNullOrEmpty()) return fallback(R.string.engine_account)
        if (!isVLESS && (alterId != 0 || encryption !in vmessCiphers)) return fallback(R.string.engine_vmess)
    }
    if (encrypted && runCatching { NativeXray.validateEncryption(vlessEncryption!!) }.isFailure) return fallback(R.string.engine_encryption)
    val vision = flow.isNotEmpty()
    if (vision && (flow !in setOf("xtls-rprx-vision", "xtls-rprx-vision-udp443") || type != "tcp" || !isTLS())) return fallback(R.string.engine_vision)
    val split = isTLS() && (fragment || tlsFragment == true)
    val reality = !realityPubKey.isNullOrBlank()
    if (reality && (hasCertificateChecks() || !alpn.isNullOrBlank())) return fallback(R.string.engine_tls)
    // ECH validation also rejects an imported profile that no longer has TLS.
    val bridge = enableECH == true || type == "kcp" || type == "http" ||
        (isTLS() && (allowInsecure == true || DataStore.globalAllowInsecure || !certificates.isNullOrBlank()))
    if (bridge && (vision || nativeGrpc || policy == Key.ENGINE_XRAY_ONLY)) return fallback(R.string.engine_transport)
    val stream = if (bridge) {
        null
    } else {
        try {
            nativeStream(vision, split)
        } catch (_: Exception) {
            return fallback(R.string.engine_transport)
        }
    }
    // Xray's Vision reader and writer race during XUDP bursts. Keep Xray-only fingerprints on Xray.
    if (policy == Key.ENGINE_AUTO && vision && stream != null) {
        val settings = stream.getAsJsonObject(if (reality) "realitySettings" else "tlsSettings")
        val fp = settings["fingerprint"].asString
        if (fp in setOf("chrome", "firefox", "safari", "random")) {
            val outbound = singBox() as Outbound_VLESSOptions
            checkNotNull(outbound.tls).apply {
                server_name = settings["serverName"]?.asString
                certificate_sha256 = settings["pinnedPeerCertSha256"]?.asString?.split(',')
                verify_certificate_by_name = settings["verifyPeerCertByName"]?.asString?.split(',')
                utls = OutboundUTLSOptions().apply {
                    enabled = true
                    fingerprint = fp
                }
            }
            outbound.flow = flow
            outbound.packet_encoding = "xudp"
            outbound._hack_config_map["strict_vision"] = true
            return outbound
        }
    }
    return buildSingBoxOutboundStandardV2RayBean(this, nativeStream = stream != null).also { outbound ->
        outbound.type = "xray-${outbound.type}"
        if (stream != null) outbound._hack_config_map["xray_stream"] = stream
        if (outbound is Outbound_VLESSOptions && vision) outbound.flow = flow
    }
}

private fun StandardV2RayBean.nativeStream(vision: Boolean, split: Boolean): JsonObject {
    val network = if (type == "splithttp") "xhttp" else type
    val stream = JSONObject().put("network", network)
    if (isTLS()) {
        val reality = !realityPubKey.isNullOrBlank()
        val security = if (reality) "reality" else "tls"
        val tls = JSONObject()
        if (!sni.isNullOrBlank()) tls.put("serverName", sni)
        if (!utlsFingerprint.isNullOrBlank()) tls.put("fingerprint", utlsFingerprint)
        if (reality) {
            if (!tls.has("serverName")) tls.put("serverName", serverAddress)
            tls.put("publicKey", realityPubKey).put("shortId", realityShortId)
        } else {
            if (!alpn.isNullOrBlank()) tls.put("alpn", JSONArray(alpn!!.listByLineOrComma()))
            if (!pinnedPeerCertSha256.isNullOrBlank()) tls.put("pinnedPeerCertSha256", pinnedPeerCertSha256)
            if (!verifyPeerCertByName.isNullOrBlank()) tls.put("verifyPeerCertByName", verifyPeerCertByName)
        }
        stream.put("security", security).put("${security}Settings", tls)
    }
    when (network) {
        "grpc" -> stream.put("grpcSettings", JSONObject().put("serviceName", path).put("authority", grpcAuthority).put("multiMode", grpcMultiMode))

        "xhttp" -> {
            val options = if (xhttpExtra.isNullOrBlank()) JSONObject() else XhttpExtraConverter.forXray(xhttpExtra!!)
            options.put("mode", xhttpMode).put("path", path).put("host", host)
            stream.put("xhttpSettings", options)
        }

        "ws", "httpupgrade" -> {
            var requestPath = path.orEmpty().ifBlank { "/" }
            if (network == "ws") {
                require(earlyDataHeaderName.isNullOrBlank() || earlyDataHeaderName.equals("Sec-WebSocket-Protocol", true))
                if ((wsMaxEarlyData ?: 0) > 0) {
                    requestPath = requestPath.substringBefore("?ed=")
                    require('?' !in requestPath)
                    requestPath += "?ed=$wsMaxEarlyData"
                }
            }
            stream.put("${network}Settings", JSONObject().put("host", host).put("path", requestPath))
        }
    }
    return JsonParser.parseString(NativeXray.streamSettings(stream, vision).toString()).asJsonObject.apply {
        if (split) {
            addTlsFragment()
            xhttpDownload()?.addTlsFragment()
        }
    }
}

internal fun JsonObject.xhttpDownload(): JsonObject? {
    val settings = this["xhttpSettings"] as? JsonObject ?: return null
    return (settings["extra"] as? JsonObject ?: settings)["downloadSettings"] as? JsonObject
}

// The two legs can use different transports. TCP fragmentation cannot apply to QUIC.
internal fun JsonObject.addTlsFragment() {
    if (has("finalmask") || this["security"]?.asString !in setOf("tls", "reality")) return
    val alpn = (this["tlsSettings"] as? JsonObject)?.get("alpn") as? JsonArray
    if (alpn?.singleOrNull()?.asString != "h3") add("finalmask", JsonParser.parseString(tlsFragmentMask().toString()))
}

// Use the final config rather than today's preference: a setting may have changed since the service started.
internal fun ConfigIndex.engineSummary(tags: List<String>, reasons: Map<String, Int>): String? {
    val labels = tags.mapIndexedNotNull { index, tag ->
        val outbound = outbounds[tag] ?: return@mapIndexedNotNull null
        val type = (outbound["type"] as? JsonPrimitive)?.takeIf { it.isString }?.asString
        val label = when {
            type in nativeXrayTypes -> if (outbound.has("xray_stream") || type == "xray-xdrive") "Xray" else app.getString(R.string.engine_bridge)
            type in xrayProtocols -> reasons[tag]?.let { app.getString(R.string.engine_fallback, app.getString(it)) } ?: "sing-box"
            else -> return@mapIndexedNotNull null
        }
        if (tags.size == 1) label else app.getString(R.string.engine_hop, tags.size - index, label)
    }
    return labels.takeIf { it.isNotEmpty() }?.asReversed()?.joinToString("\n")
}
