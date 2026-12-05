package top.boya.starradar.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import top.boya.starradar.data.AppPrefs
import top.boya.starradar.data.RadarApiClient
import top.boya.starradar.notify.NotificationHelper
import java.util.Calendar
import java.util.concurrent.TimeUnit

class DailyCheckWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val prefs = AppPrefs(applicationContext)
        if (!prefs.pushEnabled) return Result.success()

        return try {
            val api = RadarApiClient()
            val summary = api.fetchLatestSummary()
            if (summary.hasData &&
                summary.digestId.isNotBlank() &&
                summary.digestId != prefs.lastNotifiedDigestId
            ) {
                if (NotificationHelper.showDigestNotification(applicationContext, summary)) {
                    prefs.lastNotifiedDigestId = summary.digestId
                }
            }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

object DailyCheckScheduler {
    private const val WORK_NAME = "github_star_radar_daily_check"

    fun schedule(context: Context, hour: Int, minute: Int) {
        val initialDelayMs = computeDelayMillis(hour, minute)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = PeriodicWorkRequestBuilder<DailyCheckWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

    private fun computeDelayMillis(targetHour: Int, targetMinute: Int): Long {
        val now = Calendar.getInstance()
        val next = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, targetHour)
            set(Calendar.MINUTE, targetMinute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (before(now)) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return (next.timeInMillis - now.timeInMillis).coerceAtLeast(10_000L)
    }
}
