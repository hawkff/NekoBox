package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.tuic.TuicBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity

class TuicSettingsActivity : ProfileEditorActivity<TuicBean>() {

    override fun createEntity() = TuicBean().applyDefaultValues()

    override val schema = R.xml.tuic_preferences

    // The UUID is the user's half of the credentials.
    override val secrets = setOf(Key.SERVER_USERNAME, Key.SERVER_PASSWORD)
    override val folded = setOf(Key.SERVER_CERTIFICATES, Key.SERVER_DISABLE_SNI, Key.SERVER_REDUCE_RTT)
    override val numbers = mapOf(Key.SERVER_PORT to PORT)
    override val multiline = setOf(Key.SERVER_CERTIFICATES)

    // Without SNI there is no name to send.
    override fun shown(key: String) = key != Key.SERVER_SNI || !flag(Key.SERVER_DISABLE_SNI)

    override fun TuicBean.init() {
        DataStore.profileName = name!!
        DataStore.serverAddress = serverAddress!!
        DataStore.serverPort = serverPort!!
        DataStore.serverUsername = uuid!!
        DataStore.serverPassword = token!!
        DataStore.serverALPN = alpn!!
        DataStore.serverCertificates = caText!!
        DataStore.serverUDPRelayMode = udpRelayMode!!
        DataStore.serverCongestionController = congestionController!!
        DataStore.serverDisableSNI = disableSNI!!
        DataStore.serverSNI = sni!!
        DataStore.serverReduceRTT = reduceRTT!!
        DataStore.serverAllowInsecure = allowInsecure!!
    }

    override fun TuicBean.serialize() {
        name = DataStore.profileName
        serverAddress = DataStore.serverAddress
        serverPort = DataStore.serverPort
        uuid = DataStore.serverUsername
        token = DataStore.serverPassword
        alpn = DataStore.serverALPN
        caText = DataStore.serverCertificates
        udpRelayMode = DataStore.serverUDPRelayMode
        congestionController = DataStore.serverCongestionController
        disableSNI = DataStore.serverDisableSNI
        sni = DataStore.serverSNI
        reduceRTT = DataStore.serverReduceRTT
        allowInsecure = DataStore.serverAllowInsecure
    }
}
