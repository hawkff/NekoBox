package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.graphics.Bitmap
import android.os.Build
import android.os.Parcel
import android.os.Parcelable
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.preference.PublicDatabase
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.utils.Util
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A version 1 ZIP restores after a preview of its sections, and Restore previous configuration brings back what the
 * restore replaced, and only that. Both dialogs name the Tailscale profiles that sign in again.
 */
@RunWith(AndroidJUnit4::class)
class BackupRestoreDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val shots = File(context.getExternalFilesDir(null), "backup-shots").apply { mkdirs() }

    @Test
    fun previewRestoreAndRestorePrevious() {
        // A restore replaces every profile, group and rule: only on a disposable emulator.
        assumeTrue(Build.MODEL.contains("sdk_gphone") || Build.FINGERPRINT.startsWith("generic"))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val group = ProfileDatabase.groupDao.createGroup(ProxyGroup(name = "Before restore", userOrder = 1_000_000L))
        val profile = ProfileDatabase.proxyDao.addProxy(
            ProxyEntity(groupId = group).putBean(
                SOCKSBean().applyDefaultValues().apply {
                    name = "Before restore"
                    serverAddress = "192.0.2.1"
                    serverPort = 1080
                },
            ),
        )
        val node = ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group).putBean(TailscaleBean().applyDefaultValues().apply { name = "Before restore node" }))
        val rule = ProfileDatabase.rulesDao.createRule(RuleEntity(name = "Before restore rule", domains = "example.org", userOrder = 1_000_000L))
        val before = state()
        val settings = PublicDatabase.kvPairDao.all()
        // Not in the backup: it stays only if the settings are left out of the restore.
        DataStore.configurationStore.putString(CANARY, "kept")
        runBlocking { DataStore.configurationStore.awaitWrites() }
        val nodes = ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILSCALE).size
        val restarts = CountDownLatch(2)
        BackupFragment.restartAfterRestore = { restarts.countDown() }
        try {
            // Written as releases before version 2 wrote it: Parcel strings in the one JSON entry of a ZIP.
            val v1 = JSONObject().put("version", 1)
                .put("profiles", parcels(ProxyEntity(id = 7001, groupId = 7000, userOrder = 1).putBean(SOCKSBean().applyDefaultValues().apply { name = "From the v1 backup" })))
                .put("groups", parcels(ProxyGroup(id = 7000, name = "v1 backup group", userOrder = 1)))
                .put("rules", parcels(RuleEntity(id = 7002, name = "v1 backup rule", domains = "example.com", userOrder = 1)))
                .put("settings", parcels(*settings.toTypedArray()))
            val file = File(File(context.cacheDir, "share").apply { mkdirs() }, "nekobox_backup_v1.zip")
            file.writeBytes(encodeBackupArchive(v1.toString(), BackupArchiveFormat.ZIP))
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
                runBlocking(Dispatchers.Default) { screen.startImport(uri) }

                // The preview: each section with its size, and the Tailscale profiles the restore signs out.
                val profiles = context.getString(R.string.backup_profiles_in_groups, context.resources.getQuantityString(R.plurals.group_profiles, 1, 1), context.resources.getQuantityString(R.plurals.backup_groups, 1, 1))
                val settingsBox = context.getString(R.string.backup_section_size, context.getString(R.string.backup_settings), settings.size.toString())
                val preview = dialog(context.getString(R.string.backup_section_size, context.getString(R.string.backup_groups_and_configurations), profiles))
                assertTrue(preview.has(context.getString(R.string.backup_section_size, context.getString(R.string.backup_rules), "1")))
                assertTrue(preview.has(settingsBox))
                assertTrue(preview.has(context.resources.getQuantityString(R.plurals.restore_tailscale_sign_ins, nodes, nodes)))
                shoot("preview.png")
                assertTrue(preview.findAccessibilityNodeInfosByText(settingsBox).single().performAction(AccessibilityNodeInfo.ACTION_CLICK))
                Thread.sleep(300)
                assertTrue(preview.findAccessibilityNodeInfosByViewId("android:id/button1").single().performAction(AccessibilityNodeInfo.ACTION_CLICK))
                await { restarts.count == 1L }

                assertEquals(listOf(listOf("From the v1 backup"), listOf("v1 backup group"), listOf("v1 backup rule")), state())
                assertEquals("kept", PublicDatabase.kvPairDao[CANARY]?.string)

                // Restore previous configuration: when, which sections, and the node identities it cannot return.
                await {
                    var shown = false
                    scenario.onActivity { shown = it.findViewById<View>(R.id.restore_previous).isShown }
                    shown
                }
                scenario.onActivity { it.findViewById<View>(R.id.restore_previous).performClick() }
                // The button shares the dialog's title; its warning is the dialog's own.
                val signIns = context.resources.getQuantityString(R.plurals.restore_tailscale_sign_ins, nodes, nodes)
                val recovery = dialog(signIns)
                assertTrue(recovery.has(context.getString(R.string.restore_previous)))
                val message = recovery.findAccessibilityNodeInfosByViewId("android:id/message").single().text.toString()
                assertTrue(message, message.contains(context.getString(R.string.backup_groups_and_configurations)))
                assertTrue(message, message.contains(context.getString(R.string.backup_rules)))
                assertFalse(message, message.contains(context.getString(R.string.backup_settings)))
                assertTrue(message, message.contains(signIns))
                shoot("recovery.png")
                assertTrue(recovery.findAccessibilityNodeInfosByViewId("android:id/button1").single().performAction(AccessibilityNodeInfo.ACTION_CLICK))
                assertTrue(restarts.await(30, TimeUnit.SECONDS))

                assertEquals(before, state())
            }
        } finally {
            BackupFragment.restartAfterRestore = ::triggerFullRestart
            DataStore.configurationStore.remove(CANARY)
            ProfileDatabase.proxyDao.deleteByIds(listOf(profile, node))
            ProfileDatabase.groupDao.deleteById(group)
            ProfileDatabase.rulesDao.deleteById(rule)
        }
    }

    private companion object {
        const val CANARY = "backupDeviceTestCanary"
    }

    private fun state() = listOf(
        ProfileDatabase.proxyDao.getAll().map { it.displayName() },
        ProfileDatabase.groupDao.allGroups().map { it.name },
        ProfileDatabase.rulesDao.allRules().map { it.name },
    )

    private fun parcels(vararg values: Parcelable) = JSONArray().apply {
        values.forEach { value ->
            val parcel = Parcel.obtain()
            try {
                value.writeToParcel(parcel, 0)
                put(Util.b64EncodeUrlSafe(parcel.marshall()))
            } finally {
                parcel.recycle()
            }
        }
    }

    /** The window of the dialog that shows [text], once it is on screen. */
    private fun dialog(text: String): AccessibilityNodeInfo {
        var window: AccessibilityNodeInfo? = null
        await {
            window = instrumentation.uiAutomation.rootInActiveWindow
            window?.has(text) == true
        }
        return window!!
    }

    private fun AccessibilityNodeInfo.has(text: String) = findAccessibilityNodeInfosByText(text).any { it.text?.toString()?.contains(text) == true }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (!condition()) {
            assertTrue("Timed out", SystemClock.uptimeMillis() < deadline)
            Thread.sleep(100)
        }
        instrumentation.waitForIdleSync()
    }

    private fun shoot(name: String) {
        Thread.sleep(500)
        File(shots, name).outputStream().use { instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
