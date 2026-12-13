package xyz.nekobyte.nekobox.fmt.tuic

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.SingBoxOptions
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.canonicalEchConfig
import xyz.nekobyte.nekobox.fmt.outboundEch
import xyz.nekobyte.nekobox.fmt.validEchName
import xyz.nekobyte.nekobox.ktx.blankAsNull
import xyz.nekobyte.nekobox.ktx.linkBuilder
import xyz.nekobyte.nekobox.ktx.toLink
import xyz.nekobyte.nekobox.ktx.urlSafe
import xyz.nekobyte.nekobox.proxy.anytls.inlineEchConfig
import xyz.nekobyte.nekobox.utils.listByLineOrComma

internal fun TuicBean.echConflict(): Int? = when {
    protocolVersion != 5 -> R.string.ech_extra_tuic_version
    disableSNI == true -> R.string.ech_extra_sni
    !validEchName(sni.blankAsNull() ?: serverAddress.orEmpty()) -> R.string.ech_extra_name
    else -> null
}

internal fun TuicBean.requireEchCompatible() {
    require(echConflict() == null) { "ECH requires TUIC 5 and a DNS name with SNI" }
}

fun parseTuic(url: String): TuicBean {
    // https://github.com/daeuniverse/dae/discussions/182
    val link = url.replace("tuic://", "https://").toHttpUrlOrNull() ?: error(
        "Invalid TUIC link",
    )
    return TuicBean().apply {
        protocolVersion = 5

        name = link.fragment
        serverAddress = link.host
        serverPort = link.port

        val rawUser = link.username
        val rawPass = link.password

        if (rawUser.contains(":")) {
            val parts = rawUser.split(":", limit = 2)
            uuid = parts[0]
            token = parts.getOrElse(1) { "" }
        } else {
            uuid = rawUser
            token = rawPass
        }

        link.queryParameter("sni")?.let {
            sni = it
        }
        link.queryParameter("congestion_control")?.let {
            congestionController = it
        }
        link.queryParameter("udp_relay_mode")?.let {
            udpRelayMode = it
        }
        link.queryParameter("alpn")?.let {
            if (it != "none") alpn = it
        }
        link.queryParameter("allow_insecure")?.let {
            if (it == "1") allowInsecure = true
        }
        link.queryParameter("disable_sni")?.let {
            if (it == "1") disableSNI = true
        }
        link.inlineEchConfig()?.let {
            requireEchCompatible()
            enableECH = true
            echConfig = it
        }
    }
}

fun TuicBean.toUri(): String {
    val builder = linkBuilder().username(uuid!!).password(token!!).host(serverAddress!!).port(serverPort!!)

    builder.addQueryParameter("congestion_control", congestionController)
    builder.addQueryParameter("udp_relay_mode", udpRelayMode)

    if (sni!!.isNotBlank()) builder.addQueryParameter("sni", sni)
    if (alpn!!.isNotBlank()) builder.addQueryParameter("alpn", alpn)
    if (allowInsecure!!) builder.addQueryParameter("allow_insecure", "1")
    if (disableSNI!!) builder.addQueryParameter("disable_sni", "1")
    if (enableECH == true) {
        requireEchCompatible()
        builder.addQueryParameter("ech", canonicalEchConfig(echConfig))
    }
    if (name!!.isNotBlank()) builder.encodedFragment(name!!.urlSafe())

    return builder.toLink("tuic")
}

fun buildSingBoxOutboundTuicBean(bean: TuicBean): SingBoxOptions.Outbound_TUICOptions {
    if (bean.protocolVersion == 4) throw Exception("TUIC v4 is no longer supported")
    return SingBoxOptions.Outbound_TUICOptions().apply {
        type = "tuic"
        server = bean.serverAddress
        server_port = bean.serverPort
        uuid = bean.uuid
        password = bean.token
        congestion_control = bean.congestionController
        when (bean.udpRelayMode) {
            "quic" -> udp_relay_mode = "quic"
        }
        zero_rtt_handshake = bean.reduceRTT
        tls = SingBoxOptions.OutboundTLSOptions().apply {
            if (bean.sni!!.isNotBlank()) {
                server_name = bean.sni
            }
            if (bean.alpn!!.isNotBlank()) {
                alpn = bean.alpn!!.listByLineOrComma()
            }
            if (bean.caText!!.isNotBlank()) {
                certificate = bean.caText
            }
            if (bean.enableECH == true) {
                bean.requireEchCompatible()
                ech = outboundEch(bean.echConfig)
            }
            disable_sni = bean.disableSNI
            insecure = bean.allowInsecure!! || DataStore.globalAllowInsecure
            enabled = true
        }
    }
}
