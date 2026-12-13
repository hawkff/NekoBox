package xyz.nekobyte.nekobox.proxy.anytls

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.SingBoxOptions
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.canonicalEchConfig
import xyz.nekobyte.nekobox.fmt.outboundEch
import xyz.nekobyte.nekobox.fmt.validEchName
import xyz.nekobyte.nekobox.ktx.blankAsNull
import xyz.nekobyte.nekobox.ktx.linkBuilder
import xyz.nekobyte.nekobox.ktx.queryParameterPreservingPlus
import xyz.nekobyte.nekobox.ktx.toLink
import xyz.nekobyte.nekobox.ktx.urlSafe
import xyz.nekobyte.nekobox.utils.listByLineOrComma

internal fun AnyTLSBean.echConflict(): Int? = when {
    !realityPubKey.isNullOrBlank() || !realityShortId.isNullOrBlank() -> R.string.ech_extra_reality
    !validEchName(sni.blankAsNull() ?: serverAddress.orEmpty()) -> R.string.ech_extra_name
    else -> null
}

internal fun AnyTLSBean.requireEchCompatible() {
    require(echConflict() == null) { "ECH requires a DNS name and cannot use Reality" }
}

private val unsupportedEchOptions = setOf("echConfig", "echConfigList", "ech_config", "ech-opts", "ech-config")

// AnyTLS and TUIC links carry inline configs only. A missing value is not an instruction to query DNS.
internal fun HttpUrl.inlineEchConfig(): String? {
    val names = queryParameterNames
    require(names.none { it in unsupportedEchOptions }) { "Unsupported ECH option" }
    if ("ech" !in names) return null
    require(queryParameterValues("ech").size == 1) { "Duplicate ECH config" }
    require(queryParameterValues("security").all { it.equals("tls", ignoreCase = true) }) { "ECH requires TLS" }
    for (key in listOf("pbk", "sid")) {
        require(queryParameterValues(key).all { it.isNullOrBlank() }) { "ECH conflicts with Reality" }
    }
    for (key in listOf("disable_sni", "disable-sni", "disableSNI")) {
        require(queryParameterValues(key).all { it == "0" || it.equals("false", ignoreCase = true) }) { "ECH requires SNI" }
    }
    return canonicalEchConfig(queryParameterPreservingPlus("ech"))
}

fun buildSingBoxOutboundAnyTLSBean(bean: AnyTLSBean): SingBoxOptions.Outbound_AnyTLSOptions = SingBoxOptions.Outbound_AnyTLSOptions().apply {
    type = "anytls"
    server = bean.serverAddress
    server_port = bean.serverPort
    password = bean.password

    tls = SingBoxOptions.OutboundTLSOptions().apply {
        enabled = true
        server_name = bean.sni.blankAsNull()
        if (bean.allowInsecure!! || DataStore.globalAllowInsecure) insecure = true
        alpn = bean.alpn.blankAsNull()?.listByLineOrComma()
        bean.certificates.blankAsNull()?.let {
            certificate = it
        }
        var fingerprint = bean.utlsFingerprint.blankAsNull()
        if (!bean.realityPubKey.isNullOrBlank()) {
            reality = SingBoxOptions.OutboundRealityOptions().apply {
                enabled = true
                public_key = bean.realityPubKey
                short_id = bean.realityShortId
            }
            if (fingerprint.isNullOrBlank()) {
                fingerprint = "chrome"
            }
        }
        fingerprint?.let {
            utls = SingBoxOptions.OutboundUTLSOptions().apply {
                enabled = true
                fingerprint = it
            }
        }
        if (bean.enableECH == true) {
            bean.requireEchCompatible()
            ech = outboundEch(bean.echConfig)
        }
    }
}

fun AnyTLSBean.toUri(): String {
    val builder = linkBuilder()
        .host(serverAddress!!)
        .port(serverPort!!)
        .username(password!!)
    if (!name.isNullOrBlank()) {
        builder.encodedFragment(name!!.urlSafe())
    }
    if (allowInsecure!!) {
        builder.addQueryParameter("insecure", "1")
    }
    if (!sni.isNullOrBlank()) {
        builder.addQueryParameter("sni", sni)
    }
    if (!utlsFingerprint.isNullOrBlank()) {
        builder.addQueryParameter("fp", utlsFingerprint)
    }
    if (!realityPubKey.isNullOrBlank()) {
        builder.addQueryParameter("pbk", realityPubKey)
    }
    if (!realityShortId.isNullOrBlank()) {
        builder.addQueryParameter("sid", realityShortId)
    }
    if (enableECH == true) {
        requireEchCompatible()
        builder.addQueryParameter("ech", canonicalEchConfig(echConfig))
    }
    return builder.toLink("anytls")
}

fun parseAnytls(url: String): AnyTLSBean {
    // https://github.com/anytls/anytls-go/blob/main/docs/uri_scheme.md
    val link = url.replace("anytls://", "https://").toHttpUrlOrNull() ?: error(
        "Invalid AnyTLS link",
    )
    return AnyTLSBean().apply {
        serverAddress = link.host
        serverPort = link.port
        name = link.fragment
        password = link.username
        sni = link.queryParameter("sni") ?: ""
        link.queryParameter("insecure")?.also {
            allowInsecure = it == "1" || it == "true"
        }
        link.queryParameter("fp")?.let {
            utlsFingerprint = it
        }
        link.queryParameter("pbk")?.let {
            realityPubKey = it
        }
        link.queryParameter("sid")?.let {
            realityShortId = it
        }
        link.inlineEchConfig()?.let {
            requireEchCompatible()
            enableECH = true
            echConfig = it
        }
    }
}
