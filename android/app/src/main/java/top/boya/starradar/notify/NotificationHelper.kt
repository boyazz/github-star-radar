package top.boya.starradar.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import top.boya.starradar.MainActivity
import top.boya.starradar.R
import top.boya.starradar.data.AppPrefs
import top.boya.starradar.data.LatestSummary

object NotificationHelper {
    const val CHANNEL_ID = "daily_star_digest"
    private const val NOTIFICATION_ID = 202601

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "每日 GitHub 飙升榜",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "每天推送 GitHub 上涨 Star 最快的开源项目"
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    fun showDigestNotification(context: Context, summary: LatestSummary): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }

        createChannel(context)
        val top = summary.topRepos.firstOrNull() ?: return false
        val useZh = AppPrefs(context).translateToZh

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val inboxStyle = NotificationCompat.InboxStyle()
            .setBigContentTitle("今日 GitHub Star 飙升榜 (${summary.date ?: "最新"})")
        summary.topRepos.take(3).forEachIndexed { idx, repo ->
            inboxStyle.addLine("#${idx + 1} ${repo.fullName} (+${repo.starsToday} ★)")
        }

        val topDesc = top.displayDescription(useZh).ifBlank { "点击查看今日完整 GitHub 飙升榜" }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_radar)
            .setContentTitle("榜首：${top.fullName} (+${top.starsToday} ★)")
            .setContentText(topDesc)
            .setStyle(inboxStyle)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        return true
    }
}
