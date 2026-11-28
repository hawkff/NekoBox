package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import xyz.nekobyte.nekobox.ktx.Logs
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread

class TailcatPackageEventsTest {
    private val originalSink = Logs.sink
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val holds = CopyOnWriteArrayList<Set<Long>>()

    @Before
    fun setUp() {
        Logs.sink = {}
    }

    @After
    fun tearDown() {
        scope.cancel()
        Logs.sink = originalSink
    }

    // The rebuild never comes in these tests: the quiet time outlasts them.
    private fun watch() = TailcatGrantWatch(
        mapOf("test.ssh" to 10001, "test.term" to 10003),
        mapOf(7L to setOf("test.ssh"), 8L to setOf("test.term")),
        scope,
        { emptyMap() },
        { ids, _ -> holds += ids.toSet() },
        {},
        {},
        quietMillis = 60_000L,
    )

    @Test
    fun anEventBeforeTheWatchIsGivenToItAsOneThatCannotBeTold() {
        val events = TailcatPackageEvents()
        events.deliver("test.ssh", 10001)
        assertEquals(emptyList<Set<Long>>(), holds)
        events.install(watch())
        assertEquals(listOf(setOf(7L, 8L)), holds)
        events.deliver("test.term", 10003)
        assertEquals(setOf(8L), holds.last())
    }

    @Test
    fun anEventAtTheMomentTheWatchIsInstalledIsNeverLost() {
        // Each round, an event and the watch's installation start together from two threads: one of the two hands it on.
        repeat(300) { round ->
            holds.clear()
            val events = TailcatPackageEvents()
            val watch = watch()
            val start = CyclicBarrier(2)
            val delivering = thread {
                start.await()
                events.deliver("test.ssh", 10001)
            }
            val installing = thread {
                start.await()
                events.install(watch)
            }
            delivering.join()
            installing.join()
            assertTrue("round $round: $holds", holds.any { 7L in it })
            events.close()
        }
    }

    @Test
    fun aClosedHandoffDropsEventsAndClosesAWatchInstalledLate() {
        val events = TailcatPackageEvents()
        events.close()
        events.deliver("test.ssh", 10001)
        val watch = watch()
        events.install(watch)
        watch.packageChanged("test.ssh", 10001)
        assertEquals(emptyList<Set<Long>>(), holds)
    }
}
