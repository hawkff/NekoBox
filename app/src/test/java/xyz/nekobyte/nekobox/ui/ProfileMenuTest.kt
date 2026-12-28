package xyz.nekobyte.nekobox.ui

import android.app.Application
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProfileMenuTest {
    @get:Rule
    val compose = createComposeRule()

    private fun label(summary: String) = RuntimeEnvironment.getApplication().getString(R.string.profile_running_engine, summary)
    private fun await(text: String) = compose.waitUntil(5_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun stalledLookupDoesNotBlockActionsOrStartAnotherCallOnReopen() {
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<Long>()
        val reader = EngineSummaryReader { id ->
            calls.add(id)
            release.await(10, TimeUnit.SECONDS)
            returned.countDown()
            "late"
        }
        val id = mutableStateOf(7L)
        try {
            compose.setContent {
                val current = id.value
                ProfileMenu(current, true, reader, {}) {
                    DropdownMenuItem({ Text("Remove $current") }, { id.value++ })
                }
            }
            compose.waitUntil(5_000) { calls.isNotEmpty() }
            compose.mainClock.advanceTimeBy(500)
            compose.onNodeWithText("Remove 7").performClick()
            await("Remove 8")
            assertEquals(1L, returned.count)
            assertEquals(listOf(7L), calls)
        } finally {
            release.countDown()
        }
        compose.waitUntil(5_000) { returned.count == 0L }
        compose.onNodeWithText(label("late")).assertDoesNotExist()
        compose.onNodeWithText("Remove 8").assertExists()
    }

    @Test
    fun aLateSummaryWaitsForTheNextOpenAndDoesNotNeedAnotherLookup() {
        val open = mutableStateOf(true)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<Long>()
        val reader = EngineSummaryReader { id ->
            calls.add(id)
            release.await(10, TimeUnit.SECONDS)
            returned.countDown()
            "slow"
        }
        try {
            compose.setContent {
                ProfileMenu(7L, open.value, reader, {}) { Text("Edit") }
            }
            await("Edit")
            assertEquals(1L, returned.count)
        } finally {
            release.countDown()
        }
        compose.waitUntil(5_000) { returned.count == 0L }
        compose.onNodeWithText(label("slow")).assertDoesNotExist()
        compose.runOnIdle { open.value = false }
        compose.waitForIdle()
        compose.runOnIdle { open.value = true }
        await(label("slow"))
        assertEquals(listOf(7L), calls)
    }

    @Test
    fun onlyTheOpenMenuReadsItsPathAndDropsItOnRestartAndDisconnect() {
        val open = mutableStateOf(false)
        val calls = CopyOnWriteArrayList<Long>()
        val hops = "1. Xray\n2. sing-box (unsupported transport)"
        val reader = mutableStateOf<EngineSummaryReader?>(
            EngineSummaryReader { id ->
                calls.add(id)
                if (id == 7L) hops else null
            },
        )
        compose.setContent {
            ProfileMenu(7L, open.value, reader.value, {}) { Text("Edit") }
            ProfileMenu(8L, false, reader.value, {}) { Text("Remove") }
        }

        compose.runOnIdle {
            assertEquals(emptyList<Long>(), calls)
            open.value = true
        }
        await(label(hops))
        compose.onNodeWithText(label(hops)).assertHasNoClickAction()
        assertEquals(listOf(7L), calls)

        compose.runOnIdle { reader.value = EngineSummaryReader { null } }
        await("Edit")
        compose.onNodeWithText(label(hops)).assertDoesNotExist()
        compose.onNodeWithText(label("")).assertDoesNotExist()

        compose.runOnIdle { reader.value = EngineSummaryReader { "Xray" } }
        await(label("Xray"))
        compose.onNodeWithText(label(hops)).assertDoesNotExist()
        compose.runOnIdle { reader.value = null }
        compose.onNodeWithText(label("Xray")).assertDoesNotExist()
        compose.onNodeWithText("Edit").assertExists()
    }
}
