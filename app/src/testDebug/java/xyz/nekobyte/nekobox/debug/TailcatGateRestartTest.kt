package xyz.nekobyte.nekobox.debug

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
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
import xyz.nekobyte.nekobox.bg.proto.TailcatSidecarProcess
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.File

/** For fault cases the receiver restarts the sidecar of a profile the VPN runs with diag values and another protect path. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatGateRestartTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val logSink = Logs.sink
    private val runningCore = TailcatGate.runningCore

    @Before
    fun setUp() {
        assumeTrue(File("/bin/sh").canExecute() && File("/proc/self/environ").exists())
        ConfigBuilderTestEnv.reset()
        Logs.sink = {}
    }

    @After
    fun tearDown() {
        runBlocking { TailcatGate.handle("stop", null, null) }
        TailcatGate.runningCore = runningCore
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
        val sidecar = ConfigBuildResult.TailcatSidecar("Mac", "tailcat/7.sock", """{"v":1,"socket":"tailcat/7.sock"}""", "id-0")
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
        assertTrue(TailcatGate.handle("state", null, null, profile = 7L).startsWith("state="))
        assertTrue(restarted.stop())
    }
}
