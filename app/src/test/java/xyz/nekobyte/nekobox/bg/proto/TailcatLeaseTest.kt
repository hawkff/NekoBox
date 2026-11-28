package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Test

/** Tailcat identities in this process; across processes the sidecar's own lock decides. */
class TailcatLeaseTest {
    @Test
    fun oneIdentityHasOneCoreInThisProcess() {
        val first = TailcatLease.tryReserve("id-a")!!
        assertNull(TailcatLease.tryReserve("id-a"))
        // Other identities stay free.
        TailcatLease.tryReserve("id-b")!!.close()
        first.close()
        val second = TailcatLease.tryReserve("id-a")!!
        // A second close of a released reservation does not release the next holder's.
        first.close()
        assertNull(TailcatLease.tryReserve("id-a"))
        second.close()
    }

    @Test
    fun aServiceCoreWaitsForTheCoreOfThisProcessThatIsStillStopping() = runBlocking {
        val stopping = TailcatLease.tryReserve("id-a")!!
        val waiting = async { TailcatLease.reserve("id-a", 5_000L) }
        delay(300)
        stopping.close()
        waiting.await()!!.close()
        TailcatLease.tryReserve("id-a")!!.use {
            assertNull(TailcatLease.reserve("id-a", 300L))
        }
    }
}
