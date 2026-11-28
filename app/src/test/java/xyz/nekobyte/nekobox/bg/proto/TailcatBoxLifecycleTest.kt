package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.bg.awaitFile
import xyz.nekobyte.nekobox.bg.fakeChild
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult.TailcatSidecar
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.File
import kotlin.concurrent.thread

/** A core's Tailcat sidecars: identities reserved before the child starts, released only after its exit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class TailcatBoxLifecycleTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val logSink = Logs.sink
    private val keyed = TailcatSidecar("Mac", "tailcat/9-test.sock", """{"v":1}""", "id-0123456789abcdef0123456789abcdef")
    private val other = TailcatSidecar("Pi", "tailcat/12-test.sock", """{"v":1}""", "id-fedcba9876543210fedcba9876543210")
    private val keyless = TailcatSidecar("Pi", "tailcat/10-test.sock", """{"v":1}""", null)

    @Before
    fun setUp() {
        assumeTrue(File("/bin/sh").canExecute() && File("/proc/self/environ").exists())
        ConfigBuilderTestEnv.reset()
        Logs.sink = {}
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        Logs.sink = logSink
    }

    @Test
    fun aTestHoldsTheKeyFromBeforeItsSidecarStartsUntilTheSidecarExited() = runBlocking {
        val (script, out) = listeningChild()
        val probe = Probe(mapOf(9L to keyed), script)
        val pid = probe.runProbe {
            assertNull(TailcatLease.tryReserve(keyed.identity!!))
            out.awaitFile("pid").readText().trim()
        }
        assertEquals(listOf(setOf(keyed.identity)), probe.reserved)
        assertEquals("tailcat-test-protect", File(out, "protect").readText().trim())
        assertFalse(File("/proc/$pid").exists())
        TailcatLease.tryReserve(keyed.identity!!)!!.close()
    }

    @Test
    fun aProfileWithoutASavedKeyTakesNoLease() = runBlocking {
        val (script, out) = listeningChild()
        val probe = Probe(mapOf(10L to keyless), script)
        probe.runProbe { out.awaitFile("pid") }
        assertEquals(listOf(emptySet<String>()), probe.reserved)
    }

    @Test
    fun aKeyThisProcessRunsFailsTheTestBeforeAnySidecarStartsAndReleasesTheKeysTakenBefore() = runBlocking {
        val (script, out) = listeningChild()
        TailcatLease.tryReserve(keyed.identity!!)!!.use {
            // The first key is taken, the second is held: the test fails, and the first is free again at once.
            val failure = runCatching { Probe(linkedMapOf(12L to other, 9L to keyed), script).runProbe { 1 } }.exceptionOrNull()
            assertEquals("tailcat_key_in_use", (failure as ConnectionTestFailure).code)
            free(other)
        }
        assertFalse(File(out, "pid").exists())
        free(keyed)
    }

    @Test
    fun aServiceStartStoppedWhileItWaitsForASecondKeyReleasesTheFirstOnClose() = runBlocking {
        val (script, _) = listeningChild()
        val service = Probe(linkedMapOf(12L to other, 9L to keyed), script, connectionTest = false)
        TailcatLease.tryReserve(keyed.identity!!)!!.use {
            // A core of this process still stopping holds the second key: the start waits for it, and is stopped.
            val starting = async(Dispatchers.Default) { service.init() }
            delay(500)
            assertNull(TailcatLease.tryReserve(other.identity!!))
            starting.cancelAndJoin()
            assertTrue(starting.isCancelled)
            service.close()
            free(other)
        }
    }

    @Test
    fun aSidecarThatFindsTheKeyBusyFailsTheTestWithThatReason() = runBlocking {
        // Another process's sidecar took the key between the test's check and its child's start.
        val (script, _) = folder.fakeChild(
            """
            read -r line
            echo '{"event":"error","code":"key_busy"}'
            exit 3
            """.trimIndent(),
        )
        val failure = runCatching { Probe(mapOf(9L to keyed), script).runProbe { 1 } }.exceptionOrNull()
        assertEquals("tailcat_key_in_use", (failure as ConnectionTestFailure).code)
        TailcatLease.tryReserve(keyed.identity!!)!!.close()
    }

    @Test
    fun aKeyIsReleasedOnlyWhenItsSidecarsExitIsConfirmed() = runBlocking {
        val (script, out) = folder.fakeChild(
            """
            read -r line
            trap '' TERM
            echo ${'$'}${'$'} > "${'$'}OUT/pid"
            echo '{"event":"listening"}'
            while read -r line; do :; done
            read -r line < "${'$'}OUT/fifo"
            """.trimIndent(),
        )
        assertEquals(0, ProcessBuilder("mkfifo", File(out, "fifo").path).start().waitFor())
        // The kernel confirms the SIGKILL only after the stop has given up waiting, about seven seconds in.
        val probe = Probe(mapOf(9L to keyed), script, killDelay = 9_000L)
        probe.runProbe { out.awaitFile("pid") }
        val pid = File(out, "pid").readText().trim()
        assertTrue(File("/proc/$pid").exists())
        assertNull(TailcatLease.tryReserve(keyed.identity!!))
        withTimeout(10_000L) { probe.started.single().state.first { it == TailcatSidecarProcess.State.Stopped } }
        assertFalse(File("/proc/$pid").exists())
        withTimeout(5_000L) {
            while (true) {
                TailcatLease.tryReserve(keyed.identity!!)?.let { return@withTimeout it.close() }
                delay(20)
            }
        }
    }

    @Test
    fun twoSidecarsWithOneKeyInOneConfigStartOnce() = runBlocking {
        val (script, out) = listeningChild()
        val probe = Probe(linkedMapOf(9L to keyed, 11L to TailcatSidecar("Copy", "tailcat/11-test.sock", """{"v":1}""", keyed.identity)), script)
        probe.runProbe { out.awaitFile("pid") }
        assertEquals(listOf(9L), probe.startedIds)
    }

    private fun free(sidecar: TailcatSidecar) = TailcatLease.tryReserve(sidecar.identity!!)!!.close()

    private fun listeningChild() = folder.fakeChild(
        """
        read -r line
        echo ${'$'}${'$'} > "${'$'}OUT/pid"
        printf '%s\n' "${'$'}TAILCAT_PROTECT_PATH" > "${'$'}OUT/protect"
        echo '{"event":"listening"}'
        while read -r line; do :; done
        """.trimIndent(),
    )

    private class Probe(
        private val sidecars: Map<Long, TailcatSidecar>,
        private val executable: File,
        private val killDelay: Long? = null,
        private val connectionTest: Boolean = true,
    ) : BoxInstance(ProxyEntity(id = sidecars.keys.first(), groupId = 1)) {
        val reserved = mutableListOf<Set<String>>()
        val started = mutableListOf<TailcatSidecarProcess>()
        val startedIds = mutableListOf<Long>()

        override val isConnectionTest get() = connectionTest

        override fun buildConfig() {
            config = ConfigBuildResult("{}", emptyList(), profile.id, emptyMap(), emptyMap(), -1, tailcatSidecars = sidecars)
        }

        override suspend fun reserveTailcat(identities: Set<String>) {
            reserved += identities
            super.reserveTailcat(identities)
        }

        // JVM tests have no LocalSocket; the device test covers the test's own protect server.
        override fun tailcatProtectPath() = "tailcat-test-protect"

        override fun startSidecar(process: TailcatSidecarProcess, protectPath: String?) {
            started += process
            startedIds += tailcatProcesses.entries.single { it.value === process }.key
            killDelay?.let { ms ->
                process.pool.forceKill = { child ->
                    thread {
                        Thread.sleep(ms)
                        child.destroyForcibly()
                    }
                }
            }
            process.start(executable.path, protectPath)
        }

        // No core in JVM tests: only the sidecars.
        override suspend fun loadConfig() = Unit

        override fun launch() = startTailcat()
    }
}
