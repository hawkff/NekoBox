package xyz.nekobyte.nekobox.ui

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.database.preference.PublicDatabase
import xyz.nekobyte.nekobox.fmt.ArchivedBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.FakeTailcatTools
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIngest
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import java.io.Closeable

/**
 * A restore runs every Tailcat profile through the checks of an import and derives its public key again, the restore
 * dialog counts the device keys it brings, and no restore leaves a Tailcat profile selected.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatRestoreTest {
    // Fictional, from the address alphabet.
    private val address = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
    private val key = "privkey:" + "0123456789abcdef".repeat(4)
    private val derived = "nodekey:" + "0123456789abcdef".repeat(4).reversed()
    private val tools = FakeTailcatTools()
    private val original = TailcatTools.runner
    private val sink = Logs.sink
    private val group = ProxyGroup(id = 1, name = "group")

    private fun tailcat(id: Long, privateKey: String = key) = ProxyEntity(id = id, groupId = group.id).putBean(
        TailcatBean().apply {
            initializeDefaultValues()
            address = this@TailcatRestoreTest.address
            clientPrivateKey = privateKey
            // Never trusted: a restore derives it again.
            clientPublicKey = "nodekey:" + "f".repeat(64)
            apps = mutableListOf("com.termux")
        },
    )

    private fun socks(id: Long) = ProxyEntity(id = id, groupId = group.id).putBean(
        SOCKSBean().apply {
            initializeDefaultValues()
            serverAddress = "192.0.2.$id"
        },
    )

    private fun document(profiles: List<ProxyEntity>? = null, settings: List<KeyValuePair>? = null) = JSONObject().put("version", BackupFormatV2.versionFor(profiles.orEmpty())).apply {
        profiles?.let {
            put("profiles", BackupFormatV2.encodeProfiles(it))
            put("groups", BackupFormatV2.encodeGroups(listOf(group)))
        }
        settings?.let { put("settings", BackupFormatV2.encodeSettings(it)) }
    }

    private class Recorded : BackupRestoreOperations {
        var profiles: List<ProxyEntity>? = null
        override suspend fun replace(decoded: DecodedBackup, prepared: Closeable?, copy: (current: JSONObject) -> Unit): suspend () -> Unit {
            profiles = decoded.profiles
            return {}
        }
    }

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        TailcatTools.runner = tools
        Logs.sink = {}
    }

    @After
    fun tearDown() {
        TailcatTools.runner = original
        Logs.sink = sink
    }

    @Test
    fun aRestoreDerivesThePublicKeyAgainAndKeepsTheGrants() = runBlocking {
        val content = document(listOf(tailcat(1), tailcat(2, privateKey = ""), socks(3)))
        assertEquals(1, tailcatKeysIn(content))
        val recorded = Recorded()
        restoreBackup(content, true, false, false, recorded)
        val restored = recorded.profiles!!.associate { it.id to it.requireBean() }
        val keyed = restored.getValue(1) as TailcatBean
        assertEquals(key, keyed.clientPrivateKey)
        assertEquals(derived, keyed.clientPublicKey)
        assertEquals(listOf("com.termux"), keyed.apps)
        val keyless = restored.getValue(2) as TailcatBean
        assertEquals("", keyless.clientPublicKey)
        assertEquals(listOf("com.termux"), keyless.apps)
        assertTrue(tools.commands.contains("pubkey"))
    }

    @Test
    fun aTailcatProfileTheParserRefusesStopsTheRestoreBeforeAnyWrite() = runBlocking {
        tools.parseCode = "malformed"
        val recorded = Recorded()
        val failure = runCatching { restoreBackup(document(listOf(tailcat(1), socks(2))), true, false, false, recorded) }.exceptionOrNull()
        assertTrue("$failure", failure is TailcatIngest.Refused)
        assertFalse(failure!!.message!!.contains(address))
        assertEquals(null, recorded.profiles)
        // Rules and settings alone restore without the profiles' checks.
        tools.commands.clear()
        restoreBackup(document(listOf(tailcat(1)), listOf(KeyValuePair(Key.REMOTE_DNS).put("https://resolver.example/dns-query"))), false, false, true, recorded)
        assertEquals(emptyList<String>(), tools.commands)
    }

    @Test
    fun theDialogCountsTheKeysAndSeesWhatACopyLoses() {
        assertEquals(1, tailcatKeysIn(document(listOf(tailcat(1), tailcat(2, privateKey = ""), socks(3)))))
        assertEquals(0, tailcatKeysIn(document(listOf(socks(3)))))
        // A record that does not decode counts none; the restore refuses it.
        val broken = document(listOf(tailcat(1))).apply { getJSONArray("profiles").getJSONObject(0).put("bean", "AAAA") }
        assertEquals(0, tailcatKeysIn(broken))

        assertFalse(ConfigBuilderTestEnv.io { copyDropsTailcatGrants() })
        // An archive under Tailcat's id that is a Tailcat profile with a key: the copy keeps it without.
        val archived = ArchivedBean(ProxyEntity.TYPE_TAILCAT, KryoConverters.serialize(tailcat(4).requireBean()))
        ConfigBuilderTestEnv.io {
            ProfileDatabase.groupDao.createGroup(group)
            ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group.id).putBean(ArchivedBean(ProxyEntity.TYPE_TAILCAT, byteArrayOf(1, 2, 3))))
        }
        assertFalse(ConfigBuilderTestEnv.io { copyDropsTailcatGrants() })
        ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group.id).putBean(archived)) }
        assertTrue(ConfigBuilderTestEnv.io { copyDropsTailcatGrants() })
    }

    @Test
    fun aRestoreNeverLeavesATailcatProfileSelected() = runBlocking(Dispatchers.IO) {
        fun selection(id: Long) = listOf(KeyValuePair(Key.PROFILE_ID).put(id))
        suspend fun restoreSettings(selected: Long, before: Long): Long {
            DataStore.selectedProxy = before
            restoreBackup(document(settings = selection(selected)), false, false, true, DatabaseBackupRestoreOperations)
            return DataStore.selectedProxy
        }
        ProfileDatabase.groupDao.createGroup(group)
        ProfileDatabase.proxyDao.insert(listOf(socks(1), socks(2), tailcat(3)))
        // Settings from another installation select a profile that is a Tailcat one here: the previous selection stays.
        assertEquals(1L, restoreSettings(selected = 3, before = 1))
        // When the previous one can't be selected either, none is.
        assertEquals(0L, restoreSettings(selected = 3, before = 3))
        assertEquals(0L, restoreSettings(selected = 3, before = 99))
        // A selection of a profile that does not exist here counts as one that can't be selected.
        assertEquals(1L, restoreSettings(selected = 99, before = 1))
        // A selectable one is restored as it is.
        assertEquals(2L, restoreSettings(selected = 2, before = 1))

        // Profiles alone: the restored table puts a Tailcat profile under the selected id.
        DataStore.selectedProxy = 2
        restoreBackup(document(listOf(socks(1), tailcat(2))), true, false, false, DatabaseBackupRestoreOperations)
        assertEquals(0L, DataStore.selectedProxy)
        assertEquals(derived, ProfileDatabase.proxyDao.getById(2)!!.tailcatBean!!.clientPublicKey)

        // A stored selection that no longer reads selects nothing and stops no restore.
        PublicDatabase.kvPairDao.put(
            KeyValuePair(Key.PROFILE_ID).apply {
                valueType = KeyValuePair.TYPE_LONG
                value = byteArrayOf(1)
            },
        )
        restoreBackup(document(listOf(socks(1), socks(4))), true, false, false, DatabaseBackupRestoreOperations)
        assertEquals(listOf(1L, 4L), ProfileDatabase.proxyDao.getAll().map { it.id }.sorted())
    }

    // A profiles-only restore checks the selection after its commit: a failed one changes nothing, and a selection made
    // between the commit and the check is kept.
    @Test
    fun aProfilesOnlyRestoreTouchesTheSelectionOnlyAfterItsCommit() = runBlocking(Dispatchers.IO) {
        ProfileDatabase.groupDao.createGroup(group)
        ProfileDatabase.proxyDao.insert(listOf(socks(1), socks(2)))
        DataStore.selectedProxy = 2
        DataStore.configurationStore.awaitWrites()
        // Profile 2 becomes a Tailcat one, then the rules (a repeated id) fail the transaction.
        val failing = DecodedBackup(listOf(socks(1), tailcat(2)), listOf(group), listOf(RuleEntity(id = 1, name = "a"), RuleEntity(id = 1, name = "b")), null)
        assertTrue(runCatching { failing.commit(DatabaseBackupRestoreOperations) }.isFailure)
        assertEquals(2L, DataStore.selectedProxy)
        assertEquals(2L, PublicDatabase.kvPairDao[Key.PROFILE_ID]!!.long)
        assertTrue(ProfileDatabase.proxyDao.getById(2)!!.isSelectable())

        // Between the commit and the check, another selection lands: through this process's settings cache, or straight
        // in the settings database, as the background process's quick toggle writes it.
        fun pickingMeanwhile(pick: () -> Unit) = object : BackupRestoreOperations by DatabaseBackupRestoreOperations {
            override suspend fun replace(decoded: DecodedBackup, prepared: Closeable?, copy: (current: JSONObject) -> Unit): suspend () -> Unit {
                val after = DatabaseBackupRestoreOperations.replace(decoded, prepared, copy)
                return {
                    pick()
                    after()
                }
            }
        }
        restoreBackup(document(listOf(socks(1), tailcat(2))), true, false, false, pickingMeanwhile { DataStore.selectedProxy = 1 })
        assertEquals(1L, DataStore.selectedProxy)
        assertEquals(1L, PublicDatabase.kvPairDao[Key.PROFILE_ID]!!.long)

        restoreBackup(document(listOf(socks(1), socks(2))), true, false, false, DatabaseBackupRestoreOperations)
        DataStore.selectedProxy = 2
        restoreBackup(document(listOf(socks(1), tailcat(2))), true, false, false, pickingMeanwhile { PublicDatabase.kvPairDao.put(KeyValuePair(Key.PROFILE_ID).put(1L)) })
        assertEquals(1L, PublicDatabase.kvPairDao[Key.PROFILE_ID]!!.long)
        assertEquals(1L, DataStore.selectedProxy)

        // Nobody selected anything meanwhile: the one the restored profiles make ineligible gives way to none.
        restoreBackup(document(listOf(socks(1), socks(2))), true, false, false, DatabaseBackupRestoreOperations)
        DataStore.selectedProxy = 2
        restoreBackup(document(listOf(socks(1), tailcat(2))), true, false, false, DatabaseBackupRestoreOperations)
        assertEquals(0L, PublicDatabase.kvPairDao[Key.PROFILE_ID]!!.long)
        assertEquals(0L, DataStore.selectedProxy)
    }

    // The copy made before a restore holds the stored Tailcat profiles; one the current checks refuse stops the restore
    // before any change, by name, and a valid one comes back from the copy.
    @Test
    fun aStoredTailcatProfileTheChecksRefuseStopsTheRestoreFirst() = runBlocking(Dispatchers.IO) {
        val context = xyz.nekobyte.nekobox.NekoBox.application
        val recovery = BackupRecovery(context)
        recovery.directory.deleteRecursively()
        ProfileDatabase.groupDao.createGroup(group)
        ProfileDatabase.proxyDao.insert(listOf(socks(1), tailcat(2).apply { requireBean().name = "Mac" }))
        ProfileDatabase.rulesDao.insert(listOf(RuleEntity(id = 1, name = "before")))
        val rulesOnly = BackupSections(profiles = false, rules = true, settings = false)
        fun rules(name: String) = JSONObject().put("version", BackupFormatV2.VERSION).put("rules", BackupFormatV2.encodeRules(listOf(RuleEntity(id = 1, name = name))))

        tools.parseCode = "malformed"
        val refused = runCatching { recovery.restore(rules("refused"), rulesOnly) }.exceptionOrNull()
        assertTrue("$refused", refused is StoredTailcatInvalidException)
        assertEquals(app.getString(R.string.restore_tailcat_stored_invalid, "Mac", app.getString(R.string.tailcat_address_invalid)), refused!!.message)
        assertEquals(listOf("before"), ProfileDatabase.rulesDao.allRules().map { it.name })
        assertEquals(emptyList<RestoreCopy>(), recovery.copies())

        tools.parseCode = null
        val copy = recovery.restore(rules("after"), rulesOnly)
        val stored = ProfileDatabase.proxyDao.getById(2)!!.tailcatBean!!
        ProfileDatabase.proxyDao.deleteByIds(listOf(2L))
        recovery.restore(recovery.readCopy(copy), BackupSections(profiles = true, rules = true, settings = false))
        assertEquals(listOf("before"), ProfileDatabase.rulesDao.allRules().map { it.name })
        val restored = ProfileDatabase.proxyDao.getById(2)!!.tailcatBean!!
        assertEquals(listOf(stored.address, stored.clientPrivateKey, stored.apps), listOf(restored.address, restored.clientPrivateKey, restored.apps))
        assertEquals(derived, restored.clientPublicKey)
        check(recovery.directory.deleteRecursively())
    }
}
