package xyz.nekobyte.nekobox.bg.proto

import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.ktx.app

/** A Tailcat profile of the running service that does not serve its apps now: its name, and why, in fixed words. */
data class TailcatInert(val name: String, val reason: String)

/** Why a profile's sidecar is held stopped: a package change that touches its apps is being applied, or packages cannot be read. */
enum class TailcatHold { Applying, Unavailable }

/**
 * Plan 4.6: why each Tailcat profile the service runs, or would run in VPN mode, does not serve its apps now, by
 * profile id. [config], [processes] and [held] are the running core's; [withoutVpn] the profiles with apps that
 * proxy-only mode leaves out. A profile still starting or serving has no entry.
 */
internal fun inertTailcatProfiles(config: ConfigBuildResult, processes: Map<Long, TailcatSidecarProcess>, withoutVpn: List<ProxyEntity>, held: Map<Long, TailcatHold> = emptyMap()): Map<Long, TailcatInert> {
    val inert = LinkedHashMap<Long, TailcatInert>()
    for (profile in withoutVpn) inert[profile.id] = TailcatInert(profile.displayName(), app.getString(R.string.tailcat_needs_vpn))
    fun profileOf(tag: String) = config.trafficMap[tag]?.singleOrNull()?.takeIf { it.requireBean() is TailcatBean }
    for ((id, tag) in config.profileTagMap) {
        val profile = profileOf(tag) ?: continue
        val sidecar = config.tailcatSidecars[id]
        val reason = if (sidecar == null) {
            // Built without a sidecar: an earlier profile of the config runs this device key.
            val identity = TailcatConfig.identity(profile.requireBean() as TailcatBean)
            val first = config.tailcatSidecars.values.firstOrNull { identity != null && it.identity == identity }?.let { profileOf(it.tag) } ?: continue
            app.getString(R.string.tailcat_key_shared, first.displayName())
        } else if (held[id] != null) {
            app.getString(if (held[id] == TailcatHold.Applying) R.string.tailcat_apps_changing else R.string.tailcat_apps_unavailable)
        } else {
            // Not started: a test of this process held the key past the service's wait.
            val process = processes[id]
            val problem = if (process == null) TailcatSidecarProcess.Problem.KeyBusy else process.problem ?: continue
            when (problem) {
                TailcatSidecarProcess.Problem.Missing -> app.getString(R.string.tailcat_sidecar_missing)
                TailcatSidecarProcess.Problem.Down -> app.getString(R.string.tailcat_sidecar_down)
                TailcatSidecarProcess.Problem.KeyBusy -> app.getString(R.string.tailcat_key_busy)
                TailcatSidecarProcess.Problem.GaveUp -> app.getString(R.string.tailcat_stopped)
                TailcatSidecarProcess.Problem.RelayList -> app.getString(R.string.tailcat_relay_list_unavailable)
            }
        }
        inert[id] = TailcatInert(profile.displayName(), reason)
    }
    return inert
}
