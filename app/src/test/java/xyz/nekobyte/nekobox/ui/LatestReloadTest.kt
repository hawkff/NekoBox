package xyz.nekobyte.nekobox.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LatestReloadTest {
    // A selection on one tab sends while another tab's send is under way: it waits instead of being dropped, and the
    // service is sent the newest selection last.
    @Test
    fun aSendThatWaitsIsNotDroppedAndTheLastSentIsTheNewest() = runBlocking {
        var selected = 1L
        val sent = CopyOnWriteArrayList<Long>()
        val firstInside = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val reload = LatestReload({ selected }) { id ->
            sent += id
            if (sent.size == 1) {
                firstInside.countDown()
                check(releaseFirst.await(5, TimeUnit.SECONDS))
            }
        }
        val first = async(Dispatchers.IO) { reload.send() }
        withContext(Dispatchers.IO) { check(firstInside.await(5, TimeUnit.SECONDS)) }
        // Another tab selects 2 while the first send runs.
        selected = 2L
        val started = CompletableDeferred<Unit>()
        val second = async(Dispatchers.IO) {
            started.complete(Unit)
            reload.send()
        }
        started.await()
        releaseFirst.countDown()
        first.await()
        second.await()
        assertEquals(listOf(1L, 2L), sent.toList())
    }
}
