package xyz.nekobyte.nekobox.ui

import android.Manifest
import android.graphics.Bitmap
import android.os.Build
import android.os.Parcel
import android.os.Parcelable
import android.os.SystemClock
import android.text.format.DateUtils
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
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
 * A version 1 ZIP restores after a preview of its sections; the copy made before it is listed on the Backup screen
 * and restores the same way, here for the sections that were replaced. Opt-in, since a restore replaces every
 * profile, group and rule of the app under test: `-e backupRestore true`, on a disposable emulator.
 */
@RunWith(AndroidJUnit4::class)
class BackupRestoreDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val shots = File(context.getExternalFilesDir(null), "backup-shots").apply { mkdirs() }

    @Test
    fun previewRestoreAndRestoreTheCopyMadeBeforeIt() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("backupRestore") == "true")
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
        val recovery = BackupRecovery(context)
        val earlierCopies = recovery.copies().map { it.id }.toSet()
        val restarts = CountDownLatch(2)
        // The import waits in its dialogs: a failed step must not leave it waiting after the test.
        var import: Thread? = null
        // Stands in for the restart, which would end this process: restores are open again after it.
        BackupFragment.restartAfterRestore = {
            BackupRecovery.restartPending = false
            restarts.countDown()
        }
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
            val identities = context.getString(R.string.restore_tailscale_identities)

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.show(Destination.Backup) }
                compose.waitForIdle()
                instrumentation.waitForIdleSync()
                lateinit var screen: BackupFragment
                scenario.onActivity { activity -> screen = activity.supportFragmentManager.fragments.filterIsInstance<BackupFragment>().single() }
                // It waits for the answer to the preview.
                import = Thread { runBlocking(Dispatchers.Default) { screen.startImport(uri) } }.apply { start() }

                // The preview: each section with its size, and what replacing profiles costs Tailscale profiles.
                val profiles = context.getString(R.string.backup_profiles_in_groups, context.resources.getQuantityString(R.plurals.group_profiles, 1, 1), context.resources.getQuantityString(R.plurals.backup_groups, 1, 1))
                val settingsBox = context.getString(R.string.backup_section_size, context.getString(R.string.backup_settings), settings.size.toString())
                awaitNode(hasText(context.getString(R.string.backup_section_size, context.getString(R.string.backup_groups_and_configurations), profiles)))
                compose.onNode(hasText(context.getString(R.string.backup_section_size, context.getString(R.string.backup_rules), "1"))).assertExists()
                compose.onNode(hasText(settingsBox)).assertExists()
                compose.onNode(hasText(identities)).assertExists()
                shoot("preview.png")
                compose.onNode(hasText(settingsBox)).performClick()
                compose.onNode(hasText(context.getString(R.string.backup_import)) and hasClickAction()).performClick()
                await { restarts.count == 1L }
                import?.join(30_000)

                assertEquals(listOf(listOf("From the v1 backup"), listOf("v1 backup group"), listOf("v1 backup rule")), state())
                assertEquals("kept", PublicDatabase.kvPairDao[CANARY]?.string)

                // The copy is listed with when it was made, and restores through the same preview.
                val made = context.getString(R.string.restore_copy_made, DateUtils.formatDateTime(context, recovery.copies().first().time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME))
                val copyButton = hasText(made) and hasClickAction()
                awaitNode(copyButton)
                compose.onAllNodes(copyButton)[0].performScrollTo()
                shoot("copies.png")
                compose.onAllNodes(copyButton)[0].performClick()
                awaitNode(hasText(context.getString(R.string.backup_section_size, context.getString(R.string.backup_rules), before[2].size.toString())))
                // The title names the copy.
                compose.onNode(hasText(made) and !hasClickAction()).assertExists()
                compose.onNode(hasText(identities)).assertExists()
                compose.onNode(hasText(context.getString(R.string.backup_settings) + " (", substring = true)).performClick()
                compose.onNode(hasText(context.getString(R.string.backup_import)) and hasClickAction()).performClick()
                assertTrue(restarts.await(30, TimeUnit.SECONDS))

                assertEquals(before, state())
                assertEquals("kept", PublicDatabase.kvPairDao[CANARY]?.string)
            }
        } finally {
            import?.interrupt()
            BackupFragment.restartAfterRestore = ::triggerFullRestart
            BackupRecovery.restartPending = false
            // Whatever failed, the profiles and rules this test replaced go back: from the first copy it made.
            // A failure here must not hide the test's own, nor skip the cleanup below.
            runCatching {
                recovery.copies().lastOrNull { it.id !in earlierCopies }?.takeIf { state() != before }?.let { copy ->
                    runBlocking { recovery.restore(recovery.readCopy(copy.id), BackupSections(profiles = true, rules = true, settings = false)) }
                }
            }.onFailure { android.util.Log.e("BackupRestoreDeviceTest", "Could not put the replaced data back", it) }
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

    /** Waits until a node, such as one of a dialog, matches [matcher]. */
    private fun awaitNode(matcher: SemanticsMatcher) = compose.waitUntil(30_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (!condition()) {
            // The rule's clock drives Compose: what the shell shows comes as it catches up.
            compose.waitForIdle()
            assertTrue("Timed out", SystemClock.uptimeMillis() < deadline)
            Thread.sleep(100)
        }
        instrumentation.waitForIdleSync()
    }

    private fun shoot(name: String) {
        compose.waitForIdle()
        Thread.sleep(500)
        File(shots, name).outputStream().use { instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
