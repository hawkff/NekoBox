package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Connection tests of Tailcat profiles ([UrlTest.doTest], [UrlTest.check]). A device key runs in one sidecar at a time,
 * so a profile the VPN runs is tested through the VPN's sidecar, and only one test at a time starts a sidecar of its
 * own: two tests of profiles that share a key wait for each other instead of failing.
 */
object TailcatAccess {
    /** The sidecar's status responder: its latency is one discovery round trip to the computer. */
    const val STATUS_URL = "http://status.tailcat/"

    private val probeLock = Mutex()

    /**
     * [viaService] when the service runs the profile: null when it is stopped or does not run it, and it waits for one
     * that is starting or stopping, failing when it does not settle. Otherwise [probe], under the probe lock, after the
     * service was asked again: it may have started while this test waited for another.
     */
    suspend fun <T : Any> run(viaService: suspend () -> T?, probe: suspend () -> T): T {
        viaService()?.let { return it }
        return probeLock.withLock { viaService() ?: probe() }
    }
}
