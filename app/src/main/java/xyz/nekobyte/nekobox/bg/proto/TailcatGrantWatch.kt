package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatConfig
import xyz.nekobyte.nekobox.ktx.Logs

/**
 * Reloads the running config once a package change leaves one of its Tailcat permits on another UID than it was built
 * with ([TailcatConfig.grantsStale]): Android hands a freed UID to the next app it installs, so a permit must not
 * outlive its package. Package events come in bursts (a reinstall is a removal and an addition): one check after
 * [quietMillis] without another. A change to any other package reloads nothing.
 */
internal class TailcatGrantWatch(
    private val uids: Map<String, Int?>,
    private val scope: CoroutineScope,
    // The installed packages now, package -> UID.
    private val packageMap: () -> Map<String, Int>,
    private val reload: () -> Unit,
    private val quietMillis: Long = 500L,
) {
    private var pending: Job? = null
    private var done = false

    /** A package was added or removed (or the watch began, to catch a change since the build). */
    @Synchronized
    fun changed() {
        if (done) return
        pending?.cancel()
        pending = scope.launch {
            delay(quietMillis)
            // Packages that cannot be read now may have moved: the reload reads them again.
            val stale = try {
                TailcatConfig.grantsStale(uids, packageMap())
            } catch (e: Exception) {
                Logs.w("Tailcat: installed packages unreadable", e)
                true
            }
            synchronized(this@TailcatGrantWatch) {
                if (!stale || done) return@launch
                done = true
            }
            Logs.i("Tailcat: an app of a profile has another UID now, reloading")
            reload()
        }
    }

    @Synchronized
    fun close() {
        done = true
        pending?.cancel()
    }
}
