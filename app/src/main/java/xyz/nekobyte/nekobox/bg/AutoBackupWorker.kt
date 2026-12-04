package xyz.nekobyte.nekobox.bg

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.room.InvalidationTracker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import xyz.nekobyte.nekobox.AUTO_BACKUP_NOTIFICATION_CHANNEL
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.preference.PublicDatabase
import xyz.nekobyte.nekobox.ui.AutoBackupOutcome
import xyz.nekobyte.nekobox.ui.AutoBackups
import xyz.nekobyte.nekobox.ui.MainActivity
import java.io.File
import java.util.concurrent.TimeUnit

/** Runs [AutoBackups] for WorkManager in the main process and reports a failure until a verified success. */
class AutoBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        const val ACTION_OPEN_BACKUP = "xyz.nekobyte.nekobox.action.OPEN_BACKUP"
        private const val WORK = "auto-backup"
        private const val DAILY = "auto-backup-daily"
        private const val FORCE = "force"
        private const val NOTIFICATION_TAG = "auto-backup"

        // A change waits this long, so edits made together go into one file.
        private const val CHANGE_DELAY_MINUTES = 2L

        // One delayed run waits per process; set before it is enqueued, cleared when a run starts.
        @Volatile
        private var pending = false

        private fun enabled(context: Context) = File(context.noBackupFilesDir, "auto-backup.json").isFile

        /** A change to back up: one durable run in a few minutes, after any run in progress. */
        fun changed(context: Context) {
            if (pending || !enabled(context)) return
            pending = true
            enqueue(context, CHANGE_DELAY_MINUTES, force = false)
        }

        /** A run now; [force] writes even if nothing changed (Back up now). */
        fun runNow(context: Context, force: Boolean) = enqueue(context, 0, force)

        private fun enqueue(context: Context, delayMinutes: Long, force: Boolean) {
            val request = OneTimeWorkRequest.Builder(AutoBackupWorker::class.java)
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .setInputData(workDataOf(FORCE to force))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        /** The runs in progress and done, for the Backup screen to show each result. */
        fun runs(context: Context) = WorkManager.getInstance(context).getWorkInfosForUniqueWorkLiveData(WORK)

        /** Turned on: the daily run catches changes this process did not see; a run now writes the first file. */
        fun scheduleAll(context: Context) {
            scheduleDaily(context)
            runNow(context, force = false)
        }

        private fun scheduleDaily(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(DAILY, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequest.Builder(AutoBackupWorker::class.java, 1, TimeUnit.DAYS).build())
        }

        /** Turned off: no more runs, and no failure left showing. */
        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK)
            WorkManager.getInstance(context).cancelUniqueWork(DAILY)
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_TAG, 0)
        }

        /**
         * In the main process: profiles, groups, rules and settings changed anywhere (both databases tell other processes)
         * schedule a run. At start one run checks what changed while this process was gone, and the daily run is there.
         */
        fun observe(context: Context) {
            val app = context.applicationContext
            ProfileDatabase.instance.invalidationTracker.addObserver(
                object : InvalidationTracker.Observer(arrayOf("proxy_entities", "proxy_groups", "rules")) {
                    override fun onInvalidated(tables: Set<String>) = changed(app)
                },
            )
            PublicDatabase.instance.invalidationTracker.addObserver(
                object : InvalidationTracker.Observer(arrayOf("KeyValuePair")) {
                    override fun onInvalidated(tables: Set<String>) = changed(app)
                },
            )
            if (enabled(app)) scheduleDaily(app)
            changed(app)
        }

        fun openBackupIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).setAction(ACTION_OPEN_BACKUP).setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    override suspend fun doWork(): Result {
        pending = false
        val context = applicationContext
        return when (val outcome = AutoBackups.of(context).run(force = inputData.getBoolean(FORCE, false))) {
            is AutoBackupOutcome.Failed -> {
                val notification = NotificationCompat.Builder(context, AUTO_BACKUP_NOTIFICATION_CHANNEL)
                    .setSmallIcon(R.drawable.ic_service_active)
                    .setContentTitle(context.getString(R.string.auto_backup_failed_title))
                    .setContentText(outcome.reason)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(outcome.reason))
                    .setContentIntent(openBackupIntent(context))
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(true)
                    .build()
                NotificationManagerCompat.from(context).post(0, notification, NOTIFICATION_TAG)
                if (outcome.retry) Result.retry() else Result.success()
            }

            is AutoBackupOutcome.Written -> {
                NotificationManagerCompat.from(context).cancel(NOTIFICATION_TAG, 0)
                Result.success()
            }

            else -> Result.success()
        }
    }
}
