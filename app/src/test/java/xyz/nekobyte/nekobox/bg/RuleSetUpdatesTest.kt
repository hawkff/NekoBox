package xyz.nekobyte.nekobox.bg

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import java.io.IOException
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RuleSetUpdatesTest {
    @get:Rule val folder = TemporaryFolder()

    private val file by lazy {
        folder.root.resolve(RuleSetUpdates.GEOSITE).apply {
            writeText("old")
            setLastModified(1)
        }
    }
    private val version by lazy { RuleSetUpdates.versionFile(file) }
    private val fetched = mutableListOf<String>()

    @Before
    fun setUp() = ConfigBuilderTestEnv.reset()

    private fun install(scheduled: Boolean = true, verify: (Boolean, String, String, String) -> Unit = { _, _, _, _ -> }) = runBlocking(Dispatchers.IO) {
        RuleSetUpdates.install(file, scheduled, verify) { url, to, _ ->
            fetched += url
            to.writeText(if (url.startsWith("https://api.github.com/")) RELEASE else "new")
        }
    }

    @Test
    fun aNewReleaseReplacesTheFileOnceItIsChecked() {
        version.writeText("1")
        runBlocking(Dispatchers.IO) { ProfileDatabase.rulesDao.createRule(RuleEntity(name = "off", enabled = false, domains = "geosite:cn\ndomain:example.org", ip = "geoip:ru")) }
        var lists = ""
        assertTrue(
            install { site, fresh, current, used ->
                assertTrue(site)
                assertEquals(listOf("new", "old"), listOf(java.io.File(fresh).readText(), java.io.File(current).readText()))
                lists = used
            },
        )
        assertEquals("cn", lists)
        assertEquals(listOf("new", "2"), listOf(file.readText(), version.readText()))
        assertEquals(listOf("https://api.github.com/repos/SagerNet/sing-geosite/releases/latest", "https://example.org/geosite.db"), fetched)
        assertEquals(setOf(file.name, version.name), folder.root.list()!!.toSet())
    }

    @Test
    fun aRefusedFileLeavesTheOldOne() {
        version.writeText("1")
        assertTrue(runCatching { install { _, _, _, _ -> throw IOException("lacks a list") } }.exceptionOrNull() is IOException)
        assertEquals(listOf("old", "1"), listOf(file.readText(), version.readText()))
        assertEquals(setOf(file.name, version.name), folder.root.list()!!.toSet())
    }

    @Test
    fun theSameReleaseIsNotFetchedAgainAndCountsAsChecked() {
        version.writeText("2")
        version.setLastModified(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(8))
        assertTrue(RuleSetUpdates.due(file))
        assertFalse(install())
        assertEquals(1, fetched.size)
        assertFalse(RuleSetUpdates.due(file))
    }

    @Test
    fun aFileImportedByHandIsNeverDue() {
        version.writeText(RuleSetUpdates.IMPORTED)
        version.setLastModified(1)
        assertFalse(RuleSetUpdates.due(file))
        version.writeText("1")
        version.setLastModified(1)
        assertTrue(RuleSetUpdates.due(file))
    }

    @Test
    fun anImportMadeDuringTheDownloadStays() {
        for (scheduled in listOf(true, false)) {
            version.writeText("1")
            val picked = folder.newFile().apply { writeText("mine") }
            assertFalse(install(scheduled) { _, _, _, _ -> RuleSetUpdates.place(file, picked, RuleSetUpdates.IMPORTED) })
        }
        assertEquals(listOf("mine", RuleSetUpdates.IMPORTED), listOf(file.readText(), version.readText()))
        fetched.clear()
        assertFalse(install())
        assertEquals(emptyList<String>(), fetched)
        // By hand, the user asks for the provider's file.
        assertTrue(install(scheduled = false))
        assertEquals("new", file.readText())
    }

    @Test
    fun byHandOnlyEnabledRulesHoldAProviderBack() {
        runBlocking(Dispatchers.IO) {
            ProfileDatabase.rulesDao.createRule(RuleEntity(name = "off", enabled = false, domains = "geosite:cn"))
            ProfileDatabase.rulesDao.createRule(RuleEntity(name = "on", enabled = true, domains = "geosite:google"))
        }
        val used = mutableListOf<String>()
        for (scheduled in listOf(false, true)) {
            version.writeText("1")
            install(scheduled) { _, _, _, lists -> used += lists.lines().sorted().joinToString() }
        }
        assertEquals(listOf("google", "cn, google"), used)
    }

    @Test
    fun onlyLeftoversAreCleanedUp() {
        version.writeText("1")
        val mine = folder.newFile("rule-set-ru.db")
        val left = folder.newFile("rule-set-123.tmp")
        val running = folder.newFile("rule-set-456.tmp")
        val note = RuleSetUpdates.versionFile(mine).apply { writeText(RuleSetUpdates.IMPORTED) }
        for (old in listOf(mine, note, left)) old.setLastModified(1)
        install()
        assertEquals(listOf(true, true, false, true), listOf(mine, note, left, running).map { it.exists() })
    }

    @Test
    fun anImportCutShortIsNotTakenForAProvidersFile() {
        version.writeText("1")
        version.setLastModified(1)
        assertTrue(runCatching { RuleSetUpdates.place(file, folder.root.resolve("gone"), "2") }.isFailure)
        assertEquals("1", version.readText())
        assertTrue(runCatching { RuleSetUpdates.place(file, folder.root.resolve("gone"), RuleSetUpdates.IMPORTED) }.isFailure)
        assertFalse(RuleSetUpdates.due(file))
    }

    @Test
    fun aRefusedReleaseWaitsAWeek() {
        version.writeText("1")
        version.setLastModified(1)
        runCatching { install { _, _, _, _ -> throw IOException("lacks a list") } }
        assertFalse(RuleSetUpdates.due(file))
        assertTrue(RuleSetUpdates.due(file, System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)))
    }

    @Test
    fun aRefusalOfTheJobDoesNotStopAnUpdateByHand() {
        version.writeText("1")
        assertTrue(install(scheduled = false) { _, _, _, _ -> version.setLastModified(System.currentTimeMillis() + 5_000) })
        assertEquals("new", file.readText())
    }

    @Test
    fun aFullCustomConfigsListsCount() {
        runBlocking(Dispatchers.IO) {
            val profile = ProxyEntity(groupId = 1).putBean(
                ConfigBean().apply {
                    initializeDefaultValues()
                    config = """{"route":{"rule_set":["geosite:mine"]}}"""
                },
            )
            DataStore.selectedProxy = ProfileDatabase.proxyDao.addProxy(profile)
        }
        version.writeText("1")
        var used = ""
        install(scheduled = false) { _, _, _, lists -> used = lists }
        assertEquals("mine", used)
    }

    @Test
    fun aFileOfUnknownOriginIsLeftAlone() {
        val old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(8)
        assertFalse(RuleSetUpdates.due(file))
        version.writeText("1")
        version.setLastModified(old)
        assertTrue(RuleSetUpdates.due(file))
        file.setLastModified(old + TimeUnit.DAYS.toMillis(1))
        assertFalse(RuleSetUpdates.due(file))
        assertTrue(RuleSetUpdates.due(folder.root.resolve(RuleSetUpdates.GEOIP)))
    }

    @Test
    fun aCustomProviderUsesItsOwnAddress() {
        DataStore.rulesProvider = 4
        DataStore.rulesGeositeUrl = "https://example.net/mine.db"
        assertTrue(install())
        assertEquals(listOf("https://example.net/mine.db"), fetched)
    }

    @Test
    fun packedReleasesAndListsInStoredProfilesAreFound() {
        val packed = RuleSetUpdates.latest(JSONObject(RELEASE.replace("\"geosite.db\"", "\"geosite.db.xz\"")), RuleSetUpdates.GEOSITE)
        assertTrue(packed.packed)
        assertEquals("cn\ncategory-ads-all\ngeolocation-!cn", RuleSetUpdates.listsIn("geosite", listOf("""{"domains":"geosite:cn\ngeosite:category-ads-all","ip":"geoip:ru"}""", null, "geosite:geolocation-!cn,geosite:cn")))
    }

    private companion object {
        const val RELEASE = """{"tag_name":"2","assets":[{"name":"geosite.db","browser_download_url":"https://example.org/geosite.db"}]}"""
    }
}
