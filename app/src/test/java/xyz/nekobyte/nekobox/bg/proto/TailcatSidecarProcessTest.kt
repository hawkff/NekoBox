package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.bg.awaitFile
import xyz.nekobyte.nekobox.bg.fakeChild
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult.TailcatSidecar
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatSidecarProcessTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val logSink = Logs.sink
    private val sidecar = TailcatSidecar("Mac", "tailcat/7-test.sock", """{"v":1,"address":"tcEXAMPLEonlyNOTaREALaddress"}""", null)

    @Before
    fun setUp() {
        assumeTrue(File("/bin/sh").canExecute() && File("/proc/self/environ").exists())
        ConfigBuilderTestEnv.reset()
        Logs.sink = {}
    }

    @After
    fun tearDown() {
        Logs.sink = logSink
    }

    @Test
    fun becomesReadyOnListeningAndStopReturnsOnlyAfterTheChildExited() = runBlocking {
        val (script, out) = folder.fakeChild(
            """
            read -r line
            trap '' TERM
            echo ${'$'}${'$'} > "${'$'}OUT/pid"
            echo '{"event":"error","code":"protect_refused"}'
            echo '{"event":"listening"}'
            while read -r line; do printf '%s\n' "${'$'}line" >> "${'$'}OUT/commands"; done
            read -r line < "${'$'}OUT/fifo"
            """.trimIndent(),
        )
        // Opening a FIFO nobody writes blocks: past stdin EOF and SIGTERM, only SIGKILL ends the child.
        assertEquals(0, ProcessBuilder("mkfifo", File(out, "fifo").path).start().waitFor())
        val socket = File(NekoBox.application.noBackupFilesDir, sidecar.socket)
        socket.parentFile!!.mkdirs()
        socket.writeText("left by a killed generation")
        val process = TailcatSidecarProcess(sidecar)
        process.start(script.path, tailcatEnvironment("protect_path"))
        assertTrue(process.awaitListening())
        assertEquals("protect_refused", process.lastError)
        assertFalse(socket.exists())
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(socket.parentFile!!.toPath())))
        assertTrue(process.audit())
        assertEquals("""{"cmd":"audit"}""", out.awaitFile("commands").readText().trim())

        val pid = File(out, "pid").readText().trim()
        val stopping = System.nanoTime()
        process.stop()
        // The child ignores SIGTERM and stdin EOF: stop has to wait for the SIGKILL that follows a second later.
        assertTrue(System.nanoTime() - stopping >= 900_000_000L)
        assertFalse(File("/proc/$pid").exists())
        assertEquals(TailcatSidecarProcess.State.Stopped, process.state.value)
    }

    @Test
    fun missingExecutableAndExitCodeTwoLeaveTheProfileInert() = runBlocking {
        val missing = TailcatSidecarProcess(sidecar)
        missing.start(executable = null)
        assertEquals(TailcatSidecarProcess.State.Inert, missing.state.value)
        assertFalse(missing.awaitListening())

        val (script, _) = folder.fakeChild("exit 2")
        val refused = TailcatSidecarProcess(sidecar)
        refused.start(script.path, emptyMap())
        assertFalse(refused.awaitListening())
        withTimeout(5_000L) { refused.state.first { it == TailcatSidecarProcess.State.Inert } }
        refused.stop()
    }

    @Test
    fun environmentCarriesOnlyTheProtectPath() {
        assertEquals(mapOf("TAILCAT_PROTECT_PATH" to "protect_path"), tailcatEnvironment("protect_path"))
        assertEquals(emptyMap<String, String>(), tailcatEnvironment(null))
    }
}
