package xyz.nekobyte.nekobox.ui.profile

import androidx.compose.runtime.Composable
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardBean
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.compose.FieldKind
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.numberField
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.textField

class WireGuardSettingsActivity : ProfileEditorActivity<WireGuardBean>(R.xml.wireguard_preferences) {

    override fun createBean() = WireGuardBean()

    private val status = WireGuardStatusLoader(this)

    override fun fields(bean: WireGuardBean) = serverFields("name") + listOf(
        textField("localAddress", WireGuardBean::localAddress),
        textField("privateKey", WireGuardBean::privateKey, secret = true),
        textField("peerPublicKey", WireGuardBean::peerPublicKey),
        textField("peerPreSharedKey", WireGuardBean::peerPreSharedKey, secret = true),
        numberField("mtu", WireGuardBean::mtu, FieldKind.DIGITS),
        textField("reserved", WireGuardBean::reserved),
        textField("allowedIPs", WireGuardBean::allowedIPs),
        numberField("persistentKeepalive", WireGuardBean::persistentKeepalive, FieldKind.DIGITS),
        // The other peers' text holds their pre-shared keys.
        textField("extraPeers", WireGuardBean::extraPeers, secret = true, lines = 3),
        numberField("serverPeerPosition", WireGuardBean::serverPeerPosition, FieldKind.DIGITS),
        numberField("dnsMode", WireGuardBean::dnsMode),
        textField("importedDnsServers", WireGuardBean::importedDnsServers),
        textField("importedDnsDomains", WireGuardBean::importedDnsDomains),
        textField("customDnsServers", WireGuardBean::customDnsServers),
        textField("customDnsDomains", WireGuardBean::customDnsDomains),
    )

    override val customRows = setOf(WireGuardStatusLoader.STATUS)

    @Composable
    override fun CustomRow(item: SettingItem, values: Map<String, String>) = status.StatusRow(item, editingId)

    override fun problem(key: String, values: Map<String, String>) = wireGuardProblem(key, values)

    // Imports and the config builder would refuse it: the form's profile, and the one a save merges.
    override fun beanProblem(bean: WireGuardBean) = wireGuardDraftProblem(bean)
}
