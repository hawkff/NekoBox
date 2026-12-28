package xyz.nekobyte.nekobox.fmt.v2ray

import android.text.TextUtils
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.SingBoxOptions.*
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.NativeXray
import xyz.nekobyte.nekobox.fmt.canonicalEchConfig
import xyz.nekobyte.nekobox.fmt.echLinkValue
import xyz.nekobyte.nekobox.fmt.http.HttpBean
import xyz.nekobyte.nekobox.fmt.outboundEch
import xyz.nekobyte.nekobox.fmt.trojan.TrojanBean
import xyz.nekobyte.nekobox.fmt.validEchName
import xyz.nekobyte.nekobox.group.UnsupportedEntryException
import xyz.nekobyte.nekobox.ktx.*
import xyz.nekobyte.nekobox.utils.NGUtil
import xyz.nekobyte.nekobox.utils.Util
import xyz.nekobyte.nekobox.utils.listByLineOrComma
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

private val supportedKcpHeaderType = arrayOf(
    "none",
    "srtp",
    "utp",
    "wechat-video",
    "dtls",
    "wireguard",
    "dns",
)

data class VmessQRCode(
    var v: String = "",
    var ps: String = "",
    var add: String = "",
    var port: String = "",
    var id: String = "",
    var aid: String = "0",
    var scy: String = "",
    var net: String = "",
    var type: String = "",
    var host: String = "",
    var path: String = "",
    var tls: String = "",
    var sni: String = "",
    var alpn: String = "",
    var fp: String = "",
    var ech: String = "",
    var mode: String? = null,
    var extra: JsonElement? = null,
    var authority: String? = null,
    var fm: String? = null,
    var pcs: String? = null,
    var vcn: String? = null,
)

private fun refuseEch(reason: Int): Nothing = throw UnsupportedEntryException(app.getString(reason))

internal fun StandardV2RayBean.applyStandardEch(url: HttpUrl) {
    val values = url.queryParameterValues("ech")
    if (values.isEmpty()) return
    if (values.size != 1) refuseEch(R.string.ech_config_invalid)
    val raw = try {
        url.queryParameterPreservingPlus("ech")
    } catch (_: IllegalArgumentException) {
        null
    } ?: refuseEch(R.string.ech_config_invalid)
    applyEchParam(echLinkValue(raw), "reality" in url.queryParameterValues("security")) { key ->
        url.queryParameterValues(key).joinToString()
    }
}

internal fun StandardV2RayBean.applyEchParam(value: String?, reality: Boolean, option: (String) -> String?) {
    if (value.isNullOrEmpty()) return
    if (value.isBlank()) refuseEch(R.string.ech_config_invalid)
    if (reality || !option("pbk").isNullOrBlank()) refuseEch(R.string.standard_ech_reality)
    for (key in listOf("disable_sni", "disableSNI", "disableSni", "disable-sni")) {
        when (option(key).orEmpty().lowercase()) {
            "", "0", "false" -> Unit
            else -> refuseEch(R.string.standard_ech_sni)
        }
    }
    enableECH = true
    echConfig = value
    standardEch()
}

/** Xray stores a DoH URL or name+URL. Only the name reaches the core; it uses the profile resolver. */
private fun dynamicEch(value: String): OutboundECHOptions {
    val name = if (value.startsWith("https://", ignoreCase = true)) null else value.substringBefore('+')
    val url = try {
        URI(if (name == null) value else value.substringAfter('+'))
    } catch (_: URISyntaxException) {
        refuseEch(R.string.standard_ech_url_invalid)
    }
    if ((name != null && !validEchName(name)) || !url.scheme.equals("https", ignoreCase = true) || url.host.isNullOrEmpty() ||
        url.rawUserInfo != null || url.rawFragment != null || (url.port != -1 && url.port !in 1..65535)
    ) {
        refuseEch(R.string.standard_ech_url_invalid)
    }
    return outboundEch(null, name)
}

internal fun StandardV2RayBean.standardEch(): OutboundECHOptions? {
    if (enableECH != true) return null
    if (!isTLS()) refuseEch(R.string.standard_ech_tls)
    if (!realityPubKey.isNullOrBlank()) refuseEch(R.string.standard_ech_reality)
    if (!validEchName(sni.orEmpty().ifBlank { serverAddress.orEmpty() })) refuseEch(R.string.standard_ech_sni)
    val xhttp = type == "xhttp" || type == "splithttp"
    val quic = type == "quic" || (xhttp && alpn.orEmpty().listByLineOrComma().firstOrNull() == "h3")
    if (quic && !utlsFingerprint.isNullOrBlank()) refuseEch(R.string.standard_ech_quic_utls)
    // XHTTP's separate download uses another TLS client and does not inherit the upload's ECH.
    if (xhttp && !xhttpExtra.isNullOrBlank()) {
        val settings = runCatching { JSONObject(xhttpExtra!!) }.getOrNull()
        val extra = settings?.optJSONObject("extra") ?: settings
        if (extra != null && (!extra.isNull("download") || !extra.isNull("downloadSettings"))) refuseEch(R.string.standard_ech_download)
    }
    val config = echConfig.orEmpty().trim()
    if ("://" in config) return dynamicEch(config)
    return try {
        outboundEch(config)
    } catch (_: IllegalArgumentException) {
        refuseEch(R.string.ech_config_invalid)
    }
}

/**
 * Xray's pinnedPeerCertSha256 (pcs) as stored: comma-separated SHA-256 hashes in lowercase hex. Links write them in
 * any case, with or without ':' between bytes. Xray refuses a config with a hash of another length, so the link is
 * refused too. An absent or empty value asks for no pin; any other value must hold at least one hash.
 */
internal fun normalizedCertificatePins(value: String?): String {
    if (value.isNullOrEmpty()) return ""
    // Only tokens blank as written are skipped; one that normalizes to nothing, such as ":", is no hash.
    val pins = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { it.replace(":", "").lowercase() }
    if (pins.isEmpty() || pins.any { pin -> pin.length != 64 || pin.any { it !in "0123456789abcdef" } }) throw UnsupportedEntryException("invalid pcs")
    return pins.joinToString(",")
}

/**
 * Xray's verifyPeerCertByName (vcn) as stored: comma-separated names. An absent or empty value asks for no names;
 * any other value must hold at least one.
 */
internal fun normalizedCertificateNames(value: String?): String {
    if (value.isNullOrEmpty()) return ""
    val names = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    if (names.isEmpty()) throw UnsupportedEntryException("invalid vcn")
    return names.joinToString(",")
}

/** The certificate checks of a TLS link; REALITY authenticates the server itself and Xray ignores them there. */
private fun StandardV2RayBean.applyCertificateChecks(pcs: String?, vcn: String?) {
    if (!realityPubKey.isNullOrBlank()) return
    pinnedPeerCertSha256 = normalizedCertificatePins(pcs)
    verifyPeerCertByName = normalizedCertificateNames(vcn)
}

/** Keep dynamic URLs verbatim. Sharing an old, invalid profile must not crash or drop its value. */
private fun StandardV2RayBean.echParam(): String {
    val config = echConfig.orEmpty()
    if ("://" in config || config.isBlank()) return config
    return try {
        canonicalEchConfig(config)
    } catch (_: IllegalArgumentException) {
        config
    }
}

fun StandardV2RayBean.isTLS(): Boolean = security == "tls"

/** True when the profile pins certificates or checks them against other names. */
fun StandardV2RayBean.hasCertificateChecks(): Boolean = !pinnedPeerCertSha256.isNullOrBlank() || !verifyPeerCertByName.isNullOrBlank()

fun StandardV2RayBean.setTLS(boolean: Boolean) {
    security = if (boolean) "tls" else ""
}

/** Transports a share link may name; the core builds each of them. */
private val SHARE_LINK_TRANSPORTS = setOf("tcp", "http", "kcp", "ws", "grpc", "httpupgrade", "xhttp", "quic")

/**
 * Xray share-link options that change which servers a connection accepts: a pinned certificate
 * (pcs), the names a certificate is checked against (vcn) and Finalmask traffic masking (fm).
 * VLESS, VMess and Trojan links carry pcs and vcn to the profile; other links cannot, and Finalmask
 * is honored only for mKCP's masks and TCP fragment masks. Without them a link would trust
 * certificates its provider meant to refuse, or would not reach a server that expects masked
 * traffic. Each may be empty.
 */
private val UNSUPPORTED_LINK_OPTIONS = listOf("pcs", "vcn", "fm")

private fun decodeLinkComponent(value: String) = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

/**
 * Refuses a share link that carries an option from [UNSUPPORTED_LINK_OPTIONS] with a value. It
 * runs before any of the link formats is tried, so another format cannot accept the link without
 * it.
 */
internal fun requireSupportedLinkOptions(link: String) {
    val query = link.substringBefore('#').substringAfter('?', "")
    val parameters = query.split('&').map { decodeLinkComponent(it.substringBefore('=')) to decodeLinkComponent(it.substringAfter('=', "")) }
    val kcp = parameters.any { (name, value) -> name == "type" && value == "kcp" }
    // Only these links set a profile's TLS fragmentation and certificate checks from it.
    val fragments = link.substringBefore("://").lowercase() in setOf("vless", "vmess", "trojan")
    for ((name, value) in parameters) {
        if (name !in UNSUPPORTED_LINK_OPTIONS || (if (name == "fm") value.isBlank() else value.isEmpty())) continue
        if (fragments && name != "fm") continue
        // mKCP's own packet masks are the one Finalmask part the transport carries; TCP fragment masks
        // become the profile's TLS fragmentation.
        if (name != "fm") throw UnsupportedEntryException("unsupported $name")
        if (!fragments) throw UnsupportedEntryException(app.getString(R.string.xray_mask_incompatible))
        requireLinkMask(value, kcp)
    }
}

private fun requireLinkMask(value: String, kcp: Boolean) {
    if (!kcp) return NativeXray.validateFragmentLink(value)
    if (parseKcpFinalMask(value) == null) throw UnsupportedEntryException(app.getString(R.string.xray_mask_incompatible))
}

/** The mKCP settings an Xray Finalmask holds: a seed or the legacy checksum, and a packet header. */
internal class KcpMasks(val seed: String, val headerType: String, val legacy: Boolean)

private val KCP_MASK_HEADERS = mapOf(
    "dns" to "dns",
    "dtls" to "dtls",
    "srtp" to "srtp",
    "utp" to "utp",
    "wechat" to "wechat-video",
    "wireguard" to "wireguard",
)

/**
 * Reads a Finalmask that holds only mkcp-legacy masks in the order the core applies them: the
 * seed's cipher or the legacy checksum first, then a header around it. Returns null for any other
 * mask, order or DNS query name, which the core cannot reproduce.
 */
internal fun parseKcpFinalMask(fm: String): KcpMasks? {
    val json = NativeXray.parseMask(fm)
    if (json.keys().asSequence().any { it != "udp" }) return null
    val masks = json.optJSONArray("udp") ?: return null
    var seed = ""
    var header = ""
    var legacy = false
    for (index in 0 until masks.length()) {
        val mask = masks.optJSONObject(index) ?: return null
        if (mask.optString("type") != "mkcp-legacy" || mask.keys().asSequence().any { it != "type" && it != "settings" }) return null
        val settings = if (mask.has("settings")) mask.optJSONObject("settings") ?: return null else JSONObject()
        if (settings.keys().asSequence().any { (it != "header" && it != "value") || settings.get(it) !is String }) return null
        val name = settings.optString("header")
        val value = settings.optString("value")
        if (name.isEmpty()) {
            if (header.isNotEmpty() || seed.isNotEmpty() || legacy) return null
            if (value.isEmpty()) legacy = true else seed = value
        } else {
            if (header.isNotEmpty()) return null
            header = KCP_MASK_HEADERS[name.lowercase()] ?: return null
            if (header == "dns" && value.isNotEmpty() && value != "www.baidu.com") return null
        }
    }
    return KcpMasks(seed, header, legacy)
}

/** The Finalmask for this profile's mKCP settings when its legacy checksum needs one, else null. */
internal fun StandardV2RayBean.kcpFinalMask(): String? {
    if (kcpLegacy != true || !mKcpSeed.isNullOrBlank()) return null
    val masks = JSONArray().put(JSONObject().put("type", "mkcp-legacy").put("settings", JSONObject().put("header", "").put("value", "")))
    KCP_MASK_HEADERS.entries.firstOrNull { it.value == headerType }?.let { (name, _) ->
        masks.put(JSONObject().put("type", "mkcp-legacy").put("settings", JSONObject().put("header", name).put("value", "")))
    }
    return JSONObject().put("udp", masks).toString()
}

/**
 * Whether a VMess, VLESS or Trojan [link] asks for a fragment mask that [bean], parsed from it, leaves out
 * for lack of TLS.
 */
internal fun dropsFragmentMask(link: String, bean: AbstractBean): Boolean {
    if (bean !is StandardV2RayBean || bean.tlsFragment == true || bean.type == "kcp") return false
    val fm = if ('?' in link.substringBefore('#')) {
        link.substringBefore('#').substringAfter('?').split('&').firstOrNull { decodeLinkComponent(it.substringBefore('=')) == "fm" }
            ?.let { decodeLinkComponent(it.substringAfter('=', "")) }
    } else {
        // The VMess JSON form carries its options in the encoded object.
        runCatching { JSONObject(link.substringAfter("vmess://").substringBefore('#').decodeBase64UrlSafe()) }.getOrNull()?.takeUnless { it.isNull("fm") }?.optString("fm")
    }
    return fm?.let(::isFragmentFinalMask) == true
}

/** Whether a Finalmask holds only TCP fragment masks, which split the TLS ClientHello. */
internal fun isFragmentFinalMask(fm: String): Boolean {
    val json = runCatching { JSONObject(fm) }.getOrNull() ?: return false
    val masks = json.optJSONArray("tcp") ?: return false
    return json.keys().asSequence().all { it == "tcp" } && masks.length() > 0 &&
        (0 until masks.length()).all { masks.optJSONObject(it)?.optString("type") == "fragment" }
}

/**
 * The Finalmask for this profile's TLS fragmentation, else null. The core picks its own split points,
 * so a link carries the lengths and delays Xray clients commonly use.
 */
internal fun StandardV2RayBean.fragmentFinalMask(): String? {
    if (tlsFragment != true || security != "tls") return null
    return tlsFragmentMask().toString()
}

internal fun tlsFragmentMask(): JSONObject {
    val settings = JSONObject().put("packets", "tlshello").put("length", "100-200").put("delay", "10-20")
    return JSONObject().put("tcp", JSONArray().put(JSONObject().put("type", "fragment").put("settings", settings)))
}

// A TCP fragment mask splits the ClientHello, which the profile does itself; without TLS there is none.
private fun StandardV2RayBean.applyFragmentMask(fm: String?) {
    if (type != "kcp" && security == "tls" && fm?.let(::isFragmentFinalMask) == true) tlsFragment = true
}

private fun StandardV2RayBean.applyKcpFinalMask(fm: String?) {
    if (fm.isNullOrBlank()) return
    // As in 3x-ui, the masks win over the separate seed and headerType fields.
    val masks = parseKcpFinalMask(fm) ?: throw UnsupportedEntryException(app.getString(R.string.xray_mask_incompatible))
    mKcpSeed = masks.seed
    headerType = masks.headerType.ifEmpty { "none" }
    kcpLegacy = masks.legacy
}

fun parseV2Ray(link: String): StandardV2RayBean {
    requireSupportedLinkOptions(link)
    return parseV2RayForms(link).also { it.requireTlsOptionsKept(link) }
}

/** Kitsunebi and v2fly have no place for ECH or certificate checks. Do not import a weaker profile. */
private fun StandardV2RayBean.requireTlsOptionsKept(link: String) {
    val checkCertificates = isTLS() && realityPubKey.isNullOrBlank()
    val query = link.substringBefore('#').substringAfter('?', "")
    for (parameter in query.split('&')) {
        val name = decodeLinkComponent(parameter.substringBefore('='))
        val missing = when (name) {
            "ech" -> enableECH != true
            "pcs" -> checkCertificates && pinnedPeerCertSha256.isNullOrBlank()
            "vcn" -> checkCertificates && verifyPeerCertByName.isNullOrBlank()
            else -> continue
        }
        if (missing && parameter.substringAfter('=', "").isNotEmpty()) {
            throw UnsupportedEntryException("unsupported $name")
        }
    }
}

/** Keep security options intact: splitting at a space could accept a link without its pin, names or ECH. */
internal fun carriesCertificateChecks(link: String): Boolean = link.substringBefore('#').substringAfter('?', "").split('&').any {
    decodeLinkComponent(it.substringBefore('=')) in setOf("pcs", "vcn", "ech") && it.substringAfter('=', "").isNotEmpty()
}

private fun parseV2RayForms(link: String): StandardV2RayBean {
    // Try parse stupid formats first

    if ('?' !in link.substringBefore('#')) {
        try {
            return parseV2RayN(link)
        } catch (e: UnsupportedEntryException) {
            // A readable link with unsupported settings; the other formats would misread it.
            throw e
        } catch (_: Exception) {
            Logs.i("V2RayN parser rejected input")
        }
    }

    try {
        return tryResolveVmess4Kitsunebi(link)
    } catch (_: Exception) {
        Logs.i("Kitsunebi parser rejected input")
    }

    // "std" format

    val bean = VMessBean().apply { if (link.startsWith("vless://")) alterId = -1 }
    val url = link.replace("vmess://", "https://").replace("vless://", "https://").toHttpUrl()

    if (url.password.isNotBlank()) {
        // https://github.com/v2fly/v2fly-github-io/issues/26 (rarely use)
        bean.serverAddress = url.host
        bean.serverPort = url.port
        bean.name = url.fragment

        var protocol = url.username
        bean.alterId = url.password.substringAfterLast('-').toInt()
        bean.uuid = url.password.substringBeforeLast('-')

        if (protocol.endsWith("+tls")) {
            bean.security = "tls"
            protocol = protocol.substring(0, protocol.length - 4)

            url.queryParameter("tlsServerName")?.let {
                if (it.isNotBlank()) {
                    bean.sni = it
                }
            }
        }

        bean.type = protocol
        when (protocol) {
//            "tcp" -> {
//                url.queryParameter("type")?.let { type ->
//                    if (type == "http") {
//                        bean.headerType = "http"
//                        url.queryParameter("host")?.let {
//                            bean.host = it
//                        }
//                    }
//                }
//            }
            "http" -> {
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("host")?.let {
                    bean.host = it.split("|").joinToString(",")
                }
            }

            "ws" -> {
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("host")?.let {
                    bean.host = it
                }
            }

            "grpc" -> bean.applyGrpc(url)

            "httpupgrade" -> {
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("host")?.let {
                    bean.host = it
                }
            }

            "xhttp", "splithttp" -> {
                bean.type = "xhttp"
                url.queryParameter("host")?.let {
                    bean.host = it
                }
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("mode")?.let {
                    bean.xhttpMode = it
                }
                url.queryParameter("extra")?.let {
                    bean.xhttpExtra = XhttpExtraConverter.xrayToSingBox(it)
                }
            }
        }
        bean.applyFragmentMask(url.queryParameter("fm"))
    } else {
        // also vless format
        bean.parseDuckSoft(url)
    }

    return bean
}

private fun StandardV2RayBean.applyGrpc(url: HttpUrl) {
    path = url.queryParameter("serviceName") ?: path
    applyGrpcOptions(url.queryParameter("authority"), url.queryParameter("mode"))
}

private fun StandardV2RayBean.applyGrpcOptions(authority: String?, mode: String?) {
    if (!authority.isNullOrEmpty()) {
        val uri = runCatching { URI("https://$authority") }.getOrNull()
        if (uri == null || uri.rawAuthority != authority || uri.host == null || uri.rawUserInfo != null || (uri.port != -1 && uri.port !in 1..65535)) {
            throw UnsupportedEntryException("invalid gRPC authority")
        }
        grpcAuthority = authority
    }
    grpcMultiMode = when (mode) {
        null, "", "gun", "none" -> false
        "multi" -> true
        else -> throw UnsupportedEntryException("unsupported gRPC mode")
    }
}

// https://github.com/XTLS/Xray-core/issues/91
fun StandardV2RayBean.parseDuckSoft(url: HttpUrl) {
    serverAddress = url.host
    serverPort = url.port
    name = url.fragment

    if (this is TrojanBean) {
        password = url.username
    } else {
        uuid = url.username
    }

    // not ducksoft fmt path
    if (url.pathSegments.size > 1 || url.pathSegments[0].isNotBlank()) {
        path = url.pathSegments.joinToString("/")
    }

    type = url.queryParameter("type")?.takeIf { it.isNotBlank() } ?: "tcp"
    if (type == "h2" || url.queryParameter("headerType") == "http") type = "http"
    if (type == "splithttp") type = "xhttp"
    // Xray's newer name for its TCP transport.
    if (type == "raw") type = "tcp"
    // An unknown transport or security would build as plain TCP or without TLS, which is not the
    // node the link describes, so such a link is refused.
    if (type !in SHARE_LINK_TRANSPORTS) error("unsupported transport")

    security = url.queryParameter("security")
    if (security.isNullOrBlank()) {
        security = if (this is TrojanBean) "tls" else "none"
    }

    when (security) {
        "none" -> {}

        "tls", "reality" -> {
            // REALITY's ML-DSA-65 server verification has no counterpart in the core.
            if (!url.queryParameter("pqv").isNullOrBlank()) error("unsupported REALITY verification")
            security = "tls"
            url.queryParameter("allowInsecure")?.let {
                allowInsecure = it == "1" || it == "true"
            }
            url.queryParameter("sni")?.let {
                sni = it
            }
            url.queryParameter("host")?.let {
                if (sni.isNullOrBlank()) sni = it
            }
            url.queryParameter("alpn")?.let {
                if (it != "none") alpn = it
            }
            url.queryParameter("cert")?.let {
                certificates = it
            }
            url.queryParameter("pbk")?.let {
                realityPubKey = it
            }
            url.queryParameter("sid")?.let {
                realityShortId = it
            }
            applyCertificateChecks(url.queryParameter("pcs"), url.queryParameter("vcn"))
        }

        else -> error("unsupported security")
    }

    when (type) {
        "http" -> {
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
        }

        "kcp" -> {
            url.queryParameter("seed")?.let {
                mKcpSeed = it
            }
            url.queryParameter("headerType")?.let {
                if (it.isNotBlank()) {
                    if (it !in supportedKcpHeaderType) error("unsupported headerType")
                    headerType = it
                }
            }
            url.queryParameter("mtu")?.let {
                kcpMtu = it.toIntOrNull()
            }
            url.queryParameter("tti")?.let {
                kcpTti = it.toIntOrNull()
            }
            url.queryParameter("cwnd")?.let {
                kcpCwndMultiplier = it.toIntOrNull()
            }
            applyKcpFinalMask(url.queryParameter("fm"))
        }

        "ws" -> {
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
            url.queryParameter("ed")?.let { ed ->
                wsMaxEarlyData = ed.toInt()

                url.queryParameter("eh")?.let {
                    earlyDataHeaderName = it
                }
            }
        }

        "grpc" -> applyGrpc(url)

        "httpupgrade" -> {
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
        }

        "xhttp" -> {
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
            url.queryParameter("mode")?.let {
                xhttpMode = it
            }
            url.queryParameter("extra")?.let {
                xhttpExtra = XhttpExtraConverter.xrayToSingBox(it)
            }
        }
    }

    // maybe from matsuri vmess exoprt
    if (this is VMessBean && !isVLESS) {
        url.queryParameter("encryption")?.let {
            encryption = it
        }
    }

    url.queryParameter("packetEncoding")?.let {
        when (it) {
            "packet", "packetaddr" -> packetEncoding = 1
            "xudp" -> packetEncoding = 2
        }
    }

    url.queryParameter("flow")?.let {
        if (isVLESS) {
            encryption = it
        }
    }

    // VLESS encryption (ML-KEM-768)
    url.queryParameter("encryption")?.let {
        if (isVLESS && it != "none") {
            vlessEncryption = it
        }
    }

    url.queryParameter("fp")?.let {
        utlsFingerprint = it
    }

    if (this is TrojanBean) url.queryParameter("peer")?.takeIf { it.isNotBlank() }?.let { sni = it }
    applyStandardEch(url)
    applyFragmentMask(url.queryParameter("fm"))
}

// not sure whose format this is
private fun tryResolveVmess4Kitsunebi(server: String): VMessBean {
    // vmess://YXV0bzo1YWY1ZDBlYy02ZWEwLTNjNDMtOTNkYi1jYTMwMDg1MDNiZGJAMTgzLjIzMi41Ni4xNjE6MTIwMg
    // ?remarks=*%F0%9F%87%AF%F0%9F%87%B5JP%20-355%20TG@moon365free&obfsParam=%7B%22Host%22:%22183.232.56.161%22%7D&path=/v2ray&obfs=websocket&alterId=0

    var result = server.replace("vmess://", "")
    val indexSplit = result.indexOf("?")
    if (indexSplit > 0) {
        result = result.substring(0, indexSplit)
    }
    result = NGUtil.decode(result)

    val arr1 = result.split('@')
    if (arr1.count() != 2) {
        throw IllegalStateException("invalid kitsunebi format")
    }
    val arr21 = arr1[0].split(':')
    val arr22 = arr1[1].split(':')
    if (arr21.count() != 2) {
        throw IllegalStateException("invalid kitsunebi format")
    }

    return VMessBean().apply {
        serverAddress = arr22[0]
        serverPort = NGUtil.parseInt(arr22[1])
        uuid = arr21[1]
        encryption = arr21[0]
        if (indexSplit < 0) return@apply

        val url = ("https://localhost/path?" + server.substringAfter("?")).toHttpUrl()
        url.queryParameter("remarks")?.apply { name = this }
        url.queryParameter("alterId")?.apply { alterId = this.toInt() }
        url.queryParameter("path")?.apply { path = this }
        url.queryParameter("tls")?.apply { security = "tls" }
        url.queryParameter("allowInsecure")
            ?.apply { if (this == "1" || this == "true") allowInsecure = true }
        url.queryParameter("obfs")?.apply {
            type = this.replace("websocket", "ws").replace("none", "tcp")
            if (type == "ws") {
                url.queryParameter("obfsParam")?.apply {
                    if (this.startsWith("{")) {
                        host = JSONObject(this).getStr("Host")
                    } else if (security == "tls") {
                        sni = this
                    }
                }
            }
        }
    }
}

// Throws on V2RayN link variants the core cannot run.
fun parseV2RayN(link: String): VMessBean {
    // Lists append a remark as a URI fragment; '#' is not a base64 character.
    val result = link.substringAfter("vmess://").substringBefore('#').decodeBase64UrlSafe()
    if (result.contains("= vmess")) {
        return parseCsvVMess(result)
    }
    val bean = VMessBean()
    // The JSON form carries the same options as the query of the other forms.
    val options = runCatching { JSONObject(result) }.getOrNull()
    fun option(name: String) = options?.takeUnless { it.isNull(name) }?.opt(name)?.toString()
    val fm = option("fm")
    if (!fm.isNullOrBlank()) requireLinkMask(fm, options?.optString("net") == "kcp")
    val vmessQRCode = Gson().fromJson(result, VmessQRCode::class.java)

    // Although VmessQRCode fields are non null, looks like Gson may still create null fields
    if (TextUtils.isEmpty(vmessQRCode.add) ||
        TextUtils.isEmpty(vmessQRCode.port) ||
        TextUtils.isEmpty(vmessQRCode.id)
    ) {
        throw Exception("invalid VmessQRCode")
    }

    bean.name = vmessQRCode.ps
    bean.serverAddress = vmessQRCode.add
    bean.serverPort = vmessQRCode.port.toIntOrNull()?.takeIf { it in 1..65535 } ?: throw UnsupportedEntryException("invalid VMess port")
    bean.encryption = vmessQRCode.scy
    bean.uuid = vmessQRCode.id
    bean.alterId = vmessQRCode.aid.toIntOrNull()
    // Gson stores an explicit JSON null despite the declared type. V2RayN reads an absent net as TCP.
    val net: String? = vmessQRCode.net
    bean.type = when (net) {
        null, "" -> "tcp"
        "splithttp" -> "xhttp"
        "h2" -> "http"
        "raw" -> "tcp"
        else -> net
    }
    if (bean.type !in SHARE_LINK_TRANSPORTS) throw UnsupportedEntryException("unsupported transport")
    if (bean.type == "xhttp") {
        // Some V2RayN exports store the XHTTP mode in the transport-specific type field.
        bean.xhttpMode = vmessQRCode.mode?.takeIf { it.isNotBlank() } ?: when (val type = vmessQRCode.type) {
            "auto", "packet-up", "stream-up", "stream-one" -> type
            else -> null
        }
        val extra = vmessQRCode.extra?.takeUnless { it.isJsonNull }?.let {
            if (it.isJsonPrimitive && it.asJsonPrimitive.isString) it.asString else it.toString()
        } ?: XhttpExtraConverter.flattenedExtra(JSONObject(result))?.toString()
        if (extra != null) bean.xhttpExtra = XhttpExtraConverter.xrayToSingBox(extra)
    }
    bean.host = vmessQRCode.host
    bean.path = vmessQRCode.path
    if (bean.type == "grpc") bean.applyGrpcOptions(vmessQRCode.authority, vmessQRCode.mode ?: vmessQRCode.type.takeIf { it == "multi" })
    val headerType = vmessQRCode.type

    when (bean.type) {
        "tcp" -> {
            if (headerType == "http") {
                bean.type = "http"
            }
        }

        // 3x-ui writes the mKCP header as type and the seed as path.
        "kcp" -> {
            if (!headerType.isNullOrBlank()) {
                if (headerType !in supportedKcpHeaderType) throw UnsupportedEntryException("unsupported headerType")
                bean.headerType = headerType
            }
            bean.mKcpSeed = bean.path
            bean.path = ""
            bean.applyKcpFinalMask(options?.takeUnless { it.isNull("fm") }?.optString("fm"))
        }
    }
    // Gson stores an explicit JSON null despite the declared type.
    val tls: String? = vmessQRCode.tls
    when (tls) {
        null, "", "none" -> {}

        "tls", "reality" -> {
            bean.security = "tls"
            bean.sni = vmessQRCode.sni
            if (bean.sni.isNullOrBlank()) bean.sni = bean.host
            if (vmessQRCode.alpn != "none") bean.alpn = vmessQRCode.alpn
            bean.utlsFingerprint = vmessQRCode.fp
            bean.applyFragmentMask(options?.takeUnless { it.isNull("fm") }?.optString("fm"))
            bean.applyCertificateChecks(option("pcs"), option("vcn"))
        }

        else -> throw UnsupportedEntryException("unsupported security")
    }

    bean.applyEchParam(vmessQRCode.ech, tls == "reality", ::option)
    return bean
}

private fun parseCsvVMess(csv: String): VMessBean {
    val args = csv.split(",")

    val bean = VMessBean()

    bean.serverAddress = args[1]
    bean.serverPort = args[2].toInt()
    bean.encryption = args[3]
    bean.uuid = args[4].replace("\"", "")

    args.subList(5, args.size).forEach {
        when {
            it == "over-tls=true" -> bean.security = "tls"

            it.startsWith("tls-host=") -> bean.host = it.substringAfter("=")

            it.startsWith("obfs=") -> bean.type = it.substringAfter("=")

            it.startsWith("obfs-path=") || it.contains("Host:") -> {
                runCatching {
                    bean.path = it.substringAfter("obfs-path=\"").substringBefore("\"obfs")
                }
                runCatching {
                    bean.host = it.substringAfter("Host:").substringBefore("[")
                }
            }
        }
    }

    return bean
}

fun VMessBean.toV2rayN(): String {
    val bean = this
    return "vmess://" + VmessQRCode().apply {
        v = "2"
        ps = bean.name!!
        add = bean.serverAddress!!
        port = bean.serverPort.toString()
        id = bean.uuid!!
        aid = bean.alterId.toString()
        net = if (bean.type == "splithttp") "xhttp" else bean.type!!
        if (net == "xhttp") {
            mode = bean.xhttpMode
            if (!bean.xhttpExtra.isNullOrBlank()) {
                val converted = XhttpExtraConverter.singBoxToXray(bean.xhttpExtra!!)
                extra = runCatching { JsonParser.parseString(converted) }.getOrElse { com.google.gson.JsonPrimitive(converted) }
            }
        }
        if (net == "grpc") {
            authority = bean.grpcAuthority?.ifBlank { null }
            if (bean.grpcMultiMode == true) mode = "multi"
        }
        host = bean.host!!
        path = bean.path!!

        when (net) {
            "http" -> {
                if (!isTLS()) {
                    type = "http"
                    net = "tcp"
                }
            }

            "kcp" -> {
                if (bean.headerType!!.isNotBlank() && bean.headerType != "none") type = bean.headerType!!
                path = bean.mKcpSeed!!
                fm = bean.kcpFinalMask()
            }
        }
        if (net != "kcp") fm = bean.fragmentFinalMask()

        if (isTLS()) {
            tls = "tls"
            if (bean.realityPubKey!!.isNotBlank()) {
                tls = "reality"
            }
        }

        scy = bean.encryption!!
        sni = bean.sni!!
        alpn = bean.alpn!!.replace("\n", ",")
        fp = bean.utlsFingerprint!!
        if (bean.enableECH!!) ech = bean.echParam()
        if (isTLS() && bean.realityPubKey!!.isBlank()) {
            pcs = bean.pinnedPeerCertSha256!!.ifBlank { null }
            vcn = bean.verifyPeerCertByName!!.ifBlank { null }
        }
    }.let {
        Util.b64EncodeOneLine(Gson().toJson(it).toByteArray())
    }
}

fun StandardV2RayBean.toUriVMessVLESSTrojan(isTrojan: Boolean): String {
    // VMess
    if (this is VMessBean && !isVLESS) {
        return toV2rayN()
    }

    // VLESS & Trojan (ducksoft fmt)
    val builder = linkBuilder()
        .username(if (this is TrojanBean) password!! else uuid!!)
        .host(serverAddress!!)
        .port(serverPort!!)
        .addQueryParameter("type", type)

    if (isVLESS) {
        // Add encryption if configured
        if (vlessEncryption!!.isNotBlank() && vlessEncryption != "none") {
            builder.addQueryParameter("encryption", vlessEncryption)
        } else {
            builder.addQueryParameter("encryption", "none")
        }

        if (encryption != "auto") builder.addQueryParameter("flow", encryption)
    }

    when (type) {
        "tcp" -> {}

        "ws", "http", "httpupgrade" -> {
            if (host!!.isNotBlank()) {
                builder.addQueryParameter("host", host)
            }
            if (path!!.isNotBlank()) {
                builder.addQueryParameter("path", path)
            }
            if (type == "ws") {
                if (wsMaxEarlyData!! > 0) {
                    builder.addQueryParameter("ed", "$wsMaxEarlyData")
                    if (earlyDataHeaderName!!.isNotBlank()) {
                        builder.addQueryParameter("eh", earlyDataHeaderName)
                    }
                }
            } else if (type == "http" && !isTLS()) {
                builder.setQueryParameter("type", "tcp")
                builder.addQueryParameter("headerType", "http")
            }
        }

        "kcp" -> {
            if (headerType!!.isNotBlank() && headerType != "none") {
                builder.addQueryParameter("headerType", headerType)
            }
            if (mKcpSeed!!.isNotBlank()) {
                builder.addQueryParameter("seed", mKcpSeed)
            }
            if (kcpMtu != null && kcpMtu!! > 0) {
                builder.addQueryParameter("mtu", kcpMtu.toString())
            }
            if (kcpTti != null && kcpTti!! > 0) {
                builder.addQueryParameter("tti", kcpTti.toString())
            }
            if (kcpCwndMultiplier != null && kcpCwndMultiplier!! > 0) {
                builder.addQueryParameter("cwnd", kcpCwndMultiplier.toString())
            }
            kcpFinalMask()?.let { builder.addQueryParameter("fm", it) }
        }

        "xhttp", "splithttp" -> {
            builder.setQueryParameter("type", "xhttp")
            if (host!!.isNotBlank()) {
                builder.addQueryParameter("host", host)
            }
            if (path!!.isNotBlank()) {
                builder.addQueryParameter("path", path)
            }
            if (xhttpMode!!.isNotBlank()) {
                builder.addQueryParameter("mode", xhttpMode)
            }
            if (xhttpExtra!!.isNotBlank()) {
                builder.addQueryParameter("extra", XhttpExtraConverter.singBoxToXray(xhttpExtra!!))
            }
        }

        "grpc" -> {
            if (path!!.isNotBlank()) {
                builder.setQueryParameter("serviceName", path)
            }
            if (!grpcAuthority.isNullOrBlank()) builder.setQueryParameter("authority", grpcAuthority)
            if (grpcMultiMode == true) builder.setQueryParameter("mode", "multi")
        }
    }

    if (security!!.isNotBlank() && security != "none") {
        builder.addQueryParameter("security", security)
        when (security) {
            "tls" -> {
                if (sni!!.isNotBlank()) {
                    builder.addQueryParameter("sni", sni)
                }
                if (alpn!!.isNotBlank()) {
                    builder.addQueryParameter("alpn", alpn!!.replace("\n", ","))
                }
                if (certificates!!.isNotBlank()) {
                    builder.addQueryParameter("cert", certificates)
                }
                if (allowInsecure!!) {
                    builder.addQueryParameter("allowInsecure", "1")
                }
                if (utlsFingerprint!!.isNotBlank()) {
                    builder.addQueryParameter("fp", utlsFingerprint)
                }
                if (enableECH!!) {
                    echParam().takeIf { it.isNotBlank() }?.let { builder.addQueryParameter("ech", it) }
                }
                if (realityPubKey!!.isBlank()) {
                    if (pinnedPeerCertSha256!!.isNotBlank()) builder.addQueryParameter("pcs", pinnedPeerCertSha256)
                    if (verifyPeerCertByName!!.isNotBlank()) builder.addQueryParameter("vcn", verifyPeerCertByName)
                }
                if (realityPubKey!!.isNotBlank()) {
                    builder.setQueryParameter("security", "reality")
                    builder.addQueryParameter("pbk", realityPubKey)
                    builder.addQueryParameter("sid", realityShortId)
                }
                // Xray's Finalmask form of the profile's TLS fragmentation.
                if (type != "kcp") fragmentFinalMask()?.let { builder.addQueryParameter("fm", it) }
            }
        }
    } else if (isTrojan) {
        // Trojan links without security are read as TLS.
        builder.addQueryParameter("security", "none")
    }

    when (packetEncoding) {
        1 -> {
            builder.addQueryParameter("packetEncoding", "packetaddr")
        }

        2 -> {
            builder.addQueryParameter("packetEncoding", "xudp")
        }
    }

    if (name!!.isNotBlank()) {
        builder.encodedFragment(name!!.urlSafe())
    }

    return builder.toLink(if (isTrojan) "trojan" else "vless")
}

fun buildSingBoxOutboundStreamSettings(bean: StandardV2RayBean): V2RayTransportOptions? {
    when (bean.type) {
        "tcp" -> {
            return null
        }

        "ws" -> {
            return V2RayTransportOptions_WebsocketOptions().apply {
                type = "ws"
                headers = if (bean.host!!.isNotBlank()) mapOf("Host" to bean.host!!) else emptyMap()

                if (bean.path!!.contains("?ed=")) {
                    path = bean.path!!.substringBefore("?ed=")
                    max_early_data = bean.path!!.substringAfter("?ed=").toIntOrNull() ?: 2048
                    early_data_header_name = "Sec-WebSocket-Protocol"
                } else {
                    path = bean.path.takeIf { it!!.isNotBlank() } ?: "/"
                }

                if (bean.wsMaxEarlyData!! > 0) {
                    max_early_data = bean.wsMaxEarlyData
                }

                if (bean.earlyDataHeaderName!!.isNotBlank()) {
                    early_data_header_name = bean.earlyDataHeaderName
                }
            }
        }

        "kcp" -> {
            return V2RayTransportOptions_KCPOptions().apply {
                type = "kcp"
                mtu = if (bean.kcpMtu != null && bean.kcpMtu!! > 0) bean.kcpMtu!! else 1350
                tti = if (bean.kcpTti != null && bean.kcpTti!! > 0) bean.kcpTti!! else 50
                uplink_capacity = 12
                downlink_capacity = 100
                congestion = false
                read_buffer_size = 1
                write_buffer_size = 1
                if (bean.kcpCwndMultiplier != null && bean.kcpCwndMultiplier!! > 0) {
                    cwnd_multiplier = bean.kcpCwndMultiplier!!
                }
                header_type = bean.headerType.takeIf { it!!.isNotBlank() } ?: "none"
                if (bean.mKcpSeed!!.isNotBlank()) {
                    seed = bean.mKcpSeed
                } else if (bean.kcpLegacy == true) {
                    // A seed replaces the checksum, so share links carry only one of them.
                    legacy = true
                }
            }
        }

        "http" -> {
            return V2RayTransportOptions_HTTPOptions().apply {
                type = "http"
                if (!bean.isTLS()) method = "GET" // v2ray tcp header
                if (bean.host!!.isNotBlank()) {
                    host = bean.host!!.split(",")
                }
                path = bean.path.takeIf { it!!.isNotBlank() } ?: "/"
            }
        }

        "quic" -> {
            return V2RayTransportOptions().apply {
                type = "quic"
            }
        }

        "grpc" -> {
            return V2RayTransportOptions_GRPCOptions().apply {
                type = "grpc"
                service_name = bean.path
            }
        }

        "httpupgrade" -> {
            return V2RayTransportOptions_HTTPUpgradeOptions().apply {
                type = "httpupgrade"
                host = bean.host
                path = bean.path
            }
        }

        "xhttp", "splithttp" -> {
            val baseConfig = V2RayTransportOptions_XHTTPOptions().apply {
                type = "xhttp"
                mode = bean.xhttpMode.takeIf { it!!.isNotBlank() } ?: "auto"
                host = bean.host.takeIf { it!!.isNotBlank() }
                path = bean.path.takeIf { it!!.isNotBlank() } ?: "/"
            }
            if (bean.xhttpExtra.isNullOrBlank()) return baseConfig
            val extraJson = try {
                JSONObject(bean.xhttpExtra!!)
            } catch (_: Exception) {
                error("Invalid XHTTP extra settings")
            }
            val coreExtra = XhttpExtraConverter.forCore(extraJson)
            return try {
                val gson = Gson()
                val baseJson = JSONObject(gson.toJson(baseConfig))
                coreExtra.keys().forEach { key -> baseJson.put(key, coreExtra.get(key)) }
                gson.fromJson(baseJson.toString(), V2RayTransportOptions_XHTTPOptions::class.java)
            } catch (_: Exception) {
                error("Invalid XHTTP extra settings")
            }
        }
    }

    return null
}

fun buildSingBoxOutboundTLS(bean: StandardV2RayBean): OutboundTLSOptions? {
    val echOptions = bean.standardEch()
    if (bean.security != "tls") return null
    return OutboundTLSOptions().apply {
        enabled = true
        insecure = bean.allowInsecure!! || DataStore.globalAllowInsecure
        if (bean.sni!!.isNotBlank()) server_name = bean.sni
        if (bean.alpn!!.isNotBlank()) {
            // when the transport protocol is WebSocket, filter out h2 and h3
            val alpnList = bean.alpn!!.listByLineOrComma()
            if (bean.type == "ws") {
                val filtered = alpnList.filter { it == "http/1.1" }
                if (filtered.isNotEmpty()) alpn = filtered
            } else {
                alpn = alpnList
            }
        }
        if (bean.realityPubKey!!.isBlank()) {
            // Xray semantics in the core: a pinned leaf is trusted as it is, a pinned CA becomes the only root.
            bean.pinnedPeerCertSha256!!.listByLineOrComma().takeIf { it.isNotEmpty() }?.let { certificate_sha256 = it }
            bean.verifyPeerCertByName!!.listByLineOrComma().takeIf { it.isNotEmpty() }?.let { verify_certificate_by_name = it }
        }
        // The pins decide trust; the core refuses a custom CA beside them.
        if (bean.certificates!!.isNotBlank() && certificate_sha256 == null) certificate = bean.certificates
        // The core splits the ClientHello into TCP segments, REALITY's too.
        if (bean.tlsFragment == true) fragment = true
        var fp = bean.utlsFingerprint
        if (bean.realityPubKey!!.isNotBlank()) {
            reality = OutboundRealityOptions().apply {
                enabled = true
                public_key = bean.realityPubKey
                short_id = bean.realityShortId
            }
            if (fp.isNullOrBlank()) fp = "chrome"
        }
        if (fp!!.isNotBlank()) {
            utls = OutboundUTLSOptions().apply {
                enabled = true
                fingerprint = fp
            }
        }
        ech = echOptions
    }
}

fun buildSingBoxOutboundStandardV2RayBean(bean: StandardV2RayBean, nativeStream: Boolean = false): Outbound {
    when (bean) {
        is HttpBean -> {
            return Outbound_HTTPOptions().apply {
                type = "http"
                server = bean.serverAddress
                server_port = bean.serverPort
                username = bean.username
                password = bean.password
                tls = buildSingBoxOutboundTLS(bean)
            }
        }

        is VMessBean -> {
            if (bean.isVLESS) {
                return Outbound_VLESSOptions().apply {
                    type = "vless"
                    server = bean.serverAddress
                    server_port = bean.serverPort
                    uuid = bean.uuid
                    if (bean.encryption!!.isNotBlank() && bean.encryption != "auto") {
                        // Only Xray understands Vision's UDP/443 suffix.
                        flow = bean.encryption?.removeSuffix("-udp443")
                    }
                    if (bean.vlessEncryption!!.isNotBlank() && bean.vlessEncryption != "none") {
                        encryption = bean.vlessEncryption
                    }
                    when (bean.packetEncoding) {
                        0 -> packet_encoding = ""
                        1 -> packet_encoding = "packetaddr"
                        2 -> packet_encoding = "xudp"
                    }
                    if (!nativeStream) {
                        tls = buildSingBoxOutboundTLS(bean)
                        transport = buildSingBoxOutboundStreamSettings(bean)
                    }
                }
            }
            return Outbound_VMessOptions().apply {
                type = "vmess"
                server = bean.serverAddress
                server_port = bean.serverPort
                uuid = bean.uuid
                alter_id = bean.alterId
                security = bean.encryption.takeIf { it!!.isNotBlank() } ?: "auto"
                when (bean.packetEncoding) {
                    0 -> packet_encoding = ""
                    1 -> packet_encoding = "packetaddr"
                    2 -> packet_encoding = "xudp"
                }
                if (!nativeStream) {
                    tls = buildSingBoxOutboundTLS(bean)
                    transport = buildSingBoxOutboundStreamSettings(bean)
                }
            }
        }

        is TrojanBean -> {
            return Outbound_TrojanOptions().apply {
                type = "trojan"
                server = bean.serverAddress
                server_port = bean.serverPort
                password = bean.password
                if (!nativeStream) {
                    tls = buildSingBoxOutboundTLS(bean)
                    transport = buildSingBoxOutboundStreamSettings(bean)
                }
            }
        }

        else -> throw IllegalStateException("can't reach")
    }
}
