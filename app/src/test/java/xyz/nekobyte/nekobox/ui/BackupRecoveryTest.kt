package xyz.nekobyte.nekobox.ui

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.MAX_BACKUP_BYTES
import java.io.Closeable

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackupRecoveryTest {
    private val context = RuntimeEnvironment.getApplication()
    private val all = BackupSections(profiles = true, rules = true, settings = true)
    private val rulesOnly = BackupSections(profiles = false, rules = true, settings = false)

    @Before
    @After
    fun clean() {
        BackupRecovery(context).directory.deleteRecursively()
        BackupRecovery.restartPending = false
    }

    @Test
    fun eachRestoreKeepsAVerifiedCopyOfAllDataAndOnlyTheNewestThreeStay() = runBlocking {
        val data = FakeData()
        val recovery = BackupRecovery(context, data)
        recovery.directory.mkdirs()
        // Left by a restore that stopped while writing its copy, and the restore point of an earlier version.
        java.io.File(recovery.directory, "00000000-0000-0000-0000-000000000000.json.tmp").writeText("{}")
        java.io.File(recovery.directory, "baseline").writeText("00000000-0000-0000-0000-000000000000")
        val original = data.document().toString()

        val ids = (1..4).map { recovery.restore(backup("restore-$it"), rulesOnly) }

        assertEquals(ids.takeLast(3).reversed(), recovery.copies().map { it.id })
        assertEquals(ids.takeLast(3).toSet().map { "$it.json" }.toSet(), recovery.directory.list()!!.toSet())
        // The first copy held the data from before the first restore, all of it.
        assertEquals(listOf("rule-restore-3"), BackupFormatV2.decodeRules(recovery.readCopy(ids.last()).getJSONArray("rules")).map { it.name })
        assertEquals(JSONObject(original).getJSONArray("settings").toString(), recovery.readCopy(ids.last()).getJSONArray("settings").toString())
    }

    @Test
    fun aCopyRestoresLikeABackupWithTheSectionsThatArePicked() = runBlocking {
        val data = FakeData()
        val recovery = BackupRecovery(context, data)
        val copy = recovery.restore(backup("a"), all)
        assertEquals(listOf("rule-a"), data.rules.map { it.name })
        // Made after the restore and not picked below: it stays.
        data.settings = listOf(KeyValuePair("edited-after").put("kept"))

        val second = recovery.restore(recovery.readCopy(copy), rulesOnly)

        assertEquals(listOf("rule-original"), data.rules.map { it.name })
        assertEquals(listOf("profile-a"), data.profiles.map { it.displayName() })
        assertEquals(listOf("edited-after"), data.settings.map { it.key })
        // Going back made its own copy first.
        assertEquals(listOf(second, copy), recovery.copies().map { it.id })
        assertEquals(listOf("rule-a"), BackupFormatV2.decodeRules(recovery.readCopy(second).getJSONArray("rules")).map { it.name })
    }

    @Test
    fun aRefusedImportOrCopyChangesNothingAndKeepsNoCopy() = runBlocking {
        val cases = listOf<Triple<String, JSONObject, ((FakeData) -> JSONObject)?>>(
            Triple("version 4", backup("a").put("version", 4), null),
            Triple("version 2.5", backup("a").put("version", 2.5), null),
            Triple("version \"2\"", backup("a").put("version", "2"), null),
            Triple("missing section", backup("a").apply { remove("rules") }, null),
            Triple("repeated setting", backup("a").apply { getJSONArray("settings").put(getJSONArray("settings").get(0)) }, null),
            Triple("copy over the limit", backup("a"), { _ -> JSONObject().put("version", 2).put("padding", "x".repeat(2 * 1024 * 1024)) }),
            Triple("copy that would not restore", backup("a"), { data -> data.document().put("profiles", JSONArray().put(JSONObject())) }),
        )
        for ((name, content, snapshot) in cases) {
            val data = FakeData()
            val before = data.state()
            var stopped = false
            if (snapshot != null) data.snapshot = { snapshot(data) }
            // A copy limit small enough for the padding above; the others are far below it.
            val recovery = BackupRecovery(context, data, copyLimit = 2L * 1024 * 1024)
            assertNotNull(name, runCatching { recovery.restore(content, all) { stopped = true } }.exceptionOrNull())
            assertEquals(name, emptyList<String>(), data.calls)
            // The import is checked before the VPN stops; the copy, inside the restore's transaction, after it.
            assertEquals(name, snapshot != null, stopped)
            assertEquals(name, before, data.state())
            assertEquals(name, emptyList<String>(), recovery.directory.list().orEmpty().toList())
        }
    }

    @Test
    fun aFailureDuringTheReplacementRollsBackAndNamesItsCopy() = runBlocking {
        for (failure in listOf<suspend () -> Unit>({ error("rules failed") }, { throw kotlinx.coroutines.CancellationException("timed out") })) {
            clean()
            val data = FakeData()
            data.onRules = failure
            val recovery = BackupRecovery(context, data)
            val thrown = assertThrows(RestoreFailedException::class.java) { runBlocking { recovery.restore(backup("a"), all) } }
            // The profiles replaced before the rules failed are rolled back with them.
            assertEquals(listOf("profile-original"), data.profiles.map { it.displayName() })
            assertEquals(listOf(thrown.recoveryId), recovery.copies().map { it.id })
            assertFalse(recovery.directory.list()!!.any { it.endsWith(".tmp") })
            // Unchanged data: its retries reuse that copy.
            repeat(3) { assertEquals(thrown.recoveryId, assertThrows(RestoreFailedException::class.java) { runBlocking { recovery.restore(backup("a"), all) } }.recoveryId) }
            assertEquals(listOf(thrown.recoveryId), recovery.copies().map { it.id })
        }
    }

    @Test
    fun aRestoreRefusedAtItsLastCheckKeepsTheCopiesAsTheyWere() = runBlocking {
        val data = FakeData()
        val recovery = BackupRecovery(context, data)
        val ids = (1..3).map { recovery.restore(backup("restore-$it"), rulesOnly) }
        data.calls.clear()
        val before = data.state()

        // As the local API refuses once the service started while the copy was made.
        assertThrows(IllegalStateException::class.java) { runBlocking { recovery.restore(backup("refused"), all) { error("service_running") } } }

        assertEquals(ids.reversed(), recovery.copies().map { it.id })
        assertEquals(ids.map { "$it.json" }.toSet(), recovery.directory.list()!!.toSet())
        assertEquals(emptyList<String>(), data.calls)
        assertEquals(before, data.state())
    }

    @Test
    fun aRestoreWhoseResultCouldNotBeCopiedIsRefusedBeforeAnyChange() = runBlocking {
        // About 12 MiB of settings in a copy, so 5 MiB of incoming rules would make the next copy too large.
        val big = KeyValuePair("big").put("x".repeat(9 * 1024 * 1024))
        fun rules(mebibytes: Int) = backup("a").put("rules", BackupFormatV2.encodeRules(listOf(RuleEntity(id = 3L, name = "r".repeat(mebibytes * 1024 * 1024)))))
        val data = FakeData().apply { settings = listOf(big) }
        // With a 16 MiB copy limit, a restore may leave at most 15 MiB.
        val recovery = BackupRecovery(context, data, copyLimit = MAX_BACKUP_BYTES)
        val refused = rules(5)
        assertTrue(refused.toString().length < MAX_BACKUP_BYTES)

        assertThrows(RestoreTooLargeException::class.java) { runBlocking { recovery.restore(refused, rulesOnly) } }
        assertEquals(emptyList<String>(), data.calls)
        assertEquals(emptyList<String>(), recovery.directory.list().orEmpty().toList())

        // Near the limit, but every state it can leave still fits a copy with room to spare.
        recovery.restore(rules(2), rulesOnly)
        assertEquals(listOf("rules"), data.calls)
        assertTrue(data.document().toString().length < MAX_BACKUP_BYTES)
    }

    @Test
    fun aServiceThatDoesNotStopInTimeLeavesEveryCopy() = runBlocking {
        val data = FakeData()
        val recovery = BackupRecovery(context, data)
        val ids = (1..3).map { recovery.restore(backup("restore-$it"), rulesOnly) }
        data.calls.clear()
        DataStore.serviceState = BaseService.State.Stopping
        try {
            assertThrows(IllegalStateException::class.java) { runBlocking { recovery.restore(backup("late"), all) { awaitServiceStopped(timeoutMillis = 300) } } }
        } finally {
            DataStore.serviceState = BaseService.State.Idle
        }
        assertEquals(ids.reversed(), recovery.copies().map { it.id })
        assertEquals(ids.map { "$it.json" }.toSet(), recovery.directory.list()!!.toSet())
        assertEquals(emptyList<String>(), data.calls)
    }

    @Test
    fun aCopyThatCannotBeKeptAfterTheStopSaysTheVpnWasStopped() = runBlocking {
        val data = FakeData()
        val recovery = BackupRecovery(context, data)
        val ids = (1..3).map { recovery.restore(backup("restore-$it"), rulesOnly) }
        data.calls.clear()
        var stopRequested = false
        // Current data that would not restore: the copy is refused inside the transaction, after the stop.
        data.snapshot = { data.document().put("profiles", JSONArray().put(JSONObject())) }
        val failure = runCatching { recovery.restore(backup("lost"), all) { stopRequested = true } }.exceptionOrNull() as Exception
        assertFalse(failure is RestoreFailedException)

        assertEquals(R.string.restore_stopped_nothing_restored, restoreFailureText(failure, stopRequested, stopped = true))
        // A stop that was asked for but not seen through, as when the wait for it timed out.
        assertEquals(R.string.restore_asked_stop_nothing_restored, restoreFailureText(failure, stopRequested, stopped = false))
        assertEquals(R.string.restore_nothing_changed, restoreFailureText(failure, stopRequested = false, stopped = false))
        assertEquals(ids.reversed(), recovery.copies().map { it.id })
        assertEquals(emptyList<String>(), data.calls)
    }

    @Test
    fun theSizeCheckCountsTheMarkerARestoredTailscaleRowGetsUpToTheHeadroomEdge() = runBlocking {
        fun node(uuid: String) = ProxyEntity(id = 5L, groupId = 2L, uuid = uuid).putBean(TailscaleBean().apply { initializeDefaultValues() })
        fun incoming(uuid: String) = FakeData("a").apply { profiles = profiles + node(uuid) }.document()
        fun decoded(content: JSONObject) = decodeSections(content, profile = true, rule = false, setting = false)
        val restore = BackupSections(profiles = true, rules = false, settings = false)
        // The copy before the restore, with an empty padding that each test run fills byte by byte.
        val current = FakeData().document().put("padding", "")
        val currentBytes = current.toString().toByteArray().size
        // A blank marker gets a 36-character one at commit: it counts as if it were there already.
        val projected = projectedCopyBytes(current, currentBytes, decoded(incoming("")))
        assertEquals(projectedCopyBytes(current, currentBytes, decoded(incoming("0".repeat(36)))), projected)
        // Refused above the copy limit less 1 MiB; here a copy limit of 16 MiB.
        val headroom = MAX_BACKUP_BYTES - BackupRecovery.COPY_HEADROOM - projected

        for ((padding, fits) in listOf(headroom to true, headroom + 1 to false)) {
            clean()
            val data = FakeData()
            data.snapshot = { data.document().put("padding", "x".repeat(padding.toInt())) }
            val recovery = BackupRecovery(context, data, copyLimit = MAX_BACKUP_BYTES)
            val result = runCatching { recovery.restore(incoming(""), restore) }.exceptionOrNull()
            if (fits) {
                assertNull("$padding", result)
            } else {
                assertTrue("$padding: $result", result is RestoreTooLargeException)
                assertEquals(emptyList<String>(), data.calls)
            }
        }
    }

    @Test
    fun aRefusedReplacementKeepsEveryCopyUntilARestoreSucceeds() = runBlocking {
        val data = FakeData()
        val recovery = BackupRecovery(context, data)
        val ids = (1..3).map { recovery.restore(backup("restore-$it"), rulesOnly) }
        // The replacement refuses and rolls back: its copy is kept, and nothing is pruned.
        data.refuseProfiles = true
        val refused = assertThrows(RestoreFailedException::class.java) { runBlocking { recovery.restore(backup("b"), all) } }.recoveryId
        assertEquals(listOf(refused) + ids.reversed(), recovery.copies().map { it.id })

        // The retry finds the data unchanged, reuses that copy, and once it succeeds the newest three stay.
        data.refuseProfiles = false
        assertEquals(refused, recovery.restore(backup("b"), all))
        assertEquals(listOf(refused, ids[2], ids[1]), recovery.copies().map { it.id })
    }

    @Test
    fun rulesOverTheImportLimitGoAndComeBackThroughTheirCopy() {
        ConfigBuilderTestEnv.reset()
        // About 15.5 MiB of rules in the database: under the 16 MiB of an imported backup, and their copy is near it.
        val rules = (1L..155L).map { RuleEntity(id = it, name = "r$it-" + "x".repeat(100 * 1024), userOrder = it) }
        ConfigBuilderTestEnv.io { ProfileDatabase.rulesDao.insert(rules) }
        val recovery = BackupRecovery(NekoBox.application).apply { directory.deleteRecursively() }
        fun names() = ConfigBuilderTestEnv.io { ProfileDatabase.rulesDao.allRules().map { it.name } }

        val copy = ConfigBuilderTestEnv.io { runBlocking { recovery.restore(JSONObject().put("version", BackupFormatV2.VERSION).put("rules", JSONArray()), rulesOnly) } }
        assertEquals(emptyList<String>(), names())
        assertTrue(recovery.copy(copy).length() > 15L * 1024 * 1024)

        // Going back grows the rules past 15 MiB again; the copy limit leaves room for it.
        ConfigBuilderTestEnv.io { runBlocking { recovery.restore(recovery.readCopy(copy), rulesOnly) } }
        assertEquals(rules.map { it.name }, names())
    }

    @Test
    fun aLeaseThatFailsToCloseAfterTheWriteStillReportsTheRestore() = runBlocking {
        val data = FakeData()
        data.leaseCloses = { throw java.io.IOException("lease release failed") }
        val recovery = BackupRecovery(context, data)
        val logged = mutableListOf<String>()
        val sink = Logs.sink
        Logs.sink = { logged += it }

        val id = try {
            recovery.restore(backup("a"), all, restartAfter = true)
        } finally {
            Logs.sink = sink
        }

        assertEquals(listOf("profile-a"), data.profiles.map { it.displayName() })
        assertEquals(id, recovery.copies().first().id)
        assertTrue(BackupRecovery.restartPending)
        assertTrue(logged.toString(), logged.any { "lease" in it })
    }

    @Test
    fun aProfileRestoreRefusedByTheCallersStopCheckKeepsEveryCopy() = runBlocking {
        val data = FakeData()
        val recovery = BackupRecovery(context, data)
        val ids = (1..3).map { recovery.restore(backup("restore-$it"), rulesOnly) }
        data.calls.clear()

        assertThrows(IllegalStateException::class.java) {
            runBlocking { recovery.restore(backup("b"), all, confirmStopped = { error("service_running") }) }
        }

        assertEquals(ids.reversed(), recovery.copies().map { it.id })
        assertEquals(ids.map { "$it.json" }.toSet(), recovery.directory.list()!!.toSet())
        assertEquals(emptyList<String>(), data.calls)
    }

    @Test
    fun onlyACopyNameNamesACopyFile() {
        val recovery = BackupRecovery(context)
        for (id in listOf("../settings", "baseline", "00000000-0000-0000-0000-000000000000.json", "")) {
            assertThrows(id, IllegalArgumentException::class.java) { recovery.copy(id) }
        }
        assertEquals("00000000-0000-0000-0000-000000000000.json", recovery.copy("00000000-0000-0000-0000-000000000000").name)
    }

    @Test
    fun anErrorDuringTheReplacementReleasesTheLeaseAndGoesOnUnchanged() = runBlocking {
        val data = FakeData()
        var released = false
        data.leaseCloses = { released = true }
        val error = AssertionError("broken")
        data.onRules = { throw error }
        val recovery = BackupRecovery(context, data)

        val thrown = runCatching { recovery.restore(backup("a"), all) }.exceptionOrNull()

        assertSame(error, thrown)
        assertTrue(released)
    }

    @Test
    fun aFailureInTheWorkAfterTheCommitStillReportsTheRestore() = runBlocking {
        val data = FakeData()
        val recovery = BackupRecovery(context, data)
        val ids = (1..3).map { recovery.restore(backup("restore-$it"), rulesOnly) }
        // As retiring a Tailscale identity or removing an orphan one can fail once the sections are written.
        data.afterCommit = { error("retirement failed") }
        val logged = mutableListOf<String>()
        val sink = Logs.sink
        Logs.sink = { logged += it }

        val id = try {
            recovery.restore(backup("a"), all, restartAfter = true)
        } finally {
            Logs.sink = sink
        }

        assertEquals(listOf("rule-a"), data.rules.map { it.name })
        assertTrue(BackupRecovery.restartPending)
        assertEquals(listOf(id, ids[2], ids[1]), recovery.copies().map { it.id })
        assertTrue(logged.toString(), logged.any { "finishing it failed" in it })
    }

    @Test
    fun aStoredSettingThatNoLongerReadsStaysOutOfTheCopy() = runBlocking {
        val data = FakeData()
        val truncated = KeyValuePair("truncated").apply {
            valueType = KeyValuePair.TYPE_LONG
            value = byteArrayOf()
        }
        data.snapshot = { data.document().apply { getJSONArray("settings").put(BackupFormatV2.encodeSetting(truncated)) } }
        val recovery = BackupRecovery(context, data)
        val sink = Logs.sink
        Logs.sink = {}

        val copy = try {
            recovery.restore(backup("a"), rulesOnly)
        } finally {
            Logs.sink = sink
        }

        assertEquals(listOf("rule-a"), data.rules.map { it.name })
        val decoded = decodeBackup(recovery.readCopy(copy), profile = true, rule = true, setting = true)
        assertEquals(listOf("setting-original"), decoded.settings!!.map { it.key })
    }

    @Test
    fun afterARestoreThatRestartsTheAppRestoresAreRefusedUntilItHas() = runBlocking {
        val data = FakeData()
        val recovery = BackupRecovery(context, data)
        recovery.restore(backup("a"), rulesOnly, restartAfter = true)
        data.calls.clear()

        assertThrows(RestartPendingException::class.java) { runBlocking { recovery.restore(backup("b"), rulesOnly) } }
        assertEquals(emptyList<String>(), data.calls)
        assertEquals(1, recovery.copies().size)
    }

    @Test
    fun backupScreenAndLocalApiRestoresRunOneAfterTheOther() = runBlocking {
        val data = FakeData()
        val screen = BackupRecovery(context, data)
        val api = BackupRecovery(context, data)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        data.onRules = {
            if (!entered.isCompleted) {
                entered.complete(Unit)
                release.await()
            }
        }
        withTimeout(10_000) {
            val first = async(Dispatchers.Default) { screen.restore(backup("a"), all) }
            entered.await()
            val second = async(Dispatchers.Default) { api.restore(backup("b"), all) }
            delay(300)
            // The second restore has not made its copy, nor written, while the first is in its rules.
            assertEquals(1, data.documents)
            assertEquals(listOf("profiles", "rules"), data.calls)
            release.complete(Unit)
            first.await()
            val secondId = second.await()
            assertEquals(listOf("profiles", "rules", "settings", "profiles", "rules", "settings"), data.calls)
            assertEquals(2, data.documents)
            assertEquals(secondId, screen.copies().first().id)
            assertEquals(listOf("rule-b"), data.rules.map { it.name })
        }
    }

    private fun backup(name: String) = FakeData(name).document()

    private class FakeData(name: String = "original") : BackupRestoreOperations {
        val calls = mutableListOf<String>()
        var onRules: suspend () -> Unit = {}
        var leaseCloses: () -> Unit = {}
        var refuseProfiles = false
        var afterCommit: suspend () -> Unit = {}
        var documents = 0
        var snapshot: () -> JSONObject = { document() }
        var profiles = listOf(
            ProxyEntity(id = 1L, groupId = 2L).putBean(
                SOCKSBean().apply {
                    initializeDefaultValues()
                    this.name = "profile-$name"
                    serverAddress = "192.0.2.1"
                    serverPort = 1080
                },
            ),
        )
        var groups = listOf(ProxyGroup(id = 2L, name = "group-$name"))
        var rules = listOf(RuleEntity(id = 3L, name = "rule-$name"))
        var settings = listOf(KeyValuePair("setting-$name").put("value-$name"))

        fun state() = listOf(profiles.map { it.displayName() }, groups.map { it.name }, rules.map { it.name }, settings.map { it.key to it.string })

        fun document(): JSONObject {
            documents++
            return JSONObject().put("version", BackupFormatV2.VERSION)
                .put("profiles", BackupFormatV2.encodeProfiles(profiles))
                .put("groups", BackupFormatV2.encodeGroups(groups))
                .put("rules", BackupFormatV2.encodeRules(rules))
                .put("settings", BackupFormatV2.encodeSettings(settings))
        }

        override suspend fun prepareProfiles(profiles: List<ProxyEntity>, confirmStopped: suspend () -> Unit): Closeable {
            confirmStopped()
            return Closeable { leaseCloses() }
        }

        override suspend fun replace(decoded: DecodedBackup, prepared: Closeable?, copy: (current: JSONObject) -> Unit): suspend () -> Unit {
            copy(snapshot())
            val (profiles0, groups0) = profiles to groups
            val (rules0, settings0) = rules to settings
            try {
                decoded.profiles?.let {
                    calls += "profiles"
                    check(!refuseProfiles) { "profiles refused" }
                    profiles = it
                    groups = decoded.groups!!
                }
                decoded.rules?.let {
                    calls += "rules"
                    onRules()
                    rules = it
                }
                decoded.settings?.let {
                    calls += "settings"
                    settings = it
                }
            } catch (e: Throwable) {
                // As the transaction rolls back.
                profiles = profiles0
                groups = groups0
                rules = rules0
                settings = settings0
                throw e
            }
            return afterCommit
        }
    }
}
