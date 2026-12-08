package eu.sigmadev.replique.backup

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import eu.sigmadev.replique.proto.Conditions
import eu.sigmadev.replique.proto.DeviceConfig
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * The WorkManager side. A time of day is one one-off work, booked again for
 * the next such time by every run; an interval is a periodic work. Then a
 * catch-up after a scheduled run that could not start, a continuation after
 * a run stopped at Android's daily limit or at the mobile data limit, and
 * "Back up now".
 */
object Scheduler {
    /** The interval schedule (periodic work), and the tag of both schedules. */
    const val SCHEDULED = "replique-scheduled"

    /** The time-of-day schedule: the next night's run. */
    const val DAILY = "replique-daily"
    const val NOW = "replique-now"
    const val CONTINUE = "replique-continue"
    const val CATCH_UP = "replique-catch-up"

    /** Version 2's catch-up, on Android's charging condition; cancelled on update. */
    private const val WHEN_CHARGING = "replique-when-charging"

    /**
     * Bumped when the scheduled work changes shape: an existing schedule is
     * otherwise kept as enqueued. Version 2 dropped Android's charging
     * constraint; version 3 books a time of day again after every run, since
     * a periodic work drifts to whenever its last run happened (a night
     * without Wi-Fi moved it to the afternoon).
     */
    const val VERSION = 3

    /** How often a catch-up looks for the plug (or the battery level) again. */
    val CATCH_UP_EVERY: Duration = Duration.ofMinutes(30)

    /**
     * The network condition only. "While charging" is checked by the worker
     * itself, as "plugged in": Android's charging condition is false for a
     * phone plugged in but held at a charge limit (80%), and turns true only
     * now and then overnight, which skipped nights and, as a constraint, made
     * JobScheduler start and stop the work hundreds of times a minute.
     */
    fun constraints(conditions: Conditions, wifiOnly: Boolean = false): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (wifiOnly || conditions.unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .build()

    /**
     * A scheduled run could not start (on battery, battery low): look again
     * every [CATCH_UP_EVERY] until a backup goes through. [wifiOnly] keeps
     * waiting for Wi-Fi a run that already used its mobile data.
     */
    fun catchUp(context: Context, conditions: Conditions, wifiOnly: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setInitialDelay(CATCH_UP_EVERY.toMillis(), TimeUnit.MILLISECONDS)
            .setConstraints(constraints(conditions, wifiOnly))
            .setInputData(workDataOf(BackupWorker.KEY_ORIGIN to BackupWorker.ORIGIN_CATCH_UP, BackupWorker.KEY_WIFI_ONLY to wifiOnly))
            .addTag(CATCH_UP)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(CATCH_UP, ExistingWorkPolicy.REPLACE, request)
    }

    /** A backup went through: no catching up left to do. */
    fun caughtUp(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(CATCH_UP)
    }

    /**
     * (Re)schedules the backup. A time of day is booked afresh for the next
     * such time; an interval uses UPDATE, which keeps the current period's
     * timing when only the constraints changed, so editing a rule on the
     * website does not trigger an immediate run.
     */
    fun schedule(context: Context, config: DeviceConfig, initialDelay: Duration = Duration.ZERO) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(WHEN_CHARGING)
        if (DailyTime.parse(config.dailyAt) != null) {
            wm.cancelUniqueWork(SCHEDULED)
            nextNight(context, config)
            return
        }
        wm.cancelUniqueWork(DAILY)
        wm.enqueueUniquePeriodicWork(SCHEDULED, ExistingPeriodicWorkPolicy.UPDATE, periodic(config, initialDelay))
    }

    /**
     * Books the run at the next `daily_at`, replacing the one booked. A run
     * calls this as its very last step: it replaces (cancels) the run itself.
     */
    fun nextNight(context: Context, config: DeviceConfig) {
        WorkManager.getInstance(context).enqueueUniqueWork(DAILY, ExistingWorkPolicy.REPLACE, daily(config) ?: return)
    }

    /**
     * Schedules the backup unless it already is, without touching an existing
     * schedule. Called once the app can read shared storage (scheduling
     * earlier would start a run that can only fail), and whenever Home opens,
     * which also books a time of day again if a run died before doing so.
     */
    fun ensureScheduled(context: Context, config: DeviceConfig) {
        val wm = WorkManager.getInstance(context)
        val daily = daily(config)
        if (daily != null) {
            wm.enqueueUniqueWork(DAILY, ExistingWorkPolicy.KEEP, daily)
        } else {
            wm.enqueueUniquePeriodicWork(SCHEDULED, ExistingPeriodicWorkPolicy.KEEP, periodic(config, Duration.ZERO))
        }
    }

    private fun daily(config: DeviceConfig) = DailyTime.parse(config.dailyAt)?.let { at ->
        OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(constraints(config.conditions))
            .setInitialDelay(DailyTime.delayUntil(at).toMillis(), TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(BackupWorker.KEY_ORIGIN to BackupWorker.ORIGIN_DAILY))
            .addTag(SCHEDULED)
            .build()
    }

    private fun periodic(config: DeviceConfig, initialDelay: Duration) =
        PeriodicWorkRequestBuilder<BackupWorker>(config.intervalHours.coerceAtLeast(1).toLong(), TimeUnit.HOURS)
            .setConstraints(constraints(config.conditions))
            .setInitialDelay(initialDelay.toMillis(), TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(BackupWorker.KEY_ORIGIN to BackupWorker.ORIGIN_INTERVAL))
            .addTag(SCHEDULED)
            .build()

    /** "Back up now": no conditions (the protocol applies them to scheduled runs only). */
    fun backupNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setInputData(workDataOf(BackupWorker.KEY_ORIGIN to BackupWorker.ORIGIN_MANUAL))
            .addTag(NOW)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, request)
    }

    /**
     * Continues a backup that stopped early, under the usual conditions: once
     * Android's allowance is back ([delay]), or on Wi-Fi ([wifiOnly]) after
     * the run used its mobile data.
     */
    fun continueAfter(context: Context, delay: Duration, conditions: Conditions, wifiOnly: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setInitialDelay(delay.toMillis().coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .setConstraints(constraints(conditions, wifiOnly))
            .setInputData(workDataOf(BackupWorker.KEY_ORIGIN to BackupWorker.ORIGIN_CONTINUE, BackupWorker.KEY_WIFI_ONLY to wifiOnly))
            .addTag(CONTINUE)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(CONTINUE, ExistingWorkPolicy.REPLACE, request)
    }

    /** Stops whatever runs now (the Home screen's Stop button). */
    fun stopRunning(context: Context, config: DeviceConfig) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(NOW)
        wm.cancelUniqueWork(CONTINUE)
        wm.cancelUniqueWork(CATCH_UP)
        wm.cancelUniqueWork(WHEN_CHARGING)
        // A scheduled run can only be stopped by cancelling its work; it is
        // scheduled again right away: a time of day waits for the next one,
        // an interval for a full period, so that it does not start over the
        // moment the user stopped it.
        wm.cancelUniqueWork(SCHEDULED)
        wm.cancelUniqueWork(DAILY)
        schedule(context, config, Duration.ofHours(config.intervalHours.coerceAtLeast(1).toLong()))
    }

    fun cancelAll(context: Context) {
        val wm = WorkManager.getInstance(context)
        listOf(SCHEDULED, DAILY, NOW, CONTINUE, CATCH_UP, WHEN_CHARGING).forEach { wm.cancelUniqueWork(it) }
    }
}
