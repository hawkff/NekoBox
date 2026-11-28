package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.delay
import xyz.nekobyte.nekobox.NekoBox
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * Tailcat identities ([xyz.nekobyte.nekobox.fmt.ConfigBuildResult.TailcatSidecar.identity]) a core of this process
 * runs a sidecar for, from before the child starts until its exit is confirmed. The child itself holds the
 * authoritative lock, on no_backup/tailcat-locks/<identity>.lock, for its whole life (libtailcat), and that lock
 * outlives this process when it is killed. So this process holds no lock on that file: it would keep its own next
 * child from starting.
 */
internal object TailcatLease {
    // The sidecar's working directory; overridable for tests.
    internal var directory: () -> File = { NekoBox.application.noBackupFilesDir }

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

    /**
     * [identity] for a core of this process; null when another core of this process has it, or, with [precheck],
     * when a live sidecar of any process holds its lock. The check's own lock is released before this returns, so
     * the child started next cannot find it held.
     */
    fun tryReserve(identity: String, precheck: Boolean): Reservation? {
        synchronized(reserved) {
            if (identity in reserved || (precheck && heldBySidecar(identity))) return null
            reserved += identity
            return Reservation(identity)
        }
    }

    /** [identity], waiting up to [timeoutMs] for another core of this process to release it; null when it does not. */
    suspend fun reserve(identity: String, timeoutMs: Long): Reservation? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            tryReserve(identity, precheck = false)?.let { return it }
            if (System.nanoTime() >= deadline) return null
            delay(100)
        }
    }

    // A shared lock on a descriptor opened for reading conflicts with the child's write lock and creates nothing: a
    // file that does not exist was never locked.
    private fun heldBySidecar(identity: String): Boolean {
        val file = File(directory(), "tailcat-locks/$identity.lock")
        if (!file.exists()) return false
        RandomAccessFile(file, "r").use {
            val lock = it.channel.tryLock(0, Long.MAX_VALUE, true) ?: return true
            lock.release()
        }
        return false
    }
}
