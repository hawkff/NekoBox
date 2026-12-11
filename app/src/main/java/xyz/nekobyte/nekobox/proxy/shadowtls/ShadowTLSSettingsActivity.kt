package xyz.nekobyte.nekobox.proxy.shadowtls

import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.numberField
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField

class ShadowTLSSettingsActivity : ProfileEditorActivity<ShadowTLSBean>(R.xml.shadowtls_preferences) {

    override fun createBean() = ShadowTLSBean()

    override fun fields(bean: ShadowTLSBean) = serverFields("name") + listOf(
        numberField("version", ShadowTLSBean::version),
        textField("password", ShadowTLSBean::password, secret = true),
        textField("sni", ShadowTLSBean::sni),
        textField("alpn", ShadowTLSBean::alpn),
        textField("certificates", ShadowTLSBean::certificates, lines = 3),
        switchField("allowInsecure", ShadowTLSBean::allowInsecure),
        textField("utlsFingerprint", ShadowTLSBean::utlsFingerprint),
    )
}
