package xyz.nekobyte.nekobox.database

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Action
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.FakeTailcatTools
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIngest
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.utils.PackageCache

/** Tailcat app lists are checked and written in one step, and Add to apps never writes back an older profile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProfileManagerTailcatTest {
    // Fictional, from the address alphabet.
    private val address = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
    private val originalRunner = TailcatTools.runner
    private var groupId = 0L

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        TailcatTools.runner = FakeTailcatTools()
        PackageCache.packageMap = mapOf("test.ssh" to 10001, "test.term" to 10003, "test.shared" to 10001)
        PackageCache.installedApps = emptyMap()
        groupId = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
    }

    @After
    fun tearDown() {
        TailcatTools.runner = originalRunner
    }

    private fun bean(vararg apps: String) = TailcatBean().apply {
        name = "Mac"
        this.address = this@ProfileManagerTailcatTest.address
        this.apps = apps.toList()
        clientPrivateKey = "privkey:" + "1".repeat(64)
        initializeDefaultValues()
    }

    private fun stored(id: Long) = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id)!!.requireBean() as TailcatBean }

    // A write approved for a profile in one group is not written over the same settings in another group.
    @Test
    fun anApprovedWriteChecksTheGroupToo() {
        val mac = runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, bean("test.ssh")) }
        val shown = stored(mac.id).digest()
        val other = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        fun write(group: Long) = runBlocking(Dispatchers.IO) { ProfileManager.updateTailcatIfUnchanged(mac.id, shown, stored(mac.id).apply { apps = listOf("test.term") }, group) }
        assertFalse(write(other))
        assertEquals(listOf("test.ssh"), stored(mac.id).apps)
        assertTrue(write(groupId))
        assertEquals(listOf("test.term"), stored(mac.id).apps)
    }

    // An app another profile owns is refused by that profile's label: a name that repeats its address stays hidden.
    @Test
    fun anAppConflictNamesTheOwnerByItsLabel() {
        val owner = runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, bean("test.ssh").apply { name = address }) }
        val refusal = runCatching { runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, bean("test.ssh").apply { name = "Office" }) } }.exceptionOrNull()
        assertTrue(refusal is TailcatIngest.Refused)
        assertTrue(refusal!!.message!!.contains("#${owner.id}"))
        assertFalse(refusal.message!!.contains(address))
    }

    // A removal confirmed for one Tailcat profile deletes only that profile as it was shown.
    @Test
    fun aConfirmedRemovalDeletesOnlyTheProfileAsShown() {
        fun exists(id: Long) = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id) } != null
        fun remove(id: Long, digest: ByteArray, group: Long = groupId) = runBlocking(Dispatchers.IO) { ProfileManager.deleteTailcatIfUnchanged(id, group, digest) }
        val mac = runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, bean("test.ssh")) }
        val shown = stored(mac.id).digest()
        // Changed since it was shown: kept.
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.updateBean(mac.id, stored(mac.id).apply { exitNode = true }) }
        assertFalse(remove(mac.id, shown))
        assertTrue(exists(mac.id))
        // Another profile under the id: kept.
        val socks = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = groupId).putBean(SOCKSBean().apply { initializeDefaultValues() })) }
        assertFalse(remove(socks, shown))
        assertTrue(exists(socks))
        // The same settings in another group, as a restore can leave them under the id: kept.
        val other = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        assertFalse(remove(mac.id, stored(mac.id).digest(), other))
        assertTrue(exists(mac.id))
        // As shown: deleted.
        assertTrue(remove(mac.id, stored(mac.id).digest()))
        assertFalse(exists(mac.id))
    }

    // Two saves at once with one app: the second sees the first's list.
    @Test
    fun twoSavesAtOnceStoreAnAppOnce() {
        val results = runBlocking(Dispatchers.IO) {
            List(2) { async(Dispatchers.Default) { runCatching { ProfileManager.createProfile(groupId, bean("test.term")) } } }.awaitAll()
        }
        assertEquals(1, results.count { it.isSuccess })
        assertTrue(results.single { it.isFailure }.exceptionOrNull() is TailcatIngest.Refused)
        assertEquals(1, ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILCAT) }.size)
    }

    // An update checks the trimmed list it stores, not the text it was given.
    @Test
    fun anUpdateWithAPaddedPackageOfAnotherProfileIsRefused() {
        runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, bean("test.ssh")) }
        val office = runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, bean("test.term").apply { name = "Office" }) }
        val padded = stored(office.id).apply { apps = listOf("test.term", " test.shared ") }
        assertTrue(runCatching { runBlocking(Dispatchers.IO) { ProfileManager.updateBean(office.id, padded) } }.exceptionOrNull() is TailcatIngest.Refused)
        assertEquals(listOf("test.term"), stored(office.id).apps)
    }

    // A batch (an import) is checked too: against the stored lists and among its own profiles.
    @Test
    fun aBatchWithAnAppListedTwiceIsRefusedWhole() {
        fun ids() = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILCAT) }
        val inBatch = runCatching { runBlocking(Dispatchers.IO) { ProfileManager.createProfiles(groupId, listOf(bean("test.ssh"), bean("test.shared"))) } }
        assertTrue(inBatch.exceptionOrNull() is TailcatIngest.Refused)
        assertTrue(ids().isEmpty())
        runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, bean("test.ssh")) }
        val againstStored = runCatching { runBlocking(Dispatchers.IO) { ProfileManager.createProfiles(groupId, listOf(bean("test.shared"))) } }
        assertTrue(againstStored.exceptionOrNull() is TailcatIngest.Refused)
        runBlocking(Dispatchers.IO) { ProfileManager.createProfiles(groupId, listOf(bean("test.term"), bean())) }
        assertEquals(3, ids().size)
    }

    @Test
    fun addToAppsWritesOnlyTheAppsIntoTheProfileAsStored() {
        val mac = runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, bean("test.ssh")) }
        val approved = stored(mac.id)
        assertTrue(runBlocking(Dispatchers.IO) { ProfileManager.addTailcatApps(mac.id, approved, listOf("test.term")) })
        val after = stored(mac.id)
        assertEquals(listOf("test.ssh", "test.term"), after.apps)
        assertEquals(approved.address, after.address)
        assertEquals(approved.clientPrivateKey, after.clientPrivateKey)
    }

    // A rule is stored only while its target is as the user confirmed it, checked in the rule's write.
    @Test
    fun aRuleIsStoredOnlyWhileItsTargetIsAsConfirmed() {
        val mac = runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, bean("test.ssh")) }
        val confirmed = KryoConverters.serialize(stored(mac.id))
        runBlocking(Dispatchers.IO) { ProfileManager.updateBean(mac.id, stored(mac.id).apply { derpMapUrl = "https://relays.example/map.json" }) }
        val rule = RuleEntity(name = "Through Mac", enabled = true, packages = setOf("test.ssh"), outbound = mac.id)
        assertEquals(ProfileManager.RuleSave.TARGET_CHANGED, runBlocking(Dispatchers.IO) { ProfileManager.saveRuleToExistingTarget(rule, confirmed) })
        assertTrue(ConfigBuilderTestEnv.io { ProfileDatabase.rulesDao.allRules() }.isEmpty())
        assertEquals(ProfileManager.RuleSave.STORED, runBlocking(Dispatchers.IO) { ProfileManager.saveRuleToExistingTarget(rule, KryoConverters.serialize(stored(mac.id))) })
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.deleteByIds(listOf(mac.id)) }
        assertEquals(ProfileManager.RuleSave.TARGET_GONE, runBlocking(Dispatchers.IO) { ProfileManager.saveRuleToExistingTarget(rule.copy(id = 0L)) })
        assertEquals(1, ConfigBuilderTestEnv.io { ProfileDatabase.rulesDao.allRules() }.size)
    }

    // A refresh moved the profile to another computer and cleared its grants while the refusal showed: nothing older
    // comes back, and the caller asks again.
    @Test
    fun addToAppsRefusesAProfileThatChangedMeanwhile() {
        val mac = runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, bean("test.ssh")) }
        val approved = stored(mac.id)
        val refreshed = approved.clone().apply {
            address = "tcEXAMPLEonlyNOTaREALaddress" + "Another0123456789_-".repeat(3)
            dropGrants()
        }
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.updateBean(mac.id, refreshed) }
        val before = KryoConverters.serialize(stored(mac.id))
        assertFalse(runBlocking(Dispatchers.IO) { ProfileManager.addTailcatApps(mac.id, approved, listOf("test.term")) })
        assertArrayEquals(before, KryoConverters.serialize(stored(mac.id)))
        // A grant revoked meanwhile stays revoked too.
        val revoked = stored(mac.id).clone().apply { address = approved.address }
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.updateBean(mac.id, revoked) }
        assertFalse(runBlocking(Dispatchers.IO) { ProfileManager.addTailcatApps(mac.id, approved, listOf("test.term")) })
        assertEquals(emptyList<String>(), stored(mac.id).apps)
    }

    // An editor's save that removes an app tells the service, which drops its permit; another profile's save says nothing.
    @Test
    fun removingAnAppWhileConnectedTellsTheService() {
        val app = RuntimeEnvironment.getApplication()
        fun told() = shadowOf(app).broadcastIntents.count { it.action == Action.TAILCAT_CHANGED }
        val mac = runBlocking(Dispatchers.IO) { ProfileManager.createProfile(groupId, bean("test.ssh", "test.term")) }
        val socks = runBlocking(Dispatchers.IO) {
            ProfileManager.createProfile(
                groupId,
                SOCKSBean().apply {
                    serverAddress = "192.0.2.1"
                    serverPort = 1080
                    initializeDefaultValues()
                },
            )
        }
        DataStore.serviceState = BaseService.State.Connected
        try {
            val opened = stored(mac.id).digest()
            assertTrue(runBlocking(Dispatchers.IO) { ProfileManager.updateTailcatIfUnchanged(mac.id, opened, stored(mac.id).apply { apps = listOf("test.ssh") }) })
            assertEquals(1, told())
            // A save refused because the profile changed meanwhile writes nothing and says nothing.
            assertFalse(runBlocking(Dispatchers.IO) { ProfileManager.updateTailcatIfUnchanged(mac.id, opened, stored(mac.id).apply { apps = emptyList() }) })
            assertEquals(1, told())
            val edited = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(socks.id)!!.requireBean() as SOCKSBean }.apply { serverPort = 1081 }
            runBlocking(Dispatchers.IO) { ProfileManager.updateBean(socks.id, edited) }
            assertEquals(1, told())
        } finally {
            DataStore.serviceState = BaseService.State.Stopped
        }
    }

    // Deleting a Tailcat profile tells the service, whatever this process last heard of its state (which can be old:
    // the VPN started from Quick Settings while the app was closed): a row, a selection, a group, or a group's profiles.
    // The service decides (BaseServiceTailcatChangeTest).
    @Test
    fun deletingATailcatProfileTellsTheService() {
        val app = RuntimeEnvironment.getApplication()
        fun told() = shadowOf(app).broadcastIntents.count { it.action == Action.TAILCAT_CHANGED }
        fun tailcat(vararg apps: String, group: Long = groupId) = runBlocking(Dispatchers.IO) { ProfileManager.createProfile(group, bean(*apps).apply { name = "Mac ${apps.size}" }) }
        fun group() = ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.createGroup(ProxyGroup()) }
        fun io(block: suspend () -> Unit) = runBlocking(Dispatchers.IO) { block() }
        DataStore.serviceState = BaseService.State.Stopped
        try {
            io { ProfileManager.deleteProfile(groupId, tailcat("test.ssh").id) }
            assertEquals(1, told())
            // Its apps may have been cleared since the VPN started with them.
            io { ProfileManager.deleteProfile(groupId, tailcat().id) }
            assertEquals(2, told())
            // Another profile's deletion says nothing.
            val socks = SOCKSBean().apply {
                serverAddress = "192.0.2.1"
                serverPort = 1080
                initializeDefaultValues()
            }
            io { ProfileManager.deleteProfile(groupId, ProfileManager.createProfile(groupId, socks).id) }
            assertEquals(2, told())
            val selection = listOf(tailcat("test.term"))
            io { ProfileManager.deleteProfiles(selection) }
            assertEquals(3, told())
            val one = group().also { tailcat("test.ssh", group = it) }
            io { GroupManager.deleteGroup(one) {} }
            assertEquals(4, told())
            val two = group().also { tailcat("test.term", group = it) }
            io { GroupManager.deleteGroup(listOf(ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.getById(two)!! })) {} }
            assertEquals(5, told())
            val three = group().also { tailcat("test.ssh", group = it) }
            io { GroupManager.clearGroup(three) }
            assertEquals(6, told())
            assertEquals(0, shadowOf(app).broadcastIntents.count { it.action == Action.RELOAD })
        } finally {
            DataStore.serviceState = BaseService.State.Stopped
        }
    }
}
