package xyz.nekobyte.nekobox.group

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.tailcat.FakeTailcatTools
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.fmt.toUniversalLink
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues

/** A subscription never brings apps or a device key, and keeps a local grant only for the same computer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TailcatSubscriptionTest {
    // Fictional, from the address alphabet.
    private val first = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
    private val second = "tcANOTHERfictionalADDRESS" + "Fictional0123456789_-".repeat(3)
    private val key = "privkey:" + "0123456789abcdef".repeat(4)
    private val originalRunner = TailcatTools.runner
    private val originalSink = Logs.sink
    private lateinit var group: ProxyGroup

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        TailcatTools.runner = FakeTailcatTools()
        Logs.sink = {}
        group = ConfigBuilderTestEnv.io {
            ProxyGroup(
                name = "Subscription #1",
                type = GroupType.SUBSCRIPTION,
                subscription = SubscriptionBean().applyDefaultValues().apply { link = "https://subscription.example/list" },
            ).also { it.id = ProfileDatabase.groupDao.createGroup(it) }
        }
    }

    @After
    fun tearDown() {
        RawUpdater.beforeCommit = {}
        TailcatTools.runner = originalRunner
        Logs.sink = originalSink
    }

    private fun bean(name: String, address: String) = TailcatBean().applyDefaultValues().apply {
        this.name = name
        this.address = address
    }

    private fun update(vararg links: String) = runBlocking(Dispatchers.IO) {
        val stored = ProfileDatabase.groupDao.getById(group.id)!!
        RawUpdater.updateFromContent(stored, stored.subscription!!, links.joinToString("\n"))
        ProfileDatabase.groupDao.getById(group.id)!!.subscription!!.importWarning.orEmpty()
    }

    private fun profiles() = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getByGroup(group.id) }

    @Test
    fun aRefreshKeepsGrantsForTheSameAddressAndDropsThemForANewOne() {
        val id = ConfigBuilderTestEnv.io {
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = group.id, userOrder = 1).putBean(
                    bean("Mac", first).apply {
                        clientPrivateKey = key
                        clientPublicKey = "nodekey:" + "0123456789abcdef".repeat(4).reversed()
                        apps = mutableListOf("com.termux")
                    },
                ),
            )
        }

        update(bean("Mac", first).toUniversalLink())
        val kept = profiles().single()
        assertEquals(id, kept.id)
        assertEquals(key, kept.tailcatBean!!.clientPrivateKey)
        assertEquals(listOf("com.termux"), kept.tailcatBean!!.apps)

        val warning = update(bean("Mac", second).toUniversalLink())
        val moved = profiles().single()
        assertEquals(id, moved.id)
        assertEquals(second, moved.tailcatBean!!.address)
        assertFalse(moved.tailcatBean!!.hasGrants())
        assertEquals("", moved.tailcatBean!!.clientPublicKey)
        assertTrue(warning, warning.contains(app.getString(R.string.tailcat_subscription_grants_dropped, 1)))
    }

    private fun store(address: String, edit: TailcatBean.() -> Unit = {}) = ConfigBuilderTestEnv.io {
        ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group.id, userOrder = 1).putBean(bean("Mac", address).apply(edit)))
    }

    private fun stored(id: Long) = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id)!!.tailcatBean!! }

    @Test
    fun theWrittenRowIsTheMergedBeanCheckedAgain() {
        // A row stored with a public key that does not belong to its key, and custom JSON.
        val id = store(first) {
            clientPrivateKey = key
            clientPublicKey = "nodekey:" + "f".repeat(64)
            customOutboundJson = """{"type":"direct"}"""
            apps = mutableListOf("com.termux")
        }
        update(bean("Mac", first).toUniversalLink())
        val row = stored(id)
        assertEquals(key, row.clientPrivateKey)
        assertEquals("nodekey:" + "0123456789abcdef".repeat(4).reversed(), row.clientPublicKey)
        assertEquals("", row.customOutboundJson)
        assertEquals(listOf("com.termux"), row.apps)
    }

    // The row gains an app once, after the update merged it and before it commits.
    private fun grantOnce(id: Long) {
        var done = false
        RawUpdater.beforeCommit = {
            if (!done) {
                done = true
                val row = ProfileDatabase.proxyDao.getById(id)!!
                ProfileDatabase.proxyDao.updateProxy(row.putBean(row.tailcatBean!!.apply { apps = mutableListOf("com.termux") }))
            }
        }
    }

    @Test
    fun aGrantAddedBeforeTheCommitStaysForTheSameComputer() {
        val id = store(first)
        grantOnce(id)
        update(bean("Mac", first).apply { exitNode = true }.toUniversalLink())
        assertEquals(listOf("com.termux"), stored(id).apps)
        assertTrue(stored(id).exitNode!!)
    }

    @Test
    fun aGrantAddedBeforeTheCommitIsCountedWhenANewAddressRemovesIt() {
        val id = store(first)
        grantOnce(id)
        val warning = update(bean("Mac", second).toUniversalLink())
        assertEquals(second, stored(id).address)
        assertFalse(stored(id).hasGrants())
        assertTrue(warning, warning.contains(app.getString(R.string.tailcat_subscription_grants_dropped, 1)))
    }

    @Test
    fun aSameNamedNodeMatchesOnlyWhenTheComputerOrTheRestOfItsSettingsStayed() {
        val stored = listOf(bean("Mac", first))
        // Another computer with other settings is a new node, though both show server.tailcat.
        assertTrue(RawUpdater.matchBeans(stored, listOf(bean("Mac", second).apply { exitNode = true })).isEmpty())
        // The computer moved, the rest stayed; or the computer stayed and its settings changed.
        assertEquals(mapOf("Mac" to 0), RawUpdater.matchBeans(stored, listOf(bean("Mac", second))))
        assertEquals(mapOf("Mac" to 0), RawUpdater.matchBeans(stored, listOf(bean("Mac", first).apply { exitNode = true })))
    }

    @Test
    fun aRefusedNodeIsNotImported() {
        val warning = update(bean("Mac", first).toUniversalLink(), bean("Broken", "tcSHORT").toUniversalLink())
        assertEquals(listOf("Mac"), profiles().map { it.displayName() })
        // Counted and explained as an entry that did not import.
        assertTrue(warning, warning.contains("tailcat 1"))
        assertTrue(warning, warning.contains(app.getString(R.string.tailcat_address_invalid)))
        assertFalse(warning.contains("tcSHORT"))
    }

    @Test
    fun aBareAddressThatDidNotImportKeepsTheStoredProfile() {
        val tools = FakeTailcatTools()
        TailcatTools.runner = tools
        val id = store(first) {
            clientPrivateKey = key
            apps = mutableListOf("com.termux")
        }
        // Refused by upstream's parser, then uncheckable: either way the refresh is partial, next to a node that imports.
        for (uncheckable in listOf(false, true)) {
            tools.parseCode = "malformed".takeUnless { uncheckable }
            tools.available = !uncheckable
            val warning = update("socks5://192.0.2.2:1080#nearby", second)
            val kept = profiles().single { it.id == id }.tailcatBean!!
            assertEquals(first, kept.address)
            assertEquals(key, kept.clientPrivateKey)
            assertEquals(listOf("com.termux"), kept.apps)
            assertTrue(warning, warning.contains("tailcat 1"))
            assertFalse(warning.contains(second))
        }
    }

    // A refresh that deletes a Tailcat row, or moves it to another computer, which clears its apps, revokes it in the
    // running VPN at once, as a delete in the app does; one that leaves the row as it was, or runs in proxy-only mode,
    // does not.
    @Test
    fun aRefreshThatRevokesARowReloadsTheRunningVpn() {
        fun reloads() = shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents.count { it.action == Action.RELOAD }
        store(first) { apps = mutableListOf("com.termux") }
        DataStore.serviceState = BaseService.State.Connected
        DataStore.serviceMode = Key.MODE_VPN
        try {
            update(bean("Mac", first).toUniversalLink())
            assertEquals(listOf("com.termux"), profiles().single().tailcatBean!!.apps)
            assertEquals(0, reloads())
            update(bean("Mac", second).toUniversalLink())
            assertFalse(profiles().single().tailcatBean!!.hasGrants())
            assertEquals(1, reloads())
            // Its apps were cleared already: the running VPN may still have them, for the other computer.
            update(bean("Mac", first).toUniversalLink())
            assertEquals(2, reloads())
            update("socks5://192.0.2.2:1080#nearby")
            assertTrue(profiles().none { it.type == ProxyEntity.TYPE_TAILCAT })
            assertEquals(3, reloads())

            DataStore.serviceMode = Key.MODE_PROXY
            store(first) { apps = mutableListOf("com.termux") }
            update("socks5://192.0.2.2:1080#nearby")
            assertTrue(profiles().none { it.type == ProxyEntity.TYPE_TAILCAT })
            assertEquals(3, reloads())
        } finally {
            DataStore.serviceState = BaseService.State.Stopped
            DataStore.serviceMode = Key.MODE_PROXY
        }
    }

    @Test
    fun aSubscriptionOfRefusedTailcatNodesSaysWhy() {
        val failure = runCatching { update(bean("Broken", "tcSHORT").toUniversalLink()) }.exceptionOrNull()
        assertEquals(app.getString(R.string.tailcat_address_invalid), failure?.message)
        assertTrue(profiles().isEmpty())
    }
}
