package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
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
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.GuardedProcessPool
import xyz.nekobyte.nekobox.bg.awaitFile
import xyz.nekobyte.nekobox.bg.fakeChild
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult.TailcatSidecar
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import java.io.File
import java.io.IOException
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

    private val admission = TailcatAdmission.native

    @Before
    fun setUp() {
        // No core in JVM tests: a closing service core holds its tags in libcore.
        TailcatAdmission.native = { _, _, _ -> }
        assumeTrue(File("/bin/sh").canExecute() && File("/proc/self/environ").exists())
        ConfigBuilderTestEnv.reset()
        Logs.sink = {}
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        TailcatAdmission.native = admission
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
        free(keyed)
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
    fun aSidecarThatFindsTheKeyBusyFailsTheTestOnceWithThatReason() = runBlocking {
        // Another process's sidecar holds the key: the test's child waits for its lock, exits 3, and is not started
        // again.
        val (script, out) = folder.fakeChild(
            """
            read -r line
            echo started >> "${'$'}OUT/starts"
            echo '{"event":"error","code":"key_busy"}'
            exit 3
            """.trimIndent(),
        )
        val probe = Probe(mapOf(9L to keyed), script)
        val started = System.nanoTime()
        val failure = runCatching { probe.runProbe { 1 } }.exceptionOrNull()
        assertEquals("tailcat_key_in_use", (failure as ConnectionTestFailure).code)
        // At its exit, not at the end of the test's wait.
        assertTrue(System.nanoTime() - started < 3_000_000_000L)
        delay(1_500)
        assertEquals(1, probe.started.single().generations)
        assertEquals(listOf("started"), File(out, "starts").readLines())
        free(keyed)
    }

    @Test
    fun aBusyKeyFailsTheTestAtOnceWhileAnotherSidecarIsStillStarting() = runBlocking {
        val (silent, _) = folder.fakeChild("read -r line\nwhile read -r line; do :; done")
        val (busy, _) = folder.fakeChild(
            """
            read -r line
            echo '{"event":"error","code":"key_busy"}'
            exit 3
            """.trimIndent(),
        )
        val probe = Probe(linkedMapOf(12L to other, 9L to keyed), silent, executables = mapOf(9L to busy))
        val started = System.nanoTime()
        val failure = runCatching { probe.runProbe { 1 } }.exceptionOrNull()
        assertEquals("tailcat_key_in_use", (failure as ConnectionTestFailure).code)
        // At the busy child's exit, not when the silent one's wait ends.
        assertTrue(System.nanoTime() - started < 3_000_000_000L)
        free(other)
        free(keyed)
    }

    @Test
    fun aTestFailsWhenItsSidecarEndsDuringIt() = runBlocking {
        // As a VPN start's sweep of the app's sidecars ends it.
        val (script, out) = listeningChild()
        val probe = Probe(mapOf(9L to keyed), script)
        val failure = runCatching {
            probe.runProbe {
                ProcessBuilder("kill", "-9", out.awaitFile("pid").readText().trim()).start().waitFor()
                delay(10_000)
                1
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(app.getString(R.string.connection_test_tailcat_stopped), failure!!.message)
        assertEquals(1, probe.started.single().generations)
        free(keyed)
    }

    @Test
    fun aTestWhoseSidecarExitedFailsEvenWhenItsRequestReturnsAtOnceWithTheMainThreadBusy() = runBlocking {
        // Nothing queued on the main thread runs during this test.
        Dispatchers.setMain(StandardTestDispatcher())
        val (script, out) = listeningChild()
        val probe = Probe(mapOf(9L to keyed), script)
        val failure = runCatching {
            probe.runProbe {
                ProcessBuilder("kill", "-9", out.awaitFile("pid").readText().trim()).start().waitFor()
                // The request returns as soon as the child shows as gone.
                probe.started.single().state.first { it == TailcatSidecarProcess.State.Inert }
                1
            }
        }.exceptionOrNull()
        assertEquals(app.getString(R.string.connection_test_tailcat_stopped), failure?.message)
        free(keyed)
    }

    @Test
    fun theServiceWaitsForAllItsSidecarsAgainstOneDeadlineAndStartsWithoutTheSilentOnes() = runBlocking {
        val (silent, _) = folder.fakeChild("read -r line\nwhile read -r line; do :; done")
        val (listening, _) = listeningChild()
        val service = Probe(linkedMapOf(9L to keyed, 12L to other, 10L to keyless), silent, connectionTest = false, executables = mapOf(10L to listening))
        service.init()
        val started = System.nanoTime()
        service.startTailcat()
        val waited = System.nanoTime() - started
        // Two seconds for all of them together, not two for each silent one; no failure.
        assertTrue(waited in 1_900_000_000L..2_900_000_000L)
        assertEquals(TailcatSidecarProcess.State.Listening, service.tailcatProcesses.getValue(10L).state.value)
        assertEquals(TailcatSidecarProcess.State.Starting, service.tailcatProcesses.getValue(9L).state.value)
        // A silent one is down from the deadline on; the one that listens has no problem.
        assertEquals(TailcatSidecarProcess.Problem.Down, service.tailcatProcesses.getValue(9L).problem)
        assertEquals(null, service.tailcatProcesses.getValue(10L).problem)
        service.close()
        free(keyed)
        free(other)
    }

    @Test
    fun aReleaseDuringTheServicesReadinessWaitDoesNotDisturbIt() = runBlocking {
        val (slow, _) = folder.fakeChild("read -r line\nsleep 1\necho '{\"event\":\"listening\"}'\nwhile read -r line; do :; done")
        val (listening, _) = listeningChild()
        val other = TailcatSidecar("Term", "tailcat/8-test.sock", "{}", null)
        val service = Probe(linkedMapOf(10L to keyless, 8L to other), slow, connectionTest = false, executables = mapOf(8L to listening))
        service.init()
        // Term is held from the start; its release puts its child in the map while the wait for Mac's goes on.
        service.holdTailcat(listOf(8L), TailcatHold.Unavailable)
        val releasing = thread {
            Thread.sleep(300)
            service.releaseTailcat(listOf(8L))
        }
        service.startTailcat()
        releasing.join()
        assertEquals(TailcatSidecarProcess.State.Listening, service.tailcatProcesses.getValue(10L).state.value)
        // The thread only asked for the release; its job puts Term's child in the map a moment later.
        withTimeout(5_000L) {
            val term = installed(service, 8L)
            term.state.first { it == TailcatSidecarProcess.State.Listening }
        }
        service.close()
    }

    @Test
    fun aReleaseThatStartedAChildBeforeTheStartReachedItsProfileKeepsTheOnlyOne() = runBlocking {
        val (listening, _) = listeningChild()
        val other = TailcatSidecar("Term", "tailcat/8-test.sock", "{}", null)
        val service = Probe(linkedMapOf(10L to keyless, 8L to other), listening, connectionTest = false)
        service.init()
        // Term was held before the start, and its release has started its child before the start gets to it.
        service.holdTailcat(listOf(8L), TailcatHold.Unavailable)
        service.releaseTailcat(listOf(8L))
        val recovered = withTimeout(5_000L) { installed(service, 8L) }
        service.startTailcat()
        assertTrue(synchronized(service.tailcatProcesses) { service.tailcatProcesses[8L] } === recovered)
        assertEquals(listOf(8L, 10L), service.startedIds.sorted())
        service.close()
    }

    @Test
    fun aSidecarThatListensAfterTheServicesDeadlineIsNoLongerDown() = runBlocking {
        val (late, _) = folder.fakeChild("read -r line\nsleep 3\necho '{\"event\":\"listening\"}'\nwhile read -r line; do :; done")
        val service = Probe(linkedMapOf(10L to keyless), late, connectionTest = false)
        service.init()
        service.startTailcat()
        val process = service.tailcatProcesses.getValue(10L)
        assertEquals(TailcatSidecarProcess.Problem.Down, process.problem)
        assertTrue(process.awaitListening(timeoutMillis = 5_000L))
        // Listening is published before the problem clears, on the child's output thread.
        withTimeout(2_000L) { while (process.problem != null) delay(20) }
        service.close()
    }

    @Test
    fun aSidecarStartedAgainByAReleaseIsDownWhenStillSilentAfterTheSameWait() = runBlocking {
        val (silent, _) = folder.fakeChild("read -r line\nwhile read -r line; do :; done")
        val service = Probe(linkedMapOf(10L to keyless), silent, connectionTest = false)
        service.init()
        service.holdTailcat(listOf(10L), TailcatHold.Unavailable)
        service.startTailcat()
        service.releaseTailcat(listOf(10L))
        val process = withTimeout(5_000L) { installed(service, 10L) }
        assertEquals(null, process.problem)
        withTimeout(5_000L) { while (process.problem != TailcatSidecarProcess.Problem.Down) delay(20) }
        assertEquals(TailcatSidecarProcess.State.Starting, process.state.value)
        service.close()
    }

    @Test
    fun eachKeyIsReleasedWhenItsOwnSidecarsExitIsConfirmed() = runBlocking {
        val (stubborn, out) = folder.fakeChild(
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
        val (listening, _) = listeningChild()
        // The kernel confirms the first one's SIGKILL only after the stop has given up waiting, about seven seconds in.
        val probe = Probe(linkedMapOf(9L to keyed, 12L to other), stubborn, killDelay = 9_000L, executables = mapOf(12L to listening))
        probe.runProbe { out.awaitFile("pid") }
        val pid = File(out, "pid").readText().trim()
        assertTrue(File("/proc/$pid").exists())
        assertNull(TailcatLease.tryReserve(keyed.identity!!))
        // The other sidecar's exit was confirmed: its key does not wait for the first.
        free(other)
        withTimeout(10_000L) { probe.started.first().state.first { it == TailcatSidecarProcess.State.Stopped } }
        assertFalse(File("/proc/$pid").exists())
        withTimeout(5_000L) {
            while (true) {
                TailcatLease.tryReserve(keyed.identity!!)?.let { return@withTimeout it.close() }
                delay(20)
            }
        }
    }

    @Test
    fun aStopWaitsForAllItsSidecarsAtOnce() = runBlocking {
        // Only the SIGKILL a second after the SIGTERM ends each.
        val (stubborn, out) = folder.fakeChild(
            """
            read -r line
            trap '' TERM
            echo '{"event":"listening"}'
            while read -r line; do :; done
            read -r line < "${'$'}OUT/fifo"
            """.trimIndent(),
        )
        assertEquals(0, ProcessBuilder("mkfifo", File(out, "fifo").path).start().waitFor())
        val service = Probe(linkedMapOf(9L to keyed, 12L to other, 10L to keyless), stubborn, connectionTest = false)
        service.init()
        service.startTailcat()
        val stopping = System.nanoTime()
        service.close()
        assertTrue(System.nanoTime() - stopping in 900_000_000L..2_500_000_000L)
        assertTrue(service.started.all { it.state.value == TailcatSidecarProcess.State.Stopped })
        free(keyed)
        free(other)
    }

    @Test
    fun twoSidecarsWithOneKeyInOneConfigStartOnce() = runBlocking {
        val (script, out) = listeningChild()
        val probe = Probe(linkedMapOf(9L to keyed, 11L to TailcatSidecar("Copy", "tailcat/11-test.sock", """{"v":1}""", keyed.identity)), script)
        probe.runProbe { out.awaitFile("pid") }
        assertEquals(listOf(9L), probe.startedIds)
    }

    // The child a release job put in [id]'s place, read under the map's lock as it is written.
    private suspend fun installed(core: BoxInstance, id: Long): TailcatSidecarProcess {
        while (true) {
            synchronized(core.tailcatProcesses) { core.tailcatProcesses[id] }?.let { return it }
            delay(20)
        }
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
        private val executables: Map<Long, File> = emptyMap(),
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
            val id = tailcatProcesses.entries.single { it.value === process }.key
            started += process
            startedIds += id
            // Only the first sidecar's exit is confirmed late.
            if (startedIds.size == 1) {
                killDelay?.let { ms ->
                    process.pool.forceKill = { child ->
                        thread {
                            Thread.sleep(ms)
                            child.destroyForcibly()
                        }
                    }
                }
            }
            process.start((executables[id] ?: executable).path, protectPath, restart = if (isConnectionTest) GuardedProcessPool.Restart.Once else GuardedProcessPool.Restart.Backoff, onExited = onSidecarExit)
        }

        // No core in JVM tests: only the sidecars.
        override suspend fun loadConfig() = Unit

        override suspend fun launch() = startTailcat()
    }
}
