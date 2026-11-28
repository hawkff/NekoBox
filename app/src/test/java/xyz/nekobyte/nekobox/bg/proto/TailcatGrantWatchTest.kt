package xyz.nekobyte.nekobox.bg.proto

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import xyz.nekobyte.nekobox.ktx.Logs

class TailcatGrantWatchTest {
    private val originalSink = Logs.sink
    private var packages = mapOf("test.ssh" to 10001, "test.other" to 10002)
    private var reads = 0
    private var reloads = 0
    private var unreadable = false

    @Before
    fun setUp() {
        Logs.sink = {}
    }

    @After
    fun tearDown() {
        Logs.sink = originalSink
    }

    private fun TestScope.watch() = TailcatGrantWatch(mapOf("test.ssh" to 10001, "test.gone" to null), this, {
        reads += 1
        check(!unreadable) { "package manager gone" }
        packages
    }, { reloads += 1 })

    @Test
    fun aBurstOfPackageEventsIsCheckedOnceAndReloadsOnceWhenAGrantedUidChanged() = runTest {
        val watch = watch()
        // A reinstall: the removal, then the addition under a UID Android picked anew.
        watch.changed()
        advanceTimeBy(200)
        packages = mapOf("test.other" to 10002)
        watch.changed()
        advanceTimeBy(200)
        packages = mapOf("test.ssh" to 10077, "test.other" to 10002)
        watch.changed()
        runCurrent()
        assertEquals(0, reads)
        advanceUntilIdle()
        assertEquals(1, reads)
        assertEquals(1, reloads)
        // The reload is under way: later events change nothing.
        watch.changed()
        advanceUntilIdle()
        assertEquals(1, reloads)
    }

    @Test
    fun anUnrelatedInstallReloadsNothing() = runTest {
        val watch = watch()
        packages = packages + ("test.new" to 10003)
        watch.changed()
        advanceUntilIdle()
        assertEquals(1, reads)
        assertEquals(0, reloads)
    }

    @Test
    fun aGrantedPackageInstalledSinceTheBuildReloads() = runTest {
        val watch = watch()
        packages = packages + ("test.gone" to 10004)
        watch.changed()
        advanceUntilIdle()
        assertEquals(1, reloads)
    }

    @Test
    fun aClosedWatchChecksNothing() = runTest {
        val watch = watch()
        packages = emptyMap()
        watch.changed()
        watch.close()
        watch.changed()
        advanceUntilIdle()
        assertEquals(0, reads)
        assertEquals(0, reloads)
    }

    @Test
    fun packagesThatCannotBeReadReload() = runTest {
        val watch = watch()
        unreadable = true
        watch.changed()
        advanceUntilIdle()
        assertEquals(1, reloads)
    }
}
