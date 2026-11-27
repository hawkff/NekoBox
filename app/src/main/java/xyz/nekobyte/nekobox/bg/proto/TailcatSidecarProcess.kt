package xyz.nekobyte.nekobox.bg.proto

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
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.bg.GuardedProcessPool
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult.TailcatSidecar
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.plugin.PluginManager
import java.io.File
import java.io.IOException

const val TAILCAT_PLUGIN = "tailcat-plugin"

// The protect server runs in this process while the VPN runs; without the variable the child protects nothing.
private val vpnProtectPath get() = if (DataStore.vpnService != null) "protect_path" else null

internal fun tailcatEnvironment(protectPath: String? = vpnProtectPath) = protectPath?.let { mapOf("TAILCAT_PROTECT_PATH" to it) }.orEmpty()

/**
 * One libtailcat.so child (I1 `run`) under [GuardedProcessPool.Restart.Backoff], with its own pool so [stop] can wait
 * for this child's exit alone. [State.Inert] when it cannot start or supervision gave up: its socket stays absent, so
 * connections to the profile are refused.
 */
class TailcatSidecarProcess(private val sidecar: TailcatSidecar) {
    enum class State { Starting, Listening, Inert, Stopped }

    private val pool = GuardedProcessPool(onFatal = {}, dispatcher = Dispatchers.IO)
    private var guard: GuardedProcessPool.Guard? = null
    private val mutableState = MutableStateFlow(State.Starting)
    val state: StateFlow<State> = mutableState

    /** The code of the last `{"event":"error"}` line, such as `protect_refused`. */
    @Volatile
    var lastError: String? = null
        private set

    private val socketFile get() = File(NekoBox.application.noBackupFilesDir, sidecar.socket)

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
                beforeStart = ::prepareSocket,
                onStdout = ::onEvent,
                onGiveUp = { mutableState.value = State.Inert },
            )
        } catch (e: IOException) {
            Logs.w("Tailcat ${sidecar.tag}: ${e.message}")
            mutableState.value = State.Inert
            null
        }
    }

    // Runs once the previous generation has exited: a SIGKILLed child leaves its socket, and binding over it fails.
    private fun prepareSocket() {
        mutableState.compareAndSet(State.Listening, State.Starting)
        val socket = socketFile
        // Owner only, whatever the umask: Android leaves the files directories traversable by others.
        socket.parentFile?.apply {
            mkdirs()
            setReadable(false, false)
            setWritable(false, false)
            setExecutable(false, false)
            setReadable(true, true)
            setWritable(true, true)
            setExecutable(true, true)
        }
        socket.delete()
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
     * Stops the child and returns only after it exited (SIGTERM, then SIGKILL, each awaited up to a second), so the
     * caller may release the identity lease the child's lock_file also holds.
     */
    suspend fun stop() {
        pool.coroutineContext.job.cancelAndJoin()
        mutableState.value = State.Stopped
    }

    fun stopBlocking() = runBlocking { stop() }
}
