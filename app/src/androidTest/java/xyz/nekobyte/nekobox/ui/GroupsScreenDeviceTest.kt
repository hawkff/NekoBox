package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.WriterException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.fmt.tailscale.acquireTailscaleState
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ui.compose.EDITOR_MORE
import xyz.nekobyte.nekobox.ui.compose.EDITOR_SENTENCE
import xyz.nekobyte.nekobox.utils.toBytesString
import xyz.nekobyte.nekobox.widget.NeonQr
import xyz.nekobyte.nekobox.widget.SubscriptionQrDialog
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The groups list opens a row in place with what the provider reports, reorders a held row and removes held rows
 * together; Back and the bar's close drop the selection before anything else; a screen reader selects with the row's
 * long press; a removal a running Tailscale node refuses brings the group back; and the editor says what a group is.
 */
@RunWith(AndroidJUnit4::class)
class GroupsScreenDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    // Each run's groups have names of their own, and only the ids made here are removed.
    private val run = UUID.randomUUID().toString().substring(0, 8)
    private val names = listOf("Groups test subscription $run", "Groups test own $run")
    private val used = 1_500_000L
    private val total = 50_000_000L
    private val groups = ArrayList<Long>()
    private var savedGroup = 0L

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedGroup = DataStore.selectedGroup
        val now = System.currentTimeMillis() / 1000
        // Straight into the database: through the group manager a new subscription would start updating.
        groups += ProfileDatabase.groupDao.createGroup(
            ProxyGroup(name = names[0], type = GroupType.SUBSCRIPTION, userOrder = 1_000_000L).apply {
                subscription = SubscriptionBean().applyDefaultValues().apply {
                    link = "https://sub.example.org/s"
                    lastUpdated = (now - 3 * 86_400).toInt()
                    // As providers report it: bytes up and down, the total and when it ends.
                    subscriptionUserinfo = "upload=500000; download=1000000; total=$total; expire=${now + 27 * 86_400 + 3_600}"
                    // The provider proposes a new link and a backup, both waiting for approval.
                    offeredLink = "https://new.example.org/s"
                    offeredBackupLink = "https://backup.example.org/s"
                }
            },
        )
        groups += ProfileDatabase.groupDao.createGroup(ProxyGroup(name = names[1], userOrder = 1_000_001L)).also { id ->
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = id).putBean(
                    SOCKSBean().applyDefaultValues().apply {
                        name = "groups-test"
                        serverAddress = "192.0.2.1"
                        serverPort = 1080
                    },
                ),
            )
        }
    }

    @After
    fun tearDown() {
        for (id in groups) {
            ProfileDatabase.proxyDao.deleteAll(id)
            ProfileDatabase.groupDao.deleteById(id)
        }
        DataStore.selectedGroup = savedGroup
    }

    @Test
    fun theLastNewGroupChoiceCanBeScrolledIntoViewAfterRecreation() = groupsScreen { scenario ->
        compose.onShownNode(hasContentDescription(context.getString(R.string.group_create))).performClick()
        title(context.getString(R.string.group_new_title))
        scenario.recreate()
        title(context.getString(R.string.group_new_title))
        compose.onNode(hasText(context.getString(R.string.group_new_empty))).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun aRowOpensInPlaceWithWhatTheProviderReports() = groupsScreen {
        // The quota as a small meter and the days left; a group of your own has nothing to update.
        part(names[0], GROUP_METER).assertExists()
        part(names[0], GROUP_DAYS).assertExists()
        part(names[0], GROUP_DETAILS).assertDoesNotExist()
        assertTrue(description(names[0]).contains(context.resources.getQuantityString(R.plurals.group_days_left, 27, 27)))
        assertTrue(description(names[1]).contains(context.resources.getQuantityString(R.plurals.group_profiles, 1, 1)))
        part(names[1], GROUP_UPDATE).assertDoesNotExist()
        state(names[0], R.string.group_collapsed)

        row(names[0]).performClick()
        settle()
        state(names[0], R.string.group_expanded)
        part(names[0], GROUP_DETAILS).assertExists()
        val traffic = context.getString(R.string.group_traffic_of, used.toBytesString(), total.toBytesString())
        assertTrue(description(names[0]).contains(traffic))
        part(names[0], GROUP_TRAFFIC).assertExists()
        // The small meter has become the full bar.
        part(names[0], GROUP_METER).assertDoesNotExist()
        part(names[0], GROUP_TRAFFIC_METER).assertExists()
        // Every action stays reachable: the ⋮ keeps its square inside the row.
        val more = part(names[0], GROUP_MORE).fetchSemanticsNode()
        val card = row(names[0]).fetchSemanticsNode()
        assertTrue(more.size.width > 0 && more.size.width == more.size.height && more.boundsInRoot.right <= card.boundsInRoot.right)

        // Opening another row closes this one.
        row(names[1]).performClick()
        settle()
        part(names[0], GROUP_DETAILS).assertDoesNotExist()
        part(names[1], GROUP_DETAILS).assertExists()
    }

    @Test
    fun heldRowsMoveOrAreSelectedAndRemovedTogether() = groupsScreen { scenario ->
        fun order() = ProfileDatabase.groupDao.allGroups().map { it.name }.filter { it in names }

        // A held row that follows the finger was dragged, even if it never reached another row, and even if the finger
        // lifted right after it moved.
        for (steps in listOf(5, 2)) {
            hold(names[0], by = 2f * ViewConfiguration.get(context).scaledTouchSlop, steps = steps)
            assertFalse("$steps steps", selected(names[0]))
            title(context.getString(R.string.menu_group))
        }
        // Dragged past its neighbor, it takes its place: Home's tabs follow the stored order.
        val height = row(names[0]).fetchSemanticsNode().size.height
        hold(names[0], by = height * 1.5f, steps = 10)
        await("the move") { order() == listOf(names[1], names[0]) }
        hold(names[0], by = -height * 1.5f, steps = 10)
        await("the move back") { order() == names }

        // A finger that rests on a row and lifts without moving selects it, and does not open it.
        hold(names[0])
        row(names[0]).assertIsSelected()
        part(names[0], GROUP_DETAILS).assertDoesNotExist()
        title(selected(1))
        // While one is selected, a tap selects another instead of opening it.
        row(names[1]).performClick()
        settle()
        row(names[1]).assertIsSelected()
        part(names[1], GROUP_DETAILS).assertDoesNotExist()
        title(selected(2))

        // Remove asks first, naming the groups, then takes both off at once; one Undo brings both back, in their places.
        compose.onNode(hasContentDescription(context.getString(R.string.delete)) and hasClickAction()).performClick()
        settle()
        compose.onNode(hasText(context.resources.getQuantityString(R.plurals.group_remove, 2, 2))).assertExists()
        for (name in names) compose.onNode(hasText(name, substring = true)).assertExists()
        compose.onNode(hasText(context.getString(R.string.delete)) and hasClickAction()).performClick()
        settle()
        assertEquals(0, compose.onAllNodes(rowMatcher(names[0]) or rowMatcher(names[1])).fetchSemanticsNodes().size)
        title(context.getString(R.string.menu_group))
        scenario.onActivity { it.findViewById<View>(com.google.android.material.R.id.snackbar_action).performClick() }
        // Undo reads the list again off the main thread.
        compose.waitUntil(10_000) { shown().size == names.size }
        assertEquals(names, shown())

        // A screen reader selects with the row's long press action. Without Undo, the snackbar going away deletes the
        // groups, off the main thread.
        row(names[0]).performSemanticsAction(SemanticsActions.OnLongClick)
        settle()
        row(names[1]).performClick()
        settle()
        title(selected(2))
        compose.onNode(hasContentDescription(context.getString(R.string.delete)) and hasClickAction()).performClick()
        settle()
        compose.onNode(hasText(context.getString(R.string.delete)) and hasClickAction()).performClick()
        fun left() = ProfileDatabase.groupDao.allGroups().map { it.id }.filter { it in groups }
        await("the deletion", 15_000) { left().isEmpty() }
    }

    // A link copied while a removal waits for its Undo leaves the Undo in place: it brings the group back, and the copy's
    // message shows after it.
    @Test
    fun aCopyLeavesTheUndoOfARemovalInPlace() = groupsScreen { scenario ->
        row(names[0]).performClick()
        settle()
        // From here on the Undo's time runs: no settling until it is tapped.
        val remove = row(names[1]).fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == context.getString(R.string.delete) }
        compose.runOnUiThread { assertTrue(remove.action()) }
        compose.waitForIdle()
        compose.onNode(hasText(context.getString(R.string.share)) and hasClickAction() and hasAnyAncestor(rowMatcher(names[0]))).performClick()
        compose.waitForIdle()
        compose.onNode(hasText(context.getString(R.string.group_share_link)) and hasClickAction()).performClick()
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        var message = ""
        scenario.onActivity {
            message = it.findViewById<TextView>(com.google.android.material.R.id.snackbar_text).text.toString()
            it.findViewById<View>(com.google.android.material.R.id.snackbar_action).performClick()
        }
        assertEquals(context.resources.getQuantityString(R.plurals.removed, 1, 1), message)
        settle()
        compose.onNodeWithTag(GROUP_LIST).performScrollToNode(rowMatcher(names[1]))
        row(names[1]).assertExists()
        assertNotNull(ProfileDatabase.groupDao.getById(groups[1]))
        scenario.onActivity { message = it.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text.toString() }
        assertEquals(context.getString(R.string.action_export_msg), message)
    }

    // A QR code that cannot be made (a link longer than a code holds) says so without a snackbar: the Undo of a removal
    // waiting meanwhile stays and brings the group back.
    @Test
    fun aQrCodeThatCannotBeMadeLeavesTheUndoInPlace() {
        val name = "Groups test long link $run"
        val longLink = "https://sub.example.org/" + "a".repeat(4_000)
        groups += ProfileDatabase.groupDao.createGroup(
            ProxyGroup(name = name, type = GroupType.SUBSCRIPTION, userOrder = 1_000_002L).apply {
                subscription = SubscriptionBean().applyDefaultValues().apply { link = longLink }
            },
        )
        // What the card says when the code cannot be made.
        val failure = try {
            NeonQr.render(longLink)
            null
        } catch (e: WriterException) {
            e.readableMessage
        }
        assertNotNull("the link is too long for a code", failure)
        groupsScreen { scenario ->
            compose.onNodeWithTag(GROUP_LIST).performScrollToNode(rowMatcher(name))
            val remove = row(names[1]).fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == context.getString(R.string.delete) }
            row(name).performClick()
            settle()
            // From here on the Undo's time runs: no settling until it is tapped.
            compose.runOnUiThread { assertTrue(remove.action()) }
            compose.waitForIdle()
            compose.onNode(hasText(context.getString(R.string.share)) and hasClickAction() and hasAnyAncestor(rowMatcher(name))).performClick()
            compose.waitForIdle()
            // The card reads the link and fails to encode it off the main thread, says so in a toast, then closes. The
            // toast proves the code failed, and is heard even if the card opens and closes between two looks.
            val toasted = AtomicBoolean(false)
            instrumentation.uiAutomation.setOnAccessibilityEventListener { event ->
                if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && event.text.any { it.toString() == failure }) toasted.set(true)
            }
            try {
                compose.onNode(hasText(context.getString(R.string.group_share_qr)) and hasClickAction()).performClick()
                instrumentation.waitForIdleSync()
                await("the failure's toast") { toasted.get() }
            } finally {
                instrumentation.uiAutomation.setOnAccessibilityEventListener(null)
            }
            await("the card to close") {
                var open = true
                scenario.onActivity { open = it.supportFragmentManager.fragments.any { f -> f is SubscriptionQrDialog } }
                !open
            }
            var message = ""
            scenario.onActivity {
                message = it.findViewById<TextView>(com.google.android.material.R.id.snackbar_text).text.toString()
                it.findViewById<View>(com.google.android.material.R.id.snackbar_action).performClick()
            }
            assertEquals(context.resources.getQuantityString(R.plurals.removed, 1, 1), message)
            settle()
            assertNotNull(ProfileDatabase.groupDao.getById(groups[1]))
            compose.onNodeWithTag(GROUP_LIST).performScrollToNode(rowMatcher(names[1]))
            row(names[1]).assertExists()
        }
    }

    @Test
    fun backAndCloseDropTheSelectionFirst() = groupsScreen { scenario ->
        hold(names[1])
        title(selected(1))
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        settle()
        // The selection went; the screen stays.
        assertFalse(selected(names[1]))
        title(context.getString(R.string.menu_group))
        scenario.onActivity { assertTrue(it.currentScreen() is GroupFragment) }

        // The bar's close does the same.
        hold(names[1])
        title(selected(1))
        compose.onNode(hasContentDescription(context.getString(R.string.close)) and hasClickAction()).performClick()
        settle()
        assertFalse(selected(names[1]))
        title(context.getString(R.string.menu_group))

        // With nothing selected, Back goes Home.
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        settle()
        scenario.onActivity { assertTrue(it.currentScreen() is ConfigurationFragment) }
    }

    // A group holding a Tailscale node that runs is not deleted when its Undo runs out: it comes back, and a message
    // says why.
    @Test
    fun aRemovalARunningTailscaleNodeRefusesBringsTheGroupBack() {
        val name = "Groups test node $run"
        val group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = name, userOrder = 1_000_002L)).also { groups += it }
        val node = ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group).putBean(TailscaleBean().applyDefaultValues().apply { this.name = "Groups test node" }))
        // As a core running the node holds it.
        acquireTailscaleState(listOf(node)).use {
            groupsScreen {
                compose.onNodeWithTag(GROUP_LIST).performScrollToNode(rowMatcher(name))
                act(name, context.getString(R.string.delete))
                compose.waitUntil(5_000) { compose.onAllNodes(rowMatcher(name)).fetchSemanticsNodes().isEmpty() }
                compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag(GROUP_REFUSAL)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(hasTestTag(GROUP_REFUSAL) and hasText(context.getString(R.string.tailscale_node_in_use))).assertExists()
                compose.onNode(hasText(context.getString(android.R.string.ok)) and hasClickAction()).performClick()
                settle()
                compose.onNodeWithTag(GROUP_LIST).performScrollToNode(rowMatcher(name))
                row(name).assertExists()
                assertNotNull(ProfileDatabase.groupDao.getById(group))
                assertNotNull(ProfileDatabase.proxyDao.getById(node))
            }
        }
    }

    @Test
    fun theEditorSaysWhatTheGroupIsAndAsksForALink() {
        val edit = Intent(context, GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, groups[0])
        ActivityScenario.launch<GroupSettingsActivity>(edit).use {
            editorLoaded()
            val sentence = sentence()
            assertTrue(sentence, sentence.startsWith(context.getString(R.string.group_editor_sentence_subscription, "sub.example.org", "").substringBefore(" · ")))
            compose.onNodeWithTag(GROUP_EDITOR_PROVIDER).assertExists()
            assertEquals(2, compose.onAllNodes(hasTestTag(GROUP_EDITOR_OFFER)).fetchSemanticsNodes().size)
            // Nothing under More options is in use, so it stays folded.
            compose.onNode(hasText(context.getString(R.string.group_editor_profiles))).assertDoesNotExist()
            compose.onNodeWithTag(EDITOR_MORE).assertExists()
            compose.onNode(hasText(context.getString(R.string.group_editor_kind_own)) and hasClickAction()).performClick()
            settle()
            compose.onNodeWithTag(GROUP_EDITOR_LINK).assertDoesNotExist()
            assertEquals(context.getString(R.string.group_editor_sentence_own), sentence())
        }

        // A new subscription waits for its link, and Save says so instead of storing an empty one.
        val create = Intent(context, GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_SUBSCRIPTION, true)
        ActivityScenario.launch<GroupSettingsActivity>(create).use { scenario ->
            editorLoaded()
            compose.onNode(hasText(context.getString(R.string.group_editor_kind_subscription)) and hasClickAction()).assertIsSelected()
            assertEquals(context.getString(R.string.group_editor_sentence_new), sentence())
            compose.onNode(hasContentDescription(context.getString(R.string.apply)) and hasClickAction()).performClick()
            settle()
            scenario.onActivity { assertFalse(it.isFinishing) }
            compose.onNode(hasText(context.getString(R.string.group_editor_link_missing)), useUnmergedTree = true).assertExists()
        }
    }

    private fun groupsScreen(block: (ActivityScenario<MainActivity>) -> Unit) = ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        // The screen is built ahead, hidden: it shows once the transaction has run.
        scenario.onActivity {
            it.show(Destination.Groups)
            it.supportFragmentManager.executePendingTransactions()
        }
        // The groups made here are the last ones: the list scrolls to them once a read has brought them (a lazy list
        // composes only the rows in view).
        val listed = SystemClock.uptimeMillis() + 10_000
        while (runCatching { compose.onNodeWithTag(GROUP_LIST).performScrollToNode(rowMatcher(names[1])) }.isFailure) {
            check(SystemClock.uptimeMillis() < listed) { "the group never showed" }
            Thread.sleep(200)
        }
        settle()
        block(scenario)
    }

    private fun rowMatcher(name: String) = hasTestTag(GROUP_ROW) and hasContentDescription(name, substring = true)

    private fun row(name: String) = compose.onNode(rowMatcher(name))

    // A piece of the row, which the row reads out as a whole.
    private fun part(name: String, tag: String) = compose.onNode(hasTestTag(tag) and hasAnyAncestor(rowMatcher(name)), useUnmergedTree = true)

    private fun description(name: String) = row(name).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString()

    private fun state(name: String, text: Int) = assertEquals(context.getString(text), row(name).fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))

    private fun selected(name: String) = row(name).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected) == true

    private fun selected(count: Int) = context.resources.getQuantityString(R.plurals.group_selected, count, count)

    private fun title(text: String) = compose.waitUntil(5_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    // The test's groups as the list shows them, in its order.
    private fun shown() = compose.onAllNodes(hasTestTag(GROUP_ROW)).fetchSemanticsNodes()
        .mapNotNull { node -> names.firstOrNull { name -> node.config[SemanticsProperties.ContentDescription].joinToString().startsWith(name) } }

    private fun act(name: String, label: String) {
        val action = row(name).fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == label }
        compose.runOnUiThread { assertTrue(action.action()) }
        settle()
    }

    private fun editorLoaded() = compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(EDITOR_SENTENCE)).fetchSemanticsNodes().isNotEmpty() }

    private fun sentence() = compose.onNodeWithTag(EDITOR_SENTENCE).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }

    private fun await(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue("timed out waiting for $what", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(100)
        }
    }

    private fun settle() {
        instrumentation.waitForIdleSync()
        compose.waitForIdle()
        Thread.sleep(800)
        compose.waitForIdle()
    }

    /**
     * A finger resting on the row [name] past the long press timeout, then moving [by] pixels down in [steps] before it
     * lifts. The rule's clock runs Compose: the hold lasts on it, not in real time.
     */
    private fun hold(name: String, by: Float = 0f, steps: Int = 5) {
        row(name).performTouchInput {
            down(Offset(width / 4f, centerY))
            advanceEventTime(viewConfiguration.longPressTimeoutMillis * 2)
            // Without a move, the lift is the first event after the long press, as from a finger held still.
            if (by != 0f) repeat(steps) { moveBy(Offset(0f, by / steps), 50) }
            up()
        }
        settle()
    }
}
