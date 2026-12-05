package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.INekoBoxService
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.CORE_NOT_STARTED
import xyz.nekobyte.nekobox.bg.PROFILE_NOT_RUNNING
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app

// A Tailscale node has one saved identity, so at most one core may run it. The service is the
// authority on which nodes it runs; everything else goes through here before starting a probe.
object TailscaleAccess {

    // Probes (URL tests, peer listings) run one at a time: two tests of chains sharing a node
    // would otherwise start it twice.
    private val probeLock = Mutex()

    internal suspend fun <T> whileStopped(state: () -> BaseService.State, probe: suspend () -> T): T {
        check(state() == BaseService.State.Stopped) { "tailscale:not-stopped" }
        return probeLock.withLock {
            check(state() == BaseService.State.Stopped) { "tailscale:not-stopped" }
            probe()
        }
    }

    // The service handle while the service is starting or running, null when it is stopped.
    // The binder's own state decides: the cached state is stale in a freshly started UI
    // process, and binding is asynchronous, so the binder is waited for briefly.
    suspend fun service(binder: () -> INekoBoxService?): INekoBoxService? {
        repeat(20) {
            binder()?.let { service ->
                return service.takeIf { BaseService.State.values()[it.state].ownsTailscaleState }
            }
            delay(100)
        }
        if (DataStore.serviceState.ownsTailscaleState) error(app.getString(R.string.tailscale_service_starting))
        // No binder/cached Idle is not proof of availability. The probe must acquire OS leases.
        return null
    }

    /** Which Tailscale nodes the service runs, as only the service itself can say. */
    sealed interface Running {
        /** The service runs these nodes, chains' hops included. */
        data class Nodes(val ids: Set<Long>) : Running

        /** A live service says Stopped: it runs none. */
        data object Stopped : Running

        /**
         * No answer: no binder in time (a cached Idle proves nothing before binding), a closed binder (it answers Idle
         * once the service has let go of its data), or one that failed to say.
         */
        data object Unknown : Running
    }

    /** What the service answers through [binder], waited for briefly as [service] does; never the cached state. */
    suspend fun running(binder: () -> INekoBoxService?): Running {
        repeat(20) {
            binder()?.let { service ->
                return try {
                    val state = BaseService.State.values()[service.state]
                    when {
                        state == BaseService.State.Stopped -> Running.Stopped
                        state.ownsTailscaleState -> JSONArray(service.runningTailscaleProfiles()).let { ids -> Running.Nodes((0 until ids.length()).mapTo(HashSet()) { ids.getLong(it) }) }
                        else -> Running.Unknown
                    }
                } catch (e: Exception) {
                    // A core still starting, or a service gone meanwhile.
                    Logs.w(e)
                    Running.Unknown
                }
            }
            delay(100)
        }
        return Running.Unknown
    }

    // Runs [viaService] when the service is up, retrying while its core is still initializing.
    // PROFILE_NOT_RUNNING means the profile is not part of its configuration, and the probe may
    // go ahead as long as none of [nodes] is.
    suspend fun <T> run(binder: () -> INekoBoxService?, nodes: Collection<Long>, viaService: (INekoBoxService) -> T, probe: suspend () -> T): T {
        // A login probe must not block queries using unrelated nodes already owned by the service.
        viaServiceIfRunning(binder, nodes, viaService)?.let { return it.getOrThrow() }
        return probeLock.withLock {
            // A service may have started while this fallback waited behind another probe.
            viaServiceIfRunning(binder, nodes, viaService)?.let { return@withLock it.getOrThrow() }
            probe()
        }
    }

    // Result distinguishes a successful nullable value from the absence of a service path.
    private suspend fun <T> viaServiceIfRunning(binder: () -> INekoBoxService?, nodes: Collection<Long>, viaService: (INekoBoxService) -> T): Result<T>? {
        val service = service(binder)
        if (service != null && BaseService.State.values()[service.state] == BaseService.State.Stopping) {
            error(app.getString(R.string.tailscale_service_starting))
        }
        if (service != null) {
            try {
                return Result.success(retryWhileStarting(service) { viaService(service) })
            } catch (e: IllegalStateException) {
                if (e.message?.contains(PROFILE_NOT_RUNNING) != true) throw e
            }
            val running = JSONArray(retryWhileStarting(service) { service.runningTailscaleProfiles() })
            val busy = (0 until running.length()).map { running.getLong(it) }
            if (nodes.any { it in busy }) error(app.getString(R.string.tailscale_node_in_use))
        }
        return null
    }

    private suspend fun <T> retryWhileStarting(service: INekoBoxService, block: () -> T): T {
        repeat(TAILSCALE_READY_TIMEOUT_MS / 500) {
            try {
                return block()
            } catch (e: IllegalStateException) {
                if (e.message?.contains(CORE_NOT_STARTED) != true) throw e
                if (!BaseService.State.values()[service.state].ownsTailscaleState) throw e
            }
            delay(500)
        }
        error(app.getString(R.string.tailscale_service_starting))
    }
}
