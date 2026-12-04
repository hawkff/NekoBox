package xyz.nekobyte.nekobox.ui

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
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
                scenario.onActivity { it.displayFragmentWithId(R.id.nav_tools) }
                instrumentation.waitForIdleSync()
                scenario.onActivity { it.findViewById<ViewPager2>(R.id.tools_pager).setCurrentItem(1, false) }
                instrumentation.waitForIdleSync()
                lateinit var screen: BackupFragment
                scenario.onActivity { activity ->
                    screen = activity.supportFragmentManager.fragments.filterIsInstance<ToolsFragment>().single()
                        .childFragmentManager.fragments.filterIsInstance<BackupFragment>().single()
                }
                val import = Thread { runBlocking(Dispatchers.Default) { screen.startImport(uri) } }.apply { start() }

                // A wrong password: told so, asked again, nothing restored.
                enterPassword("not the password")
                Thread.sleep(3_000)
                assertFalse(ruleNames().contains("Encrypted backup rule"))
                enterPassword(password)
                val preview = dialog(context.getString(R.string.backup_rules) + " (")
                assertTrue(preview.findAccessibilityNodeInfosByViewId("android:id/button1").single().performAction(AccessibilityNodeInfo.ACTION_CLICK))
                assertTrue(restarts.await(30, TimeUnit.SECONDS))
                import.join(30_000)
                assertTrue(ruleNames().contains("Encrypted backup rule"))
            }
        } finally {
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

    private fun ruleNames() = ProfileDatabase.rulesDao.allRules().map { it.name }

    private fun enterPassword(text: String) {
        val window = dialog(context.getString(R.string.backup_open_message))
        val field = window.findAccessibilityNodeInfosByViewId(context.packageName + ":id/password").single()
        assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }))
        assertTrue(window.findAccessibilityNodeInfosByViewId("android:id/button1").single().performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    /** The window of the dialog that shows [text], once it is on screen. */
    private fun dialog(text: String): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (true) {
            val window = instrumentation.uiAutomation.rootInActiveWindow
            if (window != null && window.findAccessibilityNodeInfosByText(text).any { it.text?.toString()?.contains(text) == true }) return window
            assertTrue("Timed out waiting for $text", SystemClock.uptimeMillis() < deadline)
            Thread.sleep(100)
        }
    }
}
