package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.hysteria.HysteriaBean
import xyz.nekobyte.nekobox.fmt.hysteria.canonicalHysteria2ECHConfig
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity

class HysteriaSettingsActivity : ProfileEditorActivity<HysteriaBean>() {

    override fun createEntity() = HysteriaBean().applyDefaultValues()

    override val schema = R.xml.hysteria_preferences
    override val secrets = setOf(Key.SERVER_PASSWORD, Key.SERVER_OBFS)
    override val folded = setOf(Key.SERVER_UPLOAD_SPEED, Key.SERVER_DOWNLOAD_SPEED, Key.SERVER_HOP_INTERVAL, "serverHy2EchCategory")
    override val numbers = listOf(Key.SERVER_HY2_GECKO_MIN_PACKET, Key.SERVER_HY2_GECKO_MAX_PACKET, Key.SERVER_UPLOAD_SPEED, Key.SERVER_DOWNLOAD_SPEED, Key.SERVER_HOP_INTERVAL)
        .associateWith { WHOLE_NUMBER }
    override val multiline = setOf(Key.SERVER_CERTIFICATES, Key.SERVER_HY2_ECH_CONFIG)

    override fun shown(key: String): Boolean {
        val obfs = text(Key.SERVER_HY2_OBFS_TYPE).toIntOrNull() ?: HysteriaBean.OBFS_NONE
        return when (key) {
            Key.SERVER_HY2_ECH_CONFIG -> flag(Key.SERVER_HY2_ECH_ENABLED)
            Key.SERVER_OBFS -> obfs != HysteriaBean.OBFS_NONE
            Key.SERVER_HY2_GECKO_MIN_PACKET, Key.SERVER_HY2_GECKO_MAX_PACKET -> obfs == HysteriaBean.OBFS_GECKO
            else -> true
        }
    }

    override fun problem(key: String, value: String) = if (key == Key.SERVER_HY2_ECH_CONFIG) {
        runCatching { canonicalHysteria2ECHConfig(value) }.exceptionOrNull()?.let { it.message ?: getString(R.string.hysteria2_ech_config_invalid) }
    } else {
        null
    }

    override fun HysteriaBean.init() {
        DataStore.profileName = name!!
        DataStore.serverAddress = serverAddress!!
        DataStore.serverPorts = serverPorts!!
        DataStore.serverObfs = obfuscation!!
        DataStore.serverHy2ObfsType = hysteria2ObfsType!!
        DataStore.serverHy2GeckoMinPacket = geckoMinPacketSize!!
        DataStore.serverHy2GeckoMaxPacket = geckoMaxPacketSize!!
        DataStore.serverHy2EchEnabled = enableECH!!
        DataStore.serverHy2EchConfig = echConfig!!
        DataStore.serverPassword = authPayload!!
        DataStore.serverSNI = sni!!
        DataStore.serverCertificates = caText!!
        DataStore.serverAllowInsecure = allowInsecure!!
        DataStore.serverUploadSpeed = uploadMbps!!
        DataStore.serverDownloadSpeed = downloadMbps!!
        DataStore.serverHopInterval = hopInterval!!
    }

    override fun HysteriaBean.serialize() {
        check(protocolVersion == 2) { getString(R.string.hysteria1_retired) }
        name = DataStore.profileName
        serverAddress = DataStore.serverAddress
        serverPorts = DataStore.serverPorts
        obfuscation = DataStore.serverObfs
        hysteria2ObfsType = DataStore.serverHy2ObfsType
        geckoMinPacketSize = DataStore.serverHy2GeckoMinPacket
        geckoMaxPacketSize = DataStore.serverHy2GeckoMaxPacket
        enableECH = DataStore.serverHy2EchEnabled
        echConfig = DataStore.serverHy2EchConfig
        authPayload = DataStore.serverPassword
        sni = DataStore.serverSNI
        caText = DataStore.serverCertificates
        allowInsecure = DataStore.serverAllowInsecure
        uploadMbps = DataStore.serverUploadSpeed
        downloadMbps = DataStore.serverDownloadSpeed
        hopInterval = DataStore.serverHopInterval
    }
}
