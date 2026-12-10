package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.wireguard.MAX_WIREGUARD_PEERS
import xyz.nekobyte.nekobox.fmt.wireguard.checkWireGuardLimits
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity

/** What the WireGuard and AmneziaWG editors share: the keys are secrets, and the peers' text holds pre-shared keys. */
internal object WireGuardForm {
    val secrets = setOf("privateKey", "peerPreSharedKey", "extraPeers")
    val numbers = mapOf(
        "serverPort" to ProfileEditorActivity.PORT,
        "mtu" to ProfileEditorActivity.WHOLE_NUMBER,
        "persistentKeepalive" to 0..65535,
        "serverPeerPosition" to (0 until MAX_WIREGUARD_PEERS),
    )
    val folded = setOf(
        "mtu", "reserved", "persistentKeepalive", "extraPeers", "serverPeerPosition",
        "dnsMode", "importedDnsServers", "importedDnsDomains", "customDnsServers", "customDnsDomains",
    )
    val multiline = setOf("extraPeers")
}

/** Why imports and the config builder would refuse [draft], or null when they accept it. */
internal fun wireGuardDraftProblem(draft: AbstractBean): String? = runCatching { draft.checkWireGuardLimits() }.exceptionOrNull()?.readableMessage
