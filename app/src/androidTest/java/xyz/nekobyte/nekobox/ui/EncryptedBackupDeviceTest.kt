package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.AUTO_BACKUP_NOTIFICATION_CHANNEL
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.AutoBackupWorker
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.RuleEntity
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * An encrypted backup, made with libcore's scrypt, restores from the Backup screen only with its password; a wrong one
 * changes nothing. An automatic backup wrapped by this device's Keystore opens with the password alone. Opt-in, since the
 * restore replaces the app's routing rules and the Keystore key is the app's own: `-e backupRestore true`, on a
 * disposable emulator without automatic backups turned on.
 */
@RunWith(AndroidJUnit4::class)
class EncryptedBackupDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val password = "device test passphrase"

    @Before
    fun optIn() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("backupRestore") == "true")
        assumeTrue(Build.MODEL.contains("sdk_gphone") || Build.FINGERPRINT.startsWith("generic"))
        assumeTrue(AutoBackups.of(context).status() == null)
    }

    @Test
    fun anEncryptedBackupRestoresWithItsPasswordOnly() {
        val rule = ProfileDatabase.rulesDao.createRule(RuleEntity(name = "Encrypted backup rule", domains = "example.net", userOrder = 1_000_001L))
        val restarts = CountDownLatch(1)
        // The import waits in its dialogs: a failed step must not leave it waiting after the test.
        var import: Thread? = null
        BackupFragment.restartAfterRestore = {
            BackupRecovery.restartPending = false
            restarts.countDown()
        }
        try {
            val envelope = runBlocking { encryptBackup(backupDocument(profiles = false, rules = true, settings = false), password) }
            assertEquals(BackupEnvelope.VERSION, envelope.getInt("version"))
            val file = File(File(context.cacheDir, "share").apply { mkdirs() }, "nekobox_backup_20261204_101010.json")
            file.writeText(envelope.toString())
            ProfileDatabase.rulesDao.deleteById(rule)
            val uri = FileProvider.getUriForFile(context, context.packageName + ".cache", file)

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.show(Destination.Backup) }
                compose.waitForIdle()
                instrumentation.waitForIdleSync()
                lateinit var screen: BackupFragment
                scenario.onActivity { activity -> screen = activity.supportFragmentManager.fragments.filterIsInstance<BackupFragment>().single() }
                import = Thread { runBlocking(Dispatchers.Default) { screen.startImport(uri) } }.apply { start() }

                // A wrong password: told so, asked again, nothing restored.
                enterPassword("not the password")
                Thread.sleep(3_000)
                assertFalse(ruleNames().contains("Encrypted backup rule"))
                enterPassword(password)
                awaitNode(hasText(context.getString(R.string.backup_rules) + " (", substring = true))
                compose.onNode(hasText(context.getString(R.string.backup_import)) and hasClickAction()).performClick()
                assertTrue(restarts.await(30, TimeUnit.SECONDS))
                import?.join(30_000)
                assertTrue(ruleNames().contains("Encrypted backup rule"))
            }
        } finally {
            import?.interrupt()
            BackupFragment.restartAfterRestore = ::triggerFullRestart
            BackupRecovery.restartPending = false
            ProfileDatabase.rulesDao.allRules().filter { it.name == "Encrypted backup rule" }.forEach { ProfileDatabase.rulesDao.deleteById(it.id) }
        }
    }

    @Test
    fun anAutomaticBackupWrappedByTheKeystoreOpensWithThePasswordAlone() {
        val dir = File(context.cacheDir, "auto-backup-device-test").apply {
            deleteRecursively()
            mkdirs()
        }
        val folder = object : AutoBackupFolder {
            override fun canWrite(tree: String) = true
            override fun create(tree: String, name: String) = File(dir, name).also { if (!it.createNewFile()) throw IOException("exists") }.path
            override fun write(document: String, bytes: ByteArray) = File(document).writeBytes(bytes)
            override fun read(document: String, limit: Long) = File(document).readBytes()
            override fun list(tree: String) = dir.listFiles().orEmpty().filter { it.isFile }.associate { it.name to it.path }
            override fun delete(document: String) {
                File(document).delete()
            }
        }
        val backups = AutoBackups(File(dir, "state.json"), folder, KeystoreAutoBackupKeyWrap, snapshot = { backupDocument(profiles = false, rules = true, settings = false) }, deriveKey = { p, s -> libcore.Libcore.backupKey(p, s) })
        try {
            runBlocking {
                backups.enable("device-test-tree", password)
                val written = backups.run() as AutoBackupOutcome.Written
                val envelope = JSONObject(File(written.document).readText())
                assertEquals(BackupFormatV2.VERSION, decryptBackup(envelope, password).getInt("version"))
                assertThrows(WrongBackupPasswordException::class.java) { decryptBackup(envelope, "another passphrase") }
                // The device key is not needed to restore, only to write more.
                KeystoreAutoBackupKeyWrap.delete(JSONObject(File(dir, "state.json").readText()).getJSONObject("epoch").getString("alias"))
                assertEquals(BackupFormatV2.VERSION, decryptBackup(envelope, password).getInt("version"))
                val failed = backups.run(force = true) as AutoBackupOutcome.Failed
                assertEquals(context.getString(R.string.auto_backup_key_lost), failed.reason)
            }
        } finally {
            runBlocking { backups.disable() }
            dir.deleteRecursively()
        }
    }

    // Turned off, then the screen left at once: the state, the scheduled work and the failure notification still go.
    @Test
    fun turningAutomaticBackupsOffFinishesWhenTheScreenIsLeft() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val auto = AutoBackups.of(context)
        val work = WorkManager.getInstance(context)
        val notifications = context.getSystemService(NotificationManager::class.java)
        fun notified() = notifications.activeNotifications.any { it.tag == AUTO_BACKUP_TAG }
        try {
            runBlocking { auto.enable("content://${context.packageName}.test/tree/none", password) }
            // As AutoBackupWorker schedules them, a day away so it does not run here.
            work.enqueueUniquePeriodicWork(DAILY_WORK, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequest.Builder(AutoBackupWorker::class.java, 1, TimeUnit.DAYS).setInitialDelay(1, TimeUnit.DAYS).build()).result.get()
            NotificationManagerCompat.from(context).notify(
                AUTO_BACKUP_TAG,
                0,
                NotificationCompat.Builder(context, AUTO_BACKUP_NOTIFICATION_CHANNEL).setSmallIcon(R.drawable.ic_service_active).setContentTitle(context.getString(R.string.auto_backup_failed_title)).build(),
            )
            // Posting is asynchronous.
            val posted = SystemClock.elapsedRealtime() + 10_000
            while (!notified()) {
                assertTrue("The notification did not show", SystemClock.elapsedRealtime() < posted)
                Thread.sleep(100)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.show(Destination.Backup) }
                val toggle = hasText(context.getString(R.string.auto_backup_switch)) and isToggleable()
                awaitNode(toggle)
                compose.onNode(toggle).assertIsOn()
                val turnOff = compose.onNode(toggle).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                // The tap and the switch to Home in one step on the main thread: the screen goes at the next frame, before
                // turning off has ended.
                scenario.onActivity {
                    turnOff()
                    it.show(Destination.Home)
                }
                compose.waitForIdle()
                scenario.onActivity {
                    assertFalse(it.currentScreen() is BackupFragment)
                    assertTrue(it.supportFragmentManager.findFragmentByTag(Destination.Backup.toString()) == null)
                    // Straight back: a new Backup screen, which may read the state before turning off has ended.
                    it.show(Destination.Backup)
                }
                val deadline = SystemClock.elapsedRealtime() + 20_000
                while (auto.status() != null || notified() || work.getWorkInfosForUniqueWork(DAILY_WORK).get().any { !it.state.isFinished }) {
                    assertTrue("Turning off did not finish", SystemClock.elapsedRealtime() < deadline)
                    Thread.sleep(200)
                }
                // The screen that shows now follows the end of it.
                compose.waitUntil(20_000) { compose.onAllNodes(toggle).fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.Off }
            }
        } finally {
            runBlocking { auto.disable() }
            AutoBackupWorker.cancelAll(context)
        }
    }

    private fun ruleNames() = ProfileDatabase.rulesDao.allRules().map { it.name }

    private fun enterPassword(text: String) {
        awaitNode(hasText(context.getString(R.string.backup_open_message)))
        compose.onNode(hasSetTextAction()).performTextReplacement(text)
        compose.onNode(hasText(context.getString(android.R.string.ok)) and hasClickAction()).performClick()
    }

    /** Waits until a node, such as one of a dialog, matches [matcher]. */
    private fun awaitNode(matcher: SemanticsMatcher) = compose.waitUntil(30_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

    private companion object {
        // AutoBackupWorker's names for its daily work and its notification.
        const val DAILY_WORK = "auto-backup-daily"
        const val AUTO_BACKUP_TAG = "auto-backup"
    }
}
