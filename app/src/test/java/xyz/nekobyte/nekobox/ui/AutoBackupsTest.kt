package xyz.nekobyte.nekobox.ui

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AutoBackupsTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val treeA = "content://fake/tree/A"
    private val treeB = "content://fake/tree/B"

    /** A picked folder: documents by uri, in creation order; another installation may write into it too. */
    private class FakeFolder : AutoBackupFolder {
        val files = linkedMapOf<String, ByteArray>()
        val names = mutableMapOf<String, String>()
        var writable = true
        var damageReads = false

        // A provider whose documents are paths: a removed file's document goes to the next new file.
        var reuseDocuments = false
        val unreadable = mutableSetOf<String>()
        val deleted = mutableListOf<String>()
        var beforeList: () -> Unit = {}
        private var next = 0
        override fun canWrite(tree: String) = writable
        override fun create(tree: String, name: String): String {
            if (listedNames(tree).containsKey(name)) throw IOException("exists")
            val uri = if (reuseDocuments) generateSequence(1) { it + 1 }.map { "$tree/doc$it" }.first { it !in files } else "$tree/doc${++next}"
            files[uri] = ByteArray(0)
            names[uri] = name
            return uri
        }
        override fun write(document: String, bytes: ByteArray) {
            files[document] = bytes
        }
        override fun read(document: String, limit: Long): ByteArray {
            if (document in unreadable) throw IOException("The provider did not answer")
            return files.getValue(document).let { if (damageReads) it.copyOf(it.size - 1) else it }
        }
        override fun list(tree: String) = beforeList().let { listedNames(tree) }
        fun listedNames(tree: String) = names.filterKeys { it.startsWith("$tree/") }.entries
            .groupBy({ it.value }, { it.key }).filterValues { it.size == 1 }.mapValues { it.value.single() }
        override fun delete(document: String) {
            remove(document)
            deleted += document
        }
        fun remove(document: String) {
            files.remove(document)
            names.remove(document)
        }
        fun put(tree: String, name: String, bytes: ByteArray) = create(tree, name).also { files[it] = bytes }
        fun inTree(tree: String) = files.keys.filter { it.startsWith("$tree/") }
    }

    /** The Keystore: one AES key per alias, the associated data checked like GCM does. */
    private class FakeKeys : AutoBackupKeyWrap {
        val keys = mutableMapOf<String, ByteArray>()
        var unavailable = false
        override fun wrap(alias: String, key: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
            val device = ByteArray(32).also(SecureRandom()::nextBytes).also { keys[alias] = it }
            val iv = ByteArray(12).also(SecureRandom()::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(device, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return iv to cipher.doFinal(key)
        }
        override fun unwrap(alias: String, iv: ByteArray, wrapped: ByteArray, aad: ByteArray): ByteArray {
            if (unavailable) throw AutoBackupKeyUnavailableException(IllegalStateException("keystore busy"))
            val device = keys[alias] ?: throw AutoBackupKeyLostException(null)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(device, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return try {
                cipher.doFinal(wrapped)
            } catch (e: AEADBadTagException) {
                throw AutoBackupKeyLostException(e)
            }
        }
        override fun delete(alias: String) {
            keys.remove(alias)
        }
    }

    private lateinit var folder: FakeFolder
    private lateinit var keys: FakeKeys
    private lateinit var stateFile: File
    private var document = document("first-rule")
    private var now = 1_800_000_000_000L

    // Stands in for libcore's scrypt.
    private fun derive(password: String, salt: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(password.toByteArray() + salt)

    private fun backups(snapshot: suspend () -> JSONObject = { JSONObject(document.toString()) }) = AutoBackups(stateFile, folder, keys, snapshot, ::derive) { now }

    private fun <T> io(block: suspend () -> T): T = runBlocking { withContext(Dispatchers.IO) { block() } }

    private fun document(ruleName: String, traffic: Long = 0L) = JSONObject().put("version", BackupFormatV2.VERSION)
        .put(
            "profiles",
            BackupFormatV2.encodeProfiles(
                listOf(
                    ProxyEntity(id = 10L, groupId = 20L, tx = traffic, rx = traffic, ping = traffic.toInt()).apply {
                        putBean(
                            SOCKSBean().apply {
                                serverAddress = "192.0.2.10"
                                serverPort = 1080
                                name = "fixture"
                                initializeDefaultValues()
                            },
                        )
                    },
                ),
            ),
        )
        .put("groups", BackupFormatV2.encodeGroups(listOf(ProxyGroup(id = 20L, name = "fixture-group"))))
        .put("rules", BackupFormatV2.encodeRules(listOf(RuleEntity(id = 30L, name = ruleName, domains = "example.invalid"))))
        .put("settings", BackupFormatV2.encodeSettings(listOf(KeyValuePair("ordinary-setting").put("value"))))

    private fun open(uri: String, password: String) = BackupEnvelope.decrypt(parseBackupJson(folder.files.getValue(uri))) { salt -> derive(password, salt) }

    private fun state() = JSONObject(stateFile.readText())

    private val logSink = Logs.sink

    @Before
    fun setup() {
        // Logs go to libcore, which JVM tests do not load.
        Logs.sink = {}
        ConfigBuilderTestEnv.reset()
        folder = FakeFolder()
        keys = FakeKeys()
        stateFile = File(temporary.root, "auto-backup.json")
    }

    @After
    fun cleanup() {
        Logs.sink = logSink
    }

    @Test
    fun aBackupOpensWithThePasswordAloneEvenAfterTheDeviceKeyIsGone() {
        io { backups().enable(treeA, "long passphrase one") }
        val written = io { backups().run() } as AutoBackupOutcome.Written
        assertEquals("first-rule", open(written.document, "long passphrase one").getJSONArray("rules").getJSONObject(0).getString("name"))
        assertThrows(WrongBackupPasswordException::class.java) { open(written.document, "another passphrase") }
        keys.keys.clear()
        assertEquals(BackupFormatV2.VERSION, open(written.document, "long passphrase one").getInt("version"))
        // Without the device key no new backup is written, and the failure says what to do.
        val failed = io { backups().run(force = true) } as AutoBackupOutcome.Failed
        assertFalse(failed.retry)
        assertEquals(app().getString(R.string.auto_backup_key_lost), failed.reason)
        assertEquals(1, folder.inTree(treeA).size)
    }

    @Test
    fun onlyAChangeThatCountsWritesANewFile() {
        io { backups().enable(treeA, "long passphrase one") }
        assertTrue(io { backups().run() } is AutoBackupOutcome.Written)
        document = document("first-rule", traffic = 12345L)
        assertTrue(io { backups().run() } is AutoBackupOutcome.Unchanged)
        document = document("renamed-rule", traffic = 12345L)
        assertTrue(io { backups().run() } is AutoBackupOutcome.Written)
        assertTrue(io { backups().run(force = true) } is AutoBackupOutcome.Written)
        assertEquals(3, folder.inTree(treeA).size)
        // A skipped run encrypts nothing.
        assertEquals(3L, state().getJSONObject("epoch").getLong("encryptions"))
    }

    @Test
    fun pruningDeletesOnlyThisInstallationsOldestFilesInWriteOrder() {
        // Another installation's file, named as this one would name it, in the same folder.
        val foreign = folder.put(treeA, AutoBackups.fileName(now - 10_000_000L, 1), byteArrayOf(1))
        io { backups().enable(treeA, "long passphrase one", keep = 3) }
        val written = (1..5).map {
            now += 1000
            (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        }
        assertEquals(written.takeLast(3).toSet() + foreign, folder.inTree(treeA).toSet())
        assertEquals(written.take(2), folder.deleted)
        assertEquals(3, state().getJSONArray("documents").length())
    }

    @Test
    fun aBackupRemovedOutsideTheAppDoesNotCountTowardKeep() {
        io { backups().enable(treeA, "long passphrase one", keep = 3) }
        val (first, second, _) = (1..3).map {
            now += 1000
            (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        }
        folder.remove(second)
        now += 1000
        val fourth = (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        // Three backups still exist: the oldest stays.
        assertTrue(first in folder.files)
        assertTrue(fourth in folder.files)
        assertEquals(emptyList<String>(), folder.deleted)
        assertEquals(3, state().getJSONArray("documents").length())
    }

    @Test
    fun aDocumentReusedForANewBackupIsCountedOnceAndNoGoodBackupGoes() {
        folder.reuseDocuments = true
        io { backups().enable(treeA, "long passphrase one", keep = 3) }
        val (a, b, c) = (1..3).map {
            now += 1000
            (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        }
        folder.remove(c)
        now += 1000
        val d = (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        // The provider gave D the document C had: C's record no longer finds a file of its name.
        assertEquals(c, d)
        assertEquals(setOf(a, b, d), folder.inTree(treeA).toSet())
        assertEquals(emptyList<String>(), folder.deleted)
        assertEquals(3, state().getJSONArray("documents").length())
    }

    @Test
    fun nothingIsPrunedWhenTheNewBackupIsGoneFromTheListing() {
        io { backups().enable(treeA, "long passphrase one", keep = 1) }
        val a = (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        // The new file goes after it read back and before the folder is listed for pruning.
        folder.beforeList = { folder.inTree(treeA).filter { it != a }.forEach(folder::remove) }
        now += 1000
        assertTrue(io { backups().run(force = true) } is AutoBackupOutcome.Written)
        assertEquals(listOf(a), folder.inTree(treeA))
        assertEquals(emptyList<String>(), folder.deleted)
        assertEquals(2, state().getJSONArray("documents").length())
    }

    @Test
    fun aFolderStillLoadingIsNotPrunedAndKeepsEveryRecord() {
        io { backups().enable(treeA, "long passphrase one", keep = 1) }
        val a = (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        folder.beforeList = { throw IOException("The backup folder is still loading") }
        now += 1000
        val b = (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        assertEquals(setOf(a, b), folder.inTree(treeA).toSet())
        assertEquals(2, state().getJSONArray("documents").length())
        // Loaded: the next run prunes as usual.
        folder.beforeList = {}
        now += 1000
        val c = (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        assertEquals(listOf(c), folder.inTree(treeA))
    }

    @Test
    fun cleanupLeftUnfinishedIsDoneByALaterRunWithNothingChanged() {
        io { backups().enable(treeA, "long passphrase one", keep = 1) }
        val a = (io { backups().run() } as AutoBackupOutcome.Written).document
        // A change is backed up while A cannot be read: A stays, its cleanup pending.
        folder.unreadable += a
        document = document("changed-rule")
        val b = (io { backups().run() } as AutoBackupOutcome.Written).document
        assertEquals(setOf(a, b), folder.inTree(treeA).toSet())
        assertTrue(state().optBoolean("pruneNeeded"))
        // Nothing changes since; once A reads again, an ordinary run cleans up.
        folder.unreadable.clear()
        assertTrue(io { backups().run() } is AutoBackupOutcome.Unchanged)
        assertEquals(listOf(b), folder.inTree(treeA))
        assertFalse(state().optBoolean("pruneNeeded"))

        // The same after a listing that failed once.
        document = document("changed-again")
        var failures = 1
        folder.beforeList = { if (failures-- > 0) throw IOException("The provider did not answer") }
        val c = (io { backups().run() } as AutoBackupOutcome.Written).document
        assertEquals(setOf(b, c), folder.inTree(treeA).toSet())
        assertTrue(io { backups().run() } is AutoBackupOutcome.Unchanged)
        assertEquals(listOf(c), folder.inTree(treeA))
    }

    @Test
    fun aBackupThatCannotBeReadNowKeepsItsRecordAndIsNeitherCountedNorDeleted() {
        io { backups().enable(treeA, "long passphrase one", keep = 1) }
        val a = (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        folder.unreadable += a
        now += 1000
        val b = (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        assertTrue(a in folder.files)
        assertEquals(2, state().getJSONArray("documents").length())
        // Readable again: a later run prunes it.
        folder.unreadable.clear()
        now += 1000
        val c = (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        assertEquals(setOf(a, b), folder.deleted.toSet())
        assertEquals(listOf(c), folder.inTree(treeA))
    }

    @Test
    fun aFileReplacedAtARecordedPlaceIsNeitherCountedNorDeleted() {
        io { backups().enable(treeA, "long passphrase one", keep = 1) }
        val first = (io { backups().run() } as AutoBackupOutcome.Written).document
        // A provider that names files by path may give the place to another file.
        folder.files[first] = "someone else's file".toByteArray()
        now += 1000
        // Nothing changed, but the newest backup is not there any more: a new one is written.
        val second = (io { backups().run() } as AutoBackupOutcome.Written).document
        assertEquals("someone else's file", folder.files.getValue(first).toString(Charsets.UTF_8))
        assertTrue(second in folder.files)
        assertEquals(emptyList<String>(), folder.deleted)
        // A newest backup removed outside the app is written again as well.
        folder.remove(second)
        now += 1000
        assertTrue(io { backups().run() } is AutoBackupOutcome.Written)
    }

    @Test
    fun aClockSetBackNeverPrunesTheBackupJustWritten() {
        io { backups().enable(treeA, "long passphrase one", keep = 1) }
        val first = (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        now -= 86_400_000L
        val second = (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        assertEquals(listOf(second), folder.inTree(treeA))
        assertEquals(listOf(first), folder.deleted)
    }

    @Test
    fun aNewFolderGetsAFileAtOnceAndTheOldOneIsLeftAlone() {
        io { backups().enable(treeA, "long passphrase one", keep = 1) }
        val inA = (io { backups().run() } as AutoBackupOutcome.Written).document
        assertEquals(treeA, io { backups().changeFolder(treeB) })
        assertTrue(io { backups().run() } is AutoBackupOutcome.Written)
        assertTrue(io { backups().run(force = true) } is AutoBackupOutcome.Written)
        assertEquals(listOf(inA), folder.inTree(treeA))
        assertEquals(1, folder.inTree(treeB).size)
    }

    @Test
    fun aLowerKeepOrTheSameFolderAgainPrunesWhatThisInstallationWrote() {
        io { backups().enable(treeA, "long passphrase one", keep = 5) }
        val written = (1..4).map {
            now += 1000
            (io { backups().run(force = true) } as AutoBackupOutcome.Written).document
        }
        // The same folder picked again keeps the record of what was written there.
        assertEquals(treeA, io { backups().changeFolder(treeA) })
        assertEquals(4, state().getJSONArray("documents").length())
        // A lower count is not left waiting for a change of data: the next ordinary run writes and prunes.
        io { backups().setKeep(3) }
        now += 1000
        val newest = (io { backups().run() } as AutoBackupOutcome.Written).document
        assertEquals((written.takeLast(2) + newest).toSet(), folder.inTree(treeA).toSet())
        assertEquals(written.take(2).toSet(), folder.deleted.toSet())
        assertTrue(io { backups().run() } is AutoBackupOutcome.Unchanged)
    }

    @Test
    fun aFailureStaysUntilAVerifiedBackupAndAFileThatDidNotReadBackIsRemoved() {
        io { backups().enable(treeA, "long passphrase one") }
        folder.damageReads = true
        assertTrue(io { backups().run() } is AutoBackupOutcome.Failed)
        assertTrue(folder.inTree(treeA).isEmpty())
        assertNotNull(backups().status()!!.failure)
        // Nothing changed, but the failure is not a backup: the next run writes again.
        assertTrue(io { backups().run() } is AutoBackupOutcome.Failed)
        folder.damageReads = false
        assertTrue(io { backups().run() } is AutoBackupOutcome.Written)
        assertNull(backups().status()!!.failure)
        assertEquals(now, backups().status()!!.lastSuccess)
    }

    @Test
    fun aFailureIsReportedAndRetriedEvenWhenItsStateCannotBeSaved() {
        io { backups().enable(treeA, "long passphrase one") }
        assertTrue(io { backups().run() } is AutoBackupOutcome.Written)
        // Private storage refuses writes: the staged state file cannot be created.
        val staged = File(stateFile.path + ".tmp").apply { mkdirs() }
        folder.writable = false
        val failed = io { backups().run() } as AutoBackupOutcome.Failed
        assertTrue(failed.retry)
        assertEquals(app().getString(R.string.auto_backup_folder_lost), failed.reason)
        assertEquals(failed.reason, backups().status()!!.failure)
        // A change that needs a write of the state fails the same way, reported and retried.
        folder.writable = true
        document = document("changed-rule")
        val unsaved = io { backups().run() } as AutoBackupOutcome.Failed
        assertTrue(unsaved.retry)
        assertEquals(app().getString(R.string.auto_backup_state_failed), unsaved.reason)
        // Storage back, data unchanged since: the failure in memory still makes the run write, verify, and clear it.
        staged.delete()
        document = document("first-rule")
        assertTrue(io { backups().run() } is AutoBackupOutcome.Written)
        assertNull(backups().status()!!.failure)
        assertTrue(io { backups().run() } is AutoBackupOutcome.Unchanged)
        // An unreadable state is reported too, and a new Keep is refused with the error the screen shows, nothing written.
        stateFile.writeText("{not json")
        assertTrue((io { backups().run() } as AutoBackupOutcome.Failed).retry)
        assertNotNull(backups().status()!!.failure)
        assertThrows(AutoBackupStateException::class.java) { io { backups().setKeep(1) } }
        assertEquals("{not json", stateFile.readText())
        stateFile.delete()
    }

    @Test
    fun turningOffFailsWithoutTouchingTheDeviceKeyWhenTheStateCannotBeRemoved() {
        io { backups().enable(treeA, "long passphrase one") }
        // Something the app cannot delete stands where the state is.
        stateFile.delete()
        File(stateFile, "held").apply { parentFile!!.mkdirs() }.writeText("")
        assertThrows(AutoBackupStateException::class.java) { io { backups().disable() } }
        assertEquals(1, keys.keys.size)
        File(stateFile, "held").delete()
        stateFile.delete()
    }

    @Test
    fun aLostFolderGrantOrAnUnavailableKeystoreFailsBeforeAnyFile() {
        io { backups().enable(treeA, "long passphrase one") }
        folder.writable = false
        val lost = io { backups().run() } as AutoBackupOutcome.Failed
        assertEquals(app().getString(R.string.auto_backup_folder_lost), lost.reason)
        folder.writable = true
        keys.unavailable = true
        val busy = io { backups().run() } as AutoBackupOutcome.Failed
        assertTrue(busy.retry)
        assertTrue(folder.files.isEmpty())
    }

    @Test
    fun theWrappedKeyOnlyUnwrapsForTheSaltItWasMadeFor() {
        io { backups().enable(treeA, "long passphrase one") }
        val state = state()
        state.getJSONObject("epoch").put("salt", java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32)))
        stateFile.writeText(state.toString())
        val failed = io { backups().run() } as AutoBackupOutcome.Failed
        assertEquals(app().getString(R.string.auto_backup_key_lost), failed.reason)
        assertTrue(folder.files.isEmpty())
    }

    @Test
    fun aKeyNearItsEncryptionLimitIsNotUsedAgain() {
        io { backups().enable(treeA, "long passphrase one") }
        val state = state()
        state.getJSONObject("epoch").put("encryptions", AutoBackups.ENCRYPTION_LIMIT)
        stateFile.writeText(state.toString())
        assertTrue(io { backups().run(force = true) } is AutoBackupOutcome.Failed)
        io { backups().changePassword("long passphrase two") }
        assertTrue(io { backups().run() } is AutoBackupOutcome.Written)
    }

    @Test
    fun aNewPasswordWritesAtOnceAndOnlyItOpensTheNewFile() {
        io { backups().enable(treeA, "long passphrase one") }
        val old = (io { backups().run() } as AutoBackupOutcome.Written).document
        val oldAlias = state().getJSONObject("epoch").getString("alias")
        io { backups().changePassword("long passphrase two") }
        // The new device key replaced the old one only once the new epoch was saved.
        assertEquals(setOf(state().getJSONObject("epoch").getString("alias")), keys.keys.keys)
        assertFalse(oldAlias in keys.keys)
        val new = (io { backups().run() } as AutoBackupOutcome.Written).document
        open(new, "long passphrase two")
        assertThrows(WrongBackupPasswordException::class.java) { open(new, "long passphrase one") }
        open(old, "long passphrase one")
    }

    @Test
    fun turningOffWhileARunWorksWaitsForItAndStaysOff() {
        io { backups().enable(treeA, "long passphrase one") }
        val snapshotStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slow = backups {
            snapshotStarted.complete(Unit)
            release.await()
            JSONObject(document.toString())
        }
        runBlocking {
            val run = async(Dispatchers.IO) { slow.run() }
            snapshotStarted.await()
            val disable = async(Dispatchers.IO) { backups().disable() }
            release.complete(Unit)
            assertTrue(run.await() is AutoBackupOutcome.Written)
            assertEquals(treeA, disable.await())
        }
        assertFalse(stateFile.exists())
        assertTrue(keys.keys.isEmpty())
        assertTrue(io { backups().run() } is AutoBackupOutcome.Off)
    }

    @Test
    fun aSettingThatNoLongerReadsStaysOutAndDataThatWouldNotRestoreWritesNothing() {
        document.getJSONArray("settings").put(
            BackupFormatV2.encodeSetting(
                KeyValuePair("truncated").apply {
                    valueType = KeyValuePair.TYPE_LONG
                    value = byteArrayOf()
                },
            ),
        )
        io { backups().enable(treeA, "long passphrase one") }
        val written = (io { backups().run() } as AutoBackupOutcome.Written).document
        assertEquals(listOf("ordinary-setting"), open(written, "long passphrase one").getJSONArray("settings").let { (0 until it.length()).map { i -> it.getJSONObject(i).getString("key") } })
        document = document("rule").put("rules", JSONArray().put(JSONObject().put("garbage", true)))
        assertTrue(io { backups().run() } is AutoBackupOutcome.Failed)
        assertEquals(1, folder.files.size)
    }

    @Test
    fun theFolderTheKeyAndTheApiTokenAreInNoBackup() {
        val context = RuntimeEnvironment.getApplication()
        val token = "ab".repeat(32)
        File(context.noBackupFilesDir, "local-api.json").writeText(JSONObject().put("token", token).toString())
        stateFile = File(context.noBackupFilesDir, "auto-backup.json")
        io { AutoBackups(stateFile, folder, keys, deriveKey = ::derive).enable(treeA, "long passphrase one") }
        // A setting that is exported, as the control that values are read where they are.
        DataStore.webdavUsername = "positive-control-user"
        val saved = state()
        val document = io { backupDocument(profiles = true, rules = true, settings = true) }
        // Setting values are Base64url in the file: look in the values as they decode, and in the file as written.
        val exported = BackupFormatV2.decodeSettings(document.getJSONArray("settings")).flatMap { setting ->
            listOfNotNull(setting.key, setting.value.toString(Charsets.UTF_8), setting.string) + setting.stringSet.orEmpty()
        } + document.toString()
        assertTrue(exported.any { it.contains("positive-control-user") })
        for (secret in listOf(treeA, token, saved.getJSONObject("epoch").getString("salt"), saved.getJSONObject("epoch").getString("wrapped"), saved.getJSONObject("epoch").getString("alias"), "long passphrase one")) {
            assertFalse(secret, exported.any { it.contains(secret) })
        }
        stateFile.delete()
    }

    private fun app() = RuntimeEnvironment.getApplication()
}
