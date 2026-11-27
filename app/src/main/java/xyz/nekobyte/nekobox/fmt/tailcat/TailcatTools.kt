package xyz.nekobyte.nekobox.fmt.tailcat

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
        val answer = answer("genkey", "")
        val privateKey = answer.optString("private")
        val publicKey = answer.optString("public")
        if (!PRIVATE_KEY.matches(privateKey) || !PUBLIC_KEY.matches(publicKey)) throw Failed()
        return KeyPair(privateKey, publicKey)
    }

    /** The public key of [privateKey], or null when the sidecar refuses the key. */
    suspend fun publicKey(privateKey: String): String? {
        val answer = answer("pubkey", privateKey)
        if (answer.has("ok")) return null
        return answer.optString("public").takeIf { PUBLIC_KEY.matches(it) } ?: throw Failed()
    }

    /** Null when upstream's parser accepts [address], else its code: not_tailcat, legacy or malformed. */
    suspend fun addressRefusal(address: String): String? {
        val answer = answer("parse", address)
        if (answer.optBoolean("ok")) return null
        return answer.optString("code").takeIf { it in setOf("not_tailcat", "legacy", "malformed") } ?: throw Failed()
    }

    private suspend fun answer(command: String, input: String): JSONObject = try {
        JSONObject(runner.run(command, input))
    } catch (_: JSONException) {
        throw Failed()
    }

    private suspend fun runBundled(command: String, input: String): String = withContext(Dispatchers.IO) {
        val executable = try {
            PluginManager.init(TAILCAT_PLUGIN)?.path
        } catch (_: FileNotFoundException) {
            null
        } ?: throw Unavailable()
        // Nothing of this process's environment, as for the sidecar's run; stderr stays empty by contract.
        val process = try {
            ProcessBuilder(executable, command).apply { environment().clear() }.redirectErrorStream(true).start()
        } catch (_: IOException) {
            throw Failed()
        }
        coroutineScope {
            val watchdog = launch {
                delay(TIMEOUT_MILLIS)
                process.destroy()
            }
            try {
                process.outputStream.use { it.write(input.toByteArray()) }
                val output = process.inputStream.use { it.readTextBounded(MAX_ANSWER) }
                if (process.waitFor() != 0) throw Failed()
                output.lines().singleOrNull { it.isNotBlank() } ?: throw Failed()
            } catch (_: IOException) {
                throw Failed()
            } finally {
                watchdog.cancel()
                process.destroy()
            }
        }
    }
}
