package xyz.nekobyte.nekobox.proxy.shadowtls

import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.proxy.PreferenceBinding
import xyz.nekobyte.nekobox.proxy.PreferenceBindingManager
import xyz.nekobyte.nekobox.proxy.Type
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity

class ShadowTLSSettingsActivity : ProfileEditorActivity<ShadowTLSBean>() {

    override fun createEntity() = ShadowTLSBean()

    override val schema = R.xml.shadowtls_preferences
    override val secrets = setOf("password")
    override val folded = setOf("alpn", "certificates", "utlsFingerprint")
    override val numbers = mapOf("serverPort" to PORT)
    override val multiline = setOf("certificates")

    private val pbm = PreferenceBindingManager()
    private val name = pbm.add(PreferenceBinding(Type.Text, "name"))
    private val serverAddress = pbm.add(PreferenceBinding(Type.Text, "serverAddress"))
    private val serverPort = pbm.add(PreferenceBinding(Type.TextToInt, "serverPort"))
    private val password = pbm.add(PreferenceBinding(Type.Text, "password"))
    private val version = pbm.add(PreferenceBinding(Type.TextToInt, "version"))
    private val sni = pbm.add(PreferenceBinding(Type.Text, "sni"))
    private val alpn = pbm.add(PreferenceBinding(Type.Text, "alpn"))
    private val certificates = pbm.add(PreferenceBinding(Type.Text, "certificates"))
    private val allowInsecure = pbm.add(PreferenceBinding(Type.Bool, "allowInsecure"))
    private val utlsFingerprint = pbm.add(PreferenceBinding(Type.Text, "utlsFingerprint"))

    override fun ShadowTLSBean.init() {
        pbm.writeToCacheAll(this)
    }

    override fun ShadowTLSBean.serialize() {
        pbm.fromCacheAll(this)
    }
}
