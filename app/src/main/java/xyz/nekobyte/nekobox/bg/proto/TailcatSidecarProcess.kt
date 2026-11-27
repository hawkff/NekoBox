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

// The protect server runs in this process while the VPN runs; without the variable the child protects nothing.
private val vpnProtectPath get() = if (DataStore.vpnService != null) "protect_path" else null

internal fun tailcatEnvironment(protectPath: String? = vpnProtectPath) = protectPath?.let { mapOf("TAILCAT_PROTECT_PATH" to it) }.orEmpty()

/**
 * One libtailcat.so child (I1 `run`) under [GuardedProcessPool.Restart.Backoff], with its own pool so [stop] can wait
 * for this child's exit alone. The socket path and its directory are the child's: it creates the 0700 directory and
 * removes a stale socket only under its per-path lock, so the launcher never touches them. [State.Inert] when it cannot start or supervision gave up: its socket stays absent, so
 * connections to the profile are refused.
 */
class TailcatSidecarProcess(private val sidecar: TailcatSidecar) {
    enum class State { Starting, Listening, Inert, Stopped }

    @VisibleForTesting
    internal val pool = GuardedProcessPool(onFatal = {}, dispatcher = Dispatchers.IO)

    @Volatile
    private var guard: GuardedProcessPool.Guard? = null
    private val mutableState = MutableStateFlow(State.Starting)
    val state: StateFlow<State> = mutableState

    /** The code of the last `{"event":"error"}` line, such as `protect_refused`. */
    @Volatile
    var lastError: String? = null
        private set

    fun start(
        executable: String? = runCatching { PluginManager.init(TAILCAT_PLUGIN)?.path }.getOrNull(),
        environment: Map<String, String> = tailcatEnvironment(),
    ) {
        if (executable == null) {
            Logs.w("Tailcat ${sidecar.tag}: bundled sidecar missing")
            mutableState.value = State.Inert
            return
        }
        guard = try {
            pool.start(
                listOf(executable, "run"),
                environment,
                restart = GuardedProcessPool.Restart.Backoff,
                clearEnvironment = true,
                stdin = sidecar.stdinConfig,
                beforeStart = { mutableState.compareAndSet(State.Listening, State.Starting) },
                onStdout = ::onEvent,
                onGiveUp = { mutableState.value = State.Inert },
            )
        } catch (e: IOException) {
            Logs.w("Tailcat ${sidecar.tag}: ${e.message}")
            mutableState.value = State.Inert
            null
        }
    }

    private fun onEvent(line: String) {
        val event = try {
            JSONObject(line)
        } catch (_: JSONException) {
            return
        }
        when (event.optString("event")) {
            "listening" -> mutableState.compareAndSet(State.Starting, State.Listening)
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
