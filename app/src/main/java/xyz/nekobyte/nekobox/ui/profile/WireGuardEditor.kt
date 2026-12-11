package xyz.nekobyte.nekobox.ui.profile

import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.wireguard.MAX_WIREGUARD_PEERS
import xyz.nekobyte.nekobox.fmt.wireguard.checkWireGuardLimits
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.readableMessage

/** Why imports and the config builder would refuse [draft], or null when they accept it. */
internal fun wireGuardDraftProblem(draft: AbstractBean): String? = runCatching { draft.checkWireGuardLimits() }.exceptionOrNull()?.readableMessage

/** The ranges of the WireGuard and AmneziaWG number rows that take fewer than any digits, as main refused the rest. */
internal val wireGuardRanges = mapOf("persistentKeepalive" to 0..65535, "serverPeerPosition" to (0 until MAX_WIREGUARD_PEERS))

/** What is wrong with the row [key] of a WireGuard or AmneziaWG form holding [values], or null. */
internal fun wireGuardProblem(key: String, values: Map<String, String>): String? {
    val range = wireGuardRanges[key] ?: return null
    // Left empty, it is refused too, as main refused it.
    if (values[key].orEmpty().trim().toIntOrNull() in range) return null
    return app.getString(R.string.wireguard_number_out_of_range, range.first, range.last)
}
