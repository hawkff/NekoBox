package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.hysteria.HysteriaBean
import xyz.nekobyte.nekobox.fmt.hysteria.canonicalHysteria2ECHConfig
import xyz.nekobyte.nekobox.ui.compose.FieldKind
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.numberField
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField

class HysteriaSettingsActivity : ProfileEditorActivity<HysteriaBean>(R.xml.hysteria_preferences) {

    override fun createBean() = HysteriaBean()

    override fun fields(bean: HysteriaBean) = listOf(
        textField(Key.PROFILE_NAME, HysteriaBean::name),
        textField(Key.SERVER_ADDRESS, HysteriaBean::serverAddress),
        textField("serverPorts", HysteriaBean::serverPorts),
        numberField(Key.SERVER_HY2_OBFS_TYPE, HysteriaBean::hysteria2ObfsType),
        textField(Key.SERVER_OBFS, HysteriaBean::obfuscation, secret = true),
        numberField(Key.SERVER_HY2_GECKO_MIN_PACKET, HysteriaBean::geckoMinPacketSize, FieldKind.UNSIGNED, blank = 512),
        numberField(Key.SERVER_HY2_GECKO_MAX_PACKET, HysteriaBean::geckoMaxPacketSize, FieldKind.UNSIGNED, blank = 1200),
        textField(Key.SERVER_PASSWORD, HysteriaBean::authPayload, secret = true),
        textField(Key.SERVER_SNI, HysteriaBean::sni),
        textField(Key.SERVER_CERTIFICATES, HysteriaBean::caText, lines = 3),
        switchField(Key.SERVER_ALLOW_INSECURE, HysteriaBean::allowInsecure),
        numberField(Key.SERVER_UPLOAD_SPEED, HysteriaBean::uploadMbps, FieldKind.UNSIGNED),
        numberField(Key.SERVER_DOWNLOAD_SPEED, HysteriaBean::downloadMbps, FieldKind.UNSIGNED),
        // Cleared, these fall back to their defaults, as main's settings did.
        numberField(Key.SERVER_HOP_INTERVAL, HysteriaBean::hopInterval, FieldKind.UNSIGNED, blank = 10),
        switchField(Key.SERVER_HY2_ECH_ENABLED, HysteriaBean::enableECH),
        textField(Key.SERVER_HY2_ECH_CONFIG, HysteriaBean::echConfig, lines = 3),
    )

    // The obfuscation password goes with an obfuscation, the packet sizes with Gecko's; the ECH config with ECH.
    override fun shows(key: String, values: Map<String, String>): Boolean {
        val obfs = values[Key.SERVER_HY2_OBFS_TYPE]?.toIntOrNull() ?: HysteriaBean.OBFS_NONE
        return when (key) {
            Key.SERVER_HY2_ECH_CONFIG -> values[Key.SERVER_HY2_ECH_ENABLED].toBoolean()
            Key.SERVER_OBFS -> obfs != HysteriaBean.OBFS_NONE
            Key.SERVER_HY2_GECKO_MIN_PACKET, Key.SERVER_HY2_GECKO_MAX_PACKET -> obfs == HysteriaBean.OBFS_GECKO
            else -> true
        }
    }

    override fun problem(key: String, values: Map<String, String>) = if (key == Key.SERVER_HY2_ECH_CONFIG) {
        runCatching { canonicalHysteria2ECHConfig(values[key].orEmpty()) }.exceptionOrNull()?.let { it.message ?: getString(R.string.hysteria2_ech_config_invalid) }
    } else {
        null
    }
}
