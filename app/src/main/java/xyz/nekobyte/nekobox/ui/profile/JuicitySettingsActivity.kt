package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.juicity.JuicityBean
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField

class JuicitySettingsActivity : ProfileEditorActivity<JuicityBean>(R.xml.juicity_preferences) {

    override fun createBean() = JuicityBean()

    override fun fields(bean: JuicityBean) = serverFields(Key.PROFILE_NAME) + listOf(
        textField(Key.SERVER_USER_ID, JuicityBean::uuid, secret = true),
        textField(Key.SERVER_PASSWORD, JuicityBean::password, secret = true),
        textField(Key.SERVER_SNI, JuicityBean::sni),
        textField(Key.SERVER_PINNED_CERT_CHAIN_SHA256, JuicityBean::pinnedCertchainSha256),
        switchField(Key.SERVER_ALLOW_INSECURE, JuicityBean::allowInsecure),
    )
}
