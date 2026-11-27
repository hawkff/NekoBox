package xyz.nekobyte.nekobox.debug

import android.app.Application
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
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
import xyz.nekobyte.nekobox.bg.proto.TailcatSidecarProcess
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.File
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatGateStopTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val logSink = Logs.sink

    @Before
    fun setUp() {
        assumeTrue(File("/bin/sh").canExecute() && File("/proc/self/environ").exists())
        ConfigBuilderTestEnv.reset()
        Logs.sink = {}
        TailcatGate.stopConfirmMillis = 200L
    }

    @After
    fun tearDown() {
        TailcatGate.sidecar?.let { it.pool.forceKill = null }
        runBlocking { TailcatGate.handle("stop", null, null) }
        TailcatGate.stopConfirmMillis = 5_000L
        Logs.sink = logSink
    }

    @Test
    fun anUnconfirmedStopKeepsTheChildAndRefusesEveryReplacementUntilItsExitIsConfirmed() = runBlocking {
        // Past stdin EOF and SIGTERM, only SIGKILL ends this child.
        val (script, out) = folder.fakeChild(
            """
            read -r line
            trap '' TERM
            echo '{"event":"listening"}'
            while read -r line; do :; done
            read -r line < "${'$'}OUT/fifo"
            """.trimIndent(),
        )
        assertEquals(0, ProcessBuilder("mkfifo", File(out, "fifo").path).start().waitFor())
        val config = folder.newFile().apply { writeText("{}") }
        val spec = folder.newFile().apply {
            writeText(
                JSONObject().put("socket", "tailcat/gate.sock").put("config_file", config.path)
                    .put("executable", script.path).put("protect", "missing").toString(),
            )
        }
        assertTrue(TailcatGate.handle("start", spec.path, null).startsWith("state=Listening"))
        val first = checkNotNull(TailcatGate.sidecar)
        // The kernel has not confirmed the SIGKILL yet: the child is held, not killed.
        val held = AtomicReference<Process>()
        first.pool.forceKill = { held.set(it) }
        repeat(2) {
            assertThrows(IllegalStateException::class.java) { runBlocking { TailcatGate.handle("start", spec.path, null) } }
            assertSame(first, TailcatGate.sidecar)
            assertTrue(TailcatGate.describe().startsWith("state=Listening"))
        }
        assertTrue(TailcatGate.handle("stop", null, null).startsWith("stop not confirmed"))
        assertSame(first, TailcatGate.sidecar)

        held.get().destroyForcibly()
        withTimeout(5_000L) { first.state.first { it == TailcatSidecarProcess.State.Stopped } }
        assertTrue(TailcatGate.handle("start", spec.path, null).startsWith("state=Listening"))
        assertNotSame(first, TailcatGate.sidecar)
    }
}
