package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.snell.SnellBean
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.numberField
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField

class SnellSettingsActivity : ProfileEditorActivity<SnellBean>(R.xml.snell_preferences) {

    override fun createBean() = SnellBean()

    override fun fields(bean: SnellBean) = serverFields("name") + listOf(
        textField("psk", SnellBean::psk, secret = true),
        numberField("version", SnellBean::version),
        textField("network", SnellBean::network),
        textField("obfsMode", SnellBean::obfsMode),
        textField("obfsHost", SnellBean::obfsHost),
        switchField("reuse", SnellBean::reuse),
    )

    // The version decides which network and obfuscation are allowed (adjust).
    override val linkedFields = listOf(setOf("version", "network", "obfsMode"))

    private fun Map<String, String>.version() = this["version"]?.toIntOrNull() ?: 4

    // Connection reuse came with version 4.
    override fun shows(key: String, values: Map<String, String>) = key != "reuse" || values.version() >= 4

    // Versions 1 and 2 carry no UDP; version 4 has no TLS obfuscation.
    override fun choices(key: String, values: Map<String, String>) = when {
        key == "network" && values.version() <= 2 -> listOf("Auto" to "", "TCP" to "tcp")
        key == "obfsMode" && values.version() >= 4 -> listOf("None" to "", "HTTP" to "http")
        else -> null
    }

    override fun adjust(values: Map<String, String>) = values.toMutableMap().apply {
        if (values.version() <= 2 && this["network"] == "udp") this["network"] = ""
        if (values.version() >= 4 && this["obfsMode"] == "tls") this["obfsMode"] = ""
    }
}
