package xyz.nekobyte.nekobox.bg

import android.Manifest
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ui.BackupFormatV2
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class AppUpdatesTest {

    @Test
    fun aReleaseIsNewerOnlyWithAGreaterVersion() {
        assertTrue(isNewerVersion("2.0.7", "2.0.6"))
        assertTrue(isNewerVersion("2.1", "2.0.6"))
        assertTrue(isNewerVersion("2.0.10", "2.0.9"))
        assertTrue(isNewerVersion("2.1.5.1", "2.1.5"))
        assertFalse(isNewerVersion("2.1.5.1", "2.1.6"))
        assertTrue(isNewerVersion("v3.0.0", "2.0.6"))
        assertFalse(isNewerVersion("2.0.6", "2.0.6"))
        assertFalse(isNewerVersion("2.0.6.0", "2.0.6"))
        // An older or renamed release is no update, though its name differs.
        assertFalse(isNewerVersion("2.0.5", "2.0.6"))
        assertFalse(isNewerVersion("2.0.7 beta", "2.0.6"))
        assertFalse(isNewerVersion("", "2.0.6"))
        assertFalse(isNewerVersion("2.0.7", "pre-2.0.7"))
    }

    @Test
    fun aPreviewBuildIsBehindAnyReleaseOfAnotherName() {
        assertTrue(releaseIsNewer("2.0.5", current = "2.0.6", preview = true))
        assertFalse(releaseIsNewer("2.0.6", current = "2.0.6", preview = true))
        assertFalse(releaseIsNewer("2.0.5", current = "2.0.6", preview = false))
    }

    @Test
    fun digestNamesASha256OrNothing() {
        val hex = "258a597a369365a94f279ee2ed39b551b20ad45c4ba8a7cdd9e04c9957441cd4"
        assertEquals(hex, sha256OfDigest("sha256:$hex"))
        assertEquals(hex, sha256OfDigest("sha256:${hex.uppercase()}"))
        assertNull(sha256OfDigest(null))
        assertNull(sha256OfDigest(""))
        assertNull(sha256OfDigest("sha512:$hex"))
        assertNull(sha256OfDigest("sha256:${hex.dropLast(1)}"))
    }

    @Test
    fun theApkIsTheFirstSupportedAbisWithADigest() {
        fun asset(abi: String, digest: String? = "sha256:" + "a".repeat(64)) = JSONObject()
            .put("name", "NekoBox-2.0.7-$abi.apk")
            .put("browser_download_url", "https://example.com/$abi.apk")
            .apply { if (digest != null) put("digest", digest) }
        val release = JSONObject()
            .put("name", "2.0.7")
            .put("html_url", "https://example.com/release")
            .put("body", "\n Notes.\n")
            .put("assets", JSONArray().put(asset("x86_64")).put(asset("arm64-v8a")).put(asset("armeabi-v7a", digest = null)))

        val arm64 = parseRelease(release, listOf("arm64-v8a", "armeabi-v7a"))
        assertEquals(AppRelease("2.0.7", "Notes.", "https://example.com/release", ReleaseApk("https://example.com/arm64-v8a.apk", "a".repeat(64))), arm64)
        // x86 is no prefix of x86_64.
        assertNull(parseRelease(release, listOf("x86")).apk)
        assertEquals("https://example.com/x86_64.apk", parseRelease(release, listOf("x86", "x86_64")).apk?.url)
        // An APK without a digest is refused, though the device supports it.
        assertNull(parseRelease(release, listOf("armeabi-v7a", "arm64-v8a")).apk)
    }

    private val start = 1_800_000_000_000L
    private val week = TimeUnit.DAYS.toMillis(7)

    @Test
    fun manualAndScheduledChecksRecordResultsInOrder() {
        assumeTrue(AppUpdates.checksReleases)
        ConfigBuilderTestEnv.reset()
        runBlocking {
            val finish = CompletableDeferred<Unit>()
            val first = launch(start = CoroutineStart.UNDISPATCHED) {
                AppUpdates.checkRelease {
                    finish.await()
                    AppRelease("99.0", "", "", null)
                }
            }
            val second = launch(start = CoroutineStart.UNDISPATCHED) {
                AppUpdates.checkRelease { AppRelease("99.1", "", "", null) }
                AppUpdates.snooze("99.1")
            }
            finish.complete(Unit)
            first.join()
            second.join()
        }
        assertEquals("99.1", DataStore.updateAvailable)
        assertNull(AppUpdates.bannerVersion())
    }

    @Test
    fun releaseAndReminderTimesChangeTogether() {
        assumeTrue(AppUpdates.checksReleases)
        ConfigBuilderTestEnv.reset()
        AppUpdates.rememberRelease("99.0", start)
        AppUpdates.notifyIfDue("99.0", start) { true }
        AppUpdates.snooze("99.0", start)
        val listener = object : OnPreferenceDataStoreChangeListener {
            override fun onPreferenceDataStoreChanged(store: RoomPreferenceDataStore, key: String) {
                assertEquals("99.1", DataStore.updateAvailable)
                assertEquals(start, DataStore.updateFirstSeenAt)
                assertEquals(0L, DataStore.updateDismissedAt)
                assertEquals(0L, DataStore.updateNotifiedAt)
            }
        }
        DataStore.configurationStore.registerChangeListener(listener)
        try {
            AppUpdates.rememberRelease("99.1", start + 1)
        } finally {
            DataStore.configurationStore.unregisterChangeListener(listener)
        }
    }

    @Test
    fun aBlockedChannelDoesNotConsumeTheNotification() {
        assumeTrue(AppUpdates.checksReleases)
        ConfigBuilderTestEnv.reset()
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = NotificationManagerCompat.from(context)
        AppUpdates.rememberRelease("99.0", start)
        fun check(channel: String, importance: Int) {
            manager.createNotificationChannel(NotificationChannelCompat.Builder(channel, importance).setName(channel).build())
            val notification = NotificationCompat.Builder(context, channel).setSmallIcon(android.R.drawable.ic_dialog_info).build()
            AppUpdates.notifyIfDue("99.0", start) { manager.post(0, notification) }
        }
        check("blocked", NotificationManagerCompat.IMPORTANCE_NONE)
        assertEquals(0L, DataStore.updateNotifiedAt)
        check("allowed", NotificationManagerCompat.IMPORTANCE_DEFAULT)
        assertEquals(start, DataStore.updateNotifiedAt)
    }

    @Test
    fun onlySuccessfulNotificationsStartTheSevenDayWait() {
        assumeTrue(AppUpdates.checksReleases)
        ConfigBuilderTestEnv.reset()
        AppUpdates.rememberRelease("99.0", start)
        var posts = 0
        fun check(now: Long, allowed: Boolean = true) = AppUpdates.notifyIfDue("99.0", now) {
            posts++
            allowed
        }

        check(start, allowed = false)
        check(start + 1)
        assertEquals(2, posts)
        check(start + week)
        assertEquals(2, posts)
        check(start + week + 1)
        assertEquals(3, posts)
    }

    @Test
    fun snoozingPausesAllRemindersButOnlyForThatRelease() {
        assumeTrue(AppUpdates.checksReleases)
        ConfigBuilderTestEnv.reset()
        AppUpdates.rememberRelease("99.0", start)
        val later = start + 2 * week
        AppUpdates.snooze("99.0", later)
        AppUpdates.rememberRelease("99.0", later + 1)
        assertNull(AppUpdates.bannerVersion(later + week - 1))
        assertEquals(1L, AppUpdates.snoozeRemaining(later + week - 1))
        assertEquals(0L, AppUpdates.snoozeRemaining(later + week))
        assertNull(AppUpdates.launchReminderVersion(later + week - 1))
        AppUpdates.notifyIfDue("99.0", later + week - 1) { error("snoozed") }
        assertEquals("99.0", AppUpdates.bannerVersion(later + week))

        AppUpdates.snooze("99.0", later + week)
        AppUpdates.rememberRelease("99.1", later + week + 1)
        AppUpdates.snooze("99.0", later + week + 2)
        assertEquals("99.1", AppUpdates.bannerVersion(later + week + 2))
        assertEquals("99.1", AppUpdates.launchReminderVersion(later + week + 2))
        AppUpdates.notifyIfDue("99.0", later + week + 2) { error("superseded") }
    }

    @Test
    fun aLaunchOffersTheUpdateAfterTwoWeeksAndAtMostWeekly() {
        assumeTrue(AppUpdates.checksReleases)
        ConfigBuilderTestEnv.reset()
        AppUpdates.rememberRelease("99.0", start)
        AppUpdates.rememberRelease("99.1", start + week)
        val due = start + 2 * week
        assertNull(AppUpdates.launchReminderVersion(due - 1))
        assertEquals("99.1", AppUpdates.launchReminderVersion(due))
        assertEquals(0L, DataStore.updatePromptedAt)
        assertFalse(AppUpdates.launchReminderShown("99.0", due))
        assertTrue(AppUpdates.launchReminderShown("99.1", due))
        AppUpdates.notifyIfDue("99.1", due + 1) { error("already prompted") }
        AppUpdates.rememberRelease("99.2", due + 2)
        assertNull(AppUpdates.launchReminderVersion(due + week - 1))
        assertEquals("99.2", AppUpdates.launchReminderVersion(due + week))
        AppUpdates.rememberRelease(null, due + week + 1)
        assertNull(AppUpdates.bannerVersion(due + week + 1))
        assertNull(AppUpdates.launchReminderVersion(due + 2 * week))
    }

    @Test
    fun noAutomaticRemindersWhenDisabledOrAlreadyUpdated() {
        assumeTrue(AppUpdates.checksReleases)
        ConfigBuilderTestEnv.reset()
        AppUpdates.rememberRelease("99.0", start)
        DataStore.checkUpdates = false
        val due = start + 2 * week
        assertNull(AppUpdates.bannerVersion(due))
        assertNull(AppUpdates.launchReminderVersion(due))
        AppUpdates.notifyIfDue("99.0", due) { error("checks disabled") }
        DataStore.updateAvailable = BuildConfig.VERSION_NAME
        DataStore.checkUpdates = true
        assertNull(AppUpdates.bannerVersion(due))
        assertNull(AppUpdates.launchReminderVersion(due))
        AppUpdates.rememberRelease("99.1", due)
        assertNull(AppUpdates.launchReminderVersion(due))
    }

    @Test
    fun oldVersionMarkersAreNotTimesAndReminderStateStaysOnTheDevice() {
        assumeTrue(AppUpdates.checksReleases)
        ConfigBuilderTestEnv.reset()
        DataStore.updateAvailable = "99.0"
        DataStore.configurationStore.putString(Key.UPDATE_DISMISSED, "99.0")
        DataStore.configurationStore.putString(Key.UPDATE_NOTIFIED, "99.0")
        assertNull(AppUpdates.launchReminderVersion(start))
        AppUpdates.rememberRelease("99.0", start)
        assertEquals(start, DataStore.updateFirstSeenAt)
        assertEquals("99.0", AppUpdates.bannerVersion(start))
        for (key in listOf(Key.UPDATE_AVAILABLE, Key.UPDATE_DISMISSED, Key.UPDATE_NOTIFIED, Key.UPDATE_FIRST_SEEN_AT, Key.UPDATE_PROMPTED_AT)) {
            assertTrue(BackupFormatV2.isDeviceOnly(key))
        }
    }

    @Test
    fun theDailyCheckFollowsTheSetting() {
        // Store builds never schedule the check.
        assumeTrue(AppUpdates.checksReleases)
        ConfigBuilderTestEnv.reset()
        val context = RuntimeEnvironment.getApplication()
        if (!WorkManager.isInitialized()) WorkManager.initialize(context, Configuration.Builder().build())
        fun work() = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AppUpdates.WORK_NAME).get().single()
        DataStore.configurationStore.registerChangeListener(AppUpdates)
        try {
            assertTrue(DataStore.checkUpdates)
            AppUpdates.schedule(context).result.get()
            assertEquals(WorkInfo.State.ENQUEUED, work().state)
            assertEquals(TimeUnit.DAYS.toMillis(1), work().periodicityInfo?.repeatIntervalMillis)
            assertEquals(NetworkType.CONNECTED, work().constraints.requiredNetworkType)

            DataStore.checkUpdates = false
            assertEquals(WorkInfo.State.CANCELLED, work().state)
            DataStore.checkUpdates = true
            assertEquals(WorkInfo.State.ENQUEUED, work().state)
        } finally {
            DataStore.configurationStore.unregisterChangeListener(AppUpdates)
        }
    }

    @Test
    fun releaseNotesBecomePlainText() {
        val notes = plainNotes("**Subscriptions**\n- Fixes `geoip` lists, see [the docs](https://example.com).\n\n\n\n**Full Changelog**: https://example.com/compare")
        assertEquals("Subscriptions\n- Fixes geoip lists, see the docs.", notes)
        val long = (1..400).joinToString("\n") { "- line $it" }
        val cut = plainNotes(long)
        assertTrue(cut.length <= 1502 && cut.endsWith("\n…") && cut.lines().dropLast(1).all { it.startsWith("- line ") })
    }
}
