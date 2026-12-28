package xyz.nekobyte.nekobox.ui

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProfileMenuTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun onlyTheOpenMenuReadsItsPathAndDropsItOnRestartAndDisconnect() {
        val open = mutableStateOf(false)
        val calls = CopyOnWriteArrayList<Long>()
        val hops = "1. Xray\n2. sing-box (unsupported transport)"
        val reader = mutableStateOf<((Long) -> String?)?>({ id ->
            calls.add(id)
            if (id == 7L) hops else null
        })
        compose.setContent {
            ProfileMenu(7L, open.value, reader.value, {}) { Text("Edit") }
            ProfileMenu(8L, false, reader.value, {}) { Text("Remove") }
        }
        fun label(summary: String) = RuntimeEnvironment.getApplication().getString(R.string.profile_running_engine, summary)
        fun await(text: String) = compose.waitUntil(5_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

        compose.runOnIdle {
            assertEquals(emptyList<Long>(), calls)
            open.value = true
        }
        await(label(hops))
        compose.onNodeWithText(label(hops)).assertHasNoClickAction()
        assertEquals(listOf(7L), calls)

        compose.runOnIdle { reader.value = { null } }
        await("Edit")
        compose.onNodeWithText(label(hops)).assertDoesNotExist()
        compose.onNodeWithText(label("")).assertDoesNotExist()

        compose.runOnIdle { reader.value = { "Xray" } }
        await(label("Xray"))
        compose.onNodeWithText(label(hops)).assertDoesNotExist()
        compose.runOnIdle { reader.value = null }
        compose.onNodeWithText(label("Xray")).assertDoesNotExist()
        compose.onNodeWithText("Edit").assertExists()
    }
}
