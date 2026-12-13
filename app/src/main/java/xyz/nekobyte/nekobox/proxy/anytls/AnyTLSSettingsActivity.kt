package xyz.nekobyte.nekobox.proxy.anytls

import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.canonicalEchConfig
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField

class AnyTLSSettingsActivity : ProfileEditorActivity<AnyTLSBean>(R.xml.anytls_preferences) {

    override fun createBean() = AnyTLSBean()

    override fun fields(bean: AnyTLSBean) = serverFields("name") + listOf(
        textField("password", AnyTLSBean::password, secret = true),
        textField("sni", AnyTLSBean::sni),
        textField("alpn", AnyTLSBean::alpn),
        textField("certificates", AnyTLSBean::certificates, lines = 3),
        switchField("allowInsecure", AnyTLSBean::allowInsecure),
        textField("utlsFingerprint", AnyTLSBean::utlsFingerprint),
        textField("realityPubKey", AnyTLSBean::realityPubKey),
        textField("realityShortId", AnyTLSBean::realityShortId),
        switchField("enableECH", AnyTLSBean::enableECH),
        textField("echConfig", AnyTLSBean::echConfig, lines = 3),
    )

    override fun shows(key: String, values: Map<String, String>) = key != "echConfig" || values["enableECH"].toBoolean()

    override fun problem(key: String, values: Map<String, String>) = if (key == "echConfig") preview(values)?.let(::beanProblem) else null

    override fun beanProblem(bean: AnyTLSBean): String? {
        if (bean.enableECH != true) return null
        return (bean.echConflict() ?: echConfigProblem(bean.echConfig))?.let { getString(it) }
    }
}

internal fun echConfigProblem(config: String?): Int? = try {
    if (!config.isNullOrBlank()) canonicalEchConfig(config)
    null
} catch (_: IllegalArgumentException) {
    R.string.ech_config_invalid
}
