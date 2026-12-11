package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.tuic.TuicBean
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField

class TuicSettingsActivity : ProfileEditorActivity<TuicBean>(R.xml.tuic_preferences) {

    override fun createBean() = TuicBean()

    // The UUID is the user's half of the credentials.
    override fun fields(bean: TuicBean) = serverFields(Key.PROFILE_NAME) + listOf(
        textField(Key.SERVER_USERNAME, TuicBean::uuid, secret = true),
        textField(Key.SERVER_PASSWORD, TuicBean::token, secret = true),
        textField(Key.SERVER_ALPN, TuicBean::alpn),
        textField(Key.SERVER_CERTIFICATES, TuicBean::caText, lines = 3),
        textField(Key.SERVER_UDP_RELAY_MODE, TuicBean::udpRelayMode),
        textField(Key.SERVER_CONGESTION_CONTROLLER, TuicBean::congestionController),
        switchField(Key.SERVER_DISABLE_SNI, TuicBean::disableSNI),
        textField(Key.SERVER_SNI, TuicBean::sni),
        switchField(Key.SERVER_REDUCE_RTT, TuicBean::reduceRTT),
        switchField(Key.SERVER_ALLOW_INSECURE, TuicBean::allowInsecure),
    )

    // Without SNI there is no name to send: the field shows its value and takes no edits.
    override fun editable(key: String, values: Map<String, String>) = key != Key.SERVER_SNI || !values[Key.SERVER_DISABLE_SNI].toBoolean()
}
