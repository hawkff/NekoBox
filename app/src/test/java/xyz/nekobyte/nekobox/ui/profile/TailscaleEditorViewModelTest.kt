package xyz.nekobyte.nekobox.ui.profile

import android.app.Application
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.proto.LeaseBusyException
import xyz.nekobyte.nekobox.database.TailscaleDeleteIncomplete
import xyz.nekobyte.nekobox.database.TailscaleTarget
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleResetIncomplete
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The Tailscale editor's model: what a reset or a deletion that went only part of the way leaves, and one at a time. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailscaleEditorViewModelTest {
    private val bundledReset = TailscaleEditorViewModel.reset
    private val bundledDelete = TailscaleEditorViewModel.delete
    private val originalLogSink = Logs.sink
    private val node = TailscaleTarget(7L, 3L, "A")

    @Before
    fun setUp() {
        // The default sink writes through the native core, which JVM tests do not load.
        Logs.sink = {}
    }

    @After
    fun tearDown() {
        TailscaleEditorViewModel.reset = bundledReset
        TailscaleEditorViewModel.delete = bundledDelete
        Logs.sink = originalLogSink
    }

    private fun model() = TailscaleEditorViewModel(SavedStateHandle()).apply { target = node }

    // Lets the model's coroutines run on the main looper until [done].
    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!done()) {
            check(System.currentTimeMillis() < deadline) { "timed out" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    // The new marker is committed though recovering the state failed: the editor goes on with it, and says what failed.
    @Test
    fun aResetThatCommittedItsMarkerMovesTheNodeOnThoughItsCleanupFailed() {
        TailscaleEditorViewModel.reset = { throw TailscaleResetIncomplete("B", IOException("cleanup")) }
        val model = model()
        model.resetIdentity()
        // The outcome is published before the job's finally clears busy; the second reset needs both.
        until { model.resets.value != null && !model.busy.value }
        assertEquals("B", model.target?.marker)
        assertTrue(model.resets.value is TailscaleEditorViewModel.ResetOutcome.Incomplete)
        // A refused reset leaves the node as it was.
        model.consumed()
        TailscaleEditorViewModel.reset = { error("tailscale:conflict") }
        model.resetIdentity()
        until { model.resets.value != null }
        assertEquals("B", model.target?.marker)
        assertTrue(model.resets.value is TailscaleEditorViewModel.ResetOutcome.Failed)
    }

    // A deletion that committed closes the editor even when a step after it failed; one that did not keeps it open.
    @Test
    fun aDeletionTellsWhetherItCommitted() {
        fun outcome(delete: suspend (TailscaleTarget) -> Boolean): TailscaleEditorViewModel.DeleteOutcome {
            TailscaleEditorViewModel.delete = delete
            val model = model()
            model.deleteNode()
            until { model.deletions.value != null }
            return model.deletions.value!!
        }
        assertEquals(TailscaleEditorViewModel.DeleteOutcome.Deleted, outcome { true })
        assertEquals(TailscaleEditorViewModel.DeleteOutcome.DeletedIncomplete, outcome { throw TailscaleDeleteIncomplete(IOException("cleanup")) })
        assertEquals(TailscaleEditorViewModel.DeleteOutcome.Refused(R.string.tailscale_changed_meanwhile), outcome { false })
        assertEquals(TailscaleEditorViewModel.DeleteOutcome.Refused(R.string.tailscale_node_in_use), outcome { throw LeaseBusyException("in use") })
        assertEquals(TailscaleEditorViewModel.DeleteOutcome.Refused(R.string.tailscale_remove_failed), outcome { throw IOException("lock") })
    }

    // While a reset runs, a second reset and a deletion are ignored, and the model says it is busy.
    @Test
    fun oneResetOrDeletionAtATime() {
        val resets = AtomicInteger()
        val deletes = AtomicInteger()
        val gate = CountDownLatch(1)
        TailscaleEditorViewModel.reset = {
            resets.incrementAndGet()
            check(gate.await(10, TimeUnit.SECONDS))
            "B"
        }
        TailscaleEditorViewModel.delete = {
            deletes.incrementAndGet()
            true
        }
        val model = model()
        model.resetIdentity()
        assertTrue(model.busy.value)
        model.resetIdentity()
        model.deleteNode()
        gate.countDown()
        until { !model.busy.value }
        assertEquals(1, resets.get())
        assertEquals(0, deletes.get())
        assertEquals("B", model.target?.marker)
        assertFalse(model.busy.value)
        model.deleteNode()
        until { model.deletions.value != null }
        assertEquals(1, deletes.get())
    }
}
