package xyz.nekobyte.nekobox.bg.proto

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.bg.GuardedProcessPool
import xyz.nekobyte.nekobox.bg.VpnService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult.TailcatSidecar
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.networkInterfaceList
import xyz.nekobyte.nekobox.plugin.PluginManager
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

const val TAILCAT_PLUGIN = "tailcat-plugin"

/** The core's protect server, which this process runs while the VPN runs; null without the VPN. */
internal fun vpnProtectPath() = if (DataStore.vpnService != null) "protect_path" else null

/**
 * The device's interfaces for a sidecar (I1: the config's and the `interfaces` command's `interfaces` and
 * `default_interface`): [interfaces] in [networkInterfaceList]'s shape without the VPN's own tun (the interface with the
 * VPN's client address), and [defaultInterface], the interface of the network under the VPN.
 */
internal fun tailcatInterfaces(interfaces: JSONArray, defaultInterface: String?): JSONObject {
    val kept = JSONArray()
    for (i in 0 until interfaces.length()) {
        val nif = interfaces.getJSONObject(i)
        val addresses = nif.optJSONArray("addresses") ?: JSONArray()
        if ((0 until addresses.length()).none { addresses.getString(it).substringBefore('/') == VpnService.PRIVATE_VLAN4_CLIENT }) kept.put(nif)
    }
    return JSONObject().put("default_interface", defaultInterface.orEmpty()).put("interfaces", kept)
}

/** [tailcatInterfaces] for now; null when the interfaces cannot be listed. */
internal fun currentTailcatInterfaces(defaultInterface: String? = NekoBox.underlyingNetwork?.let { NekoBox.connectivity.getLinkProperties(it)?.interfaceName }) = try {
    tailcatInterfaces(networkInterfaceList(), defaultInterface)
} catch (e: IOException) {
    Logs.w("Tailcat sidecar: interfaces not listed", e)
    null
}

/**
 * The only reader of the device's interfaces for the Tailcat sidecars of a process ([tailcatInterfaceRefresher]). One
 * thread runs every refresh in the order they were asked for and is the only writer of [snapshot], so the snapshot only
 * moves to a later read: a network callback asked after a start always has the last word. A read that fails (null)
 * keeps the last snapshot; a new one is announced to every watching sidecar's writer. Nothing is read while no sidecar
 * watches.
 */
class TailcatInterfaceRefresher(private val read: () -> JSONObject?) {
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "tailcat-interfaces").apply { isDaemon = true } }
    private val watchers = CopyOnWriteArraySet<Channel<Unit>>()

    /** The newest interfaces ([tailcatInterfaces], as JSON text); no networks until a read succeeds. */
    @Volatile
    var snapshot: String = tailcatInterfaces(JSONArray(), null).toString()
        private set

    fun watch(changes: Channel<Unit>) = watchers.add(changes)

    fun unwatch(changes: Channel<Unit>) = watchers.remove(changes)

    /** Asks for a read after every one asked for before; returns at once. */
    fun refresh(): Future<*> = thread.submit {
        if (watchers.isEmpty()) return@submit
        val fresh = read()?.toString() ?: return@submit
        if (fresh == snapshot) return@submit
        snapshot = fresh
        for (changes in watchers) changes.trySend(Unit)
    }

    /** Waits up to [timeoutMillis] for a [refresh] asked for now, then gives the snapshot of that moment. */
    fun refreshed(timeoutMillis: Long = 5_000L): String {
        try {
            refresh().get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
        } catch (_: ExecutionException) {
        }
        return snapshot
    }
}

/** This process's [TailcatInterfaceRefresher]: the network callback and every sidecar generation's start ask it. */
internal val tailcatInterfaceRefresher = TailcatInterfaceRefresher { currentTailcatInterfaces() }

/**
 * One libtailcat.so child (I1 `run`) under [GuardedProcessPool.Restart.Backoff], or run once for a connection test,
 * with its own pool so [stop] can wait for this child's exit alone. The socket path and its directory are the child's: it creates the 0700 directory and
 * removes a stale socket only under its per-path lock, so the launcher never touches them. [State.Inert] when it
 * cannot start or supervision gave up: its socket stays absent, so connections to the profile are refused.
 * [onChange] runs whenever [problem] may have changed.
 */
class TailcatSidecarProcess(
    private val sidecar: TailcatSidecar,
    private val onChange: () -> Unit = {},
    private val interfaces: TailcatInterfaceRefresher = tailcatInterfaceRefresher,
) {
    enum class State { Starting, Listening, Inert, Stopped }

    /** Why the child does not serve the profile's apps now (plan 4.6). */
    enum class Problem {
        /** This build has no libtailcat.so. */
        Missing,

        /** It exited and starts again after a delay, or it cannot start. */
        Down,

        /** Its device key is locked by a sidecar of another process: a connection test's. */
        KeyBusy,

        /** It ended five times in a row, each soon after its start, and is not started again. */
        GaveUp,

        /** It listens, but its tunnel could not fetch the relay list; it tries again with the next connection. */
        RelayList,
    }

    @VisibleForTesting
    internal val pool = GuardedProcessPool(onFatal = {}, dispatcher = Dispatchers.IO)

    @Volatile
    private var guard: GuardedProcessPool.Guard? = null
    private val mutableState = MutableStateFlow(State.Starting)
    val state: StateFlow<State> = mutableState

    /** The exit code of the last generation that exited; 3 when it found its key or socket busy. */
    @Volatile
    var lastExitCode: Int? = null
        private set

    /** How many generations started. */
    val generations get() = guard?.generations ?: 0

    /** The code of the last `{"event":"error"}` line, such as `protect_refused`. */
    @Volatile
    var lastError: String? = null
        private set

    /** Null while it listens with a working tunnel, or before its first generation has said how it is. */
    @Volatile
    var problem: Problem? = null
        private set

    // Signalled by [interfaces] at each new snapshot. Conflated, so the writer sends only the newest.
    private val interfaceChanges = Channel<Unit>(Channel.CONFLATED)

    // The interfaces the current or starting generation got last, in its config or a command; under the stdin lock.
    private var interfacesSent: String? = null

    // The config line of the generation starting now: [interfaces] refreshed for this start, as they are once that
    // refresh is done. Made under the stdin lock, on the pool's thread. A config that is not JSON goes as it is: the
    // child refuses it.
    private fun configLine(): String {
        val sent = interfaces.refreshed()
        interfacesSent = sent
        return try {
            val snapshot = JSONObject(sent)
            JSONObject(sidecar.stdinConfig).put("default_interface", snapshot.getString("default_interface")).put("interfaces", snapshot.getJSONArray("interfaces")).toString()
        } catch (_: JSONException) {
            sidecar.stdinConfig
        }
    }

    // The `interfaces` command for the running generation, made under the stdin lock: the newest snapshot, or nothing
    // when the generation already has it.
    private fun interfacesCommand(): String? {
        val now = interfaces.snapshot
        if (now == interfacesSent) return null
        interfacesSent = now
        return JSONObject(now).put("cmd", "interfaces").toString()
    }

    // [replacing]: only that problem gives way, any other stays.
    @Synchronized
    private fun report(now: Problem?, replacing: Problem? = null) {
        if (problem == now || (replacing != null && problem != replacing)) return
        problem = now
        onChange()
    }

    /**
     * Starts the child with [protectPath] as its only variable, TAILCAT_PROTECT_PATH; every restart reuses it. Without
     * one the start is refused ([State.Inert]): the Android sidecar runs only with protection. [restart] Once: no restart,
     * and [State.Inert] from the exit on. [onExited] runs at each confirmed exit, before [state] shows it.
     */
    fun start(
        executable: String? = runCatching { PluginManager.init(TAILCAT_PLUGIN)?.path }.getOrNull(),
        protectPath: String? = vpnProtectPath(),
        restart: GuardedProcessPool.Restart = GuardedProcessPool.Restart.Backoff,
        onExited: (code: Int) -> Unit = {},
    ) {
        if (executable == null) {
            Logs.w("Tailcat sidecar: bundled executable missing")
            mutableState.value = State.Inert
            report(Problem.Missing)
            return
        }
        val protect = protectPath?.takeIf { it.isNotEmpty() }
        if (protect == null) {
            Logs.w("Tailcat sidecar: refused without the VPN's protect server")
            mutableState.value = State.Inert
            report(Problem.Down)
            return
        }
        interfaces.watch(interfaceChanges)
        guard = try {
            pool.start(
                listOf(executable, "run"),
                mapOf("TAILCAT_PROTECT_PATH" to protect),
                restart = restart,
                clearEnvironment = true,
                stdin = ::configLine,
                // Not listening from the moment the exit is confirmed until the next generation says so.
                onExit = { code ->
                    lastExitCode = code
                    onExited(code)
                    if (restart == GuardedProcessPool.Restart.Once) mutableState.value = State.Inert else mutableState.compareAndSet(State.Listening, State.Starting)
                    report(if (code == 3 && lastError == "key_busy") Problem.KeyBusy else Problem.Down)
                },
                onStdout = ::onEvent,
                onGiveUp = {
                    mutableState.value = State.Inert
                    // Exit code 2 is the child's own verdict that a restart cannot help; a key held all along is busy, a
                    // socket path held all along (exit 3 as well) leaves it down.
                    report(
                        when {
                            lastExitCode == 2 -> Problem.Down
                            lastExitCode == 3 -> if (lastError == "key_busy") Problem.KeyBusy else Problem.Down
                            else -> Problem.GaveUp
                        },
                    )
                },
            )
        } catch (_: IOException) {
            // Fixed text: logs may be shared, and a profile name or an exception's text can identify the computer.
            Logs.w("Tailcat sidecar: start failed")
            interfaces.unwatch(interfaceChanges)
            mutableState.value = State.Inert
            report(Problem.Down)
            null
        }
        // Each new snapshot goes to the running generation; one that came while a generation started is in its config.
        if (guard != null) pool.launch { for (change in interfaceChanges) guard?.writeLine(::interfacesCommand) }
    }

    // Readiness only from a live generation; an error is kept whenever it arrives, since the child prints its exit
    // reason (key_busy, socket_busy) just before it exits.
    private fun onEvent(line: String, live: Boolean) {
        val event = try {
            JSONObject(line)
        } catch (_: JSONException) {
            return
        }
        when (event.optString("event")) {
            "listening" -> if (live) {
                mutableState.compareAndSet(State.Starting, State.Listening)
                report(null)
            }

            "error" -> {
                val code = event.optString("code")
                lastError = code
                when {
                    live && code == "map_unavailable" -> report(Problem.RelayList)

                    // The reason of an exit 3, also when it arrives after the exit was seen.
                    (live || lastExitCode == 3) && code == "key_busy" -> report(Problem.KeyBusy)

                    !live && lastExitCode == 3 && code == "socket_busy" -> report(Problem.Down)
                }
            }

            "up" -> if (live) report(null, replacing = Problem.RelayList)
        }
    }

    /** The service's wait for the child ended before it listened: down until it does. */
    @Synchronized
    fun notListening() {
        if (problem == null && state.value == State.Starting) report(Problem.Down)
    }

    /** Waits up to two seconds for the child to listen; false when it did not. */
    suspend fun awaitListening(timeoutMillis: Long = 2_000L) = withTimeoutOrNull(timeoutMillis) {
        state.first { it != State.Starting }
    } == State.Listening

    /** Asks the child for one `{"event":"audit",...}` line; false when it is not running. */
    fun audit() = guard?.writeLine("""{"cmd":"audit"}""") == true

    /**
     * Stops the child: SIGTERM, then SIGKILL, then up to [confirmMillis] for waitFor to confirm the exit. True once the
     * exit is confirmed, so the caller may release the identity lease the child's own lock also holds. False when it
     * is not: the caller keeps ownership, and [state] becomes [State.Stopped] only when the exit is confirmed.
     */
    suspend fun stop(confirmMillis: Long = 5_000L): Boolean {
        interfaces.unwatch(interfaceChanges)
        pool.coroutineContext.job.cancelAndJoin()
        val guard = guard
        if (guard != null && !guard.awaitExit(confirmMillis)) {
            Logs.w("Tailcat sidecar: exit not confirmed after SIGKILL")
            guard.whenExited { mutableState.value = State.Stopped }
            return false
        }
        mutableState.value = State.Stopped
        return true
    }

    fun stopBlocking() = runBlocking { stop() }
}
