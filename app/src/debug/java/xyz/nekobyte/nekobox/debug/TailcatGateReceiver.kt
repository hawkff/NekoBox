package xyz.nekobyte.nekobox.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.bg.proto.TailcatSidecarProcess
import xyz.nekobyte.nekobox.bg.proto.vpnProtectPath
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult.TailcatSidecar
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.runOnIoDispatcher
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/**
 * G5's positive control: Android caches the environment a ProcessBuilder copies, so setenv may not reach a child.
 * Refuses unless [expected] is not empty and a child inheriting [environment] would get each of its variables with
 * its value. The message gives counts only, never values.
 */
internal fun requireInherited(expected: Map<String, String>, environment: Map<String, String>) {
    check(expected.isNotEmpty()) { "parent_env control failed: no variables to check" }
    val inherited = expected.count { (name, value) -> environment[name] == value }
    check(inherited == expected.size) { "parent_env control failed: $inherited of ${expected.size} variables reach an inheriting child" }
}

internal fun protectOutcome(relay: Boolean, fds: Int, protect: () -> Boolean) = when {
    !relay -> "silent"
    fds == 1 && protect() -> "protected"
    else -> "refused"
}

/**
 * Debug-only trigger for the sidecar gate: starts and stops one Tailcat sidecar in the service process. Not exported,
 * so only root reaches it:
 *
 *     am broadcast -n <package>/xyz.nekobyte.nekobox.debug.TailcatGateReceiver --es command start --es spec <file>
 *
 * Commands: `start` (with `spec`), `stop`, `state`, `audit` (asks the child for an audit event, logged with its other
 * events), `protect` (with `mode` `silent` or `relay`: what the fake protect server does from now on).
 *
 * The spec is a JSON object: `socket` (required, relative to no_backup), `config_file` (required, its single line is
 * the child's stdin config), `executable` (default: the bundled libtailcat.so), `protect` (`service`, the default:
 * the core's server, refused unless the VPN runs; `relay`: a server of this receiver that protects through the VPN;
 * `fake`: the same server, starting silent; `missing`: a path nothing listens on), `parent_env` (optional; when present
 * a non-empty object: set in this process's own environment before the start, removed at stop; the start is refused
 * unless a child that inherits the environment would get every one of them with its value, so the cleared child's
 * environment proves something). The broadcast's result data is the state after the readiness wait, followed by the
 * counts-only marker `parent_env control passed: N of N variables reach an inheriting child` when the control ran.
 *
 * The receiver's own server appends one line per request to cache/tailcat-gate-protect.log: the received socket's
 * device and inode (as /proc/net lists them) and the outcome, `protected`, `refused` or `silent`.
 */
class TailcatGateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val command = intent.getStringExtra("command")
        val spec = intent.getStringExtra("spec")
        val mode = intent.getStringExtra("mode")
        val pending = goAsync()
        runOnIoDispatcher {
            val result = try {
                TailcatGate.lock.withLock { TailcatGate.handle(command, spec, mode) }
            } catch (e: Exception) {
                Logs.w(e)
                "error: ${e.message}"
            }
            Logs.i("Tailcat gate $command: $result")
            pending.resultData = result
            pending.finish()
        }
    }
}

/** The receiver's state and commands, apart from the broadcast plumbing. */
internal object TailcatGate {
    val lock = Mutex()
    var sidecar: TailcatSidecarProcess? = null
    private var fakeProtect: FakeProtectServer? = null
    private var parentEnv: Set<String> = emptySet()

    // This process's environment, and what a child inheriting it would get; JVM tests have neither.
    @VisibleForTesting
    var setenv: (String, String?) -> Unit = { name, value -> if (value == null) Os.unsetenv(name) else Os.setenv(name, value, true) }

    @VisibleForTesting
    var inheritedEnvironment: () -> Map<String, String> = { ProcessBuilder().environment() }

    @VisibleForTesting
    var stopConfirmMillis = 5_000L

    suspend fun handle(command: String?, spec: String?, mode: String?): String = when (command) {
        "start" -> {
            check(stop()) { "the previous sidecar has not exited yet" }
            start(JSONObject(File(requireNotNull(spec) { "spec missing" }).readText()))
        }

        "stop" -> if (stop()) "stopped" else "stop not confirmed: the child has not exited yet"

        "state" -> describe()

        "audit" -> if (sidecar?.audit() == true) "audit requested" else "not running"

        "protect" -> {
            val server = checkNotNull(fakeProtect) { "no fake protect server" }
            server.relay = when (mode) {
                "relay" -> true
                "silent" -> false
                else -> error("mode must be silent or relay")
            }
            "fake protect server: $mode"
        }

        else -> error("unknown command $command")
    }

    private suspend fun start(spec: JSONObject): String {
        val config = File(spec.getString("config_file")).readText().trimEnd('\n')
        require('\n' !in config) { "config_file must hold one line" }
        // Present means a control: null or anything but an object is refused, not skipped.
        val expected = if (spec.has("parent_env")) {
            val control = spec.getJSONObject("parent_env")
            control.keys().asSequence().associateWith { control.getString(it) }
        } else {
            null
        }
        val noBackup = NekoBox.application.noBackupFilesDir
        val protectPath = when (val protect = spec.optString("protect", "service")) {
            "service" -> checkNotNull(vpnProtectPath()) { "service mode refused: the VPN is not running" }

            "relay", "fake" -> {
                fakeProtect = FakeProtectServer(File(noBackup, "tailcat-gate-protect")).apply { relay = protect == "relay" }
                "tailcat-gate-protect"
            }

            "missing" -> {
                File(noBackup, "tailcat-gate-missing").delete()
                "tailcat-gate-missing"
            }

            else -> error("unknown protect $protect")
        }
        var marker = ""
        if (expected != null) {
            for ((name, value) in expected) setenv(name, value)
            parentEnv = expected.keys
            try {
                requireInherited(expected, inheritedEnvironment())
            } catch (e: IllegalStateException) {
                stop()
                throw e
            }
            marker = "parent_env control passed: ${expected.size} of ${expected.size} variables reach an inheriting child"
            Logs.i("Tailcat gate: $marker")
        }
        val started = TailcatSidecarProcess(TailcatSidecar("gate", spec.getString("socket"), config, null))
        sidecar = started
        val executable = spec.optString("executable").ifEmpty { null }
        if (executable == null) started.start(protectPath = protectPath) else started.start(executable, protectPath)
        started.awaitListening()
        return if (marker.isEmpty()) describe() else "${describe()}; $marker"
    }

    // An unconfirmed stop keeps everything: the child may still run, under its protect server and environment.
    private suspend fun stop(): Boolean {
        sidecar?.let { if (!it.stop(stopConfirmMillis)) return false }
        sidecar = null
        fakeProtect?.close()
        fakeProtect = null
        for (name in parentEnv) setenv(name, null)
        parentEnv = emptySet()
        return true
    }

    fun describe() = sidecar?.let { "state=${it.state.value} lastError=${it.lastError}" } ?: "not running"
}

/** Answers like the core's protect server (one fd in, byte 1 out) when [relay]; silent keeps the fd unanswered. */
private class FakeProtectServer(path: File) : Closeable {
    @Volatile
    var relay = false
    private val socket = LocalSocket().apply {
        path.delete()
        bind(LocalSocketAddress(path.path, LocalSocketAddress.Namespace.FILESYSTEM))
    }
    private val server = LocalServerSocket(socket.fileDescriptor)
    private val record = File(NekoBox.application.cacheDir, "tailcat-gate-protect.log")

    init {
        thread(name = "tailcat-gate-protect", isDaemon = true) {
            while (true) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) { serve(client) }
            }
        }
    }

    private fun serve(client: LocalSocket) = client.use {
        try {
            if (it.inputStream.read() < 0) return@use
            val fds = it.ancillaryFileDescriptors.orEmpty()
            try {
                val identity = fds.joinToString(",") { fd -> Os.fstat(fd).let { stat -> "dev=${stat.st_dev} ino=${stat.st_ino}" } }
                val outcome = protectOutcome(relay, fds.size) {
                    val vpn = DataStore.vpnService
                    vpn != null && ParcelFileDescriptor.dup(fds[0]).use { fd -> vpn.protect(fd.fd) }
                }
                synchronized(record) { record.appendText("${SystemClock.elapsedRealtime()} fds=${fds.size} $identity outcome=$outcome\n") }
                when (outcome) {
                    "protected" -> it.outputStream.write(1)
                    "silent" -> it.inputStream.read() // hold the descriptor unanswered until the client gives up
                }
            } finally {
                fds.forEach(Os::close)
            }
        } catch (e: Exception) {
            Logs.w(e)
        }
    }

    override fun close() {
        try {
            // Closing alone does not wake a thread blocked in accept.
            Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR)
        } catch (_: Exception) {
        }
        server.close()
        socket.close()
    }
}
