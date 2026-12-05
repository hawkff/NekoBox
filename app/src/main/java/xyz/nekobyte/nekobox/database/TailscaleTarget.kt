package xyz.nekobyte.nekobox.database

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * A Tailscale node as the user saw it when a removal was asked for or an editor loaded it: its id, its group and its
 * identity marker (blank for a legacy node that has none yet). Taken once, and kept with an editor's draft across
 * recreation, so what is deleted or saved is the node that was shown.
 */
@Parcelize
data class TailscaleTarget(val id: Long, val groupId: Long, val marker: String) : Parcelable {
    /** Whether [stored], the row under [id] now, is still this node; a blank marker matches only a blank one. */
    fun matches(stored: ProxyEntity?) = stored != null && stored.type == ProxyEntity.TYPE_TAILSCALE && stored.groupId == groupId && stored.uuid == marker
}
