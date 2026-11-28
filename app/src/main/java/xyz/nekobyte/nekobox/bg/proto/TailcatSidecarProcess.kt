package xyz.nekobyte.nekobox.bg.proto

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import xyz.nekobyte.nekobox.bg.GuardedProcessPool
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult.TailcatSidecar
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.plugin.PluginManager
import java.io.IOException

const val TAILCAT_PLUGIN = "tailcat-plugin"

/** The core's protect server, which this process runs while the VPN runs; null without the VPN. */
internal fun vpnProtectPath() = if (DataStore.vpnService != null) "protect_path" else null

/**
 * One libtailcat.so child (I1 `run`) under [GuardedProcessPool.Restart.Backoff], or run once for a connection test,
 * with its own pool so [stop] can wait for this child's exit alone. The socket path and its directory are the child's: it creates the 0700 directory and
 * removes a stale socket only under its per-path lock, so the launcher never touches them. [State.Inert] when it
 * cannot start or supervision gave up: its socket stays absent, so connections to the profile are refused.
 */
class TailcatSidecarProcess(private val sidecar: TailcatSidecar) {
    enum class State { Starting, Listening, Inert, Stopped }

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
            return
        }
        val protect = protectPath?.takeIf { it.isNotEmpty() }
        if (protect == null) {
            Logs.w("Tailcat sidecar: refused without the VPN's protect server")
            mutableState.value = State.Inert
            return
        }
        guard = try {
            pool.start(
                listOf(executable, "run"),
                mapOf("TAILCAT_PROTECT_PATH" to protect),
                restart = restart,
                clearEnvironment = true,
                stdin = sidecar.stdinConfig,
                // Not listening from the moment the exit is confirmed until the next generation says so.
                onExit = { code ->
                    lastExitCode = code
                    onExited(code)
                    if (restart == GuardedProcessPool.Restart.Once) mutableState.value = State.Inert else mutableState.compareAndSet(State.Listening, State.Starting)
                },
                onStdout = ::onEvent,
                onGiveUp = { mutableState.value = State.Inert },
            )
        } catch (_: IOException) {
            // Fixed text: logs may be shared, and a profile name or an exception's text can identify the computer.
            Logs.w("Tailcat sidecar: start failed")
            mutableState.value = State.Inert
            null
        }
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
            "listening" -> if (live) mutableState.compareAndSet(State.Starting, State.Listening)
            "error" -> lastError = event.optString("code")
        }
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
