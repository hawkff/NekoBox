package xyz.nekobyte.nekobox.ui.profile

import android.content.DialogInterface
import android.content.Intent
import android.os.Build
import androidx.appcompat.app.AlertDialog
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.rosemoe.sora.widget.CodeEditor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsRulePair
import xyz.nekobyte.nekobox.dns.DnsSettings

@RunWith(AndroidJUnit4::class)
class DnsRulesEditorDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val empty = DnsRulePair()
    private val allow get() = compose.onNodeWithText(context.getString(R.string.dns_editor_allow))
    private val block get() = compose.onNodeWithText(context.getString(R.string.dns_editor_block))

    @Before
    fun emptyEmulator() {
        assumeTrue(Build.MODEL.startsWith("sdk_gphone") && !DataStore.serviceState.canStop)
        assumeTrue(DnsSettings.rulesFor(null) == empty && DnsSettings.rulesFor(context.packageName) == empty)
    }

    private fun open(app: String? = null) = ActivityScenario.launch<ConfigEditActivity>(ConfigEditActivity.dnsRulesIntent(context, app))

    private fun ActivityScenario<ConfigEditActivity>.edit(action: CodeEditor.() -> Unit) {
        compose.onNodeWithTag(ConfigEditActivity.CONFIG_EDITOR).assertExists()
        onActivity { it.findViewById<android.view.ViewGroup>(android.R.id.content).descendants.filterIsInstance<CodeEditor>().single().action() }
    }

    private fun CodeEditor.type(value: String) = insertText(value, value.length)

    private fun press(id: Int) = compose.onNodeWithContentDescription(context.getString(id)).performClick()

    private fun await(text: String) = compose.waitUntil(10_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun ordinaryConfigIntentKeepsJsonToolsAndWritesOnlyTheProfileDraft() {
        val key = "jsonEditorTest"
        val store = DataStore.profileCacheStore
        val before = store.getString(key)
        val dirty = DataStore.dirty
        try {
            store.putString(key, "")
            DataStore.dirty = false
            ActivityScenario.launch<ConfigEditActivity>(Intent(context, ConfigEditActivity::class.java).putExtra("key", key)).use { scenario ->
                allow.assertDoesNotExist()
                scenario.edit { type("{\"enabled\":true}") }
                assertTrue(DataStore.dirty)
                press(R.string.format)
                press(R.string.apply)
                compose.waitUntil(10_000) { scenario.state == Lifecycle.State.DESTROYED }
            }
            assertTrue(requireNotNull(store.getString(key)).contains("\"enabled\": true"))
            assertEquals(empty, DnsSettings.rulesFor(null))
        } finally {
            store.putString(key, before)
            DataStore.dirty = dirty
        }
    }

    @Test
    fun tabsKeepSeparateUndoAndCursorThroughRecreationAndDiscardBoth() {
        val dirty = DataStore.dirty
        open().use { scenario ->
            compose.onNodeWithContentDescription(context.getString(R.string.format)).assertDoesNotExist()
            block.performClick()
            allow.performClick()
            scenario.onActivity { assertFalse(it.dirty) }
            scenario.edit {
                assertFalse(isSaveEnabled)
                assertTrue(isLineNumberEnabled)
                type("allow.example")
                setSelection(0, 3)
            }
            block.performClick()
            press(R.string.dns_editor_wildcard)
            scenario.edit {
                assertEquals("*.", text.toString())
                type("deny.example")
                setSelection(0, 4)
            }
            scenario.recreate()
            block.assertIsSelected()
            scenario.edit {
                assertEquals("*.deny.example", text.toString())
                assertEquals(4, cursor.leftColumn)
                assertTrue(canUndo())
            }
            allow.performClick()
            scenario.edit {
                assertEquals("allow.example", text.toString())
                assertEquals(3, cursor.leftColumn)
            }
            press(R.string.undo)
            scenario.edit { assertEquals("", text.toString()) }
            block.performClick()
            scenario.edit { assertEquals("*.deny.example", text.toString()) }
            scenario.onActivity {
                it.onBackPressedDispatcher.onBackPressed()
                it.supportFragmentManager.executePendingTransactions()
                val question = it.supportFragmentManager.fragments.filterIsInstance<ConfigEditActivity.UnsavedChangesDialogFragment>().single()
                (question.requireDialog() as AlertDialog).getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            }
            compose.waitUntil(10_000) { scenario.state == Lifecycle.State.DESTROYED }
        }
        assertEquals(empty, DnsSettings.rulesFor(null))
        assertEquals(dirty, DataStore.dirty)
    }

    @Test
    fun invalidLineAndNormalizedCollisionFocusTheRightTabWithoutPartialWrites() {
        open().use { scenario ->
            scenario.edit { type("allowed.example\n\nnot a domain") }
            block.performClick()
            scenario.edit { type("other.example\n\n\nALLOWED.EXAMPLE.") }
            press(R.string.dns_filter_save)
            await(context.getString(R.string.dns_editor_problem, context.getString(R.string.dns_editor_allow), context.getString(R.string.dns_filter_invalid_line, 3)))
            allow.assertIsSelected()
            scenario.edit {
                assertEquals(2, cursor.leftLine)
                assertTrue(isEditable)
                setSelectionRegion(2, 0, 2, "not a domain".length)
                type("valid.example")
            }
            press(R.string.dns_filter_save)
            await(context.getString(R.string.dns_editor_problem, context.getString(R.string.dns_editor_block), context.getString(R.string.dns_editor_collision, 4)))
            block.assertIsSelected()
            scenario.edit { assertEquals(3, cursor.leftLine) }
            assertEquals(empty, DnsSettings.rulesFor(null))
        }
    }

    @Test
    fun appSaveNormalizesBothTabsAndLeavesGlobalRulesAlone() {
        val app = context.packageName
        val saved = DnsRulePair("xn--fa-hia.de", "*.blocked.example")
        val dirty = DataStore.dirty
        try {
            open(app).use { scenario ->
                compose.onNodeWithText(context.getString(R.string.dns_editor_app, app)).assertExists()
                scenario.edit { type("faß.de\nXN--FA-HIA.DE.") }
                block.performClick()
                scenario.edit { type("  *.Blocked.example.  ") }
                press(R.string.dns_filter_save)
                compose.waitUntil(10_000) { scenario.state == Lifecycle.State.DESTROYED }
            }
            assertEquals(saved, DnsSettings.rulesFor(app))
            assertEquals(empty, DnsSettings.rulesFor(null))
            assertEquals(dirty, DataStore.dirty)
        } finally {
            runBlocking { DnsSettings.saveRules(app, saved, empty) }
        }
    }

    @Test
    fun concurrentGlobalEditDoesNotOverwriteEitherTab() {
        val changed = DnsRulePair(deny = "other.example")
        try {
            open().use { scenario ->
                scenario.edit { type("mine.example") }
                assertTrue(runBlocking { DnsSettings.saveRules(null, empty, changed) })
                press(R.string.dns_filter_save)
                await(context.getString(R.string.dns_editor_changed))
                scenario.edit { assertEquals("mine.example", text.toString()) }
                assertEquals(changed, DnsSettings.rulesFor(null))
            }
        } finally {
            runBlocking { DnsSettings.saveRules(null, changed, empty) }
        }
    }
}
