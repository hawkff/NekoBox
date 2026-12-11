package xyz.nekobyte.nekobox.ui.profile

import androidx.compose.runtime.Composable
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.amneziawg.AmneziaWGBean
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.compose.FieldKind
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.compose.numberField
import xyz.nekobyte.nekobox.ui.compose.serverFields
import xyz.nekobyte.nekobox.ui.compose.switchField
import xyz.nekobyte.nekobox.ui.compose.textField

class AmneziaWGSettingsActivity : ProfileEditorActivity<AmneziaWGBean>(R.xml.amneziawg_preferences) {

    override fun createBean() = AmneziaWGBean()

    private val status = WireGuardStatusLoader(this)

    override fun fields(bean: AmneziaWGBean) = serverFields("name") + listOf(
        textField("localAddress", AmneziaWGBean::localAddress),
        textField("privateKey", AmneziaWGBean::privateKey, secret = true),
        textField("peerPublicKey", AmneziaWGBean::peerPublicKey),
        textField("peerPreSharedKey", AmneziaWGBean::peerPreSharedKey, secret = true),
        numberField("mtu", AmneziaWGBean::mtu, FieldKind.UNSIGNED),
        textField("reserved", AmneziaWGBean::reserved),
        textField("allowedIPs", AmneziaWGBean::allowedIPs, lines = 2),
        numberField("persistentKeepalive", AmneziaWGBean::persistentKeepalive, FieldKind.UNSIGNED),
        // The other peers' text holds their pre-shared keys.
        textField("extraPeers", AmneziaWGBean::extraPeers, secret = true, lines = 3),
        numberField("serverPeerPosition", AmneziaWGBean::serverPeerPosition, FieldKind.UNSIGNED),
        numberField("dnsMode", AmneziaWGBean::dnsMode),
        textField("importedDnsServers", AmneziaWGBean::importedDnsServers),
        textField("importedDnsDomains", AmneziaWGBean::importedDnsDomains),
        textField("customDnsServers", AmneziaWGBean::customDnsServers, lines = 2),
        textField("customDnsDomains", AmneziaWGBean::customDnsDomains, lines = 2),
        numberField("jc", AmneziaWGBean::jc, FieldKind.UNSIGNED),
        numberField("jmin", AmneziaWGBean::jmin, FieldKind.UNSIGNED),
        numberField("jmax", AmneziaWGBean::jmax, FieldKind.UNSIGNED),
        numberField("s1", AmneziaWGBean::s1, FieldKind.UNSIGNED),
        numberField("s2", AmneziaWGBean::s2, FieldKind.UNSIGNED),
        numberField("s3", AmneziaWGBean::s3, FieldKind.UNSIGNED),
        numberField("s4", AmneziaWGBean::s4, FieldKind.UNSIGNED),
        textField("h1", AmneziaWGBean::h1),
        textField("h2", AmneziaWGBean::h2),
        textField("h3", AmneziaWGBean::h3),
        textField("h4", AmneziaWGBean::h4),
        textField("i1", AmneziaWGBean::i1),
        textField("i2", AmneziaWGBean::i2),
        textField("i3", AmneziaWGBean::i3),
        textField("i4", AmneziaWGBean::i4),
        textField("i5", AmneziaWGBean::i5),
        textField("headerProtectionKey", AmneziaWGBean::headerProtectionKey, secret = true),
        textField("contentPaddingAddition", AmneziaWGBean::contentPaddingAddition),
        textField("rekeyAfterTime", AmneziaWGBean::rekeyAfterTime),
        textField("rekeyTimeout", AmneziaWGBean::rekeyTimeout),
        textField("rejectAfterTime", AmneziaWGBean::rejectAfterTime),
        textField("keepaliveTimeout", AmneziaWGBean::keepaliveTimeout),
        textField("maxHandshakeAttempts", AmneziaWGBean::maxHandshakeAttempts),
        switchField("randomTrailers", AmneziaWGBean::randomTrailers),
        switchField("disableCookies", AmneziaWGBean::disableCookies),
    )

    override val customRows = setOf(WireGuardStatusLoader.STATUS)

    @Composable
    override fun CustomRow(item: SettingItem, values: Map<String, String>) = status.StatusRow(item, editingId, enabled = !saveRunning)

    override fun problem(key: String, values: Map<String, String>) = wireGuardProblem(key, values)

    // Imports and the config builder would refuse it: the form's profile, and the one a save merges.
    override fun beanProblem(bean: AmneziaWGBean) = wireGuardDraftProblem(bean)
}
