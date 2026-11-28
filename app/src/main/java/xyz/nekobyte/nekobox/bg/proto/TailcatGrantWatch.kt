package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.ktx.Logs

/**
 * Keeps a running config's Tailcat permits on the UIDs they were built with ([uids], package -> UID or null when not
 * installed): Android hands a freed UID to the next app it installs. A package event that touches a profile's apps
 * (its package or its UID), or that cannot be told, stops that profile's sidecar at once ([hold]), so its connections
 * fail closed; the rest of the work waits for [quietMillis] without another event, since events come in bursts (a
 * reinstall is a removal and an addition). Then a fresh read of the installed packages decides: a moved grant
 * rebuilds the config ([rebuild]), otherwise the held profiles start again ([release]). A read that fails keeps every
 * profile held and tries again after [retryMillis], without rebuilding anything. Other packages change nothing.
 */
internal class TailcatGrantWatch(
    private val uids: Map<String, Int?>,
    // Tailcat profile id -> the packages granted to it.
    private val profiles: Map<Long, Set<String>>,
    private val scope: CoroutineScope,
    // The installed packages now, package -> UID; throws when they cannot be read.
    private val packageMap: () -> Map<String, Int>,
    private val hold: (Collection<Long>, TailcatHold) -> Unit,
    private val release: (Collection<Long>) -> Unit,
    private val rebuild: () -> Unit,
    private val quietMillis: Long = 2_000L,
    private val retryMillis: Long = 30_000L,
) {
    private val held = HashSet<Long>()

    // Counts holds: a read taken before the last one decides nothing.
    private var holds = 0
    private var pending: Job? = null
    private var done = false

    /** A package was added, removed, replaced or changed; null when the event does not say which, or its UID. */
    @Synchronized
    fun packageChanged(packageName: String?, uid: Int?) {
        if (done) return
        val touched = if (packageName == null && uid == null) {
            profiles.keys
        } else {
            profiles.filterValues { granted -> packageName in granted || (uid != null && granted.any { uids[it] == uid }) }.keys
        }
        if (touched.isEmpty()) return
        holdNow(touched, TailcatHold.Applying)
        schedule(quietMillis)
    }

    /** The packages could not be read for the config's build: nothing runs until a read succeeds. */
    @Synchronized
    fun unreadable() {
        if (done) return
        holdNow(profiles.keys, TailcatHold.Unavailable)
        schedule(retryMillis)
    }

    private fun holdNow(ids: Collection<Long>, reason: TailcatHold) {
        holds += 1
        held += ids
        hold(ids, reason)
    }

    private fun schedule(delayMillis: Long) {
        pending?.cancel()
        pending = scope.launch {
            delay(delayMillis)
            decide()
        }
    }

    private fun decide() {
        val before = synchronized(this) { holds }
        val packages = try {
            packageMap()
        } catch (e: Exception) {
            Logs.w("Tailcat: installed packages unreadable", e)
            null
        }
        // Under the lock, so an event after the read holds its profiles again after this release, not before.
        synchronized(this) {
            // A later event's own check reads again.
            if (done || holds != before) return
            if (packages == null) {
                holdNow(profiles.keys, TailcatHold.Unavailable)
                schedule(retryMillis)
                return
            }
            if (!TailcatConfig.grantsStale(uids, packages)) {
                if (held.isNotEmpty()) release(held.toList())
                held.clear()
                return
            }
            done = true
        }
        Logs.i("Tailcat: an app of a profile has another UID now, rebuilding")
        rebuild()
    }

    @Synchronized
    fun close() {
        done = true
        pending?.cancel()
    }
}
