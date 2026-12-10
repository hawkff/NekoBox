package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyGroup
import java.util.UUID

/** A screen reader moves and removes rows through actions, which do what a drag or a swipe does. */
@RunWith(AndroidJUnit4::class)
class RowActionsDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    // Each run's groups have names of their own: only those are removed afterwards.
    private val run = UUID.randomUUID().toString().substring(0, 8)
    private val names = (1..3).map { "Row action test $it $run" }

    @Test
    fun groupsMoveAndGoAwayWithoutDragging() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        runBlocking { names.forEach { GroupManager.createGroup(ProxyGroup(name = it)) } }
        fun order() = ProfileDatabase.groupDao.allGroups().map { it.name }.filter { it in names }
        fun row(name: String) = hasTestTag(GROUP_ROW) and hasContentDescription(name, substring = true)
        fun actions(name: String) = compose.onNode(row(name)).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty()
        fun act(name: String, label: Int) {
            val action = actions(name).single { it.label == context.getString(label) }
            compose.runOnUiThread { assertTrue(action.action()) }
            settle()
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                // The screen is built ahead, hidden: it shows once the transaction has run.
                scenario.onActivity {
                    it.displayFragmentWithId(R.id.nav_group)
                    it.supportFragmentManager.executePendingTransactions()
                }
                // The groups made here are the last ones: the list scrolls to them once a read has brought them (a lazy
                // list composes only the rows in view).
                val listed = SystemClock.uptimeMillis() + 10_000
                while (runCatching { compose.onNodeWithTag(GROUP_LIST).performScrollToNode(row(names[2])) }.isFailure) {
                    check(SystemClock.uptimeMillis() < listed) { "the group never showed" }
                    Thread.sleep(200)
                }
                settle()
                val labels = actions(names[0]).map { it.label }
                assertTrue(labels.containsAll(listOf(context.getString(R.string.move_down), context.getString(R.string.delete))))
                // The last row has nowhere to go down to.
                assertFalse(context.getString(R.string.move_down) in actions(names[2]).map { it.label })

                act(names[0], R.string.move_down)
                await { order() == listOf(names[1], names[0], names[2]) }
                assertEquals(listOf(names[1], names[0], names[2]), order())

                act(names[2], R.string.delete)
                compose.waitUntil(5_000) { compose.onAllNodes(row(names[2])).fetchSemanticsNodes().isEmpty() }
            }
        } finally {
            runBlocking { GroupManager.deleteGroup(ProfileDatabase.groupDao.allGroups().filter { it.name in names }) }
        }
    }

    private fun await(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(100)
    }

    private fun settle() {
        instrumentation.waitForIdleSync()
        compose.waitForIdle()
        Thread.sleep(1200)
    }
}
