package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.numberField
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField

class SocksSettingsActivity : ProfileEditorActivity<SOCKSBean>(R.xml.socks_preferences) {
    override fun createBean() = SOCKSBean()

    override fun fields(bean: SOCKSBean) = serverFields(Key.PROFILE_NAME) + listOf(
        numberField(Key.SERVER_PROTOCOL, SOCKSBean::protocol),
        textField(Key.SERVER_USERNAME, SOCKSBean::username),
        textField(Key.SERVER_PASSWORD, SOCKSBean::password, secret = true),
        switchField("sUoT", SOCKSBean::sUoT),
    )

    // Only SOCKS5 has a password.
    override fun shows(key: String, values: Map<String, String>) = key != Key.SERVER_PASSWORD || values[Key.SERVER_PROTOCOL] == SOCKSBean.PROTOCOL_SOCKS5.toString()
}
