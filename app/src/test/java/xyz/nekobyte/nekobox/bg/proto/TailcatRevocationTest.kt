package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import xyz.nekobyte.nekobox.bg.GuardedProcessPool
import xyz.nekobyte.nekobox.bg.fakeChild
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult.TailcatSidecar
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.File
import java.io.IOException
import java.net.SocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A package change that touches a profile's apps refuses that profile's connections from the event on: its sidecar's
 * socket is gone while the rebuild waits and runs, and nothing else changes. Sidecars here are small python children
 * that listen on their unix socket as libtailcat.so does and remove it as they exit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatRevocationTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val logSink = Logs.sink
    private lateinit var short: File
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cores = mutableListOf<Core>()

    // libcore's admission as the outbound reads it, by tag and owner: a tag any owner holds is refused before its socket
    // is dialed.
    private val holders = ConcurrentHashMap<String, MutableSet<String>>()
    private val admission = TailcatAdmission.native

    @Before
    fun setUp() {
        assumeTrue(File("/bin/sh").canExecute() && File("/usr/bin/python3").canExecute())
        ConfigBuilderTestEnv.reset()
        Logs.sink = {}
        TailcatAdmission.native = { tag, owner, held ->
            val owners = holders.computeIfAbsent(tag) { ConcurrentHashMap.newKeySet() }
            if (held) owners += owner else owners -= owner
        }
        val directory = File(NekoBox.application.noBackupFilesDir, "tailcat").apply { mkdirs() }
        // A unix socket path must fit in 108 bytes: dial through a short link to the directory.
        short = File("/tmp/tc-${System.nanoTime()}")
        Files.createSymbolicLink(short.toPath(), directory.toPath())
    }

    @After
    fun tearDown() {
        scope.cancel()
        // A test that failed halfway leaves no stop or close waiting on its latches.
        cores.forEach {
            it.reaping?.countDown()
            it.closingNative?.countDown()
            it.nativeCloseFails = false
            it.close()
        }
        if (::short.isInitialized) short.delete()
        TailcatAdmission.native = admission
        Logs.sink = logSink
    }

    private val sidecars = mapOf(
        7L to TailcatSidecar("Mac", "tailcat/7.sock", """{"socket":"tailcat/7.sock"}""", null),
        8L to TailcatSidecar("Term", "tailcat/8.sock", """{"socket":"tailcat/8.sock"}""", null),
    )

    private fun child(): File {
        val program = folder.newFile().apply {
            writeText(
                """
                import json, os, signal, socket, sys, threading
                path = json.loads(sys.argv[1])["socket"]
                os.makedirs(os.path.dirname(path), exist_ok=True)
                if os.path.exists(path):
                    os.unlink(path)
                server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                server.bind(path)
                server.listen(16)
                # Each child leaves its socket's name and its pid, to count the children that run.
                open(os.path.join(sys.argv[2], "%s-%d" % (os.path.basename(path), os.getpid())), "w").close()
                def bye(*_):
                    try:
                        os.unlink(path)
                    except OSError:
                        pass
                    os._exit(0)
                # A stubborn child (the test leaves a "stubborn" file) outlives SIGTERM and stdin's end: only SIGKILL ends it.
                def stubborn():
                    return os.path.exists(os.path.join(sys.argv[2], "stubborn"))
                def on_term(*_):
                    if not stubborn():
                        bye()
                signal.signal(signal.SIGTERM, on_term)
                def serve():
                    while True:
                        conn, _ = server.accept()
                        conn.close()
                threading.Thread(target=serve, daemon=True).start()
                print('{"event":"listening"}', flush=True)
                sys.stdin.read()
                while stubborn():
                    signal.pause()
                bye()
                """.trimIndent(),
            )
        }
        val (script, out) = folder.fakeChild("read -r line\nexec python3 '${program.path}' \"${'$'}line\" \"${'$'}OUT\"")
        childrenDir = out
        return script
    }

    private lateinit var childrenDir: File

    // The children of [socket] that are alive, by pid.
    private fun liveChildren(socket: String) = childrenDir.list().orEmpty().filter { it.startsWith("$socket-") }
        .map { it.substringAfterLast('-') }.filter { File("/proc/$it").exists() && !File("/proc/$it/stat").readText().contains(") Z ") }

    // The service's policy: children restart on their own, and the core does not fail for one that ends.
    private inner class Core(
        private val executable: File,
        private val configured: Map<Long, TailcatSidecar> = sidecars,
        // Built Tailcat outbounds without a sidecar, by profile id and tag.
        private val withoutSidecar: Map<Long, String> = emptyMap(),
    ) : BoxInstance(ProxyEntity(id = 1L, groupId = 1)) {
        override val isConnectionTest get() = false

        // Set: the stop of a held child waits here, as a slow stop worker would.
        var reaping: CountDownLatch? = null

        // Set: the native core's close waits here.
        var closingNative: CountDownLatch? = null
        val nativeClosing = CountDownLatch(1)

        // Set: the native core's close fails, as a panic in one of its cleanups makes it.
        var nativeCloseFails = false

        override fun closeNative() {
            nativeClosing.countDown()
            closingNative?.await()
            if (nativeCloseFails) throw IllegalStateException("close: panic in an endpoint's cleanup")
        }
        val reaped = mutableListOf<TailcatSidecarProcess>()

        override fun reapTailcat(process: TailcatSidecarProcess) {
            val paused = reaping ?: return super.reapTailcat(process)
            synchronized(reaped) { reaped += process }
            scope.launch {
                paused.await()
                process.stop()
            }
        }

        override fun buildConfig() {
            val outbounds = withoutSidecar.map { (id, tag) -> tag to listOf(ProxyEntity(id = id, groupId = 1).putBean(TailcatBean().apply { name = tag })) }.toMap()
            config = ConfigBuildResult("{}", emptyList(), 1L, outbounds, withoutSidecar, -1, tailcatSidecars = configured, tailcatUids = UIDS)
        }

        override fun tailcatProtectPath() = "protect_path"

        override fun startSidecar(process: TailcatSidecarProcess, protectPath: String?) = process.start(executable.path, protectPath, GuardedProcessPool.Restart.Backoff, onSidecarExit)

        override suspend fun loadConfig() = Unit

        override suspend fun launch() = startTailcat()
    }

    private fun started(configured: Map<Long, TailcatSidecar> = sidecars, withoutSidecar: Map<Long, String> = emptyMap()): Core = Core(child(), configured, withoutSidecar).also { core ->
        cores += core
        runBlocking {
            core.init()
            core.launch()
        }
    }

    // The core's dial of a profile, and its sidecar's lookups: refused while the tag is held; a dial then reaches the socket.
    private fun admitted(id: Long) = holders[sidecars.getValue(id).tag].isNullOrEmpty()

    private fun dials(id: Long) = admitted(id) && reaches(id)

    private fun reaches(id: Long) = try {
        SocketChannel.open(unixAddress(File(short, "$id.sock"))).close()
        true
    } catch (_: IOException) {
        false
    }

    @Test
    fun aRetiringCoreRefusesEveryProfileUntilItsNativeCoreHasClosed() {
        val core = started()
        await("both sidecars") { dials(7) && dials(8) }
        // Mac was held for a package change; its child's stop has not run when the VPN reloads.
        core.reaping = CountDownLatch(1)
        core.holdTailcat(listOf(7L), TailcatHold.Applying)
        // Term's child outlives SIGTERM, and its kill is confirmed late: the close waits on it.
        File(childrenDir, "stubborn").createNewFile()
        val term = core.tailcatProcesses.getValue(8L)
        term.pool.forceKill = { child ->
            thread {
                Thread.sleep(1_500)
                child.destroyForcibly()
            }
        }
        core.closingNative = CountDownLatch(1)
        core.retireTailcat()
        // Every outbound refuses its connections and its sidecar's lookups from the retirement on.
        assertFalse(admitted(7) || admitted(8))
        val closing = thread { core.close() }
        throughout(1_000, "refused while the children stop") { !admitted(7) && !admitted(8) && !dials(7) && !dials(8) }
        assertTrue(core.nativeClosing.await(10, TimeUnit.SECONDS))
        throughout(500, "refused while the native core closes") { !admitted(7) && !admitted(8) }
        core.closingNative!!.countDown()
        closing.join(10_000)
        // Closed: the tags are open for a successor that may use them.
        assertTrue(admitted(7) && admitted(8))
        core.reaping!!.countDown()
    }

    @Test
    fun aReleaseQueuedBeforeTheRetirementStartsNothingAndOpensNothing() {
        val core = started()
        await("both sidecars") { dials(7) && dials(8) }
        // Mac is held and released while its old child's stop waits: the release waits for that child to exit.
        core.reaping = CountDownLatch(1)
        core.holdTailcat(listOf(7L), TailcatHold.Applying)
        core.releaseTailcat(listOf(7L))
        // The VPN reloads before the old child is gone; the release then finds the core retiring.
        core.retireTailcat()
        core.reaping!!.countDown()
        await("Mac's old child to exit") { liveChildren("7.sock").isEmpty() }
        throughout(1_000, "Mac refused and without a child") { !admitted(7) && liveChildren("7.sock").isEmpty() }
        assertFalse(admitted(8))
        core.close()
        assertTrue(admitted(7) && admitted(8))
    }

    @Test
    fun aNativeCloseThatFailsReleasesNoHoldNotEvenOnALaterClose() {
        val core = started()
        await("both sidecars") { dials(7) && dials(8) }
        core.nativeCloseFails = true
        assertTrue(runCatching { core.close() }.exceptionOrNull() is IllegalStateException)
        // The endpoint the failed cleanup may have left keeps both outbounds refused until the process ends.
        assertFalse(admitted(7) || admitted(8))
        // A later close whose native close returns normally, as libcore's repeated close does, releases nothing either.
        core.nativeCloseFails = false
        core.close()
        assertFalse(admitted(7) || admitted(8))
    }

    @Test
    fun theDebugReceiversHoldNeverEndsAPackageHoldAndTheCloseEndsIt() {
        val core = started()
        await("both sidecars") { dials(7) && dials(8) }
        core.reaping = CountDownLatch(1)
        core.holdTailcat(listOf(7L), TailcatHold.Applying)
        // The receiver holds both, then ends its own holds: Mac stays held for its package change.
        assertTrue(core.holdTailcatForDebug("Mac") && core.holdTailcatForDebug("Term"))
        assertFalse(admitted(8))
        core.releaseTailcatForDebug("Mac")
        assertFalse(admitted(7))
        // A debug hold left in place ends with the core.
        core.reaping!!.countDown()
        core.close()
        assertTrue(admitted(7) && admitted(8))
        assertFalse(core.holdTailcatForDebug("Term"))
        assertTrue(admitted(8))
    }

    @Test
    fun aSuccessorsHoldOfTheSameTagOutlastsItsPredecessorsLateClose() {
        val old = started()
        await("both sidecars") { dials(7) && dials(8) }
        old.closingNative = CountDownLatch(1)
        val closing = thread { old.close() }
        assertTrue(old.nativeClosing.await(10, TimeUnit.SECONDS))
        // The old core's children are gone and its native close is still under way when its successor starts with the
        // same tags, and holds Mac for a package change.
        val successor = started()
        await("the successor's Term") { reaches(8) }
        successor.holdTailcat(listOf(7L), TailcatHold.Applying)
        old.closingNative!!.countDown()
        closing.join(10_000)
        // The old core ended only its own holds.
        assertFalse(admitted(7))
        assertTrue(dials(8))
    }

    @Test
    fun aBuiltOutboundWithoutASidecarIsHeldReleasedAndRetiredLikeTheOthers() {
        // Twin runs no sidecar (its key is Mac's) but has its outbound and its UID route.
        val core = started(withoutSidecar = mapOf(9L to "Twin"))
        await("both sidecars") { dials(7) && dials(8) }
        assertEquals(mapOf(7L to "Mac", 8L to "Term", 9L to "Twin"), core.tailcatTags)
        core.holdTailcat(listOf(9L), TailcatHold.Applying)
        assertFalse(holders["Twin"].isNullOrEmpty())
        assertTrue(dials(7) && dials(8))
        core.releaseTailcat(listOf(9L))
        assertTrue(holders["Twin"].isNullOrEmpty())
        assertTrue(core.tailcatHeld.isEmpty())
        // A retiring core holds it with the rest.
        core.retireTailcat()
        assertFalse(holders["Twin"].isNullOrEmpty())
        core.close()
        assertTrue(holders["Twin"].isNullOrEmpty())
    }

    @Test
    fun twoReleasesDuringOneSlowExitLeaveExactlyOneTrackedChild() {
        val core = started()
        await("both sidecars") { dials(7) && dials(8) }
        val old = core.tailcatProcesses.getValue(7L)
        // The old child's stop waits; meanwhile the profile is held and released twice.
        core.reaping = CountDownLatch(1)
        core.holdTailcat(listOf(7L), TailcatHold.Applying)
        core.releaseTailcat(listOf(7L))
        core.holdTailcat(listOf(7L), TailcatHold.Applying)
        core.releaseTailcat(listOf(7L))
        assertTrue(synchronized(core.tailcatProcesses) { core.tailcatProcesses[7L] } === old)
        core.reaping!!.countDown()
        await("the replacement") { dials(7) }
        Thread.sleep(500)
        assertEquals(1, liveChildren("7.sock").size)
        val tracked = core.tailcatProcesses.getValue(7L)
        assertTrue(tracked !== old)
        assertTrue(core.tailcatHeld.isEmpty())
        // The core's close stops the one child there is.
        core.close()
        await("no child of Mac") { liveChildren("7.sock").isEmpty() }
    }

    @Test
    fun aProfileWhoseKeyTheCoreCouldNotReserveIsNeverStartedByARelease() {
        val identity = "id-0123456789abcdef0123456789abcdef"
        val other = TailcatLease.tryReserve(identity)!!
        try {
            // Another core of this process holds the key: this one starts without that profile's child.
            val keyed = mapOf(7L to TailcatSidecar("Mac", "tailcat/7.sock", """{"socket":"tailcat/7.sock"}""", identity), 8L to sidecars.getValue(8L))
            val core = started(keyed)
            await("Term's sidecar") { dials(8) }
            assertEquals(null, core.tailcatProcesses[7L])
            core.holdTailcat(listOf(7L), TailcatHold.Applying)
            core.releaseTailcat(listOf(7L))
            throughout(1_000, "no child of Mac") { liveChildren("7.sock").isEmpty() }
            assertEquals(null, core.tailcatProcesses[7L])
            assertTrue(core.tailcatHeld.isEmpty())
        } finally {
            other.close()
        }
    }

    @Test
    fun theFirstDialAfterTheEventIsRefusedWhileTheChildIsStillThere() {
        val core = started()
        await("both sidecars") { dials(7) && dials(8) }
        core.reaping = CountDownLatch(1)
        watch(core, { mapOf("test.new" to 10001, "test.term" to 10003) }) {}.packageChanged("test.new", 10001)
        // Right after the event returns: refused, though the child, whose stop has not run, still serves its socket.
        assertFalse(dials(7))
        assertTrue(reaches(7))
        assertTrue(dials(8))
        assertEquals(1, synchronized(core.reaped) { core.reaped.size })
        core.reaping!!.countDown()
        await("Mac's socket to go") { !reaches(7) }
        assertFalse(dials(7))
    }

    private fun unixAddress(file: File) = Class.forName("java.net.UnixDomainSocketAddress").getMethod("of", String::class.java).invoke(null, file.path) as SocketAddress

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(20)
        }
    }

    // Both kept true for [millis], sampled every 20 ms.
    private fun throughout(millis: Long, what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < end) {
            assertTrue(what, condition())
            Thread.sleep(20)
        }
    }

    private fun watch(core: Core, packages: () -> Map<String, Int>, rebuild: () -> Unit) = TailcatGrantWatch(
        UIDS,
        mapOf(7L to setOf("test.ssh"), 8L to setOf("test.term")),
        scope,
        packages,
        core::holdTailcat,
        core::releaseTailcat,
        rebuild,
        quietMillis = 300L,
        retryMillis = 600L,
    )

    @Test
    fun aReusedUidIsRefusedFromTheEventOnWhileTheRebuildIsHeld() {
        val core = started()
        await("both sidecars") { dials(7) && dials(8) }
        // test.ssh is gone and another app has its UID; the rebuild does not get past its start until released.
        val rebuilding = CountDownLatch(1)
        val rebuildMayEnd = CountDownLatch(1)
        val rebuilds = AtomicInteger()
        val watch = watch(core, { mapOf("test.new" to 10001, "test.term" to 10003) }) {
            rebuilds.incrementAndGet()
            rebuilding.countDown()
            rebuildMayEnd.await()
        }
        watch.packageChanged("test.new", 10001)
        assertEquals(TailcatHold.Applying, core.tailcatHeld[7L])
        await("Mac's socket to go") { !dials(7) }
        // Through the quiet time and the rebuild: Mac refused, Term served.
        throughout(200, "refused before the rebuild") { !dials(7) && dials(8) }
        assertTrue(rebuilding.await(5, TimeUnit.SECONDS))
        throughout(500, "refused while the rebuild runs") { !dials(7) && dials(8) }
        // Before the rebuild closes this core, Term's app goes and another takes its UID: refused at once too.
        watch.packageChanged("test.other", 10003)
        assertFalse(dials(8))
        throughout(500, "both refused while the rebuild runs") { !dials(7) && !dials(8) }
        rebuildMayEnd.countDown()
        throughout(300, "still refused after it") { !dials(7) }
        assertEquals(1, rebuilds.get())
        assertEquals(mapOf(7L to TailcatHold.Applying, 8L to TailcatHold.Applying), core.tailcatHeld.toMap())
    }

    @Test
    fun unreadablePackagesKeepEveryProfileRefusedWithoutARebuildUntilARead() {
        val core = started()
        await("both sidecars") { dials(7) && dials(8) }
        val failures = AtomicInteger(2)
        val rebuilds = AtomicInteger()
        val watch = watch(core, {
            if (failures.getAndDecrement() > 0) throw IllegalStateException("package manager gone")
            UIDS.mapNotNull { (name, uid) -> uid?.let { name to it } }.toMap()
        }) { rebuilds.incrementAndGet() }
        watch.packageChanged("test.ssh", 10001)
        await("every socket to go") { !dials(7) && !dials(8) }
        assertEquals(TailcatHold.Unavailable, core.tailcatHeld[8L])
        // Two failed reads, then one that shows every grant where it was: both start again, nothing was rebuilt.
        await("both sidecars again") { dials(7) && dials(8) }
        assertEquals(0, rebuilds.get())
        assertTrue(core.tailcatHeld.isEmpty())
        assertFalse(failures.get() > 0)
    }

    @Test
    fun aCoreBuiltOnAFailedReadStartsNoSidecar() {
        // Two cores in a row built on failed reads: neither starts a sidecar nor asks for a rebuild.
        repeat(2) {
            val core = Core(child()).also { cores += it }
            val rebuilds = AtomicInteger()
            runBlocking { core.init() }
            watch(core, { throw IllegalStateException("package manager gone") }) { rebuilds.incrementAndGet() }.unreadable()
            runBlocking { core.launch() }
            assertTrue(core.tailcatProcesses.isEmpty())
            throughout(1_000, "nothing runs") { !dials(7) && !dials(8) }
            assertEquals(0, rebuilds.get())
            core.close()
        }
    }

    private companion object {
        val UIDS = mapOf("test.ssh" to 10001, "test.term" to 10003)
    }
}
