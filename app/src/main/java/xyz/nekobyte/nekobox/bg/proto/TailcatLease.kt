package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.delay
import java.io.Closeable

/**
 * Tailcat identities ([xyz.nekobyte.nekobox.fmt.ConfigBuildResult.TailcatSidecar.identity]) a core of this process
 * runs a sidecar for, from before the child starts until its exit is confirmed. Across processes the child's own lock
 * decides, on no_backup/tailcat-locks/<identity>.lock, held for its whole life (libtailcat), and it outlives this
 * process when it is killed. So this process takes no lock on that file, not even to look: any lock of its own
 * would conflict with a child's and could make that child give up on a key nobody runs.
 */
internal object TailcatLease {
    private val reserved = HashSet<String>()

    class Reservation internal constructor(val identity: String) : Closeable {
        private var closed = false

        override fun close() = synchronized(reserved) {
            if (!closed) {
                closed = true
                reserved.remove(identity)
            }
        }
    }

    /** [identity] for a core of this process; null when another core of this process has it. */
    fun tryReserve(identity: String): Reservation? {
        synchronized(reserved) {
            if (!reserved.add(identity)) return null
            return Reservation(identity)
        }
    }

    /** [identity], waiting up to [timeoutMs] for another core of this process to release it; null when it does not. */
    suspend fun reserve(identity: String, timeoutMs: Long): Reservation? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            tryReserve(identity)?.let { return it }
            if (System.nanoTime() >= deadline) return null
            delay(100)
        }
    }
}
