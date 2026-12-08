package eu.sigmadev.replique.backup

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import eu.sigmadev.replique.RepliqueApp
import eu.sigmadev.replique.data.Interval
import eu.sigmadev.replique.proto.DeviceConfig
import eu.sigmadev.replique.proto.RunStatus
import eu.sigmadev.replique.proto.SkipReason
import eu.sigmadev.replique.proto.SkippedRun
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope

/**
 * Runs one backup (and its check) as a WorkManager job promoted to a
 * `dataSync` foreground service, with the progress in its notification.
 */
class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app get() = applicationContext as RepliqueApp

    override suspend fun doWork(): Result {
        val store = app.store
        if (store.current.pairing == null) return Result.success()
        val origin = inputData.getString(KEY_ORIGIN)
            ?: if (inputData.getBoolean(KEY_MANUAL, false)) ORIGIN_MANUAL else ORIGIN_INTERVAL
        val config = store.current.effectiveConfig
        val (result, reschedule) = attempt(origin, config)
        // Last: booking the next night replaces this very work (a time of day
        // is a one-off work, booked again by each run so it cannot drift).
        when {
            reschedule != null -> Scheduler.schedule(applicationContext, reschedule)
            origin == ORIGIN_DAILY && result !is Result.Retry -> Scheduler.nextNight(applicationContext, store.current.effectiveConfig)
        }
        return result
    }

    /** One try; returns the result and new timing rules to schedule with, if any. */
    private suspend fun attempt(origin: String, config: DeviceConfig): Pair<Result, DeviceConfig?> {
        val store = app.store
        val scheduled = origin == ORIGIN_DAILY || origin == ORIGIN_INTERVAL
        val wifiOnly = inputData.getBoolean(KEY_WIFI_ONLY, false)
        val conditions = config.conditions

        if (origin != ORIGIN_MANUAL) {
            // Plugged in, not "charging": a phone held at its charge limit
            // still counts (see Scheduler.constraints). Only the scheduled run
            // says so; a catch-up or continuation just looks again later.
            val notReady = when {
                conditions.chargingOnly && !pluggedIn() ->
                    SkipReason.NotPluggedIn to "Le téléphone n'était pas branché : la sauvegarde se lancera dès qu'il le sera."
                !batteryAllows(conditions.minBatteryPercent) ->
                    SkipReason.BatteryLow to "Batterie sous ${conditions.minBatteryPercent} % : la sauvegarde se lancera dès que le téléphone sera branché."
                else -> null
            }
            if (notReady != null) {
                if (scheduled) skip(config.job, notReady.first, notReady.second)
                Scheduler.catchUp(applicationContext, conditions, wifiOnly)
                return Result.success() to null
            }
            // On mobile data, a run with nothing left to send there waits for Wi-Fi.
            if (isMetered() && (wifiOnly || conditions.unmeteredOnly || conditions.mobileDataLimitBytes == 0L)) {
                Scheduler.continueAfter(applicationContext, Duration.ZERO, conditions, wifiOnly = true)
                return Result.success() to null
            }
        }

        val now = Instant.now()
        val budgetApplies = Build.VERSION.SDK_INT >= 35
        val remaining = if (budgetApplies) ForegroundBudget.remaining(store.current.foregroundUsage, now) else null
        if (remaining != null && remaining < ForegroundBudget.MINIMUM_RUN) {
            val at = ForegroundBudget.availableAt(store.current.foregroundUsage, now)
            Scheduler.continueAfter(applicationContext, Duration.between(now, at), conditions, wifiOnly)
            val time = at.atZone(java.time.ZoneId.systemDefault()).toLocalTime().withSecond(0).withNano(0)
            if (scheduled) skip(config.job, SkipReason.DailyLimit, "Android limite les transferts en arrière-plan à environ 6 h par jour, déjà utilisées : la sauvegarde reprendra vers $time.")
            return Result.success() to null
        }

        try {
            setForeground(foregroundInfo(LiveRun(running = true, phase = "Préparation…")))
        } catch (e: Exception) {
            // Android 12+ refuses to start a foreground service from the
            // background unless the app is exempted from battery optimisation
            // (ForegroundServiceStartNotAllowedException), and Android 15
            // refuses once the daily dataSync allowance is used up.
            val why = "Android a refusé de la lancer en arrière-plan. Exemptez Réplique de l'optimisation de la batterie (Réglages de l'application)."
            Notifications.problem(applicationContext, "Réplique n'a pas pu démarrer la sauvegarde", why)
            report(config.job, SkipReason.ForegroundRefused, why)
            return Result.retry() to null
        }

        val start = Instant.now()
        val deadline = remaining?.let { start.plus(it) }
        // "Back up now" ignores the conditions, the mobile data limit included.
        val mobileLimit = if (origin == ORIGIN_MANUAL) null else conditions.mobileDataLimitBytes
        val outcome = try {
            coroutineScope {
                // The notification follows the live state; the foreground time
                // used is written down as it goes, in case the process dies.
                val updater = launch {
                    var lastSaved = start
                    app.live.collect { live ->
                        if (live.running) notify(live)
                        val t = Instant.now()
                        if (Duration.between(lastSaved, t) > Duration.ofMinutes(1)) {
                            lastSaved = t
                            recordUsage(start, t)
                        }
                    }
                }
                try {
                    app.backupRunner().run(
                        deadline = deadline,
                        canReadStorage = app.canReadSharedStorage(),
                        mobileDataLimit = mobileLimit,
                        isMetered = ::isMetered,
                    )
                } finally {
                    updater.cancel()
                }
            }
        } catch (e: CancellationException) {
            recordUsage(start, Instant.now())
            throw e
        }
        recordUsage(start, Instant.now())

        if (outcome.skipped != null && origin != ORIGIN_MANUAL) {
            // Another run held restic (or the pairing is gone): nothing was
            // sent, so a catch-up or continuation keeps going.
            if (!scheduled) Scheduler.catchUp(applicationContext, conditions, wifiOnly)
        }
        if (outcome.stoppedAtDeadline) {
            val t = Instant.now()
            val at = ForegroundBudget.availableAt(store.current.foregroundUsage, t)
            Scheduler.continueAfter(applicationContext, Duration.between(t, at), conditions, wifiOnly)
        }
        if (outcome.stoppedAtMobileLimit) {
            Scheduler.continueAfter(applicationContext, Duration.ZERO, conditions, wifiOnly = true)
            outcome.backup?.message?.let { Notifications.paused(applicationContext, it) }
        }
        outcome.backup?.let { backup ->
            if (backup.status == RunStatus.Success || backup.status == RunStatus.Partial) {
                Scheduler.caughtUp(applicationContext)
                Notifications.done(applicationContext, backup)
            }
            if (backup.status !in setOf(RunStatus.Success, RunStatus.Partial, RunStatus.Interrupted)) {
                Notifications.problem(
                    applicationContext,
                    "La sauvegarde a échoué",
                    backup.message ?: "restic a terminé avec le statut ${backup.status.wire}.",
                )
            }
        }
        return Result.success() to outcome.reschedule
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(app.live.value)

    private fun foregroundInfo(live: LiveRun): ForegroundInfo {
        val notification = Notifications.progress(applicationContext, live)
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(Notifications.ID_PROGRESS, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(Notifications.ID_PROGRESS, notification)
        }
    }

    private fun notify(live: LiveRun) {
        applicationContext.getSystemService(NotificationManager::class.java)
            .notify(Notifications.ID_PROGRESS, Notifications.progress(applicationContext, live))
    }

    private fun recordUsage(start: Instant, end: Instant) {
        app.store.update { it.copy(foregroundUsage = ForegroundBudget.record(it.foregroundUsage, Interval(start, end), end)) }
    }

    /** Tells the phone's owner, and Réplique, why the scheduled run did not start. */
    private suspend fun skip(job: String, reason: SkipReason, message: String) {
        Notifications.skipped(applicationContext, message)
        report(job, reason, message)
    }

    private suspend fun report(job: String, reason: SkipReason, message: String) {
        val pairing = app.store.current.pairing ?: return
        withContext(Dispatchers.IO) {
            runCatching {
                val secrets = app.secretStore.load() ?: return@runCatching
                app.apiFor(pairing, secrets).skipped(job, SkippedRun(Instant.now(), reason, message))
            }
        }
    }

    private fun isMetered(): Boolean =
        applicationContext.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true

    private fun pluggedIn(): Boolean {
        val status = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return true
        return status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
    }

    private fun batteryAllows(minPercent: Int?): Boolean {
        if (minPercent == null) return true
        val status = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return true
        val plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (plugged || level < 0) return true
        return level * 100 / scale >= minPercent
    }

    companion object {
        /** Version 2's "Back up now" flag, for work enqueued before the update. */
        const val KEY_MANUAL = "manual"

        /** What enqueued the run: one of the ORIGIN_ values. */
        const val KEY_ORIGIN = "origin"

        /** Set on a continuation or catch-up of a run that used its mobile data. */
        const val KEY_WIFI_ONLY = "wifi_only"

        const val ORIGIN_DAILY = "daily"
        const val ORIGIN_INTERVAL = "interval"
        const val ORIGIN_CATCH_UP = "catch_up"
        const val ORIGIN_CONTINUE = "continue"
        const val ORIGIN_MANUAL = "manual"
    }
}
