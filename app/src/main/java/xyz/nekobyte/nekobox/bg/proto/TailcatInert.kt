package xyz.nekobyte.nekobox.bg.proto

import androidx.annotation.VisibleForTesting
import libcore.Libcore
import org.json.JSONObject
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.ktx.app
import java.util.concurrent.atomic.AtomicLong

/** A Tailcat profile of the running service that does not serve its apps now: its name, and why, in fixed words. */
data class TailcatInert(val name: String, val reason: String)

/** [inertTailcatProfiles] as the screens get it: {"<profile id>": "<reason>"}. */
internal fun tailcatStatesJson(inert: Map<Long, TailcatInert>) = JSONObject().apply { for ((id, it) in inert) put(id.toString(), it.reason) }.toString()

/**
 * The inert states the screens and the notification were told, one snapshot at a time on the main thread. Each goes to
 * the screens as it is taken, before the notification's update, which can wait: a later snapshot, such as a stop's
 * empty one, is never overtaken by an earlier one.
 */
internal class TailcatInertBoard(private val broadcast: (String) -> Unit, private val notify: suspend (Collection<TailcatInert>) -> Unit) {
    @Volatile
    var current: Map<Long, TailcatInert> = emptyMap()
        private set

    suspend fun publish(now: Map<Long, TailcatInert>) {
        if (now == current) return
        current = now
        broadcast(tailcatStatesJson(now))
        notify(now.values)
    }
}

// A name that could carry an address or a key, as one pasted into it would: a key's prefix, or a long unbroken token.
private val CREDENTIAL_SHAPED = Regex("""(?:privkey|nodekey|discokey):|[A-Za-z0-9_+/=-]{40,}""", RegexOption.IGNORE_CASE)

/** The name a Tailcat state gives [profile] in the notification and on the screens: its own, or its number. */
internal fun tailcatLabel(profile: ProxyEntity) = tailcatLabel(profile.displayName(), "#${profile.id}")

/** [name] when it cannot carry an address or a key, else [instead]. */
internal fun tailcatLabel(name: String, instead: String) = if (CREDENTIAL_SHAPED.containsMatchIn(name)) instead else name

/**
 * libcore's admission of each Tailcat outbound, by tag: one that any owner holds refuses everything at once
 * (Libcore.holdTailcat). Each core is its own owner and ends only its own holds.
 */
internal object TailcatAdmission {
    // JVM tests have no core.
    @VisibleForTesting
    internal var native: (tag: String, owner: String, held: Boolean) -> Unit = { tag, owner, held ->
        if (held) Libcore.holdTailcat(tag, owner) else Libcore.releaseTailcat(tag, owner)
    }

    private val owners = AtomicLong()

    /** An owner of holds that nothing else in this process shares. */
    fun newOwner() = "core-${owners.incrementAndGet()}"

    fun hold(tag: String, owner: String) = native(tag, owner, true)

    fun release(tag: String, owner: String) = native(tag, owner, false)
}

/** Why a profile's sidecar is held stopped: a package change that touches its apps is being applied, or packages cannot be read. */
enum class TailcatHold { Applying, Unavailable }

/** The profiles of [tailcat] with apps that [vpn] mode, or this Android version, leaves out (TailcatConfig.unservedReason), and why. */
internal fun unservedTailcatProfiles(tailcat: List<ProxyEntity>, vpn: Boolean): Map<Long, TailcatInert> {
    val reason = TailcatConfig.unservedReason(vpn) ?: return emptyMap()
    return tailcat.filter { (it.requireBean() as? TailcatBean)?.apps.isNullOrEmpty() == false }.associate { it.id to TailcatInert(tailcatLabel(it), app.getString(reason)) }
}

/**
 * Plan 4.6: why each Tailcat profile the service runs, or would run in VPN mode, does not serve its apps now, by
 * profile id. [config], [processes] and [held] are the running core's; [unserved] is [unservedTailcatProfiles]. A
 * profile still starting or serving has no entry.
 */
internal fun inertTailcatProfiles(config: ConfigBuildResult, processes: Map<Long, TailcatSidecarProcess>, unserved: Map<Long, TailcatInert>, held: Map<Long, TailcatHold> = emptyMap()): Map<Long, TailcatInert> {
    val inert = LinkedHashMap(unserved)
    fun profileOf(tag: String) = config.trafficMap[tag]?.singleOrNull()?.takeIf { it.requireBean() is TailcatBean }
    // By id: the screens list them in a stable order, whatever the tags.
    for ((id, tag) in config.profileTagMap.toSortedMap()) {
        val profile = profileOf(tag) ?: continue
        val sidecar = config.tailcatSidecars[id]
        val reason = if (sidecar == null) {
            // Built without a sidecar: an earlier profile of the config runs this device key.
            val identity = TailcatConfig.identity(profile.requireBean() as TailcatBean)
            val first = config.tailcatSidecars.values.firstOrNull { identity != null && it.identity == identity }?.let { profileOf(it.tag) } ?: continue
            app.getString(R.string.tailcat_key_shared, tailcatLabel(first))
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
        inert[id] = TailcatInert(tailcatLabel(profile), reason)
    }
    return inert
}
