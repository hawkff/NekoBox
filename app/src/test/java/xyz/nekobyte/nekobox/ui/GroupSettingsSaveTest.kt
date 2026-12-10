package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.widget.TextView
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Action
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ui.compose.EDITOR_MORE
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The group editor's Save writes only what was changed in it over the group as stored now, refuses when a setting it
 * changed was changed elsewhere too, and leaves a running VPN to Apply.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GroupSettingsSaveTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private var controller: ActivityController<GroupSettingsActivity>? = null
    private val name get() = hasText(app.getString(R.string.group_name)) and hasSetTextAction()

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        // One process here; Robolectric cannot connect Room's remote invalidation service.
        shadowOf(application).declareComponentUnbindable(ComponentName(application, "androidx.room.MultiInstanceInvalidationService"))
        ConfigBuilderTestEnv.reset()
    }

    @After
    fun tearDown() {
        controller?.takeIf { !it.get().isDestroyed }?.pause()?.stop()?.destroy()
        DataStore.serviceState = BaseService.State.Idle
        ServiceReload.reset()
    }

    private fun open(id: Long, shown: String): GroupSettingsActivity {
        controller?.takeIf { !it.get().isDestroyed }?.pause()?.stop()?.destroy()
        val intent = Intent(RuntimeEnvironment.getApplication(), GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, id)
        return Robolectric.buildActivity(GroupSettingsActivity::class.java, intent).setup().also { controller = it }.get().also {
            compose.waitUntil(10_000) { compose.onAllNodes(name and hasText(shown)).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    private fun save() = compose.onNode(hasContentDescription(app.getString(R.string.apply)) and hasClickAction()).performClick()

    private fun group(id: Long) = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.getById(id) }!!

    private fun change(id: Long, block: ProxyGroup.() -> Unit) = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.updateGroup(ProfileDatabase.groupDao.getById(id)!!.apply(block)) }

    @Test
    fun saveWritesOnlyWhatChangedAndRefusesAConflict() {
        val id = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L)) }

        // The name changed here, the selector elsewhere meanwhile: both stay.
        val first = open(id, "Work")
        compose.onNode(name).performTextReplacement("Home")
        change(id) { isSelector = true }
        save()
        await("the save") { first.isFinishing }
        assertEquals("Home", group(id).name)
        assertTrue(group(id).isSelector)

        // The name changed here and, to another, elsewhere meanwhile: nothing is written, and the editor says so.
        val second = open(id, "Home")
        compose.onNode(name).performTextReplacement("Office")
        change(id) { name = "Lab" }
        save()
        val conflict = app.getString(R.string.group_editor_conflict)
        await("the conflict") { second.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() == conflict }
        assertFalse(second.isFinishing)
        assertEquals("Lab", group(id).name)
    }

    // The selector and its automatic selection are one setting: automatic selection turned on here while the selector was
    // turned off elsewhere is a conflict, not a save that quietly drops it.
    @Test
    fun theSelectorAndAutomaticSelectionMergeAsOneSetting() {
        val id = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L, isSelector = true)) }
        // The selector is in use, so More options is open.
        val editor = open(id, "Work")
        compose.onNode(hasText(app.getString(R.string.auto_select)) and hasClickAction()).performScrollTo().performClick()
        change(id) { isSelector = false }
        save()
        val conflict = app.getString(R.string.group_editor_conflict)
        await("the conflict") { editor.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() == conflict }
        assertFalse(editor.isFinishing)
        assertFalse(group(id).isSelector)
        assertFalse(group(id).autoSelect)
    }

    // Two saves of one group at once, as two editors' or an editor's and an update's: the second reads the group only
    // once the first has written it, so a setting both changed is a conflict, not a write over the first.
    @Test
    fun aSaveReadsTheGroupOnlyOnceAnotherUnderWayIsWritten() {
        val id = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L)) }
        val original = GroupDraft.of(group(id))

        // As the editor saves: the name changed from what it opened with, merged onto the group as read.
        fun rename(to: String, whileRead: () -> Unit = {}) = runBlocking(Dispatchers.IO) {
            GroupManager.updateGroup(id) { stored ->
                whileRead()
                original.copy(name = to).onto(GroupDraft.of(stored), original)?.applyTo(stored, null)
            }
        }
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = thread {
            rename("Office") {
                inside.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        assertTrue(inside.await(10, TimeUnit.SECONDS))
        var second: ProxyGroup? = ProxyGroup()
        val other = thread { second = rename("Lab") }
        other.join(300)
        assertTrue("the second save waits for the first", other.isAlive)
        release.countDown()
        first.join()
        other.join()
        assertNull(second)
        assertEquals("Office", group(id).name)
    }

    // The default group's empty name stays empty when only another setting changed: no default name is written.
    @Test
    fun anUntouchedEmptyNameStaysEmpty() {
        val id = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(ungrouped = true, userOrder = 1L)) }
        val editor = open(id, "")
        compose.onNodeWithTag(EDITOR_MORE).performClick()
        compose.onNode(hasText(app.getString(R.string.use_selector)) and hasClickAction()).performScrollTo().performClick()
        save()
        await("the save") { editor.isFinishing }
        assertNull(group(id).name)
        assertTrue(group(id).isSelector)
    }

    // 360 minutes; an hour picked, the field emptied, updates turned off: the hour, the last valid interval, is stored.
    @Test
    fun theLastValidIntervalIsStored() {
        val stored = ProxyGroup(name = "Sub", type = GroupType.SUBSCRIPTION).apply {
            subscription = SubscriptionBean().applyDefaultValues().apply {
                link = "https://sub.example.org/token"
                autoUpdate = true
                autoUpdateDelay = 360
            }
        }
        val draft = GroupDraft.of(stored).withInterval("60").withInterval("").copy(autoUpdate = false)
        assertEquals("", draft.interval)
        assertEquals(60, draft.applyTo(stored, null).subscription!!.autoUpdateDelay)
        assertFalse(stored.subscription!!.autoUpdate!!)
    }

    // A picked hop whose profile is gone by its check is refused, and the field keeps what it had.
    @Test
    fun aPickedProfileThatIsGoneIsRefused() {
        val id = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L)) }
        val editor = open(id, "Work")
        compose.onNodeWithTag(EDITOR_MORE).performClick()
        answer(editor, openPicker(editor, front = true), 999_999L)
        val missing = app.getString(R.string.route_profile_missing)
        await("the refusal") { editor.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() == missing }
        compose.onNode(name).performTextReplacement("Home")
        save()
        await("the save") { editor.isFinishing }
        assertEquals("Home", group(id).name)
        assertEquals(-1L, group(id).frontProxy)
    }

    // A hop cleared while a new pick for it is still being checked stays cleared: the check no longer fills it in.
    @Test
    fun clearingAHopDropsItsPickStillBeingChecked() {
        val id = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L)) }
        val hops = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Hops", userOrder = 2L)) }
        val old = socks(hops, "192.0.2.2")
        val new = socks(hops, "192.0.2.3")
        change(id) { frontProxy = old }
        // The group has a first hop, so More options is open.
        val editor = open(id, "Work")
        val request = openPicker(editor, front = true)
        val release = holdDatabase()
        try {
            answer(editor, request, new)
            compose.onNode(hasContentDescription(app.getString(R.string.group_editor_clear, app.getString(R.string.group_editor_first))) and hasClickAction()).performScrollTo().performClick()
        } finally {
            release()
        }
        // The check ends meanwhile.
        repeat(30) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        save()
        await("the save") { editor.isFinishing }
        assertEquals(-1L, group(id).frontProxy)
    }

    // Picks for both hops checked at once, Save tapped meanwhile: it waits for both checks and stores both hops.
    @Test
    fun twoPicksCheckedAtOnceAreBothSaved() {
        val id = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L)) }
        val hops = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Hops", userOrder = 2L)) }
        val first = socks(hops, "192.0.2.2")
        val last = socks(hops, "192.0.2.3")
        val editor = open(id, "Work")
        compose.onNodeWithTag(EDITOR_MORE).performClick()
        val front = openPicker(editor, front = true)
        val landing = openPicker(editor, front = false)
        val release = holdDatabase()
        try {
            answer(editor, front, first)
            answer(editor, landing, last)
            save()
        } finally {
            release()
        }
        await("the save") { editor.isFinishing }
        assertEquals(first, group(id).frontProxy)
        assertEquals(last, group(id).landingProxy)
    }

    // A routing rule's profile is in another group than the running profile: that group's chain is in the running config
    // too, so clearing its first hop waits for Apply.
    @Test
    fun aChainChangeOfARuleProfilesGroupWaitsForApply() {
        val running = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Running", userOrder = 1L)) }
        val ruled = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Ruled", userOrder = 2L)) }
        val current = socks(running, "192.0.2.1")
        val hop = socks(running, "192.0.2.2")
        val target = socks(ruled, "192.0.2.3")
        change(ruled) { frontProxy = hop }
        ConfigBuilderTestEnv.io { ProfileDatabase.rulesDao.createRule(RuleEntity(name = "ruled", domains = "full:ruled.example", outbound = target, enabled = true)) }
        DataStore.currentProfile = current
        DataStore.serviceState = BaseService.State.Connected
        ServiceReload.reset()

        // The group has a first hop, so More options is open.
        val editor = open(ruled, "Ruled")
        compose.onNode(hasContentDescription(app.getString(R.string.group_editor_clear, app.getString(R.string.group_editor_first))) and hasClickAction()).performScrollTo().performClick()
        save()
        await("the save") { editor.isFinishing }
        assertEquals(-1L, group(ruled).frontProxy)
        assertTrue(ServiceReload.pending.value)
    }

    // A selector turned on for the running profile's group restarts nothing: the change waits for Apply.
    @Test
    fun aSelectorChangeWaitsForApply() {
        val id = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Work", userOrder = 1L)) }
        val profile = socks(id, "192.0.2.1")
        DataStore.currentProfile = profile
        DataStore.serviceState = BaseService.State.Connected
        ServiceReload.reset()
        val reloads = { shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents.count { it.action == Action.RELOAD } }
        val before = reloads()

        val editor = open(id, "Work")
        compose.onNodeWithTag(EDITOR_MORE).performClick()
        compose.onNode(hasText(app.getString(R.string.use_selector)) and hasClickAction()).performScrollTo().performClick()
        save()
        await("the save") { editor.isFinishing }
        assertTrue(group(id).isSelector)
        assertEquals(before, reloads())
        assertTrue(ServiceReload.pending.value)
    }

    private fun socks(groupId: Long, address: String) = ConfigBuilderTestEnv.io {
        ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = groupId).putBean(
                SOCKSBean().apply {
                    initializeDefaultValues()
                    serverAddress = address
                    serverPort = 1080
                },
            ),
        )
    }

    // Opens the picker of the first or the last hop; its request code answers it.
    private fun openPicker(editor: GroupSettingsActivity, front: Boolean): Int {
        val title = app.getString(if (front) R.string.group_editor_first else R.string.group_editor_last)
        compose.onNode(hasText(title, substring = true) and hasClickAction()).performScrollTo().performClick()
        var request: Int? = null
        await("the picker") {
            request = shadowOf(editor).nextStartedActivityForResult?.requestCode
            request != null
        }
        return request!!
    }

    private fun answer(editor: GroupSettingsActivity, request: Int, profile: Long) = editor.activityResultRegistry.dispatchResult(request, Activity.RESULT_OK, Intent().putExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, profile))

    // Holds the profile database in a transaction on another thread until the returned call: a read elsewhere, as a
    // picked hop's check, waits for it.
    private fun holdDatabase(): () -> Unit {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = thread {
            ProfileDatabase.instance.runInTransaction(
                Runnable {
                    held.countDown()
                    release.await(10, TimeUnit.SECONDS)
                },
            )
        }
        assertTrue(held.await(10, TimeUnit.SECONDS))
        return {
            release.countDown()
            holder.join()
        }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }
}
