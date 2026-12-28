package xyz.nekobyte.nekobox.fmt

import android.app.Application
import android.database.sqlite.SQLiteException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.ui.BackupFormatV2
import xyz.nekobyte.nekobox.ui.DatabaseBackupRestoreOperations
import xyz.nekobyte.nekobox.ui.GroupDraft
import xyz.nekobyte.nekobox.ui.ServerCountries
import xyz.nekobyte.nekobox.ui.backupDocument
import xyz.nekobyte.nekobox.ui.decodeSections
import xyz.nekobyte.nekobox.ui.projectedCopyBytes
import xyz.nekobyte.nekobox.ui.restoreBackup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SelectionPolicyTest {
    private val lookup = ServerCountries.lookup
    private val primary = ProxyGroup(id = 1, name = "Home", isSelector = true, autoSelect = true)
    private val second = ProxyGroup(id = 2, name = "Work")
    private val third = ProxyGroup(id = 3, name = "Travel")

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.insert(listOf(primary, second, third)) }
    }

    @After
    fun tearDown() {
        ServerCountries.lookup = lookup
    }

    private fun socks(group: ProxyGroup, ip: String, custom: String = "") = ProfileDatabase.proxyDao.addProxy(
        ProxyEntity(groupId = group.id).putBean(
            SOCKSBean().apply {
                initializeDefaultValues()
                serverAddress = ip
                customOutboundJson = custom
            },
        ),
    )

    private fun current() = ProfileDatabase.groupDao.getById(primary.id)!!

    private fun SelectionPolicy.ids() = tiers(primary).map { tier -> tier.map { it.id } }

    @Test
    fun ordinaryAndManualSelectorsHaveNoPolicy() = ConfigBuilderTestEnv.io {
        assertNull(SelectionPolicy.load(primary))
        val policy = SelectionPolicy(balance = true)
        val configured = primary.copy(selectionPolicy = policy.encoded())
        assertNull(SelectionPolicy.load(configured.copy(autoSelect = false)))
        assertNull(SelectionPolicy.load(configured.copy(isSelector = false)))
        assertEquals(policy, SelectionPolicy.load(configured))
        assertNull(SelectionPolicy().encoded())
        assertNull(SelectionPolicy.load(primary.copy(selectionPolicy = SelectionPolicy().encoded("restored"))))
    }

    @Test
    fun priorityIsExplicitAndNeverRecursive() = ConfigBuilderTestEnv.io {
        val a = socks(primary, "node.example")
        val b = socks(second, "192.0.2.2")
        val c = socks(third, "192.0.2.3")
        ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = primary.id, type = 999, archivedData = byteArrayOf(1)))
        ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = primary.id).putBean(TailcatBean().apply { initializeDefaultValues() }))
        val hidden = ProxyGroup(id = 4, type = GroupType.PROXIES)
        ProfileDatabase.groupDao.createGroup(hidden)
        socks(hidden, "192.0.2.4")
        ProfileDatabase.groupDao.updateGroup(third.copy(selectionPolicy = SelectionPolicy(backups = listOf(second.id)).encoded()))
        assertEquals(listOf(listOf(a)), SelectionPolicy(balance = true).ids())
        val policy = SelectionPolicy(listOf(third.id, 1000, hidden.id, second.id))
        assertEquals(listOf(listOf(a), listOf(c), listOf(b)), policy.ids())
        ProfileDatabase.groupDao.deleteById(second.id)
        assertEquals(listOf(listOf(a), listOf(c)), policy.ids())
    }

    @Test
    fun onlyVerifiedLiteralAddressesInAllowedCountriesSurviveAcrossAllTiers() = ConfigBuilderTestEnv.io {
        val a = socks(primary, "192.0.2.1")
        socks(primary, "node.example")
        DataStore.rememberServerAddresses(mapOf("node.example" to "192.0.2.1"))
        socks(primary, "192.0.2.1", "{\"server\":\"192.0.2.9\"}")
        socks(second, "192.0.2.2")
        socks(second, "192.0.2.9")
        val c = socks(third, "2001:db8::1")
        ServerCountries.lookup = { addresses ->
            addresses.lines().joinToString("\n") { ip ->
                when (ip) {
                    "192.0.2.1", "2001:db8::1" -> "de"
                    "192.0.2.9" -> "fr"
                    else -> ""
                }
            }
        }
        val policy = SelectionPolicy(listOf(second.id, third.id), setOf("DE"))
        assertEquals(listOf(listOf(a), listOf(c)), policy.ids())
        ProfileDatabase.groupDao.updateGroup(primary.copy(landingProxy = c))
        assertEquals(listOf(listOf(c)), policy.ids())
        assertTrue(policy.copy(countries = setOf("US")).ids().isEmpty())
        ServerCountries.lookup = { "de" } // Truncated result must not broaden the selection.
        assertTrue(policy.ids().isEmpty())
    }

    @Test
    fun policiesTravelOnlyWithGroupsAndAnOpenDraftCannotReassignReusedIds() = runBlocking(Dispatchers.IO) {
        val policy = SelectionPolicy(listOf(third.id, second.id), setOf("DE"), true)
        ProfileDatabase.groupDao.updateGroup(primary.copy(selectionPolicy = policy.encoded()))
        val original = GroupDraft.of(current())
        val exported = backupDocument(profiles = true, rules = false, settings = true)
        assertEquals(5, exported.getInt("version"))
        assertEquals(2, backupDocument(false, false, true).getInt("version"))
        val withPolicy = decodeSections(exported, true, false, false)
        val plain = JSONObject(exported.toString()).put("groups", BackupFormatV2.encodeGroups(listOf(primary, second, third)))
        val projected = projectedCopyBytes(plain, plain.toString().toByteArray().size, withPolicy)
        assertEquals(exported.toString().toByteArray().size.toLong(), projected)
        val rows = BackupFormatV2.decodeSettings(exported.getJSONArray("settings"))
        assertTrue(rows.none { it.key.startsWith("selectionPolicy:") })
        restoreBackup(plain, false, false, true, DatabaseBackupRestoreOperations)
        assertEquals(original, GroupDraft.of(current()))
        restoreBackup(plain, true, false, false, DatabaseBackupRestoreOperations)
        assertNull(SelectionPolicy.load(current()))
        assertEquals(2, backupDocument(true, false, false).getInt("version"))
        assertNull(original.copy(name = "Changed").onto(GroupDraft.of(current()), original))
        val restored = GroupDraft.of(current())
        restoreBackup(exported, true, false, false, DatabaseBackupRestoreOperations)
        assertEquals(policy, SelectionPolicy.load(current()))
        assertNull(restored.copy(policy = policy).onto(GroupDraft.of(current()), restored))
        val generation = requireNotNull(restored.generation)
        assertTrue(runCatching { GroupManager.deleteGroup(primary.id, generation) {} }.exceptionOrNull() is IllegalStateException)
        assertEquals(exported.getJSONArray("groups").toString(), backupDocument(true, false, false).getJSONArray("groups").toString())
        ProfileDatabase.groupDao.deleteById(third.id)
        val afterDeletion = backupDocument(profiles = true, rules = false, settings = false)
        val decoded = decodeSections(afterDeletion, true, false, false).groups!!.single { it.id == primary.id }
        assertEquals(policy.copy(backups = listOf(second.id)), SelectionPolicy.load(decoded))
    }

    @Test
    fun failedGroupWriteCannotCommitItsPolicy() = runBlocking(Dispatchers.IO) {
        val before = primary.copy(selectionPolicy = SelectionPolicy(countries = setOf("DE")).encoded("restored"))
        ProfileDatabase.groupDao.updateGroup(before)
        val draft = GroupDraft.of(before).copy(name = "Changed", policy = SelectionPolicy(balance = true))
        val database = ProfileDatabase.instance.openHelper.writableDatabase
        database.execSQL("CREATE TEMP TRIGGER fail_policy AFTER UPDATE ON proxy_groups BEGIN SELECT RAISE(ABORT, 'forced failure'); END")
        try {
            val failure = runCatching { GroupManager.updateGroup(primary.id) { draft.applyTo(it, null) } }.exceptionOrNull()
            assertTrue(failure is SQLiteException)
            assertEquals(before, current())
        } finally {
            database.execSQL("DROP TRIGGER IF EXISTS fail_policy")
        }
        GroupManager.updateGroup(primary.id) { draft.applyTo(it, null) }
        assertEquals(draft, GroupDraft.of(current()))
        GroupManager.updateGroup(before.copy(name = "Renamed"))
        assertEquals(draft.copy(name = "Renamed"), GroupDraft.of(current()))
    }

    @Test
    fun aDanglingGroupOrInvalidCountryRefusesTheRestoreBeforeWriting() {
        val row = BackupFormatV2.encodeGroup(primary)
        val content = JSONObject().put("version", 2).put("profiles", JSONArray()).put("groups", JSONArray().put(row))
        for (invalid in listOf(SelectionPolicy(listOf(9)), SelectionPolicy(countries = setOf("ZZ")))) {
            row.put("selectionPolicy", invalid.json())
            assertThrows(IllegalArgumentException::class.java) { decodeSections(content, true, false, false) }
        }
    }
}
