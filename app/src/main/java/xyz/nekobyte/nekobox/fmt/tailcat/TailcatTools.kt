package xyz.nekobyte.nekobox.fmt.tailcat

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import xyz.nekobyte.nekobox.bg.proto.TAILCAT_PLUGIN
import xyz.nekobyte.nekobox.ktx.readTextBounded
import xyz.nekobyte.nekobox.plugin.PluginManager
import java.io.FileNotFoundException
import java.io.IOException

/**
 * The bundled sidecar's offline tools (I1 `genkey`, `pubkey`, `parse`), one short-lived process each, off the main
 * thread. Their input and output are an address or a key: nothing here logs them, and failures carry fixed texts.
 */
object TailcatTools {
    /** This build has no libtailcat.so. */
    class Unavailable : IOException("Tailcat tools are not in this build")

    /** The tool did not answer in time or answered something else than its contract. */
    class Failed : IOException("Tailcat tool failed")

    /** Runs `libtailcat.so COMMAND` with [input] on its stdin and returns its single output line. */
    fun interface Runner {
        suspend fun run(command: String, input: String): String
    }

    // The tools stop themselves after 2 s; this only bounds a child that does not.
    private const val TIMEOUT_MILLIS = 5_000L
    private const val MAX_ANSWER = 4096L
    private val PUBLIC_KEY = Regex("nodekey:[0-9a-f]{64}")
    private val PRIVATE_KEY = Regex("privkey:[0-9a-f]{64}")

    @VisibleForTesting
    var runner = Runner { command, input -> runBundled(command, input) }

    class KeyPair(val privateKey: String, val publicKey: String)

    suspend fun generateKey(): KeyPair {
        val answer = answer("genkey", "").fields("private", "public")
        return KeyPair(answer.text("private", PRIVATE_KEY), answer.text("public", PUBLIC_KEY))
    }

    /** The public key of [privateKey], or null when the sidecar refuses the key. */
    suspend fun publicKey(privateKey: String): String? {
        val answer = answer("pubkey", privateKey)
        return when (answer.okFlag()) {
            null -> answer.fields("public").text("public", PUBLIC_KEY)
            false -> answer.fields("ok", "code").refusal(setOf("malformed")).let { null }
            true -> throw Failed()
        }
    }

    /** Null when upstream's parser accepts [address], else its code: not_tailcat, legacy or malformed. */
    suspend fun addressRefusal(address: String): String? {
        val answer = answer("parse", address)
        return when (answer.okFlag()) {
            true -> {
                answer.fields("ok", "hybrid", "psk", "relay")
                if (answer.opt("hybrid") !is Boolean || answer.opt("psk") !is Boolean || answer.opt("relay") !in setOf("default", "embedded")) throw Failed()
                null
            }

            false -> answer.fields("ok", "code").refusal(setOf("not_tailcat", "legacy", "malformed"))

            null -> throw Failed()
        }
    }

    // Each reply is checked against its command's shape; JSONObject's own getters would coerce "true" or 1.
    private fun JSONObject.okFlag(): Boolean? = when (val ok = opt("ok")) {
        null -> null
        is Boolean -> ok
        else -> throw Failed()
    }

    // Exactly the fields of one reply shape: a success that also carries a refusal code, or a refusal that also carries
    // a key, contradicts itself.
    private fun JSONObject.fields(vararg names: String) = apply { if (keys().asSequence().toSet() != names.toSet()) throw Failed() }

    private fun JSONObject.text(name: String, format: Regex): String = (opt(name) as? String)?.takeIf { format.matches(it) } ?: throw Failed()

    private fun JSONObject.refusal(codes: Set<String>): String = (opt("code") as? String)?.takeIf { it in codes } ?: throw Failed()

    private suspend fun answer(command: String, input: String): JSONObject = try {
        JSONObject(runner.run(command, input))
    } catch (_: JSONException) {
        throw Failed()
    }

    private suspend fun runBundled(command: String, input: String): String {
        val executable = withContext(Dispatchers.IO) {
            try {
                PluginManager.init(TAILCAT_PLUGIN)?.path
            } catch (_: FileNotFoundException) {
                null
            }
        } ?: throw Unavailable()
        return exchange(listOf(executable, command), input, TIMEOUT_MILLIS)
    }

    /**
     * Runs [commandLine], writes [input] to its stdin and returns its one output line. The child is stopped when it does
     * not answer within [timeoutMillis] and when the caller is cancelled, also while a read is blocked on it.
     */
    @VisibleForTesting
    internal suspend fun exchange(commandLine: List<String>, input: String, timeoutMillis: Long): String = withContext(Dispatchers.IO) {
        // Started and owned by its cleanup in one block: a live process never crosses a cancellable dispatcher change.
        // Nothing of this process's environment, as for the sidecar's run; stderr stays empty by contract.
        val process = try {
            ProcessBuilder(commandLine).apply { environment().clear() }.redirectErrorStream(true).start()
        } catch (_: IOException) {
            throw Failed()
        }
        try {
            // Not a child of the caller: blocking pipe I/O ignores cancellation, so the caller stops waiting for it at
            // once and ends it by stopping the process.
            val answer = CoroutineScope(Dispatchers.IO).async {
                process.outputStream.use { it.write(input.toByteArray()) }
                val output = process.inputStream.use { it.readTextBounded(MAX_ANSWER) }
                if (process.waitFor() != 0) throw Failed()
                output.lines().singleOrNull { it.isNotBlank() } ?: throw Failed()
            }
            withTimeout(timeoutMillis) { answer.await() }
        } catch (_: TimeoutCancellationException) {
            throw Failed()
        } catch (_: IOException) {
            throw Failed()
        } finally {
            withContext(NonCancellable) { stop(process) }
        }
    }

    // SIGTERM, up to a second for the exit, then SIGKILL and up to another second, as GuardedProcessPool stops a child.
    private suspend fun stop(process: Process) {
        fun exited() = try {
            process.exitValue()
            true
        } catch (_: IllegalThreadStateException) {
            false
        }
        suspend fun awaitExit() = withTimeoutOrNull(1_000) {
            while (!exited()) delay(20)
        } != null
        if (exited()) return
        process.destroy()
        if (awaitExit()) return
        if (Build.VERSION.SDK_INT >= 26) {
            process.destroyForcibly()
        } else {
            try {
                Os.kill(process.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(process), OsConstants.SIGKILL)
            } catch (_: ReflectiveOperationException) {
            } catch (_: ErrnoException) {
            }
        }
        awaitExit()
    }
}
