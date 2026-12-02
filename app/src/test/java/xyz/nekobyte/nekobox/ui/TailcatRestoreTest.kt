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
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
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
        override suspend fun replace(decoded: DecodedBackup, prepared: Closeable?, copy: (current: JSONObject) -> Unit): () -> Unit {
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
}
