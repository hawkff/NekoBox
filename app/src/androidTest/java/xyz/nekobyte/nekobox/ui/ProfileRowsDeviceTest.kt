package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.GroupLayout
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.hysteria.HysteriaBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ui.compose.ProfileEditorActivity
import xyz.nekobyte.nekobox.ui.profile.SocksSettingsActivity
import java.util.UUID

/**
 * What a profile's row and its editor do with what is stored: a move stores the new order alone, the Share menu copies
 * the stored profile's config, built off the main thread, a picker's row copies too and opens no editor, and an editor
 * reads its profile off the main thread and saves its settings into the row as it is stored by then.
 */
@RunWith(AndroidJUnit4::class)
class ProfileRowsDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    // Each run's profiles have names of their own.
    private val run = UUID.randomUUID().toString().substring(0, 8)
    private val names = listOf("Row test alpha $run", "Row test bravo $run", "Row test charlie $run")
    private val retired = "Row test retired $run"
    private var group = 0L
    private var otherGroup = 0L
    private var savedGroup = 0L
    private var savedLayout: String? = null

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedGroup = DataStore.selectedGroup
        savedLayout = DataStore.configurationStore.getString(Key.GROUP_LAYOUT_MODE)
        group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Row test servers", userOrder = 1_000_000L))
        // A second basic group, so a profile of the first has somewhere to move.
        otherGroup = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Row test other", userOrder = 1_000_001L))
        names.forEachIndexed { index, name ->
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = group, userOrder = index + 1L).putBean(
                    SOCKSBean().applyDefaultValues().apply {
                        this.name = name
                        serverAddress = "192.0.2.${index + 1}"
                        serverPort = 1080
                    },
                ),
            )
        }
        DataStore.selectedGroup = group
        // Compact rows keep their actions under the menu, in a picker as well.
        DataStore.groupLayoutMode = GroupLayout.COMPACT
    }

    @After
    fun tearDown() {
        ProfileDatabase.proxyDao.deleteAll(group)
        ProfileDatabase.groupDao.deleteById(group)
        ProfileDatabase.groupDao.deleteById(otherGroup)
        DataStore.selectedGroup = savedGroup
        savedLayout.let { if (it == null) DataStore.configurationStore.remove(Key.GROUP_LAYOUT_MODE) else DataStore.configurationStore.putString(Key.GROUP_LAYOUT_MODE, it) }
    }

    private fun profile(name: String) = ProfileDatabase.proxyDao.getByGroup(group).first { it.displayName() == name }

    // The rule's clock drives Compose: what the test changed shows once it has caught up.
    private fun settle() {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(1_500)
        compose.waitForIdle()
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $what" }
            SystemClock.sleep(200)
        }
    }

    // A profile's card, by the name it shows.
    private fun card(name: String) = hasTestTag(PROFILE_ROW) and hasText(name)

    private fun awaitCard(name: String) = compose.waitUntil(20_000) { compose.onAllNodes(card(name)).fetchSemanticsNodes().isNotEmpty() }

    // Opens the card's ⋮, then its Share menu.
    private fun openShare(name: String) {
        awaitCard(name)
        compose.onNode(hasTestTag(PROFILE_MORE) and hasAnyAncestor(card(name))).performClick()
        compose.onNodeWithText(context.getString(R.string.share)).performClick()
        compose.waitForIdle()
    }

    // Back closes an open menu.
    private fun dismissMenu() {
        instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(context.getString(R.string.action_export_clipboard)).fetchSemanticsNodes().isEmpty() }
    }

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun tap(text: String) {
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    // Waits for the screen to say that something was copied.
    private fun <A : Activity> awaitCopied(scenario: ActivityScenario<A>) = await("the message") {
        var message: String? = null
        scenario.onActivity { message = it.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() }
        message == context.getString(R.string.action_export_msg)
    }

    @Test
    fun theCompactNameUsesTheSpaceUpToTheProtocol() {
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitCard(names[0])
            val name = compose.onNodeWithText(names[0], useUnmergedTree = true).fetchSemanticsNode()
            val row = compose.onNode(card(names[0])).fetchSemanticsNode()
            assertTrue(name.size.width > row.size.width / 2)
        }
    }

    @Test
    fun aRecreatedHomeKeepsItsSearchAndFindsTheSameProfile() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitCard(names[0])
            compose.onShownNode(hasContentDescription(context.getString(android.R.string.search_go))).performClick()
            val query = "alpha $run"
            compose.onNodeWithTag(HOME_SEARCH).performTextInput(query)
            val result = hasText(names[0]) and hasAnyAncestor(hasTestTag(HOME_SEARCH_RESULTS))
            fun awaitResult() = compose.waitUntil(10_000) { compose.onAllNodes(result).fetchSemanticsNodes().isNotEmpty() }
            awaitResult()
            val release = CompletableDeferred<Unit>()
            scenario.onActivity { activity ->
                val home = activity.currentScreen() as ConfigurationFragment
                ViewModelProvider(home)[ConfigurationFragment.ProfileSearch::class.java].debounce = { release.await() }
                val state = Bundle()
                instrumentation.callActivityOnSaveInstanceState(activity, state)
                val saved = Parcel.obtain().run {
                    writeBundle(state)
                    marshall().also { recycle() }
                }
                assertFalse(query in String(saved, Charsets.UTF_16LE) || query in String(saved, Charsets.UTF_8))
            }
            scenario.recreate()
            compose.onNode(hasTestTag(HOME_SEARCH) and hasText(query)).assertExists()
            // Locate a real row behind the cover, then tap there while the search is still pending.
            val behind = hasText(names[1]) and hasAnyAncestor(hasTestTag(PROFILE_ROW))
            compose.waitUntil(10_000) { compose.onAllNodes(behind, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            val target = compose.onNode(behind, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.center
            val loading = compose.onNodeWithTag(HOME_SEARCH_LOADING)
            val origin = loading.fetchSemanticsNode().boundsInRoot.topLeft
            compose.onNodeWithTag(PROFILE_ROW).assertDoesNotExist()
            val selected = DataStore.selectedProxy
            loading.performTouchInput { click(target - origin) }
            release.complete(Unit)
            awaitResult()
            assertEquals(selected, DataStore.selectedProxy)
        }
    }

    // Two columns trade orders as one column does: a profile Home does not show (Tailcat) keeps its order, so no two
    // profiles end up with the same one.
    @Test
    fun aMoveInTwoColumnsLeavesAHiddenProfilesOrder() {
        DataStore.groupLayoutMode = GroupLayout.TWO_COLUMNS
        val mixed = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Row test mixed $run", userOrder = 1_000_002L))
        fun socks(name: String, order: Long) = ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = mixed, userOrder = order).putBean(
                SOCKSBean().applyDefaultValues().apply {
                    this.name = name
                    serverAddress = "192.0.2.${order + 10}"
                    serverPort = 1080
                },
            ),
        )
        val a = socks("Row test A $run", 1L)
        val tailcat = ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = mixed, userOrder = 2L).putBean(
                TailcatBean().apply {
                    name = "Row test Tailcat $run"
                    // Fictional: the alphabet and length of an address, nothing more.
                    address = "tcEXAMPLEonlyNOTaREALaddress" + "A".repeat(64)
                    initializeDefaultValues()
                },
            ),
        )
        val b = socks("Row test B $run", 3L)
        DataStore.selectedGroup = mixed
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                settle()
                awaitCard("Row test B $run")
                val up = compose.onNode(card("Row test B $run")).fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == context.getString(R.string.move_up) }
                compose.runOnUiThread { assertTrue(up.action()) }
                // The drop writes in the background: until the stored order has B before A.
                await("the stored move") { ProfileDatabase.proxyDao.getByGroup(mixed).associate { it.id to it.userOrder }.let { it.getValue(b) < it.getValue(a) } }
                val orders = ProfileDatabase.proxyDao.getByGroup(mixed).associate { it.id to it.userOrder }
                assertEquals(2L, orders[tailcat])
                assertEquals(3, orders.values.toSet().size)
                assertTrue("B before A: $orders", orders.getValue(b) < orders.getValue(a))
            }
        } finally {
            ProfileDatabase.proxyDao.deleteAll(mixed)
            ProfileDatabase.groupDao.deleteById(mixed)
        }
    }

    // A read of the list that lands while a row is held (a subscription update ends) shows once the row is let go, also
    // when it did not move: a read begun before the hold, and one begun during it.
    @Test
    fun aReadAroundAHoldShowsAfterTheDrop() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            awaitCard(names[0])
            lateinit var page: ProfilePage
            scenario.onActivity { page = (it.currentScreen() as ConfigurationFragment).pageOf(group)!! }
            fun shown() = rows(page)
            fun addLate(index: Int) = "Row test late $index $run".also { late ->
                ProfileDatabase.proxyDao.addProxy(
                    ProxyEntity(groupId = group, userOrder = 10L + index).putBean(
                        SOCKSBean().applyDefaultValues().apply {
                            name = late
                            serverAddress = "192.0.2.${90 + index}"
                            serverPort = 1080
                        },
                    ),
                )
            }
            // Begun before the hold: the reload's read is under way when the row is picked up.
            val before = addLate(1)
            val reading = Thread { runBlocking { GroupManager.postReload(group) } }.apply { start() }
            instrumentation.runOnMainSync { page.beginDrag() }
            // The reload has read and its answer has come (the listener waits for it) while the row is held: the held
            // list keeps its rows, whether the read began before the hold or after it.
            reading.join()
            settle()
            assertFalse("the held list keeps its rows: ${shown()}", before in shown())
            instrumentation.runOnMainSync { page.commitMove() }
            settle()
            assertTrue("the drop reads again: ${shown()}", before in shown())
            // Begun during the hold.
            instrumentation.runOnMainSync { page.beginDrag() }
            val during = addLate(2)
            runBlocking { GroupManager.postReload(group) }
            settle()
            assertFalse("the held list keeps its rows: ${shown()}", during in shown())
            instrumentation.runOnMainSync { page.commitMove() }
            settle()
            assertTrue("the drop reads again: ${shown()}", during in shown())
        }
    }

    // A subscription update that stores new orders while a row is held wins: the drop writes nothing over them, and the
    // list reads them again.
    @Test
    fun aDropOverOrdersStoredDuringTheHoldWritesNothing() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            awaitCard(names[0])
            lateinit var page: ProfilePage
            scenario.onActivity { page = (it.currentScreen() as ConfigurationFragment).pageOf(group)!! }
            val a = profile(names[0]).id
            val b = profile(names[1]).id
            val c = profile(names[2]).id
            instrumentation.runOnMainSync {
                page.beginDrag()
                assertTrue(page.move(b, a))
            }
            // As an update stores them: a new server first, the others after it.
            val x = ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = group, userOrder = 1L).putBean(
                    SOCKSBean().applyDefaultValues().apply {
                        name = "Row test new $run"
                        serverAddress = "192.0.2.80"
                        serverPort = 1080
                    },
                ),
            )
            ProfileDatabase.proxyDao.updateOrders(mapOf(a to 2L, b to 3L, c to 4L))
            instrumentation.runOnMainSync { page.commitMove() }
            settle()
            val orders = ProfileDatabase.proxyDao.getByGroup(group).associate { it.id to it.userOrder }
            assertEquals(mapOf(x to 1L, a to 2L, b to 3L, c to 4L), orders)
            assertEquals(listOf("Row test new $run") + names, rows(page))
        }
    }

    // A group added and removed while the tabs are read does not come back as a tab.
    @Test
    fun aGroupRemovedWhileTheTabsAreReadStaysGone() {
        val name = "Row test passing $run"
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            runBlocking {
                val added = GroupManager.createGroup(ProxyGroup(name = name))
                GroupManager.deleteGroup(added.id)
            }
            settle()
            scenario.onActivity { assertFalse(name in (it.currentScreen() as ConfigurationFragment).tabNames) }
        }
    }

    // Undo brings a removed profile back wherever it was left out meanwhile: in an open search, and on Favorites built
    // while the removal waited. Quickly: the Undo lasts a few seconds of its own.
    @Test
    fun undoBringsTheProfileBackToSearchAndFavorites() {
        val confirm = DataStore.confirmProfileDelete
        DataStore.confirmProfileDelete = false
        val savedFavorites = DataStore.configurationStore.getString(Key.FAVORITE_PROFILES)
        val removed = profile(names[0]).id
        DataStore.updateFavoriteProfiles { it + removed }
        fun undo(scenario: ActivityScenario<MainActivity>) {
            compose.waitUntil(3_000) {
                var shown = false
                scenario.onActivity { shown = it.findViewById<View>(com.google.android.material.R.id.snackbar_action)?.isShown == true }
                shown
            }
            scenario.onActivity { it.findViewById<View>(com.google.android.material.R.id.snackbar_action).performClick() }
        }
        fun remove() {
            // The card of the page on screen: Favorites beside it shows the profile too.
            compose.onShownNode(hasTestTag(PROFILE_MORE) and hasAnyAncestor(card(names[0]))).performClick()
            compose.onNodeWithText(context.getString(R.string.delete)).performClick()
        }
        val result = hasText(names[0]) and hasAnyAncestor(hasTestTag(HOME_SEARCH_RESULTS))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var home: ConfigurationFragment
                scenario.onActivity { home = it.currentScreen() as ConfigurationFragment }
                instrumentation.runOnMainSync { home.showGroup(group) }
                awaitCard(names[0])
                // Search: no result while the removal waits, the result after Undo.
                remove()
                compose.onShownNode(hasContentDescription(context.getString(android.R.string.search_go))).performClick()
                compose.onNodeWithTag(HOME_SEARCH).performTextInput(names[0])
                compose.waitUntil(3_000) { compose.onAllNodesWithText(context.getString(R.string.search_no_results)).fetchSemanticsNodes().isNotEmpty() }
                undo(scenario)
                compose.waitUntil(5_000) { compose.onAllNodes(result).fetchSemanticsNodes().isNotEmpty() }
                instrumentation.runOnMainSync { home.closeSearch() }
                compose.waitForIdle()
                // Favorites, built while the removal waits, leaves it out; after Undo it shows it.
                remove()
                instrumentation.runOnMainSync { assertTrue(home.showGroup(FAVORITES_GROUP_ID)) }
                compose.waitUntil(3_000) {
                    var built = false
                    instrumentation.runOnMainSync { built = home.pageOf(FAVORITES_GROUP_ID)?.loaded == true }
                    built
                }
                lateinit var favorites: ProfilePage
                instrumentation.runOnMainSync { favorites = home.pageOf(FAVORITES_GROUP_ID)!! }
                // Its read, or the one the removal asked of it when it was built already, leaves the profile out.
                compose.waitUntil(3_000) { names[0] !in rows(favorites) }
                undo(scenario)
                compose.waitUntil(5_000) { names[0] in rows(favorites) }
                assertNotNull(ProfileDatabase.proxyDao.getById(removed))
            }
        } finally {
            DataStore.confirmProfileDelete = confirm
            DataStore.configurationStore.putString(Key.FAVORITE_PROFILES, savedFavorites.orEmpty())
        }
    }

    // One Undo for removals from two pages, A on its group's page and B on Favorites, with both pinned: every page on show
    // brings back both.
    @Test
    fun oneUndoBringsBackRemovalsFromTwoPages() {
        val confirm = DataStore.confirmProfileDelete
        DataStore.confirmProfileDelete = false
        val savedFavorites = DataStore.configurationStore.getString(Key.FAVORITE_PROFILES)
        val a = profile(names[0]).id
        val b = profile(names[1]).id
        DataStore.updateFavoriteProfiles { it + a + b }
        fun remove(name: String) {
            // The card of the page on screen: the page beside it shows the profile too.
            compose.onShownNode(hasTestTag(PROFILE_MORE) and hasAnyAncestor(card(name))).performClick()
            compose.onNodeWithText(context.getString(R.string.delete)).performClick()
            compose.waitForIdle()
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var home: ConfigurationFragment
                scenario.onActivity { home = it.currentScreen() as ConfigurationFragment }
                instrumentation.runOnMainSync { home.showGroup(group) }
                awaitCard(names[0])
                // Quickly, within one Undo: A on the group's page, then B on Favorites.
                remove(names[0])
                instrumentation.runOnMainSync { assertTrue(home.showGroup(FAVORITES_GROUP_ID)) }
                compose.waitUntil(3_000) {
                    var built = false
                    instrumentation.runOnMainSync { built = home.pageOf(FAVORITES_GROUP_ID)?.loaded == true }
                    built
                }
                lateinit var favorites: ProfilePage
                instrumentation.runOnMainSync { favorites = home.pageOf(FAVORITES_GROUP_ID)!! }
                compose.waitUntil(3_000) { names[1] in rows(favorites) && names[0] !in rows(favorites) }
                remove(names[1])
                compose.waitUntil(3_000) { names[1] !in rows(favorites) }
                compose.waitUntil(3_000) {
                    var shown = false
                    scenario.onActivity { shown = it.findViewById<View>(com.google.android.material.R.id.snackbar_action)?.isShown == true }
                    shown
                }
                scenario.onActivity { it.findViewById<View>(com.google.android.material.R.id.snackbar_action).performClick() }
                compose.waitUntil(5_000) { rows(favorites).containsAll(listOf(names[0], names[1])) }
                val page = onMainPage(home, group)
                if (page != null) compose.waitUntil(5_000) { rows(page).containsAll(listOf(names[0], names[1])) }
                assertTrue(DataStore.favoriteProfiles.containsAll(listOf(a, b)))
            }
        } finally {
            DataStore.confirmProfileDelete = confirm
            DataStore.configurationStore.putString(Key.FAVORITE_PROFILES, savedFavorites.orEmpty())
        }
    }

    private fun onMainPage(home: ConfigurationFragment, groupId: Long): ProfilePage? {
        var page: ProfilePage? = null
        instrumentation.runOnMainSync { page = home.pageOf(groupId) }
        return page
    }

    // A removal that went through renumbers the others in the store; the page reads them again, so the next move is not
    // taken for a change made during the drag and is stored.
    @Test
    fun theFirstMoveAfterARemovalIsStored() {
        val confirm = DataStore.confirmProfileDelete
        DataStore.confirmProfileDelete = false
        val removed = profile(names[0]).id
        val b = profile(names[1]).id
        val c = profile(names[2]).id
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                settle()
                awaitCard(names[0])
                compose.onShownNode(hasTestTag(PROFILE_MORE) and hasAnyAncestor(card(names[0]))).performClick()
                compose.onNodeWithText(context.getString(R.string.delete)).performClick()
                // Its Undo runs out, and the deletion goes through.
                await("the deletion") { ProfileDatabase.proxyDao.getById(removed) == null }
                await("the renumbered orders") { ProfileDatabase.proxyDao.getById(b)!!.userOrder == 1L }
                settle()
                val down = compose.onNode(card(names[1])).fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == context.getString(R.string.move_down) }
                compose.runOnUiThread { assertTrue(down.action()) }
                await("the stored move") { ProfileDatabase.proxyDao.getById(c)!!.userOrder < ProfileDatabase.proxyDao.getById(b)!!.userOrder }
                assertEquals(listOf(names[2], names[1]), ProfileDatabase.proxyDao.getByGroup(group).map { it.displayName() })
            }
        } finally {
            DataStore.confirmProfileDelete = confirm
        }
    }

    // A removal waiting for its Undo stays undone while its page is let go (a tab far away): nothing is deleted yet.
    @Test
    fun aRemovalWaitsForItsUndoWhenItsPageGoes() {
        val confirm = DataStore.confirmProfileDelete
        DataStore.confirmProfileDelete = false
        val far = (1..3).map { ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Row test far $it $run", userOrder = 2_000_000L + it)) }
        far.forEach { id ->
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = id).putBean(
                    SOCKSBean().applyDefaultValues().apply {
                        serverAddress = "192.0.2.70"
                        serverPort = 1080
                    },
                ),
            )
        }
        val removed = profile(names[0]).id
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                settle()
                awaitCard(names[0])
                lateinit var home: ConfigurationFragment
                scenario.onActivity { home = it.currentScreen() as ConfigurationFragment }
                compose.onNode(hasTestTag(PROFILE_MORE) and hasAnyAncestor(card(names[0]))).performClick()
                tap(context.getString(R.string.delete))
                // Quickly: the Undo lasts a few seconds of its own.
                instrumentation.runOnMainSync { assertTrue(home.showGroup(far.last())) }
                compose.waitUntil(5_000) {
                    var gone = false
                    instrumentation.runOnMainSync { gone = home.pageOf(group) == null }
                    gone
                }
                // A page that committed its removal as it went would have deleted the profile by now.
                SystemClock.sleep(300)
                var pending = false
                instrumentation.runOnMainSync { pending = home.isPendingRemoval(removed) }
                assertTrue("the removal still waits for its Undo", pending)
                assertNotNull("a page let go commits nothing", ProfileDatabase.proxyDao.getById(removed))
            }
        } finally {
            DataStore.confirmProfileDelete = confirm
            far.forEach {
                ProfileDatabase.proxyDao.deleteAll(it)
                ProfileDatabase.groupDao.deleteById(it)
            }
        }
    }

    // Under search results the pages behind take no keyboard focus: Tab moves through the bar, the field and the results
    // only. A card behind them that took the focus would leave Home's view focused with no focused node a reader sees.
    @Test
    fun theCoveredPagesTakeNoKeyboardFocus() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            awaitCard(names[0])
            compose.onShownNode(hasContentDescription(context.getString(android.R.string.search_go))).performClick()
            compose.onNodeWithTag(HOME_SEARCH).performTextInput(run)
            settle()
            compose.onNodeWithTag(HOME_SEARCH_RESULTS).assertExists()
            repeat(16) { step ->
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
                compose.waitForIdle()
                var inHome = false
                scenario.onActivity { inHome = (it.currentScreen() as ConfigurationFragment).view?.hasFocus() == true }
                if (inHome) assertTrue("Tab $step reached a covered control", compose.onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty())
            }
        }
    }

    private fun rows(page: ProfilePage): List<String> {
        var names = emptyList<String>()
        instrumentation.runOnMainSync { names = page.rows.filterIsInstance<ProfileRow>().map { it.name } }
        return names
    }

    private fun fillList(): String {
        val last = "Row test last $run"
        (4..30).forEach { index ->
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = group, userOrder = index.toLong()).putBean(
                    SOCKSBean().applyDefaultValues().apply {
                        name = if (index == 30) last else "Row test filler $index $run"
                        serverAddress = "192.0.2.${index + 1}"
                        serverPort = 1080
                    },
                ),
            )
        }
        return last
    }

    @Test
    fun tappingTheHomeTitleScrollsToTheTopAndBackToTheSelectedProfile() {
        val last = fillList()
        val saved = DataStore.selectedProxy
        try {
            DataStore.selectedProxy = profile(last).id
            ActivityScenario.launch(MainActivity::class.java).use {
                val title = hasText(context.getString(R.string.menu_home)) and hasClickAction()
                fun awaitVisible(name: String) = compose.waitUntil(20_000) { compose.countShown(card(name)) == 1 }
                awaitVisible(last)
                compose.onShownNode(title).performClick()
                awaitVisible(names.first())
                compose.onShownNode(title).performClick()
                awaitVisible(last)
            }
        } finally {
            DataStore.selectedProxy = saved
        }
    }

    // The connect button and the stats bar always show over Home, whatever the bottom bar setting: the list's last row
    // scrolls above them.
    @Test
    fun homesLastRowScrollsAboveTheConnectButton() {
        val last = fillList()
        val dock = DataStore.showBottomBar
        DataStore.showBottomBar = false
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                settle()
                await("the last row") { runCatching { compose.onShownNode(hasTestTag(PROFILE_LIST)).performScrollToNode(card(last)) }.isSuccess }
                repeat(3) { compose.onShownNode(hasTestTag(PROFILE_LIST)).performTouchInput { swipeUp() } }
                settle()
                val end = compose.onNode(card(last)).fetchSemanticsNode().boundsInWindow.bottom
                var button = 0
                scenario.onActivity { button = IntArray(2).also { at -> it.binding.orbAnchor.getLocationInWindow(at) }[1] }
                assertTrue("the last row ends at $end, the connect button starts at $button", end <= button)
            }
        } finally {
            DataStore.showBottomBar = dock
        }
    }

    // The list on show was read before the service stored a session's traffic; the move must not write that row back.
    @Test
    fun aMovedProfile_storesItsNewOrderAlone() {
        ActivityScenario.launch(MainActivity::class.java).use {
            settle()
            // Rows move only once the service has said whether it runs.
            await("the service's state") { DataStore.serviceState != BaseService.State.Idle }
            awaitCard(names[0])
            val moved = profile(names[0])
            ProfileDatabase.proxyDao.addLifetimeTraffic(moved.id, 100, 200)
            val action = compose.onNode(card(names[0])).fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == context.getString(R.string.move_down) }
            compose.runOnUiThread { assertTrue(action.action()) }
            settle()
            assertEquals(listOf(names[1], names[0], names[2]), ProfileDatabase.proxyDao.getByGroup(group).map { it.displayName() })
            val stored = ProfileDatabase.proxyDao.getById(moved.id)!!
            assertEquals(100L to 200L, stored.lifetimeRx to stored.lifetimeTx)
        }
    }

    // The config copied is the stored profile's, built off the main thread: this build refuses the database there, and
    // the list on show was read before the server moved.
    @Test
    fun theShareMenuCopiesTheStoredProfilesConfig() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            ProfileDatabase.proxyDao.updateProxy(profile(names[0]).apply { socksBean!!.serverAddress = "198.51.100.9" })
            // An earlier run's copy is not this one's.
            NekoBox.trySetPrimaryClip("nothing copied yet")
            openShare(names[0])
            tap(context.getString(R.string.menu_configuration))
            tap(context.getString(R.string.action_export_clipboard))
            await("the copied config") { "198.51.100.9" in NekoBox.getClipboardText() }
            awaitCopied(scenario)
            assertTrue("198.51.100.9" in NekoBox.getClipboardText())
        }
    }

    // One export waits for its file at a time, so the file picker's answer is for that profile; the answer, here a
    // cancel, lets the next export in.
    @Test
    fun aFileExportKeepsItsProfile_untilTheFilePickerAnswers() {
        val first = profile(names[0]).id
        val second = profile(names[1]).id
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            lateinit var home: ConfigurationFragment
            fun exporting(): Long {
                var id = 0L
                instrumentation.runOnMainSync { id = home.exportingProfile }
                return id
            }
            scenario.onActivity {
                home = it.currentScreen() as ConfigurationFragment
                home.saveConfigAs(first, "first.json")
                home.saveConfigAs(second, "second.json")
            }
            assertEquals(first, exporting())
            // Home's saved state, which a screen rebuilt after process death reads, holds the profile whose file it waits for.
            val state = Bundle()
            instrumentation.runOnMainSync { home.onSaveInstanceState(state) }
            assertEquals(first, state.getLong("exportingProfile"))
            // Back leaves the file picker once it covers the screen; a first one may only fold its keyboard away.
            await("the file picker's answer") {
                val waiting = exporting() != 0L
                if (waiting && runCatching { scenario.state }.getOrNull()?.isAtLeast(Lifecycle.State.RESUMED) == false) {
                    instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    SystemClock.sleep(1_000)
                }
                !waiting
            }
        }
    }

    @Test
    fun aPickersRowCopiesItsLink_andOpensNoEditor() {
        val link = profile(names[0]).toStdLink()
        ActivityScenario.launch(ProfileSelectActivity::class.java).use { scenario ->
            settle()
            awaitCard(names[0])
            // The screen that asked for a profile is often an editor, and editors share one store for their fields.
            compose.onNode(hasTestTag(PROFILE_MORE) and hasAnyAncestor(card(names[0]))).performClick()
            assertFalse(shown(context.getString(R.string.edit)))
            tap(context.getString(R.string.share))
            // A rebuilt picker puts a new list in place of the one that asked, so it starts no export that waits for a file.
            tap(context.getString(R.string.menu_configuration))
            assertFalse(shown(context.getString(R.string.action_export_file)))
            assertTrue(shown(context.getString(R.string.action_export_clipboard)))
            dismissMenu()
            openShare(names[0])
            tap(context.getString(R.string.action_export_clipboard))
            tap(context.getString(R.string.standard))
            assertEquals(link, NekoBox.getClipboardText())
            awaitCopied(scenario)
        }
    }

    // The editor's copy of the row is as old as the editor: what was stored while it was open stays.
    @Test
    fun anEditorsSave_keepsTheTrafficStoredWhileItWasOpen() {
        val opened = profile(names[0])
        val edit = Intent(context, SocksSettingsActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_PROFILE_ID, opened.id)
        ActivityScenario.launch<SocksSettingsActivity>(edit).use {
            // The editor shows its fields once it has read its copy of the row.
            val address = hasText(context.getString(R.string.server_address)) and hasSetTextAction()
            compose.waitUntil(20_000) { compose.onAllNodes(address).fetchSemanticsNodes().isNotEmpty() }
            ProfileDatabase.proxyDao.addLifetimeTraffic(opened.id, 100, 200)
            compose.onNode(address).performTextReplacement("198.51.100.9")
            compose.onNode(hasContentDescription(context.getString(R.string.apply)) and hasClickAction()).performClick()
            await("the save") { ProfileDatabase.proxyDao.getById(opened.id)!!.requireBean().serverAddress == "198.51.100.9" }
            val saved = ProfileDatabase.proxyDao.getById(opened.id)!!
            assertEquals(100L to 200L, saved.lifetimeRx to saved.lifetimeTx)
        }
    }

    // A profile this build cannot run has no config to copy or save; its link can still be shared.
    @Test
    fun aProfileThatCannotRun_offersNoConfigToShare() {
        ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = group, userOrder = 4L).putBean(
                HysteriaBean().apply {
                    protocolVersion = 1
                    name = retired
                    serverAddress = "192.0.2.4"
                    serverPorts = "443"
                    initializeDefaultValues()
                },
            ),
        )
        ActivityScenario.launch(MainActivity::class.java).use {
            openShare(retired)
            assertFalse(shown(context.getString(R.string.menu_configuration)))
            assertTrue(shown(context.getString(R.string.action_export_clipboard)))
            dismissMenu()
            // A profile that can run keeps both exports on Home.
            openShare(names[0])
            tap(context.getString(R.string.menu_configuration))
            assertTrue(shown(context.getString(R.string.action_export_file)))
        }
    }

    @Test
    fun anEditor_readsItsProfileOffTheMainThread() {
        val save = hasContentDescription(context.getString(R.string.apply)) and hasClickAction()
        val menu = hasContentDescription(context.getString(R.string.more_options)) and hasClickAction()
        // A new profile has none to read, and no menu for the actions on a stored profile.
        ActivityScenario.launch(SocksSettingsActivity::class.java).use {
            compose.waitUntil(20_000) { compose.onAllNodes(save).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(menu).assertDoesNotExist()
        }
        val stored = profile(names[0])
        val edit = Intent(context, SocksSettingsActivity::class.java).putExtra(ProfileEditorActivity.EXTRA_PROFILE_ID, stored.id)
        ActivityScenario.launch<SocksSettingsActivity>(edit).use { scenario ->
            // The actions on the stored profile show once it has been read, Move with the groups it can go to.
            fun awaitItsMenu() {
                compose.waitUntil(20_000) { compose.onAllNodes(menu).fetchSemanticsNodes().isNotEmpty() }
                // Its own fields: the stored profile's address.
                compose.onNode(hasText(context.getString(R.string.server_address)) and hasSetTextAction() and hasText("192.0.2.1")).assertExists()
                compose.onNode(menu).performClick()
                compose.onNode(hasText(context.getString(R.string.custom_config_json)), useUnmergedTree = true).assertExists()
                compose.onNode(hasText(context.getString(R.string.move)), useUnmergedTree = true).assertExists()
                // Closed, so the menu does not stay over the next step.
                instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                compose.waitUntil(5_000) { compose.onAllNodes(hasText(context.getString(R.string.move)), useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
            }
            awaitItsMenu()
            // A recreated editor reads it again.
            scenario.recreate()
            awaitItsMenu()
        }
    }
}
