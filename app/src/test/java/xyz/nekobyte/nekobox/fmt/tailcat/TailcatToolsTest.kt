package xyz.nekobyte.nekobox.fmt.tailcat

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** The process side of TailcatTools, with shell children standing in for the sidecar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatToolsTest {
    private val pidFile = File.createTempFile("tailcat-tool-", ".pid").apply { delete() }

    // A child that records its pid, keeps stdout open and never answers; with ignoreTerm it also ignores SIGTERM.
    private fun silentChild(ignoreTerm: Boolean) = listOf("/bin/sh", "-c", (if (ignoreTerm) "trap '' TERM; " else "") + "echo $$ > ${pidFile.path}; exec /bin/sleep 30")

    private suspend fun childPid(): Int {
        while (pidFile.length() == 0L) delay(10)
        return pidFile.readText().trim().toInt()
    }

    private fun alive(pid: Int) = File("/proc/$pid").exists() && !File("/proc/$pid/stat").readText().substringAfterLast(')').trim().startsWith("Z")

    @Test
    fun answersItsOneLine() = runBlocking {
        assertEquals("""{"ok":true}""", TailcatTools.exchange(listOf("/bin/sh", "-c", """/bin/cat >/dev/null; echo '{"ok":true}'"""), "input", 5_000))
        assertThrows(TailcatTools.Failed::class.java) { runBlocking { TailcatTools.exchange(listOf("/bin/sh", "-c", "echo x; exit 1"), "", 5_000) } }
        assertThrows(TailcatTools.Failed::class.java) { runBlocking { TailcatTools.exchange(listOf("/nonexistent/libtailcat.so"), "", 5_000) } }
        Unit
    }

    @Test
    fun anUnresponsiveChildIsKilledAtTheDeadline() = runBlocking {
        val started = System.nanoTime()
        val failed = async(Dispatchers.IO) { runCatching { TailcatTools.exchange(silentChild(ignoreTerm = true), "", 300) } }
        val pid = childPid()
        assertTrue(failed.await().exceptionOrNull() is TailcatTools.Failed)
        // The deadline, a second for SIGTERM that is ignored, then SIGKILL.
        assertTrue((System.nanoTime() - started) / 1_000_000 < 4_000)
        assertFalse(alive(pid))
    }

    @Test
    fun cancellingTheCallerStopsAChildBlockedOnItsReply() = runBlocking {
        val call = async(Dispatchers.IO, start = CoroutineStart.ATOMIC) { TailcatTools.exchange(silentChild(ignoreTerm = false), "", 60_000) }
        val pid = childPid()
        assertTrue(alive(pid))
        call.cancel()
        withTimeout(3_000) { runCatching { call.await() } }.let { assertTrue(it.exceptionOrNull() is CancellationException) }
        assertFalse(alive(pid))
    }

    // Cancelled once the child runs, while the caller's own thread is busy and cannot resume it: the child is stopped
    // anyway, by the block that started it.
    @Test
    fun cancellingWhileTheCallerCannotResumeStillStopsTheChild() = runBlocking {
        val caller = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            val call = CoroutineScope(caller.asCoroutineDispatcher()).launch(start = CoroutineStart.UNDISPATCHED) {
                runCatching { TailcatTools.exchange(silentChild(ignoreTerm = false), "", 60_000) }
            }
            caller.execute { release.await() }
            val pid = childPid()
            call.cancel()
            val deadline = System.nanoTime() + 4_000_000_000L
            while (alive(pid) && System.nanoTime() < deadline) delay(20)
            assertFalse(alive(pid))
            release.countDown()
            call.join()
        } finally {
            release.countDown()
            caller.shutdown()
        }
    }
}
