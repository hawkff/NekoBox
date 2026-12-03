package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TailcatAccessTest {
    @Test
    fun theServiceGoesFirstAndOwnSidecarsRunOneAtATime() = runTest {
        // Running: no sidecar of the test's own.
        assertEquals(1, TailcatAccess.run({ 1 }) { error("a second sidecar") })

        val firstRunning = CompletableDeferred<Unit>()
        val firstDone = CompletableDeferred<Unit>()
        var serviceRuns = false
        val first = async {
            TailcatAccess.run({ null }) {
                firstRunning.complete(Unit)
                firstDone.await()
                2
            }
        }
        firstRunning.await()
        // A second test waits for the first; the VPN started meanwhile runs the profile, so it is asked again.
        var secondProbed = false
        val second = async {
            TailcatAccess.run({ if (serviceRuns) 3 else null }) {
                secondProbed = true
                4
            }
        }
        yield()
        assertFalse(second.isCompleted)
        serviceRuns = true
        firstDone.complete(Unit)
        assertEquals(2, first.await())
        assertEquals(3, second.await())
        assertFalse(secondProbed)
    }
}
