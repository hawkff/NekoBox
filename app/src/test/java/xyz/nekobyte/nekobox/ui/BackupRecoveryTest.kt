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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.MAX_BACKUP_BYTES

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackupRecoveryTest {
    private val context = RuntimeEnvironment.getApplication()
    private val all = BackupSections(profiles = true, rules = true, settings = true)

    @Before
    fun clean() {
        BackupRecovery(context).directory.deleteRecursively()
    }

    @Test
    fun afterFailedRestoresThePreviousConfigurationIsTheDataFromBeforeTheFirstFailureForEverySectionTheyTouched() = runBlocking {
        val data = FakeData()
        val original = data.state()
        val recovery = BackupRecovery(context, data, data::document)

        // Profiles are replaced, then the rules fail: mixed data.
        data.failAt = "rules"
        val failure = assertThrows(RestoreFailedException::class.java) { runBlocking { recovery.restore(backup("a"), BackupSections(profiles = true, rules = true, settings = false)) } }
        assertEquals(listOf("profile-a"), data.profiles.map { it.displayName() })
        assertEquals(failure.recoveryId, recovery.previous()!!.id)
        assertFalse(recovery.previous()!!.finished)
        // A later restore that finishes does not make its copy of the mixed data the point.
        data.failAt = null
        recovery.restore(backup("b"), BackupSections(profiles = false, rules = false, settings = true))
        val point = recovery.previous()!!
        assertEquals(failure.recoveryId, point.id)
        assertEquals(all, point.sections)
        assertTrue(point.finished)

        recovery.restorePrevious(point)

        assertEquals(original, data.state())
    }

    @Test
    fun restorePreviousPutsBackOnlyTheSectionsTheLastRestoreReplaced() = runBlocking {
        val data = FakeData()
        val recovery = BackupRecovery(context, data, data::document)
        recovery.restore(backup("a"), BackupSections(profiles = false, rules = true, settings = false))
        assertEquals(listOf("rule-a"), data.rules.map { it.name })
        val point = recovery.previous()!!
        assertEquals(BackupSections(profiles = false, rules = true, settings = false), point.sections)
        // Made after the restore: not part of what it replaced, so it stays.
        data.settings = listOf(KeyValuePair("edited-after").put("kept"))

        recovery.restorePrevious(point)

        assertEquals(listOf("rule-original"), data.rules.map { it.name })
        assertEquals(listOf("edited-after"), data.settings.map { it.key })
        // Going back is a restore too: its copy is the next point, so the step can be repeated forward.
        assertEquals(BackupSections(profiles = false, rules = true, settings = false), recovery.previous()!!.sections)
        recovery.restorePrevious(recovery.previous()!!)
        assertEquals(listOf("rule-a"), data.rules.map { it.name })
    }

    @Test
    fun aSafetyCopyThatCannotBeKeptStopsTheRestoreBeforeAnyWrite() = runBlocking {
        val data = FakeData()
        val before = data.state()
        // Larger than a restore could read back.
        val tooLarge = BackupRecovery(context, data) { JSONObject().put("version", 2).put("padding", "x".repeat(MAX_BACKUP_BYTES.toInt())) }
        assertThrows(BackupTooLargeException::class.java) { runBlocking { tooLarge.restore(backup("a"), all) } }
        // No directory for the copy.
        tooLarge.directory.deleteRecursively()
        tooLarge.directory.writeText("not a directory")
        assertThrows(IllegalStateException::class.java) { runBlocking { BackupRecovery(context, data, data::document).restore(backup("a"), all) } }
        tooLarge.directory.delete()
        // A copy whose settings would not restore: Restore previous could not put them back.
        val truncated = KeyValuePair("truncated").apply {
            valueType = KeyValuePair.TYPE_LONG
            value = byteArrayOf()
        }
        val unreadable = BackupRecovery(context, data) { data.document().put("settings", JSONArray().put(BackupFormatV2.encodeSetting(truncated))) }
        assertThrows(IllegalStateException::class.java) { runBlocking { unreadable.restore(backup("a"), all) } }

        assertEquals(emptyList<String>(), data.calls)
        assertEquals(before, data.state())
        assertNull(BackupRecovery(context).previous())
    }

    @Test
    fun anUnsupportedVersionOrAStalePointIsRefusedBeforeACopyOrAWrite() = runBlocking {
        val data = FakeData()
        val recovery = BackupRecovery(context, data, data::document)
        assertThrows(IllegalStateException::class.java) { runBlocking { recovery.restore(backup("a").put("version", 4), all) } }
        assertFalse(recovery.directory.listFiles().orEmpty().any { it.extension == "json" })
        data.failAt = "rules"
        assertThrows(RestoreFailedException::class.java) { runBlocking { recovery.restore(backup("a"), BackupSections(profiles = false, rules = true, settings = false)) } }
        val shown = recovery.previous()!!
        // Another restore adds its sections to the same unfinished point while the dialog shows the old ones.
        data.failAt = null
        recovery.restore(backup("b"), BackupSections(profiles = false, rules = false, settings = true))
        assertEquals(shown.id, recovery.previous()!!.id)
        data.calls.clear()
        assertThrows(IllegalStateException::class.java) { runBlocking { recovery.restorePrevious(shown) } }
        assertEquals(emptyList<String>(), data.calls)
    }

    @Test
    fun aCancellationAfterTheFirstWriteStillNamesTheRecoveryCopy() = runBlocking {
        val data = FakeData()
        val recovery = BackupRecovery(context, data, data::document)
        data.onRules = { throw kotlinx.coroutines.CancellationException("timed out") }
        val failure = assertThrows(RestoreFailedException::class.java) { runBlocking { recovery.restore(backup("a"), all) } }
        assertEquals(listOf("profile-a"), data.profiles.map { it.displayName() })
        assertEquals(failure.recoveryId, recovery.previous()!!.id)
        assertFalse(recovery.previous()!!.finished)
    }

    @Test
    fun backupScreenAndLocalApiRestoresRunOneAfterTheOther() = runBlocking {
        val data = FakeData()
        val screen = BackupRecovery(context, data, data::document)
        val api = BackupRecovery(context, data, data::document)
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
            // The second restore has not taken its copy, nor written, while the first is in its rules.
            assertEquals(1, data.documents)
            assertEquals(listOf("profiles", "rules"), data.calls)
            release.complete(Unit)
            first.await()
            val secondId = second.await()
            assertEquals(listOf("profiles", "rules", "settings", "profiles", "rules", "settings"), data.calls)
            assertEquals(2, data.documents)
            assertEquals(secondId, screen.previous()!!.id)
            assertEquals(listOf("rule-b"), data.rules.map { it.name })
        }
    }

    private fun backup(name: String) = FakeData(name).document()

    private class FakeData(name: String = "original") : BackupRestoreOperations {
        val calls = mutableListOf<String>()
        var failAt: String? = null
        var onRules: suspend () -> Unit = {}
        var documents = 0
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

        override suspend fun replaceProfiles(profiles: List<ProxyEntity>, groups: List<ProxyGroup>) {
            calls += "profiles"
            check(failAt != "profiles")
            this.profiles = profiles
            this.groups = groups
        }

        override suspend fun replaceRules(rules: List<RuleEntity>) {
            calls += "rules"
            onRules()
            check(failAt != "rules")
            this.rules = rules
        }

        override suspend fun replaceSettings(settings: List<KeyValuePair>) {
            calls += "settings"
            check(failAt != "settings")
            this.settings = settings
        }
    }
}
