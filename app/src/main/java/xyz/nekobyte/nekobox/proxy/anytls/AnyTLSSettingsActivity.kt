package xyz.nekobyte.nekobox.proxy.anytls

import xyz.nekobyte.nekobox.R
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
    )
}
