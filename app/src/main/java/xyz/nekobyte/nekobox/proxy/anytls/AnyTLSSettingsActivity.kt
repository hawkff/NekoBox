package xyz.nekobyte.nekobox.proxy.anytls

import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.proxy.PreferenceBinding
import xyz.nekobyte.nekobox.proxy.PreferenceBindingManager
import xyz.nekobyte.nekobox.proxy.Type
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity

class AnyTLSSettingsActivity : ProfileEditorActivity<AnyTLSBean>() {
    override fun createEntity() = AnyTLSBean().applyDefaultValues()

    override val schema = R.xml.anytls_preferences
    override val secrets = setOf("password")
    override val folded = setOf("alpn", "certificates", "utlsFingerprint", "realityPubKey", "realityShortId")
    override val numbers = mapOf("serverPort" to PORT)
    override val multiline = setOf("certificates")

    private val pbm = PreferenceBindingManager()
    private val name = pbm.add(PreferenceBinding(Type.Text, "name"))
    private val serverAddress = pbm.add(PreferenceBinding(Type.Text, "serverAddress"))
    private val serverPort = pbm.add(PreferenceBinding(Type.TextToInt, "serverPort"))
    private val password = pbm.add(PreferenceBinding(Type.Text, "password"))
    private val sni = pbm.add(PreferenceBinding(Type.Text, "sni"))
    private val alpn = pbm.add(PreferenceBinding(Type.Text, "alpn"))
    private val certificates = pbm.add(PreferenceBinding(Type.Text, "certificates"))
    private val allowInsecure = pbm.add(PreferenceBinding(Type.Bool, "allowInsecure"))
    private val utlsFingerprint = pbm.add(PreferenceBinding(Type.Text, "utlsFingerprint"))
    private val realityPubKey = pbm.add(PreferenceBinding(Type.Text, "realityPubKey"))
    private val realityShortId = pbm.add(PreferenceBinding(Type.Text, "realityShortId"))

    override fun AnyTLSBean.init() {
        pbm.writeToCacheAll(this)
    }

    override fun AnyTLSBean.serialize() {
        pbm.fromCacheAll(this)
    }
}
