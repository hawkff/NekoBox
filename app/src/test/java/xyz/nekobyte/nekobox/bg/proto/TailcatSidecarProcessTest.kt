package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import xyz.nekobyte.nekobox.networkInterfaceList
import java.io.File
import java.net.ProtocolFamily
import java.net.SocketAddress
import java.net.StandardProtocolFamily
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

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
        val process = TailcatSidecarProcess(sidecar)
        process.start(script.path, "protect_path")
        assertTrue(process.awaitListening())
        assertEquals("protect_refused", process.lastError)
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

    // Past stdin EOF and SIGTERM, only SIGKILL ends it.
    private fun stubbornChild(): Pair<File, File> {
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
        return script to out
    }

    @Test
    fun stopWaitsForALateExitConfirmationAndOtherwiseKeepsOwnership() = runBlocking {
        for ((killDelay, confirmMillis) in listOf(2_500L to 5_000L, 4_000L to 500L)) {
            val (script, out) = stubbornChild()
            val process = TailcatSidecarProcess(sidecar)
            // The kernel confirms SIGKILL only killDelay later, past the pool's own one-second wait.
            process.pool.forceKill = { child ->
                thread {
                    Thread.sleep(killDelay)
                    child.destroyForcibly()
                }
            }
            process.start(script.path, "protect_path")
            assertTrue(process.awaitListening())
            val pid = File(out, "pid").readText().trim()
            val confirmed = process.stop(confirmMillis)
            if (confirmMillis > killDelay) {
                assertTrue(confirmed)
                assertFalse(File("/proc/$pid").exists())
                assertEquals(TailcatSidecarProcess.State.Stopped, process.state.value)
            } else {
                assertFalse(confirmed)
                assertTrue(File("/proc/$pid").exists())
                assertNotEquals(TailcatSidecarProcess.State.Stopped, process.state.value)
                withTimeout(10_000L) { process.state.first { it == TailcatSidecarProcess.State.Stopped } }
                assertFalse(File("/proc/$pid").exists())
            }
        }
    }

    @Test
    fun readinessEndsWhenTheExitIsSeenNotAfterTheBackoffDelay() = runBlocking {
        val (script, _) = folder.fakeChild(
            """
            read -r line
            echo '{"event":"listening"}'
            read -r line
            exit 1
            """.trimIndent(),
        )
        val process = TailcatSidecarProcess(sidecar)
        process.start(script.path, "protect_path")
        assertTrue(process.awaitListening())
        assertTrue(process.audit()) // any command line ends this child
        // The restart waits a second; readiness must already be gone well before it.
        withTimeout(600L) { process.state.first { it == TailcatSidecarProcess.State.Starting } }
        assertTrue(process.stop())
    }

    @Test
    fun aListeningLineDeliveredAfterItsGenerationExitedIsDiscarded() = runBlocking {
        val (script, _) = folder.fakeChild(
            """
            read -r line
            echo '{"event":"listening"}'
            if [ ! -e "${'$'}OUT/crashed" ]; then : > "${'$'}OUT/crashed"; exit 1; fi
            while read -r line; do :; done
            """.trimIndent(),
        )
        val process = TailcatSidecarProcess(sidecar)
        val exitConfirmed = CountDownLatch(1)
        val releaseLine = CountDownLatch(1)
        val lineDelivered = CountDownLatch(1)
        val releaseLooper = CountDownLatch(1)
        val events = AtomicInteger()
        // Generation 1's listening line waits until its exit is confirmed, and the looper waits, so no
        // generation 2 exists while the late line is delivered.
        process.pool.stdoutEventHook = { deliver ->
            if (events.getAndIncrement() == 0) {
                releaseLine.await()
                deliver()
                lineDelivered.countDown()
            } else {
                deliver()
            }
        }
        process.pool.afterExitConfirmed = { exitConfirmed.countDown() }
        process.pool.beforeExitHandled = { releaseLooper.await() }
        try {
            process.start(script.path, "protect_path")
            assertTrue(exitConfirmed.await(5, TimeUnit.SECONDS))
            releaseLine.countDown()
            assertTrue(lineDelivered.await(5, TimeUnit.SECONDS))
            assertEquals(TailcatSidecarProcess.State.Starting, process.state.value)
        } finally {
            releaseLine.countDown()
            releaseLooper.countDown()
        }
        // Generation 2 says it listens, and only that counts.
        assertTrue(process.awaitListening(timeoutMillis = 5_000L))
        assertTrue(process.stop())
    }

    @Test
    fun anExitReasonDeliveredAfterTheExitIsStillKept() = runBlocking {
        val (script, _) = folder.fakeChild("read -r line\necho '{\"event\":\"error\",\"code\":\"socket_busy\"}'\nexit 3")
        val process = TailcatSidecarProcess(sidecar)
        val exitConfirmed = CountDownLatch(1)
        val lineDelivered = CountDownLatch(1)
        val releaseLooper = CountDownLatch(1)
        val events = AtomicInteger()
        // The exit reason arrives only after the exit is confirmed, and no next generation runs meanwhile.
        process.pool.stdoutEventHook = { deliver ->
            if (events.getAndIncrement() == 0) {
                exitConfirmed.await()
                deliver()
                lineDelivered.countDown()
            } else {
                deliver()
            }
        }
        process.pool.afterExitConfirmed = { exitConfirmed.countDown() }
        process.pool.beforeExitHandled = { releaseLooper.await() }
        try {
            process.start(script.path, "protect_path")
            assertTrue(lineDelivered.await(5, TimeUnit.SECONDS))
            assertEquals("socket_busy", process.lastError)
            assertEquals(TailcatSidecarProcess.State.Starting, process.state.value)
        } finally {
            exitConfirmed.countDown()
            releaseLooper.countDown()
        }
        assertTrue(process.stop())
    }

    @Test
    fun failuresAreLoggedWithoutTheProfileNameOrExceptionText() {
        val logs = mutableListOf<String>()
        Logs.sink = { synchronized(logs) { logs.add(it) } }
        val named = TailcatSidecar("Office Mac of Example", "tailcat/7-test.sock", "{}", null)
        TailcatSidecarProcess(named).start(executable = null, protectPath = "protect_path")
        val notExecutable = folder.newFile("libtailcat.so")
        val failed = TailcatSidecarProcess(named)
        failed.start(notExecutable.path, "protect_path")
        assertEquals(TailcatSidecarProcess.State.Inert, failed.state.value)
        val text = synchronized(logs) { logs.joinToString("\n") }
        assertTrue(text.contains("Tailcat sidecar: start failed"))
        assertFalse(text.contains("Office Mac"))
        assertFalse(text.contains("error=") || text.contains("Permission denied") || text.contains("Cannot run program"))
    }

    @Test
    fun missingExecutableAndExitCodeTwoLeaveTheProfileInert() = runBlocking {
        val missing = TailcatSidecarProcess(sidecar)
        missing.start(executable = null)
        assertEquals(TailcatSidecarProcess.State.Inert, missing.state.value)
        assertFalse(missing.awaitListening())

        val (script, _) = folder.fakeChild("exit 2")
        val refused = TailcatSidecarProcess(sidecar)
        refused.start(script.path, "protect_path")
        assertFalse(refused.awaitListening())
        withTimeout(5_000L) { refused.state.first { it == TailcatSidecarProcess.State.Inert } }
        assertTrue(refused.stop())
    }

    // The unit tests compile against Android's classes, which lack unix-domain channels; the JVM running them has them.
    private fun unixAddress(file: File) = Class.forName("java.net.UnixDomainSocketAddress").getMethod("of", String::class.java).invoke(null, file.path) as SocketAddress

    private fun unixListener(file: File): ServerSocketChannel {
        val open = ServerSocketChannel::class.java.getMethod("open", ProtocolFamily::class.java)
        return (open.invoke(null, StandardProtocolFamily.valueOf("UNIX")) as ServerSocketChannel).apply { bind(unixAddress(file)) }
    }

    @Test
    fun launcherLeavesTheSocketPathAndADifferentListenerAlone() = runBlocking {
        val directory = File(NekoBox.application.noBackupFilesDir, "tailcat").apply { mkdirs() }
        Files.setPosixFilePermissions(directory.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        val live = File(directory, "7-live.sock")
        // A unix socket path must fit in 108 bytes: bind through a short link to the directory.
        val short = File("/tmp/tc-${System.nanoTime()}")
        Files.createSymbolicLink(short.toPath(), directory.toPath())
        val listener = unixListener(File(short, live.name))
        val regular = File(directory, "7-file.sock").apply { writeText("not a socket") }
        try {
            // A competing launch for the live path, and one for the regular file: the child decides, not the launcher.
            val (script, _) = folder.fakeChild("exit 2")
            for (path in listOf(live, regular)) {
                val competing = TailcatSidecarProcess(TailcatSidecar("Mac", "tailcat/${path.name}", "{}", null))
                competing.start(script.path, "protect_path")
                withTimeout(5_000L) { competing.state.first { it == TailcatSidecarProcess.State.Inert } }
                competing.stop()
            }
            assertEquals("not a socket", regular.readText())
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory.toPath())))
            SocketChannel.open(unixAddress(File(short, live.name))).close()
        } finally {
            listener.close()
            short.delete()
            live.delete()
            regular.delete()
        }
    }

    @Test
    fun aStartWithoutAProtectPathIsRefusedAndAStartWithOneHandsItToEveryGeneration() = runBlocking {
        val (script, out) = folder.fakeChild(
            """
            echo started >> "${'$'}OUT/starts"
            echo ${'$'}${'$'} > "${'$'}OUT/pid"
            if [ ! -e "${'$'}OUT/crashed" ]; then : > "${'$'}OUT/crashed"; exit 1; fi
            echo '{"event":"listening"}'
            while read -r line; do :; done
            """.trimIndent(),
        )
        for (missing in listOf(null, "")) {
            val refused = TailcatSidecarProcess(sidecar)
            refused.start(script.path, protectPath = missing)
            assertEquals(TailcatSidecarProcess.State.Inert, refused.state.value)
        }
        assertFalse(File(out, "starts").exists())
        // No switch turns protection off: no start takes a flag beside its paths.
        val starts = TailcatSidecarProcess::class.java.declaredMethods.filter { it.name.startsWith("start") }
        assertTrue(starts.isNotEmpty())
        assertTrue(starts.none { java.lang.Boolean.TYPE in it.parameterTypes })

        val process = TailcatSidecarProcess(sidecar)
        process.start(script.path, "protect_path")
        assertTrue(process.awaitListening(timeoutMillis = 5_000L))
        assertEquals(2, File(out, "starts").readLines().size)
        val pid = File(out, "pid").readText().trim()
        assertEquals("TAILCAT_PROTECT_PATH=protect_path\u0000", File("/proc/$pid/environ").readText())
        assertTrue(process.stop())
    }

    private suspend fun TailcatSidecarProcess.awaitProblem(expected: TailcatSidecarProcess.Problem?, timeoutMillis: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (problem != expected && System.currentTimeMillis() < deadline) delay(20)
        assertEquals(expected, problem)
    }

    @Test
    fun aRelayListThatCouldNotBeFetchedIsTheProblemUntilTheTunnelIsUp() = runBlocking {
        // The audit command stands in for the next connection, which fetches the list again.
        val (script, _) = folder.fakeChild(
            """
            read -r line
            echo '{"event":"listening"}'
            echo '{"event":"error","code":"map_unavailable"}'
            read -r line
            echo '{"event":"up","path":"relay"}'
            while read -r line; do :; done
            """.trimIndent(),
        )
        val changes = AtomicInteger()
        val process = TailcatSidecarProcess(sidecar, onChange = { changes.incrementAndGet() })
        process.start(script.path, "protect_path")
        assertTrue(process.awaitListening())
        process.awaitProblem(TailcatSidecarProcess.Problem.RelayList)
        assertEquals(TailcatSidecarProcess.State.Listening, process.state.value)
        assertTrue(process.audit())
        process.awaitProblem(null)
        assertEquals(2, changes.get())
        assertTrue(process.stop())
    }

    @Test
    fun aChildThatFindsItsKeyBusyIsKeyBusyAndOneThatCannotStartIsDown() = runBlocking {
        val (busy, _) = folder.fakeChild(
            """
            read -r line
            echo '{"event":"error","code":"key_busy"}'
            exit 3
            """.trimIndent(),
        )
        val process = TailcatSidecarProcess(sidecar)
        process.start(busy.path, "protect_path")
        process.awaitProblem(TailcatSidecarProcess.Problem.KeyBusy)
        assertTrue(process.stop())

        // Exit 3 for a socket path another child holds: no key is in contention, the profile is down.
        val (socketBusy, _) = folder.fakeChild("read -r line\necho '{\"event\":\"error\",\"code\":\"socket_busy\"}'\nexit 3")
        val blocked = TailcatSidecarProcess(sidecar)
        blocked.start(socketBusy.path, "protect_path")
        blocked.awaitProblem(TailcatSidecarProcess.Problem.Down)
        delay(300)
        assertEquals(TailcatSidecarProcess.Problem.Down, blocked.problem)
        assertTrue(blocked.stop())

        // Exit code 2: the child's own verdict that a restart cannot help.
        val (broken, _) = folder.fakeChild("read -r line\nexit 2")
        val final = TailcatSidecarProcess(sidecar)
        final.start(broken.path, "protect_path")
        withTimeout(5_000L) { final.state.first { it == TailcatSidecarProcess.State.Inert } }
        assertEquals(TailcatSidecarProcess.Problem.Down, final.problem)
        assertTrue(final.stop())

        val missing = TailcatSidecarProcess(sidecar)
        missing.start(executable = null, protectPath = "protect_path")
        assertEquals(TailcatSidecarProcess.Problem.Missing, missing.problem)
    }

    @Test
    fun fiveQuickExitsInARowAreGivenUp() = runBlocking {
        // Restarts after 1, 2, 4 and 8 s; the fifth quick exit ends supervision.
        val (script, out) = folder.fakeChild("read -r line\necho started >> \"${'$'}OUT/starts\"\nexit 1")
        val process = TailcatSidecarProcess(sidecar)
        process.start(script.path, "protect_path")
        process.awaitProblem(TailcatSidecarProcess.Problem.Down)
        withTimeout(30_000L) { process.state.first { it == TailcatSidecarProcess.State.Inert } }
        // The state and the problem are published one after the other on the looper's thread.
        process.awaitProblem(TailcatSidecarProcess.Problem.GaveUp)
        assertEquals(5, File(out, "starts").readLines().size)
        assertTrue(process.stop())
    }

    private val wlan = """{"name":"wlan0","index":3,"mtu":1500,"up":true,"loopback":false,"pointToPoint":false,"multicast":true,"addresses":["192.0.2.10/24","2001:db8::10/64"]}"""

    @Test
    fun theInterfacesLeaveOutTheVpnsOwnInterfaceAndNameTheDefaultOne() {
        val interfaces = JSONArray(
            """[{"name":"lo","index":1,"mtu":65536,"up":true,"loopback":true,"addresses":["127.0.0.1/8","::1/128"]},
            {"name":"tun0","index":9,"mtu":1500,"up":true,"pointToPoint":true,"addresses":["172.19.0.1/30","fdfe:dcba:9876::1/126"]},
            $wlan]""",
        )
        val snapshot = tailcatInterfaces(interfaces, "wlan0")
        assertEquals("wlan0", snapshot.getString("default_interface"))
        val kept = snapshot.getJSONArray("interfaces")
        assertEquals(listOf("lo", "wlan0"), (0 until kept.length()).map { kept.getJSONObject(it).getString("name") })
        assertEquals(JSONObject(wlan).toString(), kept.getJSONObject(1).toString())
        // A lost network: no default interface.
        assertEquals("", tailcatInterfaces(JSONArray(), null).getString("default_interface"))
        // This host's own list has the same shape.
        val host = tailcatInterfaces(networkInterfaceList(), null).getJSONArray("interfaces")
        for (i in 0 until host.length()) {
            val nif = host.getJSONObject(i)
            assertTrue(nif.getString("name").isNotEmpty())
            assertTrue(nif.has("index") && nif.has("mtu") && nif.has("up") && nif.getJSONArray("addresses").length() >= 0)
        }
    }

    private fun names(line: JSONObject) = line.getJSONArray("interfaces").let { list -> (0 until list.length()).map { list.getJSONObject(it).getString("name") } }

    @Test
    fun eachGenerationsConfigCarriesTheNewestInterfacesAndTheRunningOneGetsEachChange() = runBlocking {
        // A generation writes its config line and then its commands to gen1 or gen2; the first exits on the second list.
        val (script, out) = folder.fakeChild(
            """
            read -r line
            if [ -e "${'$'}OUT/gen1" ]; then f=gen2; else f=gen1; fi
            printf '%s\n' "${'$'}line" > "${'$'}OUT/${'$'}f"
            echo '{"event":"listening"}'
            while read -r line; do
              printf '%s\n' "${'$'}line" >> "${'$'}OUT/${'$'}f"
              case "${'$'}line" in *rmnet0*) [ "${'$'}f" = gen1 ] && exit 1 ;; esac
            done
            """.trimIndent(),
        )
        val first = tailcatInterfaces(JSONArray("[$wlan]"), "wlan0")
        val second = tailcatInterfaces(JSONArray("""[{"name":"rmnet0","index":7,"mtu":1400,"up":true,"addresses":["198.51.100.7/32"]}]"""), "rmnet0")
        // What the refresher reads: the test changes it, then asks for a refresh as a network callback does.
        var current = first
        val refresher = TailcatInterfaceRefresher { current }
        val process = TailcatSidecarProcess(sidecar, interfaces = refresher)
        process.start(script.path, "protect_path")
        assertTrue(process.awaitListening())
        // The config line keeps the profile's fields and adds the interfaces; nothing else was written yet.
        val config = JSONObject(out.awaitFile("gen1").readLines().single())
        assertEquals("tcEXAMPLEonlyNOTaREALaddress", config.getString("address"))
        assertEquals("wlan0", config.getString("default_interface"))
        assertEquals(listOf("wlan0"), names(config))
        refresher.refresh().get()
        current = second
        refresher.refresh().get()
        val gen2 = out.awaitFile("gen2", 10_000L)
        withTimeout(5_000L) { while (gen2.readLines().isEmpty()) delay(20) }
        // The running generation got the change once, as a command; the next one's config has it.
        val gen1 = File(out, "gen1").readLines().map(::JSONObject)
        assertEquals(2, gen1.size)
        assertEquals("interfaces", gen1[1].getString("cmd"))
        assertEquals("rmnet0", gen1[1].getString("default_interface"))
        assertEquals(listOf("rmnet0"), names(gen1[1]))
        val next = JSONObject(gen2.readLines().single())
        assertEquals("rmnet0", next.getString("default_interface"))
        assertEquals(listOf("rmnet0"), names(next))
        assertTrue(process.stop())
    }

    @Test
    fun aGenerationReadsTheInterfacesAsItStartsSoAFailedFirstReadDoesNotLast() = runBlocking {
        // Each generation writes its config line to gen1 or gen2; the first exits at once.
        val (script, out) = folder.fakeChild(
            """
            read -r line
            if [ -e "${'$'}OUT/gen1" ]; then f=gen2; else f=gen1; fi
            printf '%s\n' "${'$'}line" > "${'$'}OUT/${'$'}f"
            [ "${'$'}f" = gen1 ] && exit 1
            echo '{"event":"listening"}'
            while read -r line; do :; done
            """.trimIndent(),
        )
        val reads = AtomicInteger()
        // The first read fails, as the enumeration can; the next one, at the restart, works; later ones fail again.
        val refresher = TailcatInterfaceRefresher { if (reads.incrementAndGet() == 2) tailcatInterfaces(JSONArray("[$wlan]"), "wlan0") else null }
        val process = TailcatSidecarProcess(sidecar, interfaces = refresher)
        process.start(script.path, "protect_path")
        assertTrue(process.awaitListening(timeoutMillis = 5_000L))
        assertEquals(emptyList<String>(), names(JSONObject(File(out, "gen1").readLines().single())))
        val second = JSONObject(out.awaitFile("gen2").readLines().single())
        assertEquals(listOf("wlan0"), names(second))
        assertEquals("wlan0", second.getString("default_interface"))
        assertEquals(2, reads.get())
        // A failed read keeps the last good list.
        assertEquals(listOf("wlan0"), names(JSONObject(refresher.refreshed())))
        assertTrue(process.stop())
    }

    @Test
    fun aNetworkChangeAskedForDuringAStartsReadHasTheLastWord() = runBlocking {
        // The generation writes its config line and then its commands to gen1.
        val (script, out) = folder.fakeChild(
            """
            read -r line
            printf '%s\n' "${'$'}line" > "${'$'}OUT/gen1"
            echo '{"event":"listening"}'
            while read -r line; do printf '%s\n' "${'$'}line" >> "${'$'}OUT/gen1"; done
            """.trimIndent(),
        )
        val offline = tailcatInterfaces(JSONArray("""[{"name":"lo","index":1,"mtu":65536,"up":true,"loopback":true,"addresses":["127.0.0.1/8"]}]"""), null)
        val healthy = tailcatInterfaces(JSONArray("[$wlan]"), "wlan0")
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val reads = AtomicInteger()
        // The start's read sees no network and pauses; the read the network callback asks for sees Wi-Fi back.
        val refresher = TailcatInterfaceRefresher {
            if (reads.incrementAndGet() == 1) {
                reading.countDown()
                resume.await()
                offline
            } else {
                healthy
            }
        }
        val process = TailcatSidecarProcess(sidecar, interfaces = refresher)
        val starting = thread { process.start(script.path, "protect_path") }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        val callback = refresher.refresh()
        resume.countDown()
        starting.join()
        callback.get(5, TimeUnit.SECONDS)
        assertTrue(process.awaitListening())
        assertEquals(healthy.toString(), refresher.snapshot)
        // The child's last word is the callback's read: as a command after the config that has the start's read, or in
        // the config itself when that refresh ran before the start's wait ended. Nothing older follows.
        val gen1 = out.awaitFile("gen1")
        withTimeout(5_000L) { while (gen1.readLines().lastOrNull()?.let { names(JSONObject(it)) } != listOf("wlan0")) delay(20) }
        delay(500)
        val lines = gen1.readLines().map(::JSONObject)
        assertEquals(listOf("wlan0"), names(lines.last()))
        assertEquals("wlan0", lines.last().getString("default_interface"))
        assertTrue(lines.size == 1 || (lines.last().getString("cmd") == "interfaces" && names(lines.first()) == listOf("lo")))
        assertTrue(process.stop())
    }
}
