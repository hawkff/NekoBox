package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.shadowsocksr.ShadowsocksRBean
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.textField

class ShadowsocksRSettingsActivity : ProfileEditorActivity<ShadowsocksRBean>(R.xml.shadowsocksr_preferences) {

    override fun createBean() = ShadowsocksRBean()

    override fun fields(bean: ShadowsocksRBean) = serverFields(Key.PROFILE_NAME) + listOf(
        textField(Key.SERVER_METHOD, ShadowsocksRBean::method),
        textField(Key.SERVER_PASSWORD, ShadowsocksRBean::password, secret = true),
        textField(Key.SERVER_PROTOCOL, ShadowsocksRBean::protocol),
        // It can be a user's "uid:password".
        textField(Key.SERVER_PROTOCOL_PARAM, ShadowsocksRBean::protocolParam, secret = true),
        textField(Key.SERVER_OBFS, ShadowsocksRBean::obfs),
        textField(Key.SERVER_OBFS_PARAM, ShadowsocksRBean::obfsParam),
    )
}
