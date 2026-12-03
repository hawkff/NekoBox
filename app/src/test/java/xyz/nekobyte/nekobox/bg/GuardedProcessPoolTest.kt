package xyz.nekobyte.nekobox.bg

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** A /bin/sh child for supervision tests; [body] may use $OUT, a directory for what the child reports. */
internal fun TemporaryFolder.fakeChild(body: String): Pair<File, File> {
    val out = newFolder()
    val script = newFile().apply {
        writeText("#!/bin/sh\nOUT='${out.path}'\n$body\n")
        setExecutable(true)
    }
    return script to out
}

internal fun File.awaitFile(name: String, timeoutMillis: Long = 5_000L): File {
    val file = File(this, name)
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (!file.exists() && System.currentTimeMillis() < deadline) Thread.sleep(20)
    return file
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class GuardedProcessPoolTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val logSink = Logs.sink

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
    fun earlyExitsFailInsteadOfRestartingInALoop() {
        assertTrue(shouldFailAfterProcessExit(0))
        assertTrue(shouldFailAfterProcessExit(999))
        assertFalse(shouldFailAfterProcessExit(1_000))
        assertFalse(shouldFailAfterProcessExit(60_000))
    }

    @Test
    fun backoffDoublesToAMinuteAndStartsOverAfterAMinuteRun() {
        val backoff = RestartBackoff()
        assertEquals(
            listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L),
            List(8) { backoff.next(uptimeMillis = 20_000L, exitCode = 1) },
        )
        assertEquals(1_000L, backoff.next(uptimeMillis = 60_000L, exitCode = 1))
        assertEquals(2_000L, backoff.next(uptimeMillis = 0L, exitCode = 137))
    }

    @Test
    fun backoffGivesUpAfterFiveShortRunsInARow() {
        val backoff = RestartBackoff()
        repeat(4) { assertNotNull(backoff.next(uptimeMillis = 9_999L, exitCode = 1)) }
        assertNull(backoff.next(uptimeMillis = 0L, exitCode = 1))

        val interrupted = RestartBackoff()
        repeat(4) { interrupted.next(uptimeMillis = 0L, exitCode = 1) }
        assertNotNull(interrupted.next(uptimeMillis = 10_000L, exitCode = 1))
        repeat(4) { assertNotNull(interrupted.next(uptimeMillis = 0L, exitCode = 1)) }
        assertNull(interrupted.next(uptimeMillis = 0L, exitCode = 1))
    }

    @Test
    fun exitCodeTwoEndsBackoffEvenAfterALongRun() {
        assertNull(RestartBackoff().next(uptimeMillis = 120_000L, exitCode = 2))
    }

    @Test
    fun exitCodeThreeIsRetried() {
        // I1: 3 means the key or the socket path is busy for now (key_busy, socket_busy); only 2 is final.
        assertEquals(1_000L, RestartBackoff().next(uptimeMillis = 0L, exitCode = 3))
    }

    @Test
    fun backoffChildThatExitsWithCodeTwoIsNotRestartedAndNeverCallsOnFatal() = runBlocking {
        val (script, out) = folder.fakeChild("echo started >> \"\$OUT/starts\"\nexit 2")
        var fatal = false
        val gaveUp = CountDownLatch(1)
        val pool = GuardedProcessPool(onFatal = { fatal = true }, dispatcher = Dispatchers.IO)
        pool.start(listOf(script.path), restart = GuardedProcessPool.Restart.Backoff, onGiveUp = { gaveUp.countDown() })
        assertTrue(gaveUp.await(5, TimeUnit.SECONDS))
        pool.coroutineContext.job.cancelAndJoin()
        assertFalse(fatal)
        assertEquals(listOf("started"), File(out, "starts").readLines())
    }

    @Test
    fun aChildRunOnceIsNotRestartedWhateverItsExitAndNeverCallsOnFatal() = runBlocking {
        // Exit 3 is restarted under backoff; run once, it ends supervision as any other code does.
        val (script, out) = folder.fakeChild("echo started >> \"\$OUT/starts\"\nsleep 1.2\nexit 3")
        var fatal = false
        val gaveUp = CountDownLatch(1)
        val pool = GuardedProcessPool(onFatal = { fatal = true }, dispatcher = Dispatchers.IO)
        val guard = pool.start(listOf(script.path), restart = GuardedProcessPool.Restart.Once, onGiveUp = { gaveUp.countDown() })
        assertTrue(gaveUp.await(5, TimeUnit.SECONDS))
        delay(1_500)
        pool.coroutineContext.job.cancelAndJoin()
        assertFalse(fatal)
        assertEquals(1, guard.generations)
        assertEquals(listOf("started"), File(out, "starts").readLines())
    }

    @Test
    fun fatalPolicyStillStopsOnAnEarlyExit() = runBlocking {
        val (script, _) = folder.fakeChild("exit 2")
        val fatal = CountDownLatch(1)
        val pool = GuardedProcessPool(onFatal = { fatal.countDown() }, dispatcher = Dispatchers.IO)
        pool.start(listOf(script.path))
        assertTrue(fatal.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun stdinIsWrittenAtEveryStartAndTheEnvironmentHoldsOnlyWhatWasGiven() = runBlocking {
        val (script, out) = folder.fakeChild(
            """
            read -r line
            printf '%s\n' "${'$'}line" >> "${'$'}OUT/stdin"
            if [ ! -e "${'$'}OUT/crashed" ]; then : > "${'$'}OUT/crashed"; exit 1; fi
            echo ${'$'}${'$'} > "${'$'}OUT/pid"
            while read -r line; do printf '%s\n' "${'$'}line" >> "${'$'}OUT/commands"; done
            """.trimIndent(),
        )
        var fatal = false
        val pool = GuardedProcessPool(onFatal = { fatal = true }, dispatcher = Dispatchers.IO)
        val guard = pool.start(
            listOf(script.path),
            mapOf("TAILCAT_PROTECT_PATH" to "protect_path"),
            restart = GuardedProcessPool.Restart.Backoff,
            clearEnvironment = true,
            stdin = { """{"v":1}""" },
        )
        val pid = out.awaitFile("pid").readText().trim()
        assertEquals(listOf("""{"v":1}""", """{"v":1}"""), File(out, "stdin").readLines())
        assertEquals("TAILCAT_PROTECT_PATH=protect_path\u0000", File("/proc/$pid/environ").readText())
        assertTrue(guard.writeLine("""{"cmd":"audit"}"""))
        assertEquals("""{"cmd":"audit"}""", out.awaitFile("commands").readText().trim())
        pool.coroutineContext.job.cancelAndJoin()
        assertFalse(File("/proc/$pid").exists())
        assertFalse(fatal)
    }

    @Test
    fun commandsWrittenDuringARestartNeverPrecedeTheConfigLine() = runBlocking {
        val (script, out) = folder.fakeChild(
            """
            read -r line
            printf '%s\n' "${'$'}line" >> "${'$'}OUT/first"
            if [ ! -e "${'$'}OUT/two" ]; then
                if [ -e "${'$'}OUT/one" ]; then : > "${'$'}OUT/two"; else : > "${'$'}OUT/one"; fi
                exit 1
            fi
            echo ${'$'}${'$'} > "${'$'}OUT/pid"
            while read -r line; do :; done
            """.trimIndent(),
        )
        val config = """{"v":1}"""
        val pool = GuardedProcessPool(Dispatchers.IO) {}
        val guard = pool.start(listOf(script.path), restart = GuardedProcessPool.Restart.Backoff, stdin = { config })
        val writing = AtomicBoolean(true)
        val writer = thread { while (writing.get()) guard.writeLine("""{"cmd":"audit"}""") }
        try {
            out.awaitFile("pid", timeoutMillis = 10_000L)
        } finally {
            writing.set(false)
            writer.join()
        }
        assertEquals(List(3) { config }, File(out, "first").readLines())
        pool.coroutineContext.job.cancelAndJoin()
    }

    @Test
    fun aCommandIsMadeUnderTheLockAStartWritesItsConfigUnder() = runBlocking {
        val (script, out) = folder.fakeChild(
            """
            read -r line
            if [ ! -e "${'$'}OUT/crashed" ]; then : > "${'$'}OUT/crashed"; exit 1; fi
            printf '%s\n' "${'$'}line" > "${'$'}OUT/stdin"
            while read -r line; do printf '%s\n' "${'$'}line" >> "${'$'}OUT/stdin"; done
            """.trimIndent(),
        )
        val pool = GuardedProcessPool(Dispatchers.IO) {}
        val configs = AtomicInteger()
        val restarting = CountDownLatch(1)
        val release = CountDownLatch(1)
        // The restart's config write waits, holding the lock, until the test lets it go.
        pool.beforeConfigWrite = {
            if (configs.getAndIncrement() == 1) {
                restarting.countDown()
                release.await()
            }
        }
        var version = "old"
        val guard = pool.start(listOf(script.path), restart = GuardedProcessPool.Restart.Backoff, stdin = { "config $version" })
        assertTrue(restarting.await(5, TimeUnit.SECONDS))
        val made = AtomicBoolean(false)
        val writer = thread {
            guard.writeLine {
                made.set(true)
                "command $version"
            }
        }
        Thread.sleep(300)
        // Not made while the start holds the lock; once it is made, it sees what the config saw.
        assertFalse(made.get())
        version = "new"
        release.countDown()
        writer.join()
        assertTrue(made.get())
        withTimeout(5_000L) { while (File(out, "stdin").let { !it.exists() || it.readLines().size < 2 }) delay(20) }
        assertEquals(listOf("config new", "command new"), File(out, "stdin").readLines())
        pool.coroutineContext.job.cancelAndJoin()
    }

    @Test
    fun aGenerationWhoseConfigWriteFailedIsReapedButTakesNoCommands() = runBlocking {
        val (script, out) = folder.fakeChild(
            """
            echo ${'$'}${'$'} > "${'$'}OUT/pid"
            while read -r line; do printf '%s\n' "${'$'}line" >> "${'$'}OUT/stdin"; done
            """.trimIndent(),
        )
        val pool = GuardedProcessPool(Dispatchers.IO) {}
        pool.beforeConfigWrite = { throw IOException("simulated failed config write") }
        val guard = pool.start(listOf(script.path), restart = GuardedProcessPool.Restart.Backoff, stdin = { """{"v":1}""" })
        val pid = out.awaitFile("pid").readText().trim()
        // The child is alive and its pipe is fine, but nothing may follow a config that was not written.
        assertFalse(guard.writeLine("""{"cmd":"audit"}"""))
        assertFalse(File(out, "stdin").exists())
        pool.coroutineContext.job.cancelAndJoin()
        assertFalse(File("/proc/$pid").exists())
    }

    @Test
    fun closeBeforeTheLooperRunsStillStopsTheChild() = runBlocking {
        val (script, out) = folder.fakeChild("echo \$\$ > \"\$OUT/pid\"\nwhile read -r line; do :; done")
        val executor = Executors.newSingleThreadExecutor()
        val busy = CountDownLatch(1)
        executor.execute { busy.await() }
        try {
            val pool = GuardedProcessPool(onFatal = {}, dispatcher = executor.asCoroutineDispatcher())
            pool.start(listOf(script.path))
            val pid = out.awaitFile("pid").readText().trim()
            pool.cancel()
            busy.countDown()
            pool.coroutineContext.job.join()
            assertFalse(File("/proc/$pid").exists())
        } finally {
            busy.countDown()
            executor.shutdown()
        }
    }
}
