package xyz.nekobyte.nekobox.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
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
 * the core's server, refused unless the VPN runs; `fake`: a server of this receiver that starts silent; `missing`: a path
 * nothing listens on), `parent_env` (object: set in this process's own environment before the start, removed at stop).
 * The broadcast's result data is the state after the readiness wait.
 */
class TailcatGateReceiver : BroadcastReceiver() {
    private object Gate {
        val lock = Mutex()
        var sidecar: TailcatSidecarProcess? = null
        var fakeProtect: FakeProtectServer? = null
        var parentEnv: Set<String> = emptySet()
    }

    override fun onReceive(context: Context, intent: Intent) {
        val command = intent.getStringExtra("command")
        val spec = intent.getStringExtra("spec")
        val mode = intent.getStringExtra("mode")
        val pending = goAsync()
        runOnIoDispatcher {
            val result = try {
                Gate.lock.withLock { handle(command, spec, mode) }
            } catch (e: Exception) {
                Logs.w(e)
                "error: ${e.message}"
            }
            Logs.i("Tailcat gate $command: $result")
            pending.resultData = result
            pending.finish()
        }
    }

    private suspend fun handle(command: String?, spec: String?, mode: String?): String = when (command) {
        "start" -> {
            stop()
            start(JSONObject(File(requireNotNull(spec) { "spec missing" }).readText()))
        }

        "stop" -> {
            stop()
            "stopped"
        }

        "state" -> describe()

        "audit" -> if (Gate.sidecar?.audit() == true) "audit requested" else "not running"

        "protect" -> {
            val server = checkNotNull(Gate.fakeProtect) { "no fake protect server" }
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
        val noBackup = NekoBox.application.noBackupFilesDir
        val protectPath = when (val protect = spec.optString("protect", "service")) {
            "service" -> checkNotNull(vpnProtectPath()) { "service mode refused: the VPN is not running" }

            "fake" -> {
                Gate.fakeProtect = FakeProtectServer(File(noBackup, "tailcat-gate-protect"))
                "tailcat-gate-protect"
            }

            "missing" -> {
                File(noBackup, "tailcat-gate-missing").delete()
                "tailcat-gate-missing"
            }

            else -> error("unknown protect $protect")
        }
        val parentEnv = spec.optJSONObject("parent_env")
        if (parentEnv != null) {
            for (name in parentEnv.keys()) Os.setenv(name, parentEnv.getString(name), true)
            Gate.parentEnv = parentEnv.keys().asSequence().toSet()
            val inherited = ProcessBuilder().environment().keys.count { it in Gate.parentEnv }
            Logs.i("Tailcat gate: $inherited of ${Gate.parentEnv.size} parent variables would be inherited")
        }
        val sidecar = TailcatSidecarProcess(TailcatSidecar("gate", spec.getString("socket"), config, null))
        Gate.sidecar = sidecar
        val executable = spec.optString("executable").ifEmpty { null }
        if (executable == null) sidecar.start(protectPath = protectPath) else sidecar.start(executable, protectPath)
        sidecar.awaitListening()
        return describe()
    }

    private suspend fun stop() {
        Gate.sidecar?.stop()
        Gate.sidecar = null
        Gate.fakeProtect?.close()
        Gate.fakeProtect = null
        for (name in Gate.parentEnv) Os.unsetenv(name)
        Gate.parentEnv = emptySet()
    }

    private fun describe() = Gate.sidecar?.let { "state=${it.state.value} lastError=${it.lastError}" } ?: "not running"

    /** Answers like the core's protect server (one fd in, byte 1 out) when [relay]; silent keeps the fd unanswered. */
    private class FakeProtectServer(path: File) : Closeable {
        @Volatile
        var relay = false
        private val socket = LocalSocket().apply {
            path.delete()
            bind(LocalSocketAddress(path.path, LocalSocketAddress.Namespace.FILESYSTEM))
        }
        private val server = LocalServerSocket(socket.fileDescriptor)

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
                    val vpn = DataStore.vpnService
                    if (relay && fds.size == 1 && vpn != null) {
                        if (ParcelFileDescriptor.dup(fds[0]).use { fd -> vpn.protect(fd.fd) }) it.outputStream.write(1)
                    } else if (!relay) {
                        it.inputStream.read() // hold the descriptor unanswered until the client gives up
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
}
