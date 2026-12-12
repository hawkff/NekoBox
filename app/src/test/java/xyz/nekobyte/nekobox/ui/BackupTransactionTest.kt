package xyz.nekobyte.nekobox.ui

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.database.preference.PublicDatabase
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.group.RawUpdater
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.utils.Theme
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The copy made before a restore is read in the transaction that replaces the data: another writer commits before
 * it, and is in the copy, or after it, on top of the restored data.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackupTransactionTest {
    private val rulesOnly = BackupSections(profiles = false, rules = true, settings = false)
    private val sink = Logs.sink
    private lateinit var group: ProxyGroup
    private lateinit var subscription: SubscriptionBean

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        Logs.sink = {}
        BackupRecovery(NekoBox.application).directory.deleteRecursively()
        ConfigBuilderTestEnv.io {
            subscription = SubscriptionBean().applyDefaultValues().apply { link = "https://subscription.example/list" }
            group = ProxyGroup(name = "subscription", type = GroupType.SUBSCRIPTION, subscription = subscription).also { it.id = ProfileDatabase.groupDao.createGroup(it) }
            ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group.id).putBean(socks("stored", 1)))
            // A Tailscale row from before markers existed: an export gives it one.
            ProfileDatabase.proxyDao.addProxyRow(ProxyEntity(groupId = group.id).putBean(TailscaleBean().apply { initializeDefaultValues() }))
            ProfileDatabase.rulesDao.insert(listOf(RuleEntity(id = 1L, name = "rule-before")))
        }
    }

    @After
    fun tearDown() {
        Logs.sink = sink
        BackupRecovery.restartPending = false
    }

    @Test
    fun writersDuringTheRestoreLandOnTopOfTheRestoredData() {
        // A subscription refresh, a direct insert and an export's marker backfill, all while the restore holds its
        // transaction between its copy and its commit.
        val writers = listOf<Pair<String, () -> Unit>>(
            "refresh" to { runBlocking { RawUpdater.updateFromContent(group, subscription, "socks://192.0.2.7:1080#refreshed") } },
            "insert" to { ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group.id).putBean(socks("inserted", 8))) },
            "backfill" to { runBlocking { backupDocument(profiles = true, rules = false, settings = false) } },
        )
        for ((name, write) in writers) {
            setUp()
            val inside = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            val recovery = BackupRecovery(NekoBox.application, pausing(inside, proceed))
            var copy = ""
            val restore = thread { copy = runBlocking { recovery.restore(rules("rule-restored"), rulesOnly) } }
            assertTrue(name, inside.await(10, TimeUnit.SECONDS))
            val writer = thread { write() }
            // It waits for the restore's transaction.
            writer.join(500)
            assertTrue(name, writer.isAlive)
            proceed.countDown()
            restore.join(10_000)
            writer.join(10_000)
            assertFalse(name, writer.isAlive)

            val stored = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getAll() }
            val copied = BackupFormatV2.decodeProfiles(recovery.readCopy(copy).getJSONArray("profiles"))
            assertEquals(name, listOf("rule-restored"), ConfigBuilderTestEnv.io { ProfileDatabase.rulesDao.allRules().map { it.name } })
            when (name) {
                "refresh" -> {
                    assertEquals(name, listOf("refreshed"), stored.filter { it.type != ProxyEntity.TYPE_TAILSCALE }.map { it.displayName() })
                    assertEquals(name, listOf("stored"), copied.filter { it.type != ProxyEntity.TYPE_TAILSCALE }.map { it.displayName() })
                }

                "insert" -> {
                    assertTrue(name, stored.any { it.displayName() == "inserted" })
                    assertFalse(name, copied.any { it.displayName() == "inserted" })
                }

                "backfill" -> {
                    assertTrue(name, stored.single { it.type == ProxyEntity.TYPE_TAILSCALE }.uuid.isNotBlank())
                    assertTrue(name, copied.single { it.type == ProxyEntity.TYPE_TAILSCALE }.uuid.isBlank())
                }
            }
        }
    }

    @Test
    fun aFailureAfterTheCopyRollsEverythingBackAndLeavesNoStagedFile() {
        val recovery = BackupRecovery(NekoBox.application)
        val before = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getAll().map { it.displayName() } to ProfileDatabase.rulesDao.allRules().map { it.name } }
        val content = rules("rule-restored").put("profiles", BackupFormatV2.encodeProfiles(listOf(ProxyEntity(id = 50L, groupId = 51L).putBean(socks("restored", 9)))))
            .put("groups", BackupFormatV2.encodeGroups(listOf(ProxyGroup(id = 51L, name = "restored"))))
        val db = ProfileDatabase.instance.openHelper.writableDatabase
        // The rules fail after the profiles were replaced in the same transaction.
        db.execSQL("CREATE TRIGGER refuse_rules BEFORE INSERT ON rules BEGIN SELECT RAISE(ABORT, 'refused'); END")
        val failure = try {
            ConfigBuilderTestEnv.io { runCatching { runBlocking { recovery.restore(content, BackupSections(profiles = true, rules = true, settings = false)) } }.exceptionOrNull() }
        } finally {
            db.execSQL("DROP TRIGGER refuse_rules")
        }

        assertTrue("$failure", failure is RestoreFailedException)
        assertEquals(before, ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getAll().map { it.displayName() } to ProfileDatabase.rulesDao.allRules().map { it.name } })
        assertEquals(listOf("${(failure as RestoreFailedException).recoveryId}.json"), recovery.directory.list()!!.toList())
    }

    @Test
    fun settingsWrittenDuringASettingsRestoreLandOnTopAndDeviceOnlyRowsStay() {
        val store = DataStore.configurationStore
        runBlocking {
            DataStore.approvePluginSigner("approved-before")
            store.awaitWrites()
        }
        val inside = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val recovery = BackupRecovery(NekoBox.application, pausing(inside, proceed))
        val content = JSONObject().put("version", BackupFormatV2.VERSION)
            .put("settings", BackupFormatV2.encodeSettings(listOf(KeyValuePair("restoredKey").put("restored"))))
        var copy = ""
        val restore = thread { copy = runBlocking { recovery.restore(content, BackupSections(profiles = false, rules = false, settings = true)) } }
        assertTrue(inside.await(10, TimeUnit.SECONDS))
        // An ordinary write-through setting and a durable signer approval, both after the copy was read.
        store.putString("writtenDuring", "during")
        val approval = thread { runBlocking { DataStore.approvePluginSigner("approved-during") } }
        approval.join(500)
        assertTrue(approval.isAlive)
        proceed.countDown()
        restore.join(10_000)
        approval.join(10_000)
        assertFalse(approval.isAlive)
        ConfigBuilderTestEnv.io {
            runBlocking { store.awaitWrites() }
            store.refreshBlocking()
        }

        val rows = ConfigBuilderTestEnv.io { PublicDatabase.kvPairDao.all().associateBy { it.key } }
        assertEquals("restored", rows["restoredKey"]?.string)
        assertEquals("during", rows["writtenDuring"]?.string)
        assertEquals(setOf("approved-before", "approved-during"), rows[Key.PLUGIN_SIGNER_APPROVALS]?.stringSet)
        assertEquals("restored", store.getString("restoredKey"))
        assertEquals("during", store.getString("writtenDuring"))
        assertEquals(setOf("approved-before", "approved-during"), DataStore.pluginSignerApprovals)
        // The copy has what was there before, and neither write made during the restore.
        val copied = BackupFormatV2.decodeSettings(recovery.readCopy(copy).getJSONArray("settings")).map { it.key }
        assertFalse(copied.contains("writtenDuring"))
        assertFalse(copied.contains("restoredKey"))
    }

    @Test
    fun aBackupWithARetiredThemeRestoresAsDynamicAndKeepsItsNightSetting() {
        // Written by hand, as an older app wrote it: the encoder maps the theme already.
        fun row(key: String, type: Int, bytes: ByteArray) = JSONObject().put("key", key).put("valueType", type).put("value", Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
        val settings = JSONArray()
            .put(row(Key.APP_THEME, KeyValuePair.TYPE_LONG, ByteBuffer.allocate(8).putLong(Theme.RETIRED_ACCENTS.first.toLong()).array()))
            .put(row(Key.NIGHT_THEME, KeyValuePair.TYPE_STRING, "2".toByteArray()))
        val content = JSONObject().put("version", BackupFormatV2.VERSION).put("settings", settings)
        ConfigBuilderTestEnv.io { runBlocking { BackupRecovery(NekoBox.application).restore(content, BackupSections(profiles = false, rules = false, settings = true)) } }

        assertEquals(Theme.DYNAMIC.toLong(), ConfigBuilderTestEnv.io { PublicDatabase.kvPairDao[Key.APP_THEME]?.long })
        assertEquals(Theme.DYNAMIC, DataStore.appTheme)
        assertEquals(2, DataStore.nightTheme)
    }

    private fun pausing(inside: CountDownLatch, proceed: CountDownLatch) = object : BackupRestoreOperations by DatabaseBackupRestoreOperations {
        override suspend fun replace(decoded: DecodedBackup, prepared: Closeable?, copy: (current: JSONObject) -> Unit) = DatabaseBackupRestoreOperations.replace(decoded, prepared) { current ->
            copy(current)
            inside.countDown()
            proceed.await()
        }
    }

    private fun rules(name: String) = JSONObject().put("version", BackupFormatV2.VERSION).put("rules", JSONArray().put(BackupFormatV2.encodeRule(RuleEntity(id = 2L, name = name))))

    private fun socks(name: String, host: Int) = SOCKSBean().applyDefaultValues().apply {
        this.name = name
        serverAddress = "192.0.2.$host"
        serverPort = 1080
    }
}
