package xyz.nekobyte.nekobox.bg

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.Operation
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import libcore.Libcore
import org.json.JSONObject
import xyz.nekobyte.nekobox.APP_UPDATE_NOTIFICATION_CHANNEL
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.isPreview
import xyz.nekobyte.nekobox.ui.MainActivity
import java.util.concurrent.TimeUnit

/** A release on GitHub, with the APK for this device when the release has one with a SHA-256 digest. */
data class AppRelease(val version: String, val notes: String, val page: String, val apk: ReleaseApk?)

data class ReleaseApk(val url: String, val sha256: String)

private val VERSION = Regex("""\d{1,9}(\.\d{1,9})*""")
private val SHA256_DIGEST = Regex("sha256:([0-9a-fA-F]{64})")

/** Whether [release] is a later version than [current], number by number; a name that is no dotted number is not. */
internal fun isNewerVersion(release: String, current: String): Boolean {
    val (newer, older) = listOf(release, current).map { version -> version.removePrefix("v").takeIf { it.matches(VERSION) } ?: return false }
        .map { version -> version.split('.').map(String::toInt) }
    for (i in 0 until maxOf(newer.size, older.size)) {
        val order = newer.getOrElse(i) { 0 }.compareTo(older.getOrElse(i) { 0 })
        if (order != 0) return order > 0
    }
    return false
}

/** A preview build is behind any release of another name; a release build, behind a later version. */
internal fun releaseIsNewer(version: String, current: String = BuildConfig.VERSION_NAME, preview: Boolean = isPreview) = if (preview) version.isNotBlank() && version != current else isNewerVersion(version, current)

/** The hex SHA-256 of a GitHub asset's "digest", or null when it names none. */
internal fun sha256OfDigest(digest: String?): String? = digest?.let { SHA256_DIGEST.matchEntire(it) }?.groupValues?.get(1)?.lowercase()

/** The release in GitHub's [json], with the APK of the first of [abis] it has one for, and that one only with a digest. */
internal fun parseRelease(json: JSONObject, abis: List<String>): AppRelease {
    val assets = json.optJSONArray("assets")
    val apks = (0 until (assets?.length() ?: 0)).map { assets!!.getJSONObject(it) }.filter { it.optString("name").endsWith(".apk") }
    val asset = abis.firstNotNullOfOrNull { abi -> apks.firstOrNull { it.getString("name").endsWith("-$abi.apk") } }
    return AppRelease(
        version = json.getString("name"),
        notes = plainNotes(json.optString("body")),
        page = json.getString("html_url"),
        apk = asset?.let { apk -> sha256OfDigest(apk.optString("digest"))?.let { ReleaseApk(apk.getString("browser_download_url"), it) } },
    )
}

/** Release notes as plain text for the update dialog: Markdown marks and link targets go, long notes are cut at a line. */
internal fun plainNotes(markdown: String, max: Int = 1500): String {
    val text = markdown.lineSequence().filterNot { it.startsWith("**Full Changelog**") }.joinToString("\n")
        .replace(Regex("""\[([^\]]+)]\([^)]*\)"""), "$1")
        .replace("**", "")
        .replace("`", "")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
    return if (text.length <= max) text else text.take(max).substringBeforeLast('\n') + "\n…"
}

private val REMINDER_INTERVAL = TimeUnit.DAYS.toMillis(7)
private val LAUNCH_DELAY = TimeUnit.DAYS.toMillis(14)

private fun recent(time: Long, now: Long) = time > 0 && now - time in 0 until REMINDER_INTERVAL

object AppUpdates : OnPreferenceDataStoreChangeListener {
    const val ACTION_OFFER = "xyz.nekobyte.nekobox.OFFER_UPDATE"
    const val NOTIFICATION_TAG = "appUpdate"
    internal const val WORK_NAME = "AppUpdateCheck"
    private const val LATEST = "https://api.github.com/repos/hawkff/NekoBox/releases/latest"

    // Serialize the worker and manual fetches without blocking Home on the network.
    private val checks = Mutex()

    internal suspend fun checkRelease(fetch: suspend () -> AppRelease? = { fetchNewerRelease() }) = checks.withLock {
        val release = fetch()
        currentCoroutineContext().ensureActive()
        rememberRelease(release?.version)
        release
    }

    private fun fetchNewerRelease(): AppRelease? {
        val client = Libcore.newHttpClient().apply { throughRunningProxy() }
        val response = client.newRequest().apply { setURL(LATEST) }.execute()
        val release = parseRelease(JSONObject(response.getContentStringLimited(10L * 1024 * 1024)), Build.SUPPORTED_ABIS.toList())
        return release.takeIf { releaseIsNewer(it.version) }
    }

    // Store builds update through their store: a GitHub release cannot replace them.
    val checksReleases = BuildConfig.FLAVOR == "oss" || isPreview

    private val enabled get() = checksReleases && DataStore.checkUpdates

    // The worker and a manual check can finish while Home is dismissing the previous release.
    @Synchronized
    internal fun rememberRelease(version: String?, now: Long = System.currentTimeMillis()) {
        if (!enabled) return
        val available = version.orEmpty()
        val previous = DataStore.updateAvailable
        val stillBehind = releaseIsNewer(previous) && DataStore.updateFirstSeenAt in 1L..now
        if (available == previous && (available.isEmpty() || stillBehind)) return
        // One transaction: a restart must not pair the old version with the new release's cleared snooze.
        DataStore.configurationStore.putStrings(
            buildMap {
                put(Key.UPDATE_AVAILABLE, available)
                put(Key.UPDATE_DISMISSED, null)
                put(Key.UPDATE_NOTIFIED, null)
                // Frequent releases must not restart the two-week wait or prompt on consecutive launches.
                if (available.isEmpty() || !stillBehind) {
                    put(Key.UPDATE_FIRST_SEEN_AT, if (available.isEmpty()) null else now.toString())
                    put(Key.UPDATE_PROMPTED_AT, null)
                }
            },
        )
        if (previous.isNotEmpty()) cancelNotification()
    }

    internal fun snoozeRemaining(now: Long): Long {
        val dismissed = DataStore.updateDismissedAt
        return if (enabled && recent(dismissed, now)) REMINDER_INTERVAL - (now - dismissed) else 0L
    }

    @Synchronized
    internal fun bannerVersion(now: Long = System.currentTimeMillis()): String? {
        if (!enabled || snoozeRemaining(now) > 0) return null
        return DataStore.updateAvailable.takeIf { releaseIsNewer(it) }
    }

    @Synchronized
    internal fun snooze(version: String, now: Long = System.currentTimeMillis()) {
        if (version != DataStore.updateAvailable) return
        DataStore.updateDismissedAt = now
        cancelNotification()
    }

    @Synchronized
    internal fun launchReminderVersion(now: Long = System.currentTimeMillis()): String? {
        val firstSeen = DataStore.updateFirstSeenAt
        if (firstSeen <= 0 || now - firstSeen < LAUNCH_DELAY || recent(DataStore.updatePromptedAt, now)) return null
        return bannerVersion(now)
    }

    @Synchronized
    internal fun launchReminderShown(version: String, now: Long = System.currentTimeMillis()): Boolean {
        if (launchReminderVersion(now) != version) return false
        DataStore.updatePromptedAt = now
        cancelNotification()
        return true
    }

    @Synchronized
    internal fun notifyIfDue(version: String, now: Long = System.currentTimeMillis(), post: () -> Boolean) {
        if (bannerVersion(now) != version || recent(DataStore.updateNotifiedAt, now) || recent(DataStore.updatePromptedAt, now)) return
        if (post()) DataStore.updateNotifiedAt = now
    }

    @Synchronized
    private fun cancelNotification(context: Context = app) = NotificationManagerCompat.from(context).cancel(NOTIFICATION_TAG, 0)

    /** Checks daily while the setting is on, from the main process, where WorkManager runs. */
    fun schedule(context: Context = app): Operation {
        val workManager = WorkManager.getInstance(context)
        if (!enabled) {
            cancelNotification(context)
            return workManager.cancelUniqueWork(WORK_NAME)
        }
        // Kept as scheduled: every start of the app would otherwise move the next check a day away.
        return workManager.enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequest.Builder(Check::class.java, 1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build(),
        )
    }

    override fun onPreferenceDataStoreChanged(store: RoomPreferenceDataStore, key: String) {
        if (key == Key.CHECK_UPDATES) schedule()
    }

    /** Opens the app on the update dialog. */
    fun offerIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).setAction(ACTION_OFFER).setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    class Check(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            if (!enabled) return Result.success()
            val release = try {
                checkRelease()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                return Result.retry()
            }
            if (release != null && !isStopped) notifyIfDue(release.version) { notify(release) }
            return Result.success()
        }

        private fun notify(release: AppRelease): Boolean {
            val context = applicationContext
            val offer = offerIntent(context)
            val notification = NotificationCompat.Builder(context, APP_UPDATE_NOTIFICATION_CHANNEL)
                .setSmallIcon(R.drawable.ic_update)
                .setContentTitle(context.getString(R.string.update_dialog_title))
                .setContentText(context.getString(R.string.app_update_available, release.version))
                .setContentIntent(offer)
                .addAction(R.drawable.ic_update, context.getString(R.string.app_update_action), offer)
                .setAutoCancel(true)
                .build()
            return NotificationManagerCompat.from(context).post(0, notification, NOTIFICATION_TAG)
        }
    }
}
