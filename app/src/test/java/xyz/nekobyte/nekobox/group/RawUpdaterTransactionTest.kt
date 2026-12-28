package xyz.nekobyte.nekobox.group

import android.database.Cursor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.GroupOrder
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.IPv6Mode
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.SubscriptionFilterMode
import xyz.nekobyte.nekobox.bg.NetworkAutomation
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RoutingProfiles
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.fmt.ArchivedBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.internal.ChainBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.v2ray.StandardV2RayBean
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.support.MuteLogs
import xyz.nekobyte.nekobox.ui.BackupFormatV2
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RawUpdaterTransactionTest {
    private lateinit var group: ProxyGroup
    private lateinit var subscription: SubscriptionBean

    @get:Rule
    val muteLogs = MuteLogs()

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        ConfigBuilderTestEnv.io {
            subscription = SubscriptionBean().applyDefaultValues().apply {
                link = "https://subscription.example/list"
                lastUpdated = 1234
                subscriptionUserinfo = "download=20; total=100"
                customDnsResolver = "https://resolver.example/dns-query"
                autoUpdate = true
                autoUpdateDelay = 90
            }
            group = ProxyGroup(
                name = "Subscription #1",
                type = GroupType.SUBSCRIPTION,
                subscription = subscription,
                userOrder = 7,
                isSelector = true,
            ).also { it.id = ProfileDatabase.groupDao.createGroup(it) }
            listOf("first", "second", "stale").forEachIndexed { index, name ->
                val bean = SOCKSBean().applyDefaultValues().apply {
                    this.name = name
                    serverAddress = "192.0.2.${index + 1}"
                    serverPort = 1080
                    customOutboundJson = """{"marker":"stored-$name"}"""
                    customConfigJson = """{"marker":"config-$name"}"""
                }
                ProfileDatabase.proxyDao.addProxy(
                    ProxyEntity(
                        groupId = group.id,
                        userOrder = listOf(9L, 3L, 18L)[index],
                        tx = 10L + index,
                        rx = 20L + index,
                        lifetimeTx = 100L + index,
                        lifetimeRx = 200L + index,
                        status = 1,
                        ping = 50 + index,
                        uuid = "stored-$name",
                        error = "stored-result",
                    ).putBean(bean),
                )
            }
        }
    }

    @Test
    fun anUpdateForAGroupDeletedMeanwhile_failsAndStoresNothing() = runTest {
        withContext(Dispatchers.IO) {
            GroupManager.deleteGroup(listOf(group)) {}
            val failure = runCatching { RawUpdater.updateFromContent(group, subscription, "socks://192.0.2.9:1080#late") }.exceptionOrNull()
            assertEquals("Group deleted during the update", failure?.message)
            assertTrue(ProfileDatabase.proxyDao.getByGroup(group.id).isEmpty())
        }
    }

    @Test
    fun rejectedResponses_preserveEveryDatabaseColumnAndInMemoryMetadata() = runTest {
        withContext(Dispatchers.IO) {
            val refused = """{"protocol":"trojan","streamSettings":{"finalMask":{"tcp":[{"type":"noise","script":"private-value"}]}}}"""
            assertEquals(app.getString(R.string.xray_mask_unsafe), assertRejected(refused).message)
            val inputs = listOf(
                "", " \n\t", "{}", "[]", "{\"outbounds\":[]}",
                "{\"method\":[]}", "[{\"method\":[]}]", "{\"method\":\"aes-128-gcm\"}",
                "proxies: []", "proxies: [{type: unsupported}]",
                "proxies: [{type: socks5, server: 192.0.2.1, port: invalid}]",
                "proxies: !!invalid.GlobalTag {}",
                "[Interface]\nPrivateKey=invalid",
                "socks://192.0.2.1:bad-port",
                "<html>Service unavailable</html>",
                "#support-url: https://support.example/help",
            )
            for (input in inputs) {
                val body = "#profile-title: Replacement\n#subscription-userinfo: download=999\n$input"
                assertRejected(body)
                assertRejected(Base64.getEncoder().encodeToString(body.toByteArray()))
            }
        }
    }

    @Test
    fun emptyFilterResults_areDistinctFromInvalidResponsesAndPreserveData() = runTest {
        withContext(Dispatchers.IO) {
            for ((mode, regex) in listOf(SubscriptionFilterMode.INCLUDE to "^missing$", SubscriptionFilterMode.EXCLUDE to ".*")) {
                subscription.filterMode = mode
                subscription.filterRegex = regex
                ProfileDatabase.groupDao.updateGroup(group)
                assertEquals(app.getString(R.string.subscription_filter_empty), assertRejected(validContent).message)
            }
            subscription.filterRegex = "["
            ProfileDatabase.groupDao.updateGroup(group)
            assertEquals(app.getString(R.string.subscription_filter_invalid), assertRejected(validContent).message)
        }
    }

    @Test
    fun dataOnlyRecords_rejectReconciliationWithoutChangingAnyRows() = runTest {
        withContext(Dispatchers.IO) {
            val bean = ArchivedBean(25, byteArrayOf(1, 2, 3)).applyDefaultValues()
            ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group.id, userOrder = 30).putBean(bean))
            assertEquals(app.getString(R.string.profile_unsupported), assertRejected(validContent).message)
        }
    }

    @Test
    fun groupWriteFailure_rollsBackInsertsUpdatesDeletesAndMetadata() = runTest {
        withContext(Dispatchers.IO) {
            val db = ProfileDatabase.instance.openHelper.writableDatabase
            db.execSQL("CREATE TRIGGER reject_group_update BEFORE UPDATE ON proxy_groups BEGIN SELECT RAISE(ABORT, 'test rejection'); END")
            try {
                val failure = assertRejected(validContent)
                assertTrue(failure.toString().contains("test rejection"))
            } finally {
                db.execSQL("DROP TRIGGER reject_group_update")
            }
        }
    }

    @Test
    fun countGuardFailure_rollsBackProfileWritesAndMetadata() = runTest {
        withContext(Dispatchers.IO) {
            val db = ProfileDatabase.instance.openHelper.writableDatabase
            db.execSQL("CREATE TRIGGER ignore_profile_insert BEFORE INSERT ON proxy_entities BEGIN SELECT RAISE(IGNORE); END")
            try {
                assertTrue(assertRejected(validContent).message!!.startsWith("Exist profiles:"))
            } finally {
                db.execSQL("DROP TRIGGER ignore_profile_insert")
            }
        }
    }

    @Test
    fun acceptedUpdate_commitsProfilesAndHttpMetadataTogether() = runTest {
        withContext(Dispatchers.IO) {
            val before = ProfileDatabase.proxyDao.getByGroup(group.id).associateBy { it.displayName() }
            RawUpdater.updateFromContent(
                group,
                subscription,
                validContent,
                httpTitle = "base64:${Base64.getEncoder().encodeToString("HTTP title".toByteArray())}",
                httpUserinfo = "download=50; total=100",
                contentDisposition = "attachment; filename*=UTF-8''disposition",
            )
            val after = ProfileDatabase.proxyDao.getByGroup(group.id)
            assertEquals(listOf("second", "first", "added"), after.map { it.displayName() })
            assertEquals(listOf(1L, 2L, 3L), after.map { it.userOrder })
            for (entity in after.take(2)) {
                val old = before.getValue(entity.displayName())
                assertEquals(old.id, entity.id)
                assertEquals(old.tx, entity.tx)
                assertEquals(old.rx, entity.rx)
                assertEquals(old.lifetimeTx, entity.lifetimeTx)
                assertEquals(old.lifetimeRx, entity.lifetimeRx)
                assertEquals(old.uuid, entity.uuid)
                assertEquals(old.requireBean().customOutboundJson, entity.requireBean().customOutboundJson)
                assertEquals(old.requireBean().customConfigJson, entity.requireBean().customConfigJson)
            }
            assertEquals("192.0.2.22", after.first().requireBean().serverAddress)
            val storedGroup = ProfileDatabase.groupDao.getById(group.id)!!
            assertEquals("HTTP title", group.name)
            assertEquals(group.name, storedGroup.name)
            assertEquals("download=50; total=100", subscription.subscriptionUserinfo)
            assertArrayEquals(KryoConverters.serialize(subscription), KryoConverters.serialize(storedGroup.subscription))
            assertTrue(subscription.lastUpdated!! > 1234)
            assertEquals("https://resolver.example/dns-query", subscription.customDnsResolver)
        }
    }

    @Test
    fun trafficSavedWhileAnUpdateRuns_staysAfterItStores() = runTest {
        withContext(Dispatchers.IO) {
            val first = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "first" }
            val db = ProfileDatabase.instance.openHelper.writableDatabase
            // The service saves traffic and a test result after the update read the rows, before it stores them.
            db.execSQL(
                "CREATE TRIGGER traffic_meanwhile BEFORE INSERT ON proxy_entities BEGIN " +
                    "UPDATE proxy_entities SET rx = 777, lifetimeRx = lifetimeRx + 5, trafficResets = trafficResets + 1, ping = 9 WHERE id = ${first.id}; END",
            )
            try {
                RawUpdater.updateFromContent(group, subscription, validContent)
            } finally {
                db.execSQL("DROP TRIGGER traffic_meanwhile")
            }
            val stored = ProfileDatabase.proxyDao.getById(first.id)!!
            assertEquals(777L, stored.rx)
            assertEquals(first.lifetimeRx + 5, stored.lifetimeRx)
            // A clear counted meanwhile stays counted.
            assertEquals(first.trafficResets + 1, stored.trafficResets)
            assertEquals(9, stored.ping)
            // The update itself still lands: the profile moved up.
            assertEquals(2L, stored.userOrder)
        }
    }

    @Test
    fun aProfileMovedToAnotherGroupDuringAnUpdate_staysThere() = runTest {
        withContext(Dispatchers.IO) {
            val stored = ProfileDatabase.proxyDao.getByGroup(group.id).associateBy { it.displayName() }
            val other = ProxyGroup(name = "other").also { it.id = ProfileDatabase.groupDao.createGroup(it) }

            // The provider dropped it: it is not deleted from the group it went to.
            val stale = stored.getValue("stale")
            afterTheUpdateReadTheProfiles { ProfileDatabase.proxyDao.updateGroup(stale.id, other.id) }
            val ui = RecordingInterface(confirm = false)
            RawUpdater.updateFromContent(group, subscription, validContent, ui)
            assertEquals(other.id, ProfileDatabase.proxyDao.getById(stale.id)?.groupId)
            // The summary does not list it as deleted.
            assertEquals(emptyList<String>(), ui.deleted)
            assertEquals(listOf("second", "first", "added"), ProfileDatabase.proxyDao.getByGroup(group.id).map { it.displayName() })

            // The provider changed it: it is not taken back, and the update fails without storing anything.
            val second = stored.getValue("second")
            afterTheUpdateReadTheProfiles { ProfileDatabase.proxyDao.updateGroup(second.id, other.id) }
            val failure = runCatching {
                RawUpdater.updateFromContent(group, subscription, validContent.replace("192.0.2.22", "192.0.2.23"))
            }.exceptionOrNull()
            assertEquals("Profiles of the group changed during the update", failure?.message)
            val moved = ProfileDatabase.proxyDao.getById(second.id)!!
            assertEquals(other.id, moved.groupId)
            assertEquals("192.0.2.22", moved.requireBean().serverAddress)
        }
    }

    // Only its order would change; another profile joining keeps the group's count, which alone would not tell.
    @Test
    fun aReorderedProfileMovedAwayWhileAnotherJoins_failsTheUpdate() = runTest {
        withContext(Dispatchers.IO) {
            val first = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "first" }
            val other = ProxyGroup(name = "other").also { it.id = ProfileDatabase.groupDao.createGroup(it) }
            afterTheUpdateReadTheProfiles {
                ProfileDatabase.proxyDao.updateGroup(first.id, other.id)
                addSocks("joined", "192.0.2.30", 40)
            }
            val failure = runCatching { RawUpdater.updateFromContent(group, subscription, validContent) }.exceptionOrNull()
            assertEquals("Profiles of the group changed during the update", failure?.message)
            val moved = ProfileDatabase.proxyDao.getById(first.id)!!
            assertEquals(other.id, moved.groupId)
            assertEquals(first.userOrder, moved.userOrder)
        }
    }

    // A restore commits while the response is on its way: the refresh stores nothing over what it restored.
    @Test
    fun aRefreshOfWhatARestoreReplaced_storesNothing() = runTest {
        withContext(Dispatchers.IO) {
            // Another provider's subscription under this group's id.
            val profiles = snapshot()[0]
            val other = SubscriptionBean().applyDefaultValues().apply { link = "https://other.example/list" }
            afterTheUpdateReadTheProfiles { ProfileDatabase.groupDao.updateGroup(group.copy(subscription = other)) }
            val failure = runCatching { RawUpdater.updateFromContent(group, subscription, validContent) }.exceptionOrNull()
            assertEquals("The subscription changed during the update; nothing was stored", failure?.message)
            assertEquals(profiles, snapshot()[0])
            assertEquals("https://other.example/list", ProfileDatabase.groupDao.getById(group.id)!!.subscription!!.link)

            // This subscription again, with other settings under the id of a profile the provider dropped.
            ProfileDatabase.groupDao.updateGroup(group)
            val stale = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "stale" }
            afterTheUpdateReadTheProfiles {
                ProfileDatabase.proxyDao.updateProxy(stale.putBean((stale.requireBean() as SOCKSBean).apply { name = "restored" }))
            }
            val rowsChanged = runCatching { RawUpdater.updateFromContent(group, subscription, validContent) }.exceptionOrNull()
            assertEquals("Profiles of the group changed during the update", rowsChanged?.message)
            assertEquals("restored", ProfileDatabase.proxyDao.getById(stale.id)?.displayName())
            assertEquals(listOf("second", "first", "restored"), ProfileDatabase.proxyDao.getByGroup(group.id).map { it.displayName() })

            // A local override saved meanwhile is no other row: the refresh stores and keeps it.
            val second = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "second" }
            afterTheUpdateReadTheProfiles {
                ProfileDatabase.proxyDao.updateProxy(second.putBean(second.requireBean().apply { customOutboundJson = """{"marker":"saved-meanwhile"}""" }))
            }
            RawUpdater.updateFromContent(group, subscription, validContent)
            val refreshed = ProfileDatabase.proxyDao.getById(second.id)!!.requireBean()
            assertEquals("192.0.2.22", refreshed.serverAddress)
            assertEquals("""{"marker":"saved-meanwhile"}""", refreshed.customOutboundJson)
        }
    }

    // The same link with other settings restored meanwhile: the refresh keeps neither its response nor its old settings.
    @Test
    fun aRefreshOfASubscriptionRestoredWithOtherSettings_storesNothing() = runTest {
        withContext(Dispatchers.IO) {
            val profiles = snapshot()[0]
            val restored = KryoConverters.deserialize(SubscriptionBean(), KryoConverters.serialize(subscription)).apply {
                filterMode = SubscriptionFilterMode.INCLUDE
                filterRegex = "restored"
                outputFormat = SubscriptionFormat.SING_BOX
            }
            afterTheUpdateReadTheProfiles { ProfileDatabase.groupDao.updateGroup(group.copy(subscription = restored)) }
            val failure = runCatching { RawUpdater.updateFromContent(group, subscription, validContent) }.exceptionOrNull()
            assertEquals("The subscription changed during the update; nothing was stored", failure?.message)
            assertEquals(profiles, snapshot()[0])
            assertArrayEquals(KryoConverters.serialize(restored), KryoConverters.serialize(ProfileDatabase.groupDao.getById(group.id)!!.subscription))
        }
    }

    // A refused format change records its warning, and nothing else, on the subscription it fetched.
    @Test
    fun aRefusedFormatChange_writesOnlyItsWarningAndNeverOverARestoredSubscription() = runTest {
        withContext(Dispatchers.IO) {
            val raw = singBoxOutbounds(listOf("raw1" to "198.51.100.1"))
            val notice = app.getString(R.string.subscription_representation_kept, 3, app.getString(R.string.subscription_representation_raw))
            fun afterTheUpdatePlanned(action: () -> Unit) {
                var done = false
                Logs.sink = { message ->
                    if (!done && "Unique profiles:" in message) {
                        done = true
                        action()
                    }
                }
            }

            // A reminder stamps the stored row meanwhile: the stamp stays next to the warning.
            afterTheUpdatePlanned {
                val stored = ProfileDatabase.groupDao.getById(group.id)!!
                ProfileDatabase.groupDao.updateGroup(stored.apply { subscription!!.expiryNotifiedAt = 99 })
            }
            assertEquals(notice, runCatching { RawUpdater.updateFromContent(group, subscription, raw) }.exceptionOrNull()?.message)
            val noted = ProfileDatabase.groupDao.getById(group.id)!!.subscription!!
            assertEquals(notice, noted.importWarning)
            assertEquals(99, noted.expiryNotifiedAt)

            // The same link restored with other settings meanwhile: nothing is written over it.
            subscription.importWarning = ""
            ProfileDatabase.groupDao.updateGroup(group)
            val restored = KryoConverters.deserialize(SubscriptionBean(), KryoConverters.serialize(subscription)).apply { customUserAgent = "restored/1.0" }
            afterTheUpdatePlanned { ProfileDatabase.groupDao.updateGroup(group.copy(subscription = restored)) }
            val failure = runCatching { RawUpdater.updateFromContent(group, subscription, raw) }.exceptionOrNull()
            assertEquals("The subscription changed during the update; nothing was stored", failure?.message)
            assertArrayEquals(KryoConverters.serialize(restored), KryoConverters.serialize(ProfileDatabase.groupDao.getById(group.id)!!.subscription))
        }
    }

    @Test
    fun groupSettingsSavedAfterTheUpdateWasQueued_stay() = runTest {
        withContext(Dispatchers.IO) {
            val first = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "first" }
            // The update holds the group as read before these were saved.
            ProfileDatabase.groupDao.updateGroup(group.copy(frontProxy = first.id, userOrder = 2, order = GroupOrder.BY_NAME))
            RawUpdater.updateFromContent(group, subscription, validContent)
            val stored = ProfileDatabase.groupDao.getById(group.id)!!
            assertEquals(first.id, stored.frontProxy)
            assertEquals(2L, stored.userOrder)
            assertEquals(GroupOrder.BY_NAME, stored.order)
            assertEquals("Body title", stored.name)
            assertTrue(subscription.lastUpdated!! > 1234)
            // The caller's copy now shows what was stored.
            assertEquals(first.id, group.frontProxy)
            assertEquals(2L, group.userOrder)
            assertEquals(GroupOrder.BY_NAME, group.order)
        }
    }

    @Test
    fun anUpdateOfAGroupGoneOrNoLongerASubscription_endsQuietly() = runTest {
        withContext(Dispatchers.IO) {
            val ui = RecordingInterface(confirm = false)
            ProfileDatabase.groupDao.updateGroup(group.copy(type = GroupType.BASIC))
            assertFalse(GroupUpdater.executeUpdate(group, byUser = false, userInterface = ui))
            assertFalse(group.id in GroupUpdater.updating)

            GroupManager.deleteGroup(listOf(group)) {}
            assertFalse(GroupUpdater.executeUpdate(group, byUser = false, userInterface = ui))
            assertFalse(group.id in GroupUpdater.updating)
            assertTrue(ui.failures.isEmpty())
        }
    }

    @Test
    fun nodesThatOnlyMoved_keepTheirStoredSettingsUnwritten() = runTest {
        withContext(Dispatchers.IO) {
            val links = listOf("socks://192.0.2.1:1080#first", "socks://192.0.2.2:1080#second")
            RawUpdater.updateFromContent(group, subscription, links.joinToString("\n"))
            val db = ProfileDatabase.instance.openHelper.writableDatabase
            db.execSQL("CREATE TRIGGER no_bean_rewrite BEFORE UPDATE OF socksBean ON proxy_entities BEGIN SELECT RAISE(ABORT, 'bean rewritten'); END")
            try {
                RawUpdater.updateFromContent(group, subscription, links.reversed().joinToString("\n"))
            } finally {
                db.execSQL("DROP TRIGGER no_bean_rewrite")
            }
            val after = ProfileDatabase.proxyDao.getByGroup(group.id)
            assertEquals(listOf("second", "first"), after.map { it.displayName() })
            assertEquals(listOf(1L, 2L), after.map { it.userOrder })
        }
    }

    @Test
    fun forcedResolution_keepsNamelessNodesThatResolveToOneAddress() = runTest {
        withContext(Dispatchers.IO) {
            DataStore.ipv6Mode = IPv6Mode.DISABLE
            // localhost resolves from the hosts file, with no DNS query.
            val loopback = InetAddress.getAllByName("localhost").first { it is Inet4Address }.hostAddress
            subscription.forceResolve = true
            subscription.deduplication = false
            ProfileDatabase.groupDao.updateGroup(group)
            RawUpdater.updateFromContent(group, subscription, "socks://localhost:1080\nsocks://$loopback:1080")
            val after = ProfileDatabase.proxyDao.getByGroup(group.id)
            assertEquals(listOf(loopback, loopback), after.map { it.requireBean().serverAddress })
            assertEquals(2, after.map { it.displayName() }.toSet().size)
        }
    }

    @Test
    fun forcedResolution_runsAfterTheFilterOnHostNames() = runTest {
        withContext(Dispatchers.IO) {
            DataStore.ipv6Mode = IPv6Mode.DISABLE
            // localhost resolves from the hosts file, with no DNS query.
            val loopback = InetAddress.getAllByName("localhost").first { it is Inet4Address }.hostAddress
            subscription.forceResolve = true
            subscription.filterMode = SubscriptionFilterMode.INCLUDE
            subscription.filterRegex = "^localhost"
            ProfileDatabase.groupDao.updateGroup(group)
            RawUpdater.updateFromContent(group, subscription, "socks://localhost:1080\nsocks://192.0.2.9:1080#other")
            val resolved = ProfileDatabase.proxyDao.getByGroup(group.id).single()
            assertEquals(loopback, resolved.requireBean().serverAddress)
            // Stored under the host it was given, so a later partial update's filter keeps it.
            assertEquals("localhost:1080", resolved.displayName())
        }
    }

    @Test
    fun aFetchedResponse_isParsedOnce() = runTest {
        withContext(Dispatchers.IO) {
            val body = "socks://192.0.2.1:1080#first\nsocks://192.0.2.22:1080#second"
            var tries = 0
            Logs.sink = { if ("Trying SOCKS parser" in it) tries++ }
            RawUpdater.parseImport(body)
            val perParse = tries
            tries = 0
            var fetches = 0
            RawUpdater.updateFromLink(group, subscription, null, byUser = false, reconfigureUpdater = {}) { _, _, _ ->
                fetches++
                RawUpdater.FetchedResponse(body) { "" }
            }
            assertTrue(perParse > 0)
            assertEquals(fetches * perParse, tries)
        }
    }

    @Test
    fun aNodeWhoseSettingsChange_losesItsTestResultAndExit() = runTest {
        withContext(Dispatchers.IO) {
            val stored = ProfileDatabase.proxyDao.getByGroup(group.id).associateBy { it.displayName() }
            val first = stored.getValue("first")
            val second = stored.getValue("second")
            DataStore.rememberProxyExits(mapOf(first.id to "198.51.100.1", second.id to "198.51.100.2"))
            // second moves to another server; first gets a new remark only.
            RawUpdater.updateFromContent(group, subscription, "socks://192.0.2.22:1080#second\nsocks://192.0.2.1:1080#renamed")
            val moved = ProfileDatabase.proxyDao.getById(second.id)!!
            assertEquals(0, moved.status)
            assertEquals(0, moved.ping)
            assertNull(moved.error)
            val renamed = ProfileDatabase.proxyDao.getById(first.id)!!
            assertEquals("renamed", renamed.displayName())
            assertEquals(first.status, renamed.status)
            assertEquals(first.ping, renamed.ping)
            assertEquals(first.error, renamed.error)
            assertNull(DataStore.proxyExits[second.id])
            assertEquals("198.51.100.1", DataStore.proxyExits[first.id])
        }
    }

    @Test
    fun aSingBoxOutboundWhoseTagAloneChanges_keepsItsTestResultAndExit() = runTest {
        withContext(Dispatchers.IO) {
            // A list of sing-box outbounds only, so no stored native profile turns into a raw one.
            ProfileDatabase.proxyDao.deleteAll(group.id)
            RawUpdater.updateFromContent(group, subscription, singBoxOutbounds(listOf("Edge | 5 GB" to "198.51.100.1")))
            val tested = ProfileDatabase.proxyDao.getByGroup(group.id).single()
            assertTrue(tested.requireBean() is ConfigBean)
            ProfileDatabase.proxyDao.updateProxy(
                tested.apply {
                    status = 1
                    ping = 42
                },
            )
            DataStore.rememberProxyExits(mapOf(tested.id to "198.51.100.9"))
            RawUpdater.updateFromContent(group, subscription, singBoxOutbounds(listOf("Edge | 4 GB" to "198.51.100.1")))
            val renamed = ProfileDatabase.proxyDao.getById(tested.id)!!
            assertEquals("Edge | 4 GB", renamed.displayName())
            assertEquals(42, renamed.ping)
            assertEquals("198.51.100.9", DataStore.proxyExits[tested.id])
        }
    }

    @Test
    fun remarkChanges_preserveProfileIdsHistoryAndOverrides() = runTest {
        withContext(Dispatchers.IO) {
            val before = ProfileDatabase.proxyDao.getByGroup(group.id).associateBy { it.requireBean().serverAddress }
            RawUpdater.updateFromContent(
                group,
                subscription,
                "socks://192.0.2.2:1080#first\nsocks://192.0.2.1:1080#quota-remaining\nsocks://192.0.2.3:1080#days-remaining",
            )
            val after = ProfileDatabase.proxyDao.getByGroup(group.id)
            assertEquals(listOf("first", "quota-remaining", "days-remaining"), after.map { it.displayName() })
            for (entity in after) {
                val old = before.getValue(entity.requireBean().serverAddress)
                assertEquals(old.id, entity.id)
                assertEquals(old.uuid, entity.uuid)
                assertEquals(old.lifetimeTx, entity.lifetimeTx)
                assertEquals(old.lifetimeRx, entity.lifetimeRx)
                assertEquals(old.requireBean().customOutboundJson, entity.requireBean().customOutboundJson)
                assertEquals(old.requireBean().customConfigJson, entity.requireBean().customConfigJson)
            }
        }
    }

    @Test
    fun remarkTakenByAnUnrelatedNode_startsFreshWithoutStoredOverrides() = runTest {
        withContext(Dispatchers.IO) {
            val first = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "first" }
            RawUpdater.updateFromContent(group, subscription, "socks://other:secret@198.51.100.7:1080#first\nsocks://192.0.2.2:1080#second")
            val replacement = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "first" }
            assertNotEquals(first.id, replacement.id)
            assertEquals("", replacement.requireBean().customOutboundJson)
            assertEquals("", replacement.requireBean().customConfigJson)
            assertNull(ProfileDatabase.proxyDao.getById(first.id))
        }
    }

    @Test
    fun partialResponse_keepsUnmatchedProfilesAfterTheListedOnes() = runTest {
        withContext(Dispatchers.IO) {
            val stale = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "stale" }
            // The third entry names a transport the core cannot build, so it is not imported.
            val content = "socks://192.0.2.1:1080#first\nsocks://192.0.2.2:1080#second\n" +
                "vless://00000000-0000-4000-8000-000000000001@192.0.2.5:443?type=future&security=none#future"
            RawUpdater.updateFromContent(group, subscription, content)
            val after = ProfileDatabase.proxyDao.getByGroup(group.id)
            assertEquals(listOf("first", "second", "stale"), after.map { it.displayName() })
            assertEquals(listOf(1L, 2L, 3L), after.map { it.userOrder })
            assertEquals(stale.id, after.last().id)
            assertEquals(stale.requireBean().customOutboundJson, after.last().requireBean().customOutboundJson)
            assertEquals(
                listOf(
                    app.getString(R.string.subscription_import_failed, 2, 1, "vless 1"),
                    app.getString(R.string.subscription_kept_partial, 1),
                ).joinToString("\n"),
                subscription.importWarning,
            )

            // A complete response removes it.
            RawUpdater.updateFromContent(group, subscription, "socks://192.0.2.1:1080#first\nsocks://192.0.2.2:1080#second")
            assertEquals(listOf("first", "second"), ProfileDatabase.proxyDao.getByGroup(group.id).map { it.displayName() })
            assertEquals("", subscription.importWarning)
        }
    }

    @Test
    fun aNodeThatGainsACertificatePin_keepsItsProfileWithThePin() = runTest {
        withContext(Dispatchers.IO) {
            val node = "vless://00000000-0000-4000-8000-000000000001@192.0.2.5:443?type=tcp&security=tls&sni=a.example"
            val socks = "socks://192.0.2.1:1080#first\nsocks://192.0.2.2:1080#second"
            RawUpdater.updateFromContent(group, subscription, "$socks\n$node#pinned")
            val pinned = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "pinned" }

            // The provider now pins the certificate (synthetic value); the profile keeps its place and gains the pin.
            RawUpdater.updateFromContent(group, subscription, "$socks\n$node&pcs=${"0F".repeat(32)}#pinned")
            val after = ProfileDatabase.proxyDao.getByGroup(group.id)
            assertEquals(listOf("first", "second", "pinned"), after.map { it.displayName() })
            assertEquals(pinned.id, after.last().id)
            assertEquals("0f".repeat(32), (after.last().requireBean() as StandardV2RayBean).pinnedPeerCertSha256)
            assertEquals("", subscription.importWarning.orEmpty())
        }
    }

    @Test
    fun aHysteria2NodeThatGainsAPinnedCertificate_keepsItsStoredProfile() = runTest {
        withContext(Dispatchers.IO) {
            val node = "hy2://secret@192.0.2.5:443?sni=a.example"
            val socks = "socks://192.0.2.1:1080#first\nsocks://192.0.2.2:1080#second"
            RawUpdater.updateFromContent(group, subscription, "$socks\n$node#fast")
            val fast = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "fast" }
            // Synthetic certificate name constraint; the boundary refuses it for this scheme too.
            RawUpdater.updateFromContent(group, subscription, "$socks\n$node&vcn=a.example#fast")
            val after = ProfileDatabase.proxyDao.getByGroup(group.id)
            assertEquals(listOf("first", "second", "fast"), after.map { it.displayName() })
            assertEquals(fast.id, after.last().id)
            assertEquals(
                app.getString(R.string.subscription_import_failed, 2, 1, "hy2 1") + " " + app.getString(R.string.subscription_import_reasons, "unsupported vcn"),
                subscription.importWarning.orEmpty().lines().first(),
            )
        }
    }

    @Test
    fun droppedProfilesStillReferenced_areKeptInsteadOfOrphaned() = runTest {
        withContext(Dispatchers.IO) {
            val stale = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "stale" }
            val second = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "second" }
            val first = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "first" }
            val chains = ProxyGroup(name = "chains").also { it.id = ProfileDatabase.groupDao.createGroup(it) }
            ProfileDatabase.rulesDao.insert(listOf(RuleEntity(name = "via stale", domains = "example.com", outbound = stale.id)))
            ProfileDatabase.proxyDao.addProxy(
                ProxyEntity(groupId = chains.id, userOrder = 1).putBean(ChainBean().applyDefaultValues().apply { proxies = listOf(second.id) }),
            )
            val fronted = ProxyGroup(name = "fronted", frontProxy = first.id).also { it.id = ProfileDatabase.groupDao.createGroup(it) }

            RawUpdater.updateFromContent(group, subscription, "socks://192.0.2.4:1080#added")
            // Kept profiles follow the listed one in their stored order (second, first, stale).
            val after = ProfileDatabase.proxyDao.getByGroup(group.id)
            assertEquals(listOf("added", "second", "first", "stale"), after.map { it.displayName() })
            assertEquals(listOf(second.id, first.id, stale.id), after.drop(1).map { it.id })
            assertEquals(listOf(1L, 2L, 3L, 4L), after.map { it.userOrder })
            assertEquals(app.getString(R.string.subscription_kept_referenced, 3), subscription.importWarning)

            // Once nothing refers to them, the next update deletes them.
            ProfileDatabase.rulesDao.reset()
            ProfileDatabase.proxyDao.deleteByGroup(chains.id)
            ProfileDatabase.groupDao.updateGroup(fronted.apply { frontProxy = -1L })
            RawUpdater.updateFromContent(group, subscription, "socks://192.0.2.4:1080#added")
            assertEquals(listOf("added"), ProfileDatabase.proxyDao.getByGroup(group.id).map { it.displayName() })
            assertEquals("", subscription.importWarning)
        }
    }

    @Test
    fun networkRuleTargetsSurviveCompleteSubscriptionUpdates() = runTest {
        withContext(Dispatchers.IO) {
            val target = ProfileDatabase.proxyDao.getByGroup(group.id).single { it.displayName() == "stale" }
            DataStore.selectedProxy = 0L
            DataStore.currentProfile = 0L
            DataStore.networkAutomation = false
            NetworkAutomation.saveRules(listOf(NetworkAutomation.Rule(NetworkAutomation.Kind.MOBILE, action = NetworkAutomation.Action.CONNECT, profileId = target.id)))

            RawUpdater.updateFromContent(group, subscription, validContent)

            val kept = ProfileDatabase.proxyDao.getById(target.id)!!
            assertArrayEquals(KryoConverters.serialize(target.requireBean()), KryoConverters.serialize(kept.requireBean()))
            assertEquals(target.lifetimeTx, kept.lifetimeTx)
            assertEquals(target.lifetimeRx, kept.lifetimeRx)
            assertEquals(target.id, NetworkAutomation.rules().single().profileId)
            assertEquals(app.getString(R.string.subscription_kept_referenced, 1), subscription.importWarning)

            NetworkAutomation.saveRules(emptyList())
            RawUpdater.updateFromContent(group, subscription, validContent)
            assertNull(ProfileDatabase.proxyDao.getById(target.id))
        }
    }

    @Test
    fun selectedAndRunningProfiles_areKeptWhenTheProviderDropsThem() = runTest {
        withContext(Dispatchers.IO) {
            val stored = ProfileDatabase.proxyDao.getByGroup(group.id).associateBy { it.displayName() }
            DataStore.selectedProxy = stored.getValue("stale").id
            DataStore.currentProfile = stored.getValue("second").id
            RawUpdater.updateFromContent(group, subscription, "socks://192.0.2.1:1080#first")
            val after = ProfileDatabase.proxyDao.getByGroup(group.id)
            assertEquals(listOf("first", "second", "stale"), after.map { it.displayName() })
            assertEquals(stored.getValue("stale").id, DataStore.selectedProxy)
            assertTrue(after.any { it.id == DataStore.selectedProxy })
            assertEquals(app.getString(R.string.subscription_kept_referenced, 2), subscription.importWarning)
        }
    }

    @Test
    fun representationChange_keepsEveryStoredProfileUntilTheUserAgrees() = runTest {
        withContext(Dispatchers.IO) {
            for (index in 4..10) addSocks("node$index", "192.0.2.$index", 15L + index)
            val stored = ProfileDatabase.proxyDao.getByGroup(group.id)
            assertEquals(10, stored.size)
            DataStore.selectedProxy = stored.single { it.displayName() == "second" }.id
            ProfileDatabase.rulesDao.insert(listOf(RuleEntity(name = "via first", domains = "example.com", outbound = stored.single { it.displayName() == "first" }.id)))
            val profiles = snapshot()[0]
            val native = stored.joinToString("\n") { "socks://${it.requireBean().serverAddress}:1080#${it.displayName()}" }
            val raw = singBoxOutbounds((1..11).map { "raw$it" to "198.51.100.$it" })

            // A background update is refused; only the notice is stored.
            val notice = app.getString(R.string.subscription_representation_kept, 8, app.getString(R.string.subscription_representation_raw))
            assertEquals(notice, runCatching { RawUpdater.updateFromContent(group, subscription, raw) }.exceptionOrNull()?.message)
            assertEquals(notice, subscription.importWarning)
            assertEquals(notice, ProfileDatabase.groupDao.getById(group.id)!!.subscription!!.importWarning)
            assertEquals(profiles, snapshot()[0])

            // A manual update the user declines changes nothing either.
            val declined = RecordingInterface(confirm = false)
            assertEquals(notice, runCatching { RawUpdater.updateFromContent(group, subscription, raw, declined, byUser = true) }.exceptionOrNull()?.message)
            assertEquals(1, declined.confirms.size)
            assertTrue(declined.confirms.single().contains("8"))
            assertEquals(profiles, snapshot()[0])

            // The native feed returns: every profile keeps its ID, history, overrides and references.
            RawUpdater.updateFromContent(group, subscription, native)
            val after = ProfileDatabase.proxyDao.getByGroup(group.id)
            assertEquals(stored.map { it.id }, after.map { it.id })
            for ((old, new) in stored.zip(after)) {
                assertEquals(old.lifetimeTx, new.lifetimeTx)
                assertEquals(old.uuid, new.uuid)
                assertEquals(old.requireBean().customOutboundJson, new.requireBean().customOutboundJson)
            }
            assertEquals(stored.single { it.displayName() == "second" }.id, DataStore.selectedProxy)
            assertEquals(stored.single { it.displayName() == "first" }.id, ProfileDatabase.rulesDao.allRules().single().outbound)
            assertEquals("", subscription.importWarning)
        }
    }

    @Test
    fun representationChange_onceConfirmed_replacesOnlyProfilesNotInUse() = runTest {
        withContext(Dispatchers.IO) {
            val stored = ProfileDatabase.proxyDao.getByGroup(group.id).associateBy { it.displayName() }
            DataStore.selectedProxy = stored.getValue("stale").id
            ProfileDatabase.rulesDao.insert(listOf(RuleEntity(name = "via first", domains = "example.com", outbound = stored.getValue("first").id)))
            val accepted = RecordingInterface(confirm = true)
            RawUpdater.updateFromContent(group, subscription, singBoxOutbounds(listOf("raw1" to "198.51.100.1", "raw2" to "198.51.100.2")), accepted, byUser = true)

            val after = ProfileDatabase.proxyDao.getByGroup(group.id)
            assertEquals(listOf("raw1", "raw2", "first", "stale"), after.map { it.displayName() })
            assertEquals(listOf(stored.getValue("first").id, stored.getValue("stale").id), after.drop(2).map { it.id })
            assertEquals("""{"marker":"stored-first"}""", after[2].requireBean().customOutboundJson)
            assertTrue(after.take(2).all { it.requireBean() is ConfigBean && it.requireBean().customOutboundJson == "" })
            // The summary lists replacements as removed and added, never as updated.
            assertEquals(listOf("second"), accepted.deleted)
            assertEquals(listOf("raw1", "raw2"), accepted.added)
            assertTrue(accepted.updated.isEmpty())
            assertEquals(app.getString(R.string.subscription_kept_referenced, 2), subscription.importWarning)
        }
    }

    @Test
    fun mixedFeeds_convertingSomeNodesAreAlsoAskedFirst() = runTest {
        withContext(Dispatchers.IO) {
            val shadowsocks = """{"server":"192.0.2.50","server_port":8388,"method":"aes-128-gcm","password":"x","remarks":"ss-node"}"""
            ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group.id, userOrder = 30).putBean(RawUpdater.parseJSON(JSONObject(shadowsocks)).single()))
            val profiles = snapshot()[0]
            // One native entry stays; the other nodes now arrive as sing-box outbounds.
            val mixed = "[" + shadowsocks + "," + singBoxOutbounds(listOf("first" to "192.0.2.1", "second" to "192.0.2.2")).let { JSONObject(it).getJSONArray("outbounds").join(",") } + "]"
            val failure = runCatching { RawUpdater.updateFromContent(group, subscription, mixed) }.exceptionOrNull()
            assertEquals(app.getString(R.string.subscription_representation_kept, 3, app.getString(R.string.subscription_representation_raw)), failure?.message)
            assertEquals(profiles, snapshot()[0])
        }
    }

    @Test
    fun warningsShowAfterTheUpdateFinishesAndOnlyWhenTheyChange() = runTest {
        withContext(Dispatchers.IO) {
            val partial = "socks://192.0.2.1:1080#first\nsocks://192.0.2.2:1080#second\n" +
                "vless://00000000-0000-4000-8000-000000000001@192.0.2.5:443?type=future&security=none#future"
            val updatingWhileShown = mutableListOf<Boolean>()
            val ui = RecordingInterface(confirm = false) { updatingWhileShown += group.id in GroupUpdater.updating }
            GroupUpdater.updating += group.id
            RawUpdater.updateFromContent(group, subscription, partial, ui, byUser = true)
            assertEquals(listOf(false), updatingWhileShown)
            assertEquals(listOf(subscription.importWarning), ui.alerts)

            // An unchanged warning stays in the settings only; a changed one shows again.
            RawUpdater.updateFromContent(group, subscription, partial, ui, byUser = true)
            assertEquals(1, ui.alerts.size)
            RawUpdater.updateFromContent(group, subscription, "$partial\nmieru://192.0.2.6", ui, byUser = true)
            assertEquals(2, ui.alerts.size)
            // Background updates never show it.
            RawUpdater.updateFromContent(group, subscription, partial, ui)
            assertEquals(2, ui.alerts.size)
        }
    }

    // An update by hand over plain HTTP asks before it goes out with no proxy. One that ends at that question
    // gives the group up, so the next update of it runs.
    @Test
    fun anUpdateCancelledAtItsQuestion_givesTheGroupUp() = runTest {
        withContext(Dispatchers.IO) {
            subscription.link = "http://subscription.example/list"
            ProfileDatabase.groupDao.updateGroup(group)
            val asked = CompletableDeferred<Unit>()
            val stuck = object : GroupManager.Interface by RecordingInterface(confirm = false) {
                override suspend fun confirm(message: String): Boolean {
                    asked.complete(Unit)
                    awaitCancellation()
                }
            }
            val update = launch { GroupUpdater.executeUpdate(group, byUser = true, userInterface = stuck) }
            asked.await()
            assertTrue(group.id in GroupUpdater.updating)
            update.cancelAndJoin()
            assertFalse(group.id in GroupUpdater.updating)
        }
    }

    @Test
    fun aWarningNobodyDismisses_neverHoldsTheUpdateOrTheNextOne() = runTest {
        withContext(Dispatchers.IO) {
            val partial = "socks://192.0.2.1:1080#first\n" +
                "vless://00000000-0000-4000-8000-000000000001@192.0.2.5:443?type=future&security=none#future"
            val shown = CompletableDeferred<Unit>()
            val stuck = RecordingInterface(confirm = false) {
                shown.complete(Unit)
                awaitCancellation()
            }
            GroupUpdater.updating += group.id
            val first = launch { RawUpdater.updateFromContent(group, subscription, partial, stuck, byUser = true) }
            shown.await()
            // The update committed and released the group before the warning showed.
            assertFalse(group.id in GroupUpdater.updating)
            assertEquals(listOf("first", "second", "stale"), ProfileDatabase.proxyDao.getByGroup(group.id).map { it.displayName() })
            RawUpdater.updateFromContent(group, subscription, validContent)
            assertEquals(listOf("second", "first", "added"), ProfileDatabase.proxyDao.getByGroup(group.id).map { it.displayName() })
            first.cancelAndJoin()
        }
    }

    @Test
    fun providerProposedLinks_areStoredAsHttpsOffersWithoutTouchingTheLink() = runTest {
        withContext(Dispatchers.IO) {
            subscription.backupLinks = "https://backup.example/list"
            ProfileDatabase.groupDao.updateGroup(group)
            RawUpdater.updateFromContent(
                group,
                subscription,
                validContent,
                httpMeta = mapOf("new-domain" to "moved.example", "fallback-url" to "https://backup.example/list"),
            )
            assertEquals("https://subscription.example/list", subscription.link)
            assertEquals("https://moved.example/list", subscription.offeredLink)
            // Already an approved backup, so nothing to offer.
            assertEquals("", subscription.offeredBackupLink)

            RawUpdater.updateFromContent(
                group,
                subscription,
                validContent,
                httpMeta = mapOf("new-url" to "https://new.example/list?t=1", "new-domain" to "ignored.example", "fallback-url" to "http://cleartext.example/list"),
            )
            assertEquals("https://new.example/list?t=1", subscription.offeredLink)
            assertEquals("", subscription.offeredBackupLink)

            RawUpdater.updateFromContent(group, subscription, "#new-url: https://subscription.example/list\n#fallback-url: https://second.example/list\n$validContent")
            assertEquals("", subscription.offeredLink)
            assertEquals("https://second.example/list", subscription.offeredBackupLink)
            assertArrayEquals(KryoConverters.serialize(subscription), KryoConverters.serialize(ProfileDatabase.groupDao.getById(group.id)!!.subscription))

            // Offers describe the last update only.
            RawUpdater.updateFromContent(group, subscription, validContent)
            assertEquals("", subscription.offeredLink)
            assertEquals("", subscription.offeredBackupLink)
            assertEquals("https://subscription.example/list", subscription.link)
            assertEquals("https://backup.example/list", subscription.backupLinks)
        }
    }

    @Test
    fun providerRoutingLine_isStoredAsAnInactiveRulesOnlyProfile() = runTest {
        withContext(Dispatchers.IO) {
            DataStore.configurationStore.remove(Key.ROUTING_PROFILES)
            DataStore.configurationStore.remove(Key.ROUTING_PROFILE_ACTIVE)
            val profile = JSONObject()
                .put("Name", "Provider")
                .put("GlobalProxy", "true")
                .put("RemoteDNSType", "DoH")
                .put("DirectSites", JSONArray(listOf("geosite:private", "ext:custom.dat:tag")))
                .put("BlockSites", JSONArray(listOf("geosite:category-ads-all")))
            val link = "happ://routing/onadd/" + Base64.getEncoder().encodeToString(profile.toString().toByteArray())
            val nodes = validContent.lines().filterNot { it.startsWith('#') }.joinToString("\n")
            RawUpdater.updateFromContent(group, subscription, "$link\n$nodes")

            assertEquals(3, ProfileDatabase.proxyDao.countByGroup(group.id))
            val stored = RoutingProfiles.list().single()
            assertEquals(RoutingProfiles.subscriptionSource(group.id), stored.source)
            assertEquals("Provider", stored.name)
            assertEquals(2, stored.ruleCount)
            assertFalse(stored.content.has("settings"))
            assertEquals(0L, RoutingProfiles.activeId)
            assertEquals(
                app.getString(R.string.routing_profile_not_applied, "Provider", "DirectSites (1), RemoteDNSType, onadd"),
                subscription.importWarning,
            )

            RawUpdater.updateFromContent(group, subscription, "happ://routing/off\n$nodes")
            assertEquals(app.getString(R.string.subscription_routing_off_ignored), subscription.importWarning)
            assertEquals(1, RoutingProfiles.list().size)
        }
    }

    @Test
    fun configRoutingRules_becomeTheGroupsInactiveProfileWhenNoHeaderSendsOne() = runTest {
        withContext(Dispatchers.IO) {
            DataStore.configurationStore.remove(Key.ROUTING_PROFILES)
            DataStore.configurationStore.remove(Key.ROUTING_PROFILE_ACTIVE)
            fun body(vararg rules: JSONObject) = JSONArray(
                listOf("first" to "192.0.2.1", "second" to "192.0.2.22").map { (name, address) ->
                    val server = JSONObject().put("address", address).put("port", 1080)
                    JSONObject()
                        .put("remarks", name)
                        .put(
                            "outbounds",
                            JSONArray()
                                .put(JSONObject().put("tag", "proxy").put("protocol", "socks").put("settings", JSONObject().put("servers", JSONArray().put(server))))
                                .put(JSONObject().put("tag", "direct").put("protocol", "freedom")),
                        )
                        .put("routing", JSONObject().put("rules", JSONArray(rules.toList())))
                },
            ).toString()
            val direct = JSONObject().put("type", "field").put("outboundTag", "direct").put("domain", JSONArray(listOf("geosite:category-ru")))
            val inbound = JSONObject().put("type", "field").put("outboundTag", "direct").put("inboundTag", JSONArray(listOf("socks-in")))
            val everything = JSONObject().put("type", "field").put("outboundTag", "proxy").put("network", "tcp,udp")

            RawUpdater.updateFromContent(group, subscription, body(direct, inbound, everything))
            assertEquals(2, ProfileDatabase.proxyDao.countByGroup(group.id))
            val stored = RoutingProfiles.list().single()
            assertEquals(RoutingProfiles.subscriptionSource(group.id), stored.source)
            assertEquals(group.displayName(), stored.name)
            assertEquals(1, stored.ruleCount)
            assertEquals(0L, RoutingProfiles.activeId)
            assertEquals(app.getString(R.string.routing_profile_not_applied, group.displayName(), "inboundTag (1)"), subscription.importWarning)

            // A routing header wins over the rules in the configs and refreshes the same profile.
            val happ = JSONObject().put("Name", "Provider").put("BlockSites", JSONArray(listOf("geosite:category-ads-all")))
            val header = Base64.getEncoder().encodeToString(happ.toString().toByteArray())
            RawUpdater.updateFromContent(group, subscription, body(direct, everything), httpMeta = mapOf("routing" to header))
            val refreshed = RoutingProfiles.list().single()
            assertEquals("Provider", refreshed.name)
            assertEquals(listOf("BlockSites"), BackupFormatV2.decodeRules(refreshed.content.getJSONArray("rules")).map { it.name })
            assertEquals("", subscription.importWarning)

            // Rules that only send everything through the proxy lose nothing and change no profile.
            RawUpdater.updateFromContent(group, subscription, body(everything))
            assertEquals("", subscription.importWarning)
            assertEquals(listOf("Provider"), RoutingProfiles.list().map { it.name })

            // Rules that cannot be imported are listed even when none of them can.
            RawUpdater.updateFromContent(group, subscription, body(inbound, everything))
            assertEquals(app.getString(R.string.subscription_routing_rules_not_imported, "inboundTag (1)"), subscription.importWarning)
            assertEquals(listOf("Provider"), RoutingProfiles.list().map { it.name })
        }
    }

    @Test
    fun providerMetadata_isStoredValidatedAndClearedWhenOmitted() = runTest {
        withContext(Dispatchers.IO) {
            val body = "#announce: base64:${Base64.getEncoder().encodeToString("Body notice".toByteArray())}\n#support-url: https://body.example\n$validContent"
            var reconfigured = 0
            RawUpdater.updateFromContent(
                group,
                subscription,
                body,
                httpMeta = mapOf(
                    "support-url" to "https://t.me/support",
                    "profile-web-page-url" to "javascript:alert(1)",
                    "announce" to "x".repeat(300),
                    "profile-update-interval" to "12",
                ),
                reconfigureUpdater = { reconfigured++ },
            )
            assertEquals(1, reconfigured)
            assertEquals("https://t.me/support", subscription.supportUrl)
            assertEquals("", subscription.webPageUrl)
            assertEquals("x".repeat(200), subscription.announce)
            assertEquals(true, subscription.autoUpdate)
            assertEquals(12 * 60, subscription.autoUpdateDelay)
            assertEquals(12 * 60, subscription.providerUpdateInterval)
            val stored = ProfileDatabase.groupDao.getById(group.id)!!.subscription!!
            assertArrayEquals(KryoConverters.serialize(subscription), KryoConverters.serialize(stored))

            // The user's schedule survives an unchanged provider interval and applies again on a new one.
            subscription.autoUpdate = false
            subscription.autoUpdateDelay = 45
            ProfileDatabase.groupDao.updateGroup(group)
            RawUpdater.updateFromContent(group, subscription, body, httpMeta = mapOf("profile-update-interval" to "12"), reconfigureUpdater = { reconfigured++ })
            assertEquals(false, subscription.autoUpdate)
            assertEquals(45, subscription.autoUpdateDelay)
            assertEquals(1, reconfigured)
            RawUpdater.updateFromContent(group, subscription, body, httpMeta = mapOf("profile-update-interval" to "6"), reconfigureUpdater = { reconfigured++ })
            assertEquals(true, subscription.autoUpdate)
            assertEquals(6 * 60, subscription.autoUpdateDelay)
            assertEquals(2, reconfigured)

            // Preamble values apply when the response carries no headers; omitted keys clear.
            RawUpdater.updateFromContent(group, subscription, body)
            assertEquals("https://body.example", subscription.supportUrl)
            assertEquals("Body notice", subscription.announce)
            assertEquals(0, subscription.providerUpdateInterval)
            RawUpdater.updateFromContent(group, subscription, validContent)
            assertEquals("", subscription.supportUrl)
            assertEquals("", subscription.announce)
            assertEquals(6 * 60, subscription.autoUpdateDelay)
        }
    }

    @Test
    fun metadataFallbacks_preserveCustomNamesAndFileUsage() = runTest {
        withContext(Dispatchers.IO) {
            RawUpdater.updateFromContent(group, subscription, validContent, httpTitle = "base64:!", contentDisposition = "attachment; filename*=UTF-8''Disposition%20title")
            assertEquals("Disposition title", group.name)
            assertEquals("download=30; total=100", subscription.subscriptionUserinfo)
            ProfileDatabase.groupDao.updateGroup(group.apply { name = "Subscription #1" })
            RawUpdater.updateFromContent(group, subscription, validContent, httpTitle = " ", httpUserinfo = " ", contentDisposition = "attachment; filename*=UTF-8''%invalid")
            assertEquals("Body title", group.name)
            assertEquals("download=30; total=100", subscription.subscriptionUserinfo)
            ProfileDatabase.groupDao.updateGroup(group.apply { name = "Custom name" })
            val links = validContent.lines().filterNot { it.startsWith('#') }.joinToString("\n")
            RawUpdater.updateFromContent(group, subscription, links, httpTitle = "Ignored title")
            assertEquals("Custom name", group.name)
            assertEquals("download=30; total=100", subscription.subscriptionUserinfo)
            RawUpdater.updateFromContent(group, subscription, links, httpUserinfo = "")
            assertEquals("", subscription.subscriptionUserinfo)
            assertEquals("Custom name", ProfileDatabase.groupDao.getById(group.id)!!.name)
        }
    }

    /** Runs [action] once, after the update read the stored profiles and before it stores its changes. */
    private fun afterTheUpdateReadTheProfiles(action: () -> Unit) {
        var done = false
        Logs.sink = { message ->
            if (!done && "toReplace profiles:" in message) {
                done = true
                action()
            }
        }
    }

    private fun addSocks(name: String, address: String, order: Long) {
        val bean = SOCKSBean().applyDefaultValues().apply {
            this.name = name
            serverAddress = address
            serverPort = 1080
            customOutboundJson = """{"marker":"stored-$name"}"""
        }
        ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group.id, userOrder = order, lifetimeTx = order).putBean(bean))
    }

    private fun singBoxOutbounds(nodes: List<Pair<String, String>>) = JSONObject().put(
        "outbounds",
        JSONArray().apply {
            for ((tag, server) in nodes) put(JSONObject().put("type", "socks").put("tag", tag).put("server", server).put("server_port", 1080))
        },
    ).toString()

    /** Records what an update shows; [onAlert] runs while a warning is showing. */
    private class RecordingInterface(private val confirm: Boolean, private val onAlert: suspend () -> Unit = {}) : GroupManager.Interface {
        val confirms = mutableListOf<String>()
        val alerts = mutableListOf<String>()
        val failures = mutableListOf<String>()
        var added = emptyList<String>()
        var updated = emptyMap<String, String>()
        var deleted = emptyList<String>()

        override suspend fun confirm(message: String): Boolean {
            confirms += message
            return confirm
        }

        override suspend fun alert(message: String) {
            alerts += message
            onAlert()
        }

        override suspend fun onUpdateSuccess(
            group: ProxyGroup,
            changed: Int,
            added: List<String>,
            updated: Map<String, String>,
            deleted: List<String>,
            duplicate: List<String>,
            byUser: Boolean,
        ) {
            this.added = added
            this.updated = updated
            this.deleted = deleted
        }

        override suspend fun onUpdateFailure(group: ProxyGroup, message: String) {
            failures += message
        }
    }

    private suspend fun assertRejected(content: String): Throwable {
        val before = snapshot()
        val groupBytes = KryoConverters.serialize(group)
        val subscriptionBytes = KryoConverters.serialize(subscription)
        val failure = runCatching {
            RawUpdater.updateFromContent(group, subscription, content, httpTitle = "HTTP replacement", httpUserinfo = "download=999")
        }.exceptionOrNull()
        assertNotNull("Update must fail without reconciling", failure)
        assertEquals(before, snapshot())
        assertArrayEquals(groupBytes, KryoConverters.serialize(group))
        assertArrayEquals(subscriptionBytes, KryoConverters.serialize(subscription))
        assertSame(subscription, group.subscription)
        return failure!!
    }

    private fun snapshot() = listOf("proxy_entities", "proxy_groups").map { table ->
        ProfileDatabase.instance.openHelper.readableDatabase.query("SELECT * FROM $table ORDER BY id").use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        (0 until cursor.columnCount).map { index ->
                            when (cursor.getType(index)) {
                                Cursor.FIELD_TYPE_NULL -> null
                                Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(index).toList()
                                Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                                Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                                else -> cursor.getString(index)
                            }
                        },
                    )
                }
            }
        }
    }

    private val validContent = """
        #profile-title: Body title
        #subscription-userinfo: download=30; total=100
        socks://192.0.2.22:1080#second
        socks://192.0.2.1:1080#first
        socks://192.0.2.4:1080#added
    """.trimIndent()
}
