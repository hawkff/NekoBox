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
    private var packages = mapOf("test.ssh" to 10001, "test.term" to 10003)
    private var reads = 0
    private var unreadable = 0
    private var duringRead: (() -> Unit)? = null
    private val holds = mutableListOf<Pair<Set<Long>, TailcatHold>>()
    private val releases = mutableListOf<Set<Long>>()
    private var rebuilds = 0

    @Before
    fun setUp() {
        Logs.sink = {}
    }

    @After
    fun tearDown() {
        Logs.sink = originalSink
    }

    // Mac (7) has test.ssh; Term (8) has test.term and test.gone, which was not installed at the build.
    private fun TestScope.watch() = TailcatGrantWatch(
        mapOf("test.ssh" to 10001, "test.term" to 10003, "test.gone" to null),
        mapOf(7L to setOf("test.ssh"), 8L to setOf("test.term", "test.gone")),
        this,
        {
            reads += 1
            duringRead?.invoke()
            check(unreadable-- <= 0) { "package manager gone" }
            packages
        },
        { ids, reason -> holds += ids.toSet() to reason },
        { releases += it.toSet() },
        { rebuilds += 1 },
        quietMillis = 500L,
        retryMillis = 5_000L,
    )

    @Test
    fun anEventOnAGrantedPackageHoldsItsProfileAtOnceAndOnlyTheRebuildWaits() = runTest {
        val watch = watch()
        watch.packageChanged("test.ssh", 10001)
        // Before any time passes: the sidecar of Mac is stopped, Term's is left alone.
        assertEquals(listOf(setOf(7L) to TailcatHold.Applying), holds)
        // A reinstall: the addition comes under a UID Android picked anew, within the quiet time.
        advanceTimeBy(300)
        packages = mapOf("test.ssh" to 10077, "test.term" to 10003)
        watch.packageChanged("test.ssh", 10077)
        runCurrent()
        assertEquals(0, reads)
        advanceUntilIdle()
        assertEquals(1, reads)
        assertEquals(1, rebuilds)
        assertEquals(emptyList<Set<Long>>(), releases)
        // The rebuild is under way: a later event still holds at once, and asks for no second rebuild.
        watch.packageChanged("test.ssh", 10077)
        advanceUntilIdle()
        assertEquals(1, rebuilds)
        assertEquals(3, holds.size)
    }

    @Test
    fun anotherProfilesEventWhileTheRebuildIsOnItsWayIsHeldAtOnce() = runTest {
        val watch = watch()
        packages = mapOf("test.term" to 10003)
        watch.packageChanged("test.ssh", 10001)
        advanceUntilIdle()
        assertEquals(1, rebuilds)
        // The old core runs until the rebuild closes it: Term's app is replaced by one under its UID meanwhile.
        watch.packageChanged("test.other", 10003)
        assertEquals(setOf(8L) to TailcatHold.Applying, holds.last())
        advanceUntilIdle()
        assertEquals(1, rebuilds)
        assertEquals(emptyList<Set<Long>>(), releases)
    }

    @Test
    fun installingTheOnlyAppOfAProfileWithoutASidecarRebuilds() = runTest {
        // Solo (no sidecar: its one app was not installed at the build) is in the grants, not among the running profiles.
        val watch = TailcatGrantWatch(
            mapOf("test.ssh" to 10001, "test.solo" to null),
            mapOf(7L to setOf("test.ssh")),
            this,
            {
                reads += 1
                packages + ("test.solo" to 10020)
            },
            { ids, reason -> holds += ids.toSet() to reason },
            { releases += it.toSet() },
            { rebuilds += 1 },
            quietMillis = 500L,
        )
        watch.packageChanged("test.solo", 10020)
        // Nothing runs for it to hold; the check still comes after the quiet time.
        assertEquals(emptyList<Any>(), holds)
        advanceUntilIdle()
        assertEquals(1, reads)
        assertEquals(1, rebuilds)
    }

    @Test
    fun anEventWithoutAUidHoldsEveryProfileWhateverItsPackage() = runTest {
        watch().packageChanged("test.unknown", null)
        assertEquals(listOf(setOf(7L, 8L) to TailcatHold.Applying), holds)
    }

    @Test
    fun anAppGivenAGrantedUidHoldsThatProfile() = runTest {
        watch().packageChanged("test.new", 10003)
        assertEquals(listOf(setOf(8L) to TailcatHold.Applying), holds)
    }

    @Test
    fun anEventThatCannotBeToldHoldsEveryProfile() = runTest {
        watch().packageChanged(null, null)
        assertEquals(listOf(setOf(7L, 8L) to TailcatHold.Applying), holds)
    }

    @Test
    fun anUnrelatedPackageChangesNothing() = runTest {
        val watch = watch()
        watch.packageChanged("test.new", 10099)
        advanceUntilIdle()
        assertEquals(emptyList<Any>(), holds)
        assertEquals(0, reads)
        assertEquals(0, rebuilds)
    }

    @Test
    fun aReplacedAppUnderItsOwnUidStartsAgainWithoutARebuild() = runTest {
        val watch = watch()
        watch.packageChanged("test.term", 10003)
        advanceUntilIdle()
        assertEquals(listOf(setOf(8L)), releases)
        assertEquals(0, rebuilds)
    }

    @Test
    fun aGrantedPackageInstalledSinceTheBuildRebuilds() = runTest {
        val watch = watch()
        packages = packages + ("test.gone" to 10004)
        watch.packageChanged("test.gone", 10004)
        advanceUntilIdle()
        assertEquals(1, rebuilds)
    }

    @Test
    fun failedReadsKeepEveryProfileHeldWithoutRebuildingAndASuccessfulOneStartsThemAgain() = runTest {
        val watch = watch()
        unreadable = 2
        watch.packageChanged("test.ssh", 10001)
        advanceTimeBy(600)
        assertEquals(setOf(7L, 8L) to TailcatHold.Unavailable, holds.last())
        // The retry fails as well: still held, nothing rebuilt.
        advanceTimeBy(5_100)
        assertEquals(2, reads)
        assertEquals(0, rebuilds)
        assertEquals(emptyList<Set<Long>>(), releases)
        advanceUntilIdle()
        assertEquals(3, reads)
        assertEquals(listOf(setOf(7L, 8L)), releases)
        assertEquals(0, rebuilds)
    }

    @Test
    fun aBuildWhosePackagesCouldNotBeReadRunsNoProfileAndDoesNotRebuildOnAnotherFailure() = runTest {
        // Two cores in a row, each built on a failed read: neither asks for a rebuild, so there is no restart loop.
        repeat(2) {
            unreadable = 1
            val watch = watch()
            watch.unreadable()
            assertEquals(setOf(7L, 8L) to TailcatHold.Unavailable, holds.last())
            advanceTimeBy(5_100)
            watch.close()
        }
        assertEquals(2, reads)
        assertEquals(0, rebuilds)
        assertEquals(emptyList<Set<Long>>(), releases)
    }

    @Test
    fun aReadTakenBeforeALaterEventDecidesNothing() = runTest {
        val watch = watch()
        // The removal comes while the check of an earlier event reads the packages, which still show the app.
        duringRead = {
            duringRead = null
            packages = mapOf("test.term" to 10003)
            watch.packageChanged("test.ssh", 10001)
        }
        watch.packageChanged("test.ssh", 10001)
        advanceUntilIdle()
        assertEquals(emptyList<Set<Long>>(), releases)
        assertEquals(2, reads)
        assertEquals(1, rebuilds)
    }

    @Test
    fun aClosedWatchDoesNothing() = runTest {
        val watch = watch()
        watch.close()
        watch.packageChanged("test.ssh", 10001)
        watch.unreadable()
        advanceUntilIdle()
        assertEquals(emptyList<Any>(), holds)
        assertEquals(0, reads)
    }
}
