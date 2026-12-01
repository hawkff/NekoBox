package xyz.nekobyte.nekobox.bg.proto

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatInertBoardTest {
    @Test
    fun aStopsClearIsNeverOvertakenByAnEarlierSnapshotWhoseNotificationWaits() = runTest {
        val broadcasts = mutableListOf<String>()
        val notified = mutableListOf<Collection<TailcatInert>>()
        val builderFree = CompletableDeferred<Unit>()
        val board = TailcatInertBoard({ broadcasts += it }) { inert ->
            // The first update waits for the notification's builder.
            if (notified.isEmpty()) builderFree.await()
            notified += inert
        }
        val twin = mapOf(9L to TailcatInert("Twin", "key shared"))
        launch { board.publish(twin) }
        runCurrent()
        // The stop's clear comes while the first update still waits.
        launch { board.publish(emptyMap()) }
        runCurrent()
        assertEquals(listOf("""{"9":"key shared"}""", "{}"), broadcasts)
        assertEquals(emptyMap<Long, TailcatInert>(), board.current)
        builderFree.complete(Unit)
        runCurrent()
        assertEquals(listOf("""{"9":"key shared"}""", "{}"), broadcasts)
        assertEquals(emptyMap<Long, TailcatInert>(), board.current)
    }

    @Test
    fun anUnchangedSnapshotIsToldNobody() = runTest {
        val broadcasts = mutableListOf<String>()
        val board = TailcatInertBoard({ broadcasts += it }) {}
        board.publish(emptyMap())
        assertEquals(emptyList<String>(), broadcasts)
    }
}
