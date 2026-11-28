package xyz.nekobyte.nekobox.debug

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.bg.fakeChild
import xyz.nekobyte.nekobox.bg.proto.ProxyInstance
import xyz.nekobyte.nekobox.bg.proto.TailcatAdmission
import xyz.nekobyte.nekobox.bg.proto.TailcatSidecarProcess
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.File
import kotlin.concurrent.thread

/** For fault cases the receiver restarts the sidecar of a profile the VPN runs with diag values and another protect path. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatGateRestartTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val logSink = Logs.sink
    private val runningCore = TailcatGate.runningCore

    private val admission = TailcatAdmission.native

    @Before
    fun setUp() {
        assumeTrue(File("/bin/sh").canExecute() && File("/proc/self/environ").exists())
        ConfigBuilderTestEnv.reset()
        Logs.sink = {}
        // No core in JVM tests: a closing service core holds its tags in libcore.
        TailcatAdmission.native = { _, _, _ -> }
    }

    @After
    fun tearDown() {
        runBlocking { TailcatGate.handle("stop", null, null) }
        TailcatGate.runningCore = runningCore
        TailcatAdmission.native = admission
        Logs.sink = logSink
    }

    @Test
    fun aRunningProfilesSidecarIsReplacedByOneWithTheDiagValuesAndTheReceiversProtectServer() = runBlocking {
        // Each generation writes its config line and protect path into a folder of its own.
        val (script, out) = folder.fakeChild(
            """
            read -r line
            dir="${'$'}OUT/${'$'}${'$'}"; mkdir "${'$'}dir"
            printf '%s\n' "${'$'}line" > "${'$'}dir/config"
            printf '%s\n' "${'$'}TAILCAT_PROTECT_PATH" > "${'$'}dir/protect"
            echo '{"event":"listening"}'
            while read -r line; do :; done
            """.trimIndent(),
        )
        val sidecar = ConfigBuildResult.TailcatSidecar("Mac", "tailcat/7.sock", """{"v":1,"socket":"tailcat/7.sock"}""", null)
        val core = ProxyInstance(ProxyEntity().putBean(SOCKSBean().apply { initializeDefaultValues() }))
        core.config = ConfigBuildResult("{}", emptyList(), 1L, emptyMap(), mapOf(7L to "Mac"), -1L, tailcatSidecars = mapOf(7L to sidecar))
        val first = TailcatSidecarProcess(sidecar)
        core.tailcatProcesses[7L] = first
        first.start(script.path, "protect_path")
        assertTrue(first.awaitListening())
        TailcatGate.runningCore = { core }

        val spec = folder.newFile().apply {
            writeText(JSONObject().put("profile", 7L).put("diag", JSONObject().put("exit_after_ms", 300)).put("protect", "missing").put("executable", script.path).toString())
        }
        assertTrue(TailcatGate.handle("restart", spec.path, null).startsWith("state=Listening"))
        val restarted = core.tailcatProcesses.getValue(7L)
        assertNotSame(first, restarted)
        assertEquals(TailcatSidecarProcess.State.Stopped, first.state.value)
        val generations = out.listFiles()!!.filter { it.isDirectory }
        assertEquals(2, generations.size)
        val replaced = generations.single { JSONObject(File(it, "config").readText()).has("diag") }
        val line = JSONObject(File(replaced, "config").readText())
        assertEquals(300, line.getJSONObject("diag").getInt("exit_after_ms"))
        assertEquals("tailcat/7.sock", line.getString("socket"))
        assertEquals("tailcat-gate-missing", File(replaced, "protect").readText().trim())
        assertTrue(TailcatGate.handle("state", null, null, profileExtra = "7").startsWith("state="))
        // A profile that is no number is refused like any other bad command, inside the receiver's error handling.
        assertTrue(runCatching { TailcatGate.handle("state", null, null, profileExtra = "seven") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(restarted.stop())
    }

    @Test
    fun aRestartThatMeetsTheCoresCloseInstallsNoChild() = runBlocking {
        // The running child ignores SIGTERM and stdin EOF, and the kernel confirms its SIGKILL late: the restart waits.
        val (stubborn, stubbornOut) = folder.fakeChild(
            """
            read -r line
            trap '' TERM
            echo '{"event":"listening"}'
            while read -r line; do :; done
            read -r line < "${'$'}OUT/fifo"
            """.trimIndent(),
        )
        assertEquals(0, ProcessBuilder("mkfifo", File(stubbornOut, "fifo").path).start().waitFor())
        val (replacement, replacementOut) = folder.fakeChild("read -r line\n: > \"${'$'}OUT/started\"\necho '{\"event\":\"listening\"}'\nwhile read -r line; do :; done")
        val sidecar = ConfigBuildResult.TailcatSidecar("Mac", "tailcat/7.sock", """{"v":1,"socket":"tailcat/7.sock"}""", null)
        val core = ProxyInstance(ProxyEntity().putBean(SOCKSBean().apply { initializeDefaultValues() }))
        core.config = ConfigBuildResult("{}", emptyList(), 1L, emptyMap(), mapOf(7L to "Mac"), -1L, tailcatSidecars = mapOf(7L to sidecar))
        val first = TailcatSidecarProcess(sidecar)
        first.pool.forceKill = { child ->
            thread {
                Thread.sleep(1_500)
                child.destroyForcibly()
            }
        }
        core.installTailcatSidecar(7L, first, replacing = null) { it.start(stubborn.path, "protect_path") }
        assertTrue(first.awaitListening())
        TailcatGate.runningCore = { core }
        val spec = folder.newFile().apply {
            writeText(JSONObject().put("profile", 7L).put("protect", "missing").put("executable", replacement.path).toString())
        }
        // The VPN stops while the restart waits for the old child.
        val closing = thread {
            Thread.sleep(500)
            core.close()
        }
        val refused = runCatching { TailcatGate.handle("restart", spec.path, null) }.exceptionOrNull()
        closing.join()
        assertTrue(refused.toString(), refused is IllegalStateException)
        assertFalse(File(replacementOut, "started").exists())
        assertTrue(core.tailcatProcesses.isEmpty())
        assertEquals(TailcatSidecarProcess.State.Stopped, first.state.value)
        assertFalse(core.installTailcatSidecar(7L, TailcatSidecarProcess(sidecar), replacing = null) { error("must not start") })
    }
}
