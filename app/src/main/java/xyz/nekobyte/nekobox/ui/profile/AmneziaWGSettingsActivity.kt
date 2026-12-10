package xyz.nekobyte.nekobox.ui.profile

import androidx.compose.runtime.Composable
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.amneziawg.AmneziaWGBean
import xyz.nekobyte.nekobox.proxy.PreferenceBinding
import xyz.nekobyte.nekobox.proxy.PreferenceBindingManager
import xyz.nekobyte.nekobox.proxy.Type
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity

class AmneziaWGSettingsActivity : ProfileEditorActivity<AmneziaWGBean>() {

    override fun createEntity() = AmneziaWGBean()

    override val schema = R.xml.amneziawg_preferences
    override val secrets = WireGuardForm.secrets + "headerProtectionKey"
    override val numbers = WireGuardForm.numbers + listOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4").associateWith { WHOLE_NUMBER }

    // The AmneziaWG 2 settings stay folded too, until one is in use.
    override val folded = WireGuardForm.folded + listOf(
        "headerProtectionKey", "contentPaddingAddition", "rekeyAfterTime", "rekeyTimeout", "rejectAfterTime", "keepaliveTimeout",
        "maxHandshakeAttempts", "randomTrailers", "disableCookies",
    )
    override val multiline = WireGuardForm.multiline

    private val pbm = PreferenceBindingManager()
    private val name = pbm.add(PreferenceBinding(Type.Text, "name"))
    private val serverAddress = pbm.add(PreferenceBinding(Type.Text, "serverAddress"))
    private val serverPort = pbm.add(PreferenceBinding(Type.TextToInt, "serverPort"))
    private val localAddress = pbm.add(PreferenceBinding(Type.Text, "localAddress"))
    private val privateKey = pbm.add(PreferenceBinding(Type.Text, "privateKey"))
    private val peerPublicKey = pbm.add(PreferenceBinding(Type.Text, "peerPublicKey"))
    private val peerPreSharedKey = pbm.add(PreferenceBinding(Type.Text, "peerPreSharedKey"))
    private val mtu = pbm.add(PreferenceBinding(Type.TextToInt, "mtu"))
    private val reserved = pbm.add(PreferenceBinding(Type.Text, "reserved"))
    private val allowedIPs = pbm.add(PreferenceBinding(Type.Text, "allowedIPs"))
    private val persistentKeepalive = pbm.add(PreferenceBinding(Type.TextToInt, "persistentKeepalive"))
    private val extraPeers = pbm.add(PreferenceBinding(Type.Text, "extraPeers"))
    private val serverPeerPosition = pbm.add(PreferenceBinding(Type.TextToInt, "serverPeerPosition"))
    private val dnsMode = pbm.add(PreferenceBinding(Type.TextToInt, "dnsMode"))
    private val importedDnsServers = pbm.add(PreferenceBinding(Type.Text, "importedDnsServers"))
    private val importedDnsDomains = pbm.add(PreferenceBinding(Type.Text, "importedDnsDomains"))
    private val customDnsServers = pbm.add(PreferenceBinding(Type.Text, "customDnsServers"))
    private val customDnsDomains = pbm.add(PreferenceBinding(Type.Text, "customDnsDomains"))
    private val status = WireGuardStatusLoader(this)

    private val jc = pbm.add(PreferenceBinding(Type.TextToInt, "jc"))
    private val jmin = pbm.add(PreferenceBinding(Type.TextToInt, "jmin"))
    private val jmax = pbm.add(PreferenceBinding(Type.TextToInt, "jmax"))
    private val s1 = pbm.add(PreferenceBinding(Type.TextToInt, "s1"))
    private val s2 = pbm.add(PreferenceBinding(Type.TextToInt, "s2"))
    private val s3 = pbm.add(PreferenceBinding(Type.TextToInt, "s3"))
    private val s4 = pbm.add(PreferenceBinding(Type.TextToInt, "s4"))
    private val h1 = pbm.add(PreferenceBinding(Type.Text, "h1"))
    private val h2 = pbm.add(PreferenceBinding(Type.Text, "h2"))
    private val h3 = pbm.add(PreferenceBinding(Type.Text, "h3"))
    private val h4 = pbm.add(PreferenceBinding(Type.Text, "h4"))
    private val i1 = pbm.add(PreferenceBinding(Type.Text, "i1"))
    private val i2 = pbm.add(PreferenceBinding(Type.Text, "i2"))
    private val i3 = pbm.add(PreferenceBinding(Type.Text, "i3"))
    private val i4 = pbm.add(PreferenceBinding(Type.Text, "i4"))
    private val i5 = pbm.add(PreferenceBinding(Type.Text, "i5"))
    private val headerProtectionKey = pbm.add(PreferenceBinding(Type.Text, "headerProtectionKey"))
    private val contentPaddingAddition = pbm.add(PreferenceBinding(Type.Text, "contentPaddingAddition"))
    private val rekeyAfterTime = pbm.add(PreferenceBinding(Type.Text, "rekeyAfterTime"))
    private val rekeyTimeout = pbm.add(PreferenceBinding(Type.Text, "rekeyTimeout"))
    private val rejectAfterTime = pbm.add(PreferenceBinding(Type.Text, "rejectAfterTime"))
    private val keepaliveTimeout = pbm.add(PreferenceBinding(Type.Text, "keepaliveTimeout"))
    private val maxHandshakeAttempts = pbm.add(PreferenceBinding(Type.Text, "maxHandshakeAttempts"))
    private val randomTrailers = pbm.add(PreferenceBinding(Type.Bool, "randomTrailers"))
    private val disableCookies = pbm.add(PreferenceBinding(Type.Bool, "disableCookies"))

    override fun AmneziaWGBean.init() {
        pbm.writeToCacheAll(this)
    }

    override fun AmneziaWGBean.serialize() {
        pbm.fromCacheAll(this)
    }

    override fun draftProblem() = wireGuardDraftProblem(edited())

    override fun mergedProblem(bean: AmneziaWGBean) = wireGuardDraftProblem(bean)

    @Composable
    override fun drawField(item: SettingItem) = status.drawRow(item)
}
