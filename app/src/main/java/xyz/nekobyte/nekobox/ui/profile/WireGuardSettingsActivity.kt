package xyz.nekobyte.nekobox.ui.profile

import androidx.compose.runtime.Composable
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardBean
import xyz.nekobyte.nekobox.proxy.PreferenceBinding
import xyz.nekobyte.nekobox.proxy.PreferenceBindingManager
import xyz.nekobyte.nekobox.proxy.Type
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity

class WireGuardSettingsActivity : ProfileEditorActivity<WireGuardBean>() {

    override fun createEntity() = WireGuardBean()

    override val schema = R.xml.wireguard_preferences
    override val secrets = WireGuardForm.secrets
    override val numbers = WireGuardForm.numbers
    override val folded = WireGuardForm.folded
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

    override fun WireGuardBean.init() {
        pbm.writeToCacheAll(this)
    }

    override fun WireGuardBean.serialize() {
        pbm.fromCacheAll(this)
    }

    override fun draftProblem() = wireGuardDraftProblem(edited())

    override fun mergedProblem(bean: WireGuardBean) = wireGuardDraftProblem(bean)

    @Composable
    override fun drawField(item: SettingItem) = status.drawRow(item)
}
