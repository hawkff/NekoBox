package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.shadowsocks.ShadowsocksBean
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.ProfileField
import xyz.nekobyte.nekobox.ui.compose.numberField
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField

class ShadowsocksSettingsActivity : ProfileEditorActivity<ShadowsocksBean>(R.xml.shadowsocks_preferences) {

    override fun createBean() = ShadowsocksBean()

    // The plugin is stored as "name;options"; no name, no plugin.
    private fun plugin(name: String, options: String) = if (name.isNotBlank()) "$name;$options" else ""

    override fun fields(bean: ShadowsocksBean) = serverFields("name") + listOf(
        textField("method", ShadowsocksBean::method),
        textField("password", ShadowsocksBean::password, secret = true),
        ProfileField<ShadowsocksBean>("pluginName", { it.plugin.orEmpty().substringBefore(";") }, { bean, name -> bean.plugin = plugin(name, bean.plugin.orEmpty().substringAfter(";", "")) }),
        ProfileField<ShadowsocksBean>("pluginConfig", { it.plugin.orEmpty().substringAfter(";", "") }, { bean, options -> bean.plugin = plugin(bean.plugin.orEmpty().substringBefore(";"), options) }),
        switchField("sUoT", ShadowsocksBean::sUoT),
        switchField("enableMux", ShadowsocksBean::enableMux),
        numberField("muxType", ShadowsocksBean::muxType),
        numberField("muxMode", ShadowsocksBean::muxMode),
        numberField("muxConcurrency", ShadowsocksBean::muxConcurrency),
        numberField("muxMaxConnections", ShadowsocksBean::muxMaxConnections),
        numberField("muxMinStreams", ShadowsocksBean::muxMinStreams),
        switchField("muxPadding", ShadowsocksBean::muxPadding),
        switchField("muxBrutal", ShadowsocksBean::muxBrutal),
        numberField("muxBrutalUpMbps", ShadowsocksBean::muxBrutalUpMbps),
        numberField("muxBrutalDownMbps", ShadowsocksBean::muxBrutalDownMbps),
    )

    // One string holds both.
    override val linkedFields = listOf(setOf("pluginName", "pluginConfig"))

    override fun shows(key: String, values: Map<String, String>) = showsMux(key, values)
}

/**
 * Whether the multiplexing row [key] shows, as Shadowsocks and the V2Ray-like editors have them: the stream limit in the
 * streams mode (0), the connection limits in the other; Brutal's speeds while it is on. Any other row shows.
 */
internal fun showsMux(key: String, values: Map<String, String>) = when (key) {
    "muxConcurrency" -> values["muxMode"] == "0"
    "muxMaxConnections", "muxMinStreams" -> values["muxMode"] != "0"
    "muxBrutalUpMbps", "muxBrutalDownMbps" -> values["muxBrutal"] == "true"
    else -> true
}
