package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.http.HttpBean
import xyz.nekobyte.nekobox.fmt.trojan.TrojanBean
import xyz.nekobyte.nekobox.fmt.v2ray.StandardV2RayBean
import xyz.nekobyte.nekobox.fmt.v2ray.VMessBean
import xyz.nekobyte.nekobox.fmt.v2ray.standardEch
import xyz.nekobyte.nekobox.group.UnsupportedEntryException
import xyz.nekobyte.nekobox.ui.compose.FieldKind
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.ProfileField
import xyz.nekobyte.nekobox.ui.compose.numberField
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField

/** The editor of HTTP, VMess, VLESS and Trojan profiles, which share one schema; each shows the rows it has. */
abstract class StandardV2RaySettingsActivity : ProfileEditorActivity<StandardV2RayBean>(R.xml.standard_v2ray_preferences) {

    private enum class Kind { HTTP, VMESS, VLESS, TROJAN }

    private var kind = Kind.VMESS

    // A field of one kind of bean, given only for a bean of that kind.
    @Suppress("UNCHECKED_CAST")
    private fun <T : StandardV2RayBean> ProfileField<T>.ofAny() = this as ProfileField<StandardV2RayBean>

    override fun fields(bean: StandardV2RayBean): List<ProfileField<StandardV2RayBean>> {
        kind = when {
            bean is HttpBean -> Kind.HTTP
            bean is TrojanBean -> Kind.TROJAN
            bean.isVLESS -> Kind.VLESS
            else -> Kind.VMESS
        }
        val credentials = when (bean) {
            is HttpBean -> listOf(textField("username", HttpBean::username).ofAny(), textField("password", HttpBean::password, secret = true).ofAny())

            // Trojan's password is under the user ID's row.
            is TrojanBean -> listOf(textField("uuid", TrojanBean::password, secret = true).ofAny())

            is VMessBean -> listOf(textField("uuid", StandardV2RayBean::uuid, secret = true), numberField("alterId", VMessBean::alterId, FieldKind.DIGITS).ofAny())

            else -> listOf(textField("uuid", StandardV2RayBean::uuid, secret = true))
        }
        return serverFields("name") + credentials + listOf(
            textField("encryption", StandardV2RayBean::encryption),
            textField("vlessEncryption", StandardV2RayBean::vlessEncryption),
            numberField("packetEncoding", StandardV2RayBean::packetEncoding),
            textField(Key.PROXY_ENGINE, StandardV2RayBean::proxyEngine),
            textField("type", StandardV2RayBean::type),
            textField("host", StandardV2RayBean::host),
            textField("path", StandardV2RayBean::path),
            textField("grpcAuthority", StandardV2RayBean::grpcAuthority),
            switchField("grpcMultiMode", StandardV2RayBean::grpcMultiMode),
            textField("headerType", StandardV2RayBean::headerType),
            numberField("kcpCwndMultiplier", StandardV2RayBean::kcpCwndMultiplier),
            textField("mKcpSeed", StandardV2RayBean::mKcpSeed, secret = true),
            numberField("kcpMtu", StandardV2RayBean::kcpMtu),
            numberField("kcpTti", StandardV2RayBean::kcpTti),
            switchField("kcpLegacy", StandardV2RayBean::kcpLegacy),
            textField("security", StandardV2RayBean::security),
            numberField("wsMaxEarlyData", StandardV2RayBean::wsMaxEarlyData),
            textField("earlyDataHeaderName", StandardV2RayBean::earlyDataHeaderName),
            textField("xhttpMode", StandardV2RayBean::xhttpMode),
            // Its headers can carry a credential.
            textField("xhttpExtra", StandardV2RayBean::xhttpExtra, secret = true, lines = 2),
            textField("sni", StandardV2RayBean::sni),
            textField("alpn", StandardV2RayBean::alpn),
            textField("certificates", StandardV2RayBean::certificates, lines = 2),
            textField("pinnedPeerCertSha256", StandardV2RayBean::pinnedPeerCertSha256),
            textField("verifyPeerCertByName", StandardV2RayBean::verifyPeerCertByName),
            switchField("allowInsecure", StandardV2RayBean::allowInsecure),
            switchField("tlsFragment", StandardV2RayBean::tlsFragment),
            textField("utlsFingerprint", StandardV2RayBean::utlsFingerprint),
            textField("realityPubKey", StandardV2RayBean::realityPubKey),
            textField("realityShortId", StandardV2RayBean::realityShortId),
            switchField("enableMux", StandardV2RayBean::enableMux),
            numberField("muxType", StandardV2RayBean::muxType),
            numberField("muxMode", StandardV2RayBean::muxMode),
            numberField("muxConcurrency", StandardV2RayBean::muxConcurrency),
            numberField("muxMaxConnections", StandardV2RayBean::muxMaxConnections),
            numberField("muxMinStreams", StandardV2RayBean::muxMinStreams),
            switchField("muxPadding", StandardV2RayBean::muxPadding),
            switchField("muxBrutal", StandardV2RayBean::muxBrutal),
            numberField("muxBrutalUpMbps", StandardV2RayBean::muxBrutalUpMbps),
            numberField("muxBrutalDownMbps", StandardV2RayBean::muxBrutalDownMbps),
            switchField("enableECH", StandardV2RayBean::enableECH),
            // An imported DoH URL can include a private token.
            textField("echConfig", StandardV2RayBean::echConfig, secret = true, lines = 3),
        )
    }

    // VLESS is a VMess profile whose Alter ID is -1: one is not edited as the other.
    override fun kindOf(bean: AbstractBean) = if (bean is VMessBean && bean.isVLESS) "VLESS" else super.kindOf(bean)

    override val foldedCategories = setOf(Key.SERVER_WS_CATEGORY, "serverMuxCategory", Key.SERVER_ECH_CATEORY)

    override fun shows(key: String, values: Map<String, String>): Boolean {
        val network = values["type"]
        return when (key) {
            Key.PROXY_ENGINE, "type" -> kind != Kind.HTTP

            "encryption", "packetEncoding" -> kind == Kind.VMESS || kind == Kind.VLESS

            "alterId" -> kind == Kind.VMESS

            "vlessEncryption" -> kind == Kind.VLESS

            // The transport's rows, for the transport picked.
            "host" -> network in setOf("http", "ws", "httpupgrade", "xhttp")

            "path" -> network in setOf("http", "ws", "grpc", "httpupgrade", "xhttp")

            "grpcAuthority", "grpcMultiMode" -> kind != Kind.HTTP && network == "grpc"

            "headerType", "kcpCwndMultiplier", "mKcpSeed", "kcpMtu", "kcpTti", "kcpLegacy" -> network == "kcp"

            "wsMaxEarlyData", "earlyDataHeaderName" -> network == "ws"

            "xhttpMode", "xhttpExtra" -> network == "xhttp"

            // TLS's rows, with TLS.
            "sni", "alpn", "certificates", "pinnedPeerCertSha256", "verifyPeerCertByName", "allowInsecure", "tlsFragment",
            "utlsFingerprint", "realityPubKey", "realityShortId",
            -> "tls" in values["security"].orEmpty()

            // Keep the switch reachable if TLS was just turned off.
            "enableECH" -> values["security"] == "tls" || values[key].toBoolean()

            "echConfig" -> values["enableECH"].toBoolean()

            else -> showsMux(key, values)
        }
    }

    override fun problem(key: String, values: Map<String, String>): String? = if (key == "echConfig") preview(values)?.let(::beanProblem) else null

    override fun beanProblem(bean: StandardV2RayBean): String? = try {
        bean.standardEch()
        null
    } catch (e: UnsupportedEntryException) {
        // An unrelated edit may keep a legacy config as stored. Connecting still requires valid ECH.
        val stored = storedProfile?.requireBean() as? StandardV2RayBean
        if (stored?.echSettings() == bean.echSettings()) null else e.message
    }

    private fun StandardV2RayBean.echSettings() = listOf(enableECH, echConfig, security, realityPubKey, sni, serverAddress, type, utlsFingerprint, alpn, xhttpExtra)

    override fun label(key: String, values: Map<String, String>): String? {
        val network = values["type"]
        return when (key) {
            "uuid" -> if (kind == Kind.TROJAN) getString(R.string.password) else null

            "encryption" -> if (kind == Kind.VLESS) getString(R.string.xtls_flow) else null

            "host" -> when (network) {
                "ws" -> getString(R.string.ws_host)
                "httpupgrade" -> getString(R.string.http_upgrade_host)
                "xhttp" -> getString(R.string.xhttp_host)
                else -> getString(R.string.http_host)
            }

            "path" -> when (network) {
                "ws" -> getString(R.string.ws_path)
                "grpc" -> getString(R.string.grpc_service_name)
                "httpupgrade" -> getString(R.string.http_upgrade_path)
                "xhttp" -> getString(R.string.xhttp_path)
                else -> getString(R.string.http_path)
            }

            else -> null
        }
    }

    override fun choices(key: String, values: Map<String, String>) = when {
        key == Key.PROXY_ENGINE -> listOf(getString(R.string.proxy_engine_inherit) to "") +
            resources.getStringArray(R.array.proxy_engines).zip(resources.getStringArray(R.array.proxy_engine_values))

        key == "encryption" && kind == Kind.VLESS -> resources.getStringArray(R.array.xtls_flow_value).map { it to it }

        else -> null
    }
}
