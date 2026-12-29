package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.GroupLayout
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.group.MullvadRelays
import xyz.nekobyte.nekobox.ktx.applyDefaultValues

/** Lists of proxies live on the Proxies screen, which shows them alone; Home and Groups leave them out. */
@RunWith(AndroidJUnit4::class)
class ProxiesScreenDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val serversName = "Proxies test servers"
    private val listName = "Proxies test residential"
    private val groups = ArrayList<Long>()
    private var savedGroup = 0L
    private var savedList = 0L
    private var savedExits: String? = null
    private var savedFolds: String? = null
    private var savedSelected = 0L
    private var savedFavorites: String? = null
    private var savedPicks: String? = null
    private var savedRecentsOn = true
    private var savedSections: Boolean? = null
    private val savedLayouts = HashMap<String, String?>()

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        savedGroup = DataStore.selectedGroup
        savedList = DataStore.selectedProxyList
        savedExits = DataStore.configurationStore.getString(Key.PROXY_EXITS)
        savedFolds = DataStore.configurationStore.getString(Key.FOLDED_SECTIONS)
        for (key in listOf(Key.GROUP_LAYOUT_MODE, Key.FAVORITES_LAYOUT_MODE)) savedLayouts[key] = DataStore.configurationStore.getString(key)
        savedSelected = DataStore.selectedProxy
        savedFavorites = DataStore.configurationStore.getString(Key.FAVORITE_PROFILES)
        savedPicks = DataStore.configurationStore.getString(Key.RECENT_PICKS)
        savedRecentsOn = DataStore.recentsOn
        savedSections = DataStore.configurationStore.getBoolean(Key.PROFILE_SECTIONS)
        groups += group(serversName, GroupType.BASIC, "192.0.2.10")
        groups += group(listName, GroupType.PROXIES, "198.51.100.7", "198.51.100.8")
        // A checked proxy shows the address it leaves from.
        val first = ProfileDatabase.proxyDao.getByGroup(groups[1]).first { it.requireBean().serverAddress == "198.51.100.7" }
        DataStore.rememberProxyExits(mapOf(first.id to "203.0.113.77"))
    }

    private fun group(name: String, type: Int, vararg servers: String): Long = ProfileDatabase.groupDao.createGroup(
        ProxyGroup(name = name, type = type, userOrder = 1_000_000L + groups.size),
    ).also { id ->
        for (server in servers) {
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = id).putBean(
                    SOCKSBean().applyDefaultValues().apply {
                        serverAddress = server
                        serverPort = 1080
                        username = "user"
                        password = "pw"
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
        DataStore.selectedProxyList = savedList
        DataStore.configurationStore.putString(Key.PROXY_EXITS, savedExits.orEmpty())
        DataStore.configurationStore.putString(Key.FOLDED_SECTIONS, savedFolds.orEmpty())
        DataStore.selectedProxy = savedSelected
        DataStore.recentsOn = savedRecentsOn
        DataStore.configurationStore.putBoolean(Key.PROFILE_SECTIONS, savedSections)
        DataStore.configurationStore.putString(Key.FAVORITE_PROFILES, savedFavorites.orEmpty())
        DataStore.configurationStore.putString(Key.RECENT_PICKS, savedPicks.orEmpty())
        for ((key, value) in savedLayouts) if (value == null) DataStore.configurationStore.remove(key) else DataStore.configurationStore.putString(key, value)
        runBlocking { DataStore.configurationStore.awaitWrites() }
    }

    /**
     * Favorites' ⋮ holds a layout of its own, on Home and on the Proxies screen alike: picked there it leaves the other
     * tabs as they are, and their layout leaves Favorites as it is. A screen kept in the background follows on return.
     */
    @Test
    fun favoritesKeepsALayoutOfItsOwn_onHomeAndTheProxiesScreen() {
        val server = ProfileDatabase.proxyDao.getByGroup(groups[0]).first()
        DataStore.updateFavoriteProfiles { it + server.id }
        DataStore.groupLayoutMode = GroupLayout.TWO_COLUMNS
        DataStore.configurationStore.remove(Key.FAVORITES_LAYOUT_MODE)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            lateinit var home: ConfigurationFragment
            lateinit var proxies: ConfigurationFragment
            // The Proxies screen is built first, on Favorites, and stays in the background as a visit leaves it.
            scenario.onActivity { activity ->
                home = activity.currentScreen() as ConfigurationFragment
                activity.show(Destination.Proxies)
            }
            settle()
            scenario.onActivity { activity ->
                proxies = activity.currentScreen() as ConfigurationFragment
                assertTrue(proxies.showGroup(FAVORITES_GROUP_ID))
            }
            settle()
            assertEquals("Favorites shows the tabs' layout until it has its own", GroupLayout.TWO_COLUMNS, layoutOf(proxies, FAVORITES_GROUP_ID))
            scenario.onActivity { activity -> activity.show(Destination.Home) }
            settle()
            scenario.onActivity { assertTrue(home.showGroup(FAVORITES_GROUP_ID)) }
            settle()
            openMenu(context.getString(R.string.favorites_layout))
            assertFalse("Favorites has no order to sort", shown(context.getString(R.string.group_order_origin)))
            assertFalse("nor sections", shown(context.getString(R.string.profile_sections)))
            compose.onNode(hasText(context.getString(R.string.layout_double_column)) and isSelected()).assertExists()
            pick(context.getString(R.string.layout_compact))
            assertEquals(GroupLayout.COMPACT, layoutOf(home, FAVORITES_GROUP_ID))
            assertEquals(GroupLayout.TWO_COLUMNS, DataStore.groupLayoutMode)
            // The servers' tab keeps its layout and its own menu; changing it leaves Favorites alone.
            scenario.onActivity { assertTrue(home.showGroup(groups[0])) }
            settle()
            assertEquals(GroupLayout.TWO_COLUMNS, layoutOf(home, groups[0]))
            openMenu(context.getString(R.string.sort_and_layout))
            assertTrue(shown(context.getString(R.string.group_order_origin)))
            compose.onNode(hasText(context.getString(R.string.layout_double_column)) and isSelected()).assertExists()
            pick(context.getString(R.string.layout_single_column))
            assertEquals(GroupLayout.CARDS, layoutOf(home, groups[0]))
            assertEquals(GroupLayout.COMPACT, layoutOf(home, FAVORITES_GROUP_ID))
            // Back on Favorites, its menu marks its own layout, not the last of the three.
            scenario.onActivity { assertTrue(home.showGroup(FAVORITES_GROUP_ID)) }
            settle()
            openMenu(context.getString(R.string.favorites_layout))
            compose.onNode(hasText(context.getString(R.string.layout_compact)) and isSelected()).assertExists()
            compose.onNode(hasText(context.getString(R.string.layout_double_column)) and isSelected()).assertDoesNotExist()
            instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            settle()
            // Back on the kept Proxies screen, Favorites shows its own layout.
            scenario.onActivity { activity -> activity.show(Destination.Proxies) }
            settle()
            assertEquals(GroupLayout.COMPACT, layoutOf(proxies, FAVORITES_GROUP_ID))
        }
    }

    // Opens the screen's ⋮ and in it [part].
    private fun openMenu(part: String) {
        compose.onShownNode(hasTestTag(HOME_MENU)).performClick()
        compose.onNodeWithText(part).performClick()
        compose.waitForIdle()
    }

    private fun pick(entry: String) {
        compose.onNodeWithText(entry).performClick()
        settle()
    }

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    // The layout [screen]'s page for [groupId] shows.
    private fun layoutOf(screen: ConfigurationFragment, groupId: Long): Int {
        var layout = -1
        instrumentation.runOnMainSync { layout = screen.pageOf(groupId)!!.layout }
        return layout
    }

    // The section titles and the profile names on [screen]'s open page, in order.
    private fun titles(screen: ConfigurationFragment) = rows(screen).filterIsInstance<HeaderRow>().map { it.title }

    private fun names(screen: ConfigurationFragment) = rows(screen).filterIsInstance<ProfileRow>().map { it.name }

    private fun rows(screen: ConfigurationFragment): List<PageRow> {
        var rows = emptyList<PageRow>()
        instrumentation.runOnMainSync { rows = screen.currentPage()!!.rows }
        return rows
    }

    // A card or a header, by what it shows or says.
    private fun card(name: String) = hasTestTag(PROFILE_ROW) and hasText(name)

    private fun header(title: String) = hasTestTag(PROFILE_SECTION) and hasContentDescription("$title, ", substring = true)

    @Test
    fun homeNestsMultipleExitsAndAJumpOpensBothFolds() {
        val list = group("Country exits", GroupType.BASIC)
        groups += list
        val bypassTitle = "🇩🇪 | Bypass"
        val bypass = (1..3).map { "$bypassTitle № $it" }
        val exits = listOf("🇩🇪 Berlin 1", "🇯🇵 Tokyo", "🇩🇪 Berlin 2", "🇩🇪 Berlin 3") + bypass + "Office"
        val ids = exits.mapIndexed { index, label ->
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = list, userOrder = index.toLong()).putBean(
                    SOCKSBean().applyDefaultValues().apply {
                        name = label
                        serverAddress = "192.0.2.${index + 1}"
                        serverPort = 1080
                    },
                ),
            )
        }
        DataStore.groupLayoutMode = GroupLayout.TWO_COLUMNS
        DataStore.selectedGroup = list
        DataStore.selectedProxy = ids[1]
        DataStore.recentsOn = false
        DataStore.profileSections = true
        val unrelated = "$list\t+ country:de"
        DataStore.updateFoldedSections { it + "$list\t" + unrelated }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            lateinit var home: ConfigurationFragment
            scenario.onActivity {
                home = it.currentScreen() as ConfigurationFragment
                assertTrue(home.showGroup(list))
            }
            settle()
            val countries = context.getString(R.string.profile_section_countries)
            val germany = ProfileWords.countryLabel("de")
            val child = header(germany.substringAfter(' '))
            val other = context.getString(R.string.profile_section_other)
            assertEquals(listOf(countries, germany, bypassTitle, other), titles(home))
            assertEquals(listOf(4, 3, 3, 1), rows(home).filterIsInstance<HeaderRow>().map { it.count })
            assertEquals(listOf(exits[1]) + bypass, names(home))
            assertFalse("$list\t" in DataStore.foldedSections)
            scenario.onActivity {
                val page = home.currentPage()!!
                page.scrollToProfile(ids[1])
                assertEquals(page.indexOf(ids[1]), page.scrollRequest!!.index)
            }
            compose.onShownNode(hasTestTag(PROFILE_LIST)).performScrollToNode(child)
            compose.onNode(child).performClick()
            compose.waitForIdle()
            val opened = listOf(exits[0], exits[2], exits[3], exits[1]) + bypass
            assertEquals(opened, names(home))
            val cards = rows(home).filterIsInstance<ProfileRow>()
            assertEquals(cards.first().sectionKey, cards[2].sectionKey)
            assertFalse(cards.first().sectionKey == cards[3].sectionKey)
            fun top(name: String) = compose.onNode(card(name)).fetchSemanticsNode().boundsInWindow.top
            assertTrue(top(exits[1]) > top(exits[3]))
            compose.onNode(child).performClick()
            compose.waitForIdle()
            compose.onShownNode(hasTestTag(PROFILE_LIST)).performScrollToNode(header(countries))
            compose.onNode(header(countries)).performClick()
            compose.waitForIdle()
            assertEquals(listOf(countries, bypassTitle, other), titles(home))
            assertEquals(bypass, names(home))
            scenario.onActivity { home.currentPage()!!.scrollToProfile(ids[2]) }
            compose.waitForIdle()
            assertEquals(opened, names(home))
            assertTrue(unrelated in DataStore.foldedSections)
            scenario.onActivity { home.currentPage()!!.rebuild() }
            assertEquals(opened, names(home))
            scenario.onActivity {
                DataStore.profileSections = false
                home.currentPage()!!.rebuild()
            }
            assertEquals(exits, names(home))
            assertTrue(titles(home).isEmpty())
        }
    }

    /**
     * A pick leads its list under Recent, and stays in its place below too; a star brings Favorites to the Proxies
     * screen; turning Recent off drops the fold and forgets the picks.
     */
    @Test
    fun aPickLeadsTheListUnderRecent_andAStarBringsFavoritesHere() {
        val name = "Proxies test recent"
        val list = group(name, GroupType.PROXIES, "198.51.100.11", "198.51.100.12", "198.51.100.13", "198.51.100.14", "198.51.100.15")
        groups += list
        DataStore.turnRecents(true)
        val picked = ProfileDatabase.proxyDao.getByGroup(list).first { it.requireBean().serverAddress == "198.51.100.13" }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            scenario.onActivity { activity -> activity.show(Destination.Proxies) }
            settle()
            lateinit var screen: ConfigurationFragment
            scenario.onActivity { activity ->
                screen = activity.currentScreen() as ConfigurationFragment
                assertTrue(screen.showGroup(list))
            }
            settle()
            assertFalse("nothing picked yet: ${titles(screen)}", context.getString(R.string.recent) in titles(screen))
            compose.onNode(card(picked.displayName())).performClick()
            settle()
            // The rest of a list without sections goes under All, so it does not read as Recent's.
            assertEquals(listOf(context.getString(R.string.recent), context.getString(R.string.recent_all)), titles(screen))
            assertEquals("the pick leads, and keeps its place: ${names(screen)}", listOf(picked.displayName()), names(screen).take(1))
            assertEquals(2, names(screen).count { it == picked.displayName() })
            assertEquals(listOf(picked.id), DataStore.recentPicks[list])

            DataStore.updateFavoriteProfiles { it + picked.id }
            runBlocking {
                GroupManager.postReload(FAVORITES_GROUP_ID)
                ProfileManager.postUpdate(picked.id, noTraffic = true)
            }
            settle()
            assertEquals("Favorites joins the Proxies screen", context.getString(R.string.favorites), tabs(screen).first())
            val stars = rows(screen).filterIsInstance<ProfileRow>().filter { it.name == picked.displayName() }.map { it.favorite }
            assertEquals("a star wherever the favorite shows", listOf(true, true), stars)
            assertEquals(2, compose.onAllNodesWithTag(PROFILE_FAVORITE, useUnmergedTree = true).fetchSemanticsNodes().size)

            // All folds like a section, and a jump to a profile under it opens it again.
            val other = ProfileDatabase.proxyDao.getByGroup(list).first { it.requireBean().serverAddress == "198.51.100.15" }
            compose.onNode(header(context.getString(R.string.recent_all))).performClick()
            settle()
            assertFalse("All folds: ${names(screen)}", other.displayName() in names(screen))
            instrumentation.runOnMainSync { screen.currentPage()!!.scrollToProfile(other.id) }
            settle()
            assertTrue("a jump opens All: ${names(screen)}", other.displayName() in names(screen))

            compose.onShownNode(hasTestTag(HOME_MENU)).performClick()
            compose.onNodeWithText(context.getString(R.string.recents_turn_off)).performClick()
            settle()
            assertFalse(context.getString(R.string.recent) in titles(screen))
            assertTrue(DataStore.recentPicks.isEmpty())
        }
    }

    // The rule's clock drives Compose: what the test changed shows once it has caught up.
    private fun settle() {
        // The rule's clock drives Compose: the shell shows a screen once it has caught up.
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        SystemClock.sleep(1_500)
        compose.waitForIdle()
    }

    private fun tabs(screen: ConfigurationFragment): List<String> {
        var names = emptyList<String>()
        instrumentation.runOnMainSync { names = screen.tabNames }
        return names
    }

    @Test
    fun theProxiesScreenShowsOnlyProxyListsAndHomeNone() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            lateinit var home: ConfigurationFragment
            scenario.onActivity { home = it.currentScreen() as ConfigurationFragment }
            assertTrue("Home shows the servers", serversName in tabs(home))
            assertFalse("Home leaves the proxy list out", listName in tabs(home))
            scenario.onActivity { it.show(Destination.Proxies) }
            settle()
            lateinit var proxies: ConfigurationFragment
            scenario.onActivity { proxies = it.currentScreen() as ConfigurationFragment }
            assertTrue(proxies.proxies)
            assertEquals(listOf(listName), tabs(proxies).filter { it.startsWith("Proxies test") })
            assertFalse(serversName in tabs(proxies))
            scenario.onActivity { assertTrue(proxies.showGroup(groups[1])) }
            settle()
            // Home stays under it with a bar of its own: this screen's names it, and a screen with a list shows no empty state.
            compose.onShownNode(hasText(context.getString(R.string.menu_proxies)))
            assertEquals(0, compose.countShown(hasTestTag(HOME_EMPTY)))
            scenario.onActivity { activity ->
                val proxies = activity.currentScreen() as ConfigurationFragment
                val rows = proxies.currentPage()!!.rows.filterIsInstance<ProfileRow>()
                assertTrue("a checked proxy names its exit: ${rows.map { it.details }}", rows.any { context.getString(R.string.proxies_exit, "203.0.113.77") in it.details })
            }
            // Proxy rows keep Connect and Use as exit under ⋮, in any layout: no card buttons.
            compose.onShownNode(hasTestTag(PROFILE_MORE))
            assertEquals(0, compose.countShown(hasContentDescription(context.getString(R.string.edit))))
            scenario.onActivity { activity ->
                activity.show(Destination.Groups)
                activity.supportFragmentManager.executePendingTransactions()
            }
            settle()
            // A row reads out its name first.
            fun group(name: String) = hasTestTag(GROUP_ROW) and hasContentDescription("$name. ", substring = true)
            // A lazy list composes only the rows in view: it scrolls to the row once a read has brought it.
            val listed = SystemClock.uptimeMillis() + 10_000
            while (runCatching { compose.onNodeWithTag(GROUP_LIST).performScrollToNode(group(serversName)) }.isFailure) {
                check(SystemClock.uptimeMillis() < listed) { "the group never showed" }
                Thread.sleep(200)
            }
            compose.onNode(group(serversName)).assertExists()
            // The list's rows are keyed by group id, so its keys tell what it holds, in view or not.
            val indexOf = compose.onNodeWithTag(GROUP_LIST).fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
            assertTrue("the servers are listed", indexOf(groups[0]) >= 0)
            assertEquals("Groups leaves the proxy list out", -1, indexOf(groups[1]))
        }
    }

    /**
     * Mullvad's list opens by country, then city, as Mullvad's app does; a lone city opens with its country. 280
     * servers, each with an exit on record, and each fold still answers at once.
     */
    @Test
    fun mullvadsListOpensByCountryThenCity_andFoldsAtOnce() {
        val servers = JSONArray()
        for ((c, country) in listOf("se", "al", "de", "fr", "gb", "nl", "no", "pl", "ro", "us").withIndex()) {
            // Albania has one city; the others three, of ten servers each. City codes are letters, as Mullvad's are.
            val letter = 'a' + c
            val cities = if (country == "al") listOf("tia" to "Tirana") else listOf("${letter}a" to "Alpha$c", "${letter}b" to "Bravo$c", "${letter}c" to "Charlie$c")
            for ((city, name) in cities) {
                for (n in 1..10) {
                    val number = "%03d".format(n)
                    servers.put(
                        JSONObject().put("country_code", country).put("city_code", city).put("city_name", name).put("active", true)
                            .put("socks_name", "$country-$city-wg-socks5-$number.relays.mullvad.net").put("socks_port", 1080).put("pubkey", ""),
                    )
                }
            }
        }
        val parsed = MullvadRelays.parse(servers.toString())
        assertEquals(280, parsed.relays.size)
        // A list of the test's own: sync without one would fill, and the teardown delete, a Mullvad list already there.
        val list = ProfileDatabase.groupDao.createGroup(
            ProxyGroup(name = "Proxies test Mullvad", type = GroupType.PROXIES, subscription = MullvadRelays.subscription(null), userOrder = 1_000_000L + groups.size),
        )
        groups += list
        runBlocking { MullvadRelays.sync(list, parsed) }
        DataStore.rememberProxyExits(ProfileDatabase.proxyDao.getByGroup(list).associate { it.id to "2001:db8::${it.id}" })
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settle()
            scenario.onActivity { activity -> activity.show(Destination.Proxies) }
            settle()
            lateinit var screen: ConfigurationFragment
            scenario.onActivity { activity ->
                screen = activity.currentScreen() as ConfigurationFragment
                assertTrue(screen.showGroup(list))
            }
            settle()
            fun texts() = rows(screen).map { if (it is HeaderRow) it.title else (it as ProfileRow).name } +
                rows(screen).filterIsInstance<ProfileRow>().flatMap { listOfNotNull(it.type, it.details.ifEmpty { null }) }
            fun tap(title: String) {
                // A header reads its title without the flag; the grid composes only what is near the screen: scrolled to it
                // first.
                val node = header(rows(screen).filterIsInstance<HeaderRow>().first { it.title == title }.spoken)
                compose.onShownNode(hasTestTag(PROFILE_LIST)).performScrollToNode(node)
                compose.waitForIdle()
                val before = rows(screen).size
                val started = SystemClock.uptimeMillis()
                compose.onNode(node).performClick()
                // The whole fold: its click and the rows it shows, composed.
                compose.waitUntil(5_000) { rows(screen).size != before }
                compose.waitForIdle()
                val took = SystemClock.uptimeMillis() - started
                assertTrue("folding $title took $took ms", took < 500)
                settle()
            }
            // Countries start folded.
            assertTrue("${texts()}", texts().containsAll(listOf("\uD83C\uDDF8\uD83C\uDDEA Sweden", "\uD83C\uDDE6\uD83C\uDDF1 Albania")))
            assertFalse("001" in texts())
            tap("\uD83C\uDDE6\uD83C\uDDF1 Albania")
            assertTrue("a lone city opens with its country: ${texts()}", texts().containsAll(listOf("Tirana", "001", "002")))
            tap("\uD83C\uDDE6\uD83C\uDDF1 Albania")
            assertFalse("Tirana" in texts())
            tap("\uD83C\uDDF8\uD83C\uDDEA Sweden")
            assertTrue(texts().containsAll(listOf("Alpha0", "Bravo0", "Charlie0")))
            assertFalse("cities start folded", "001" in texts())
            tap("Bravo0")
            assertTrue(texts().containsAll(listOf("001", "002")))
            // The server rows leave the country, city and protocol to the headers: no SOCKS5, no exit line.
            assertFalse(texts().any { it == "SOCKS5" || it.startsWith("exit ") })
            // A pick leads the list under Recent, named whole: no country or city stands above it there.
            val relay = hasTestTag(PROFILE_ROW) and hasContentDescription("001", substring = true)
            compose.onShownNode(hasTestTag(PROFILE_LIST)).performScrollToNode(relay)
            compose.onNode(relay).performClick()
            settle()
            assertEquals(context.getString(R.string.recent), titles(screen).first())
            assertEquals("\uD83C\uDDF8\uD83C\uDDEA Bravo0 001", names(screen).first())
        }
    }
}
