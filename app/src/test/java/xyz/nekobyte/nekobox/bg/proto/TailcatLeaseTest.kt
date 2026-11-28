package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Tailcat identities in this process, and the lock a sidecar of another process holds on one. */
class TailcatLeaseTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val originalDirectory = TailcatLease.directory
    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = temporary.newFolder()
        TailcatLease.directory = { directory }
    }

    @After
    fun tearDown() {
        TailcatLease.directory = originalDirectory
    }

    @Test
    fun oneIdentityHasOneCoreInThisProcess() {
        val first = TailcatLease.tryReserve("id-a", precheck = true)!!
        assertNull(TailcatLease.tryReserve("id-a", precheck = true))
        assertNull(TailcatLease.tryReserve("id-a", precheck = false))
        // Other identities stay free.
        TailcatLease.tryReserve("id-b", precheck = true)!!.close()
        first.close()
        val second = TailcatLease.tryReserve("id-a", precheck = true)!!
        // A second close of a released reservation does not release the next holder's.
        first.close()
        assertNull(TailcatLease.tryReserve("id-a", precheck = false))
        second.close()
        // No sidecar ever ran: the check created nothing.
        assertEquals(emptyList<String>(), directory.list()!!.toList())
    }

    @Test
    fun aServiceCoreWaitsForTheCoreOfThisProcessThatIsStillStopping() = runBlocking {
        val stopping = TailcatLease.tryReserve("id-a", precheck = false)!!
        val waiting = async { TailcatLease.reserve("id-a", 5_000L) }
        delay(300)
        stopping.close()
        waiting.await()!!.close()
        TailcatLease.tryReserve("id-a", precheck = false)!!.use {
            assertNull(TailcatLease.reserve("id-a", 300L))
        }
    }

    @Test
    fun aSidecarOfAnotherProcessHoldsTheKeyUntilItEnds() {
        val locks = File(directory, "tailcat-locks").apply { mkdir() }
        val process = holder(File(locks, "id-a.lock"), hold = true)
        val reader = Executors.newSingleThreadExecutor()
        try {
            assertEquals("acquired", reader.submit<String> { process.inputStream.bufferedReader().readLine() }.get(10, TimeUnit.SECONDS))
            // A test checks; the service leaves it to its own child, which waits for the lock.
            assertNull(TailcatLease.tryReserve("id-a", precheck = true))
            TailcatLease.tryReserve("id-a", precheck = false)!!.close()
            TailcatLease.tryReserve("id-b", precheck = true)!!.close()
            process.outputStream.write(1)
            process.outputStream.flush()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            val reservation = TailcatLease.tryReserve("id-a", precheck = true)
            assertNotNull(reservation)
            // The check released its own lock: the child started next takes the key at once.
            assertEquals("acquired", holder(File(locks, "id-a.lock"), hold = false).inputStream.bufferedReader().readLine())
            reservation!!.close()
        } finally {
            process.destroyForcibly()
            reader.shutdownNow()
        }
    }

    private fun holder(file: File, hold: Boolean): Process {
        val fixture = ProcessLockFixture::class.java
        return ProcessBuilder(
            listOfNotNull(
                File(System.getProperty("java.home"), "bin/java").path,
                "-cp",
                File(requireNotNull(requireNotNull(fixture.protectionDomain).codeSource).location.toURI()).path,
                fixture.name,
                file.path,
                "hold".takeIf { hold },
            ),
        ).redirectErrorStream(true).start()
    }
}
