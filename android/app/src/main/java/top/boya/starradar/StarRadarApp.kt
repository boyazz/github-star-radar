package top.boya.starradar

import android.app.Application
import top.boya.starradar.data.AppPrefs
import top.boya.starradar.notify.NotificationHelper
import top.boya.starradar.worker.DailyCheckScheduler

class StarRadarApp : Application() {
    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannel(this)
        val prefs = AppPrefs(this)
        if (prefs.pushEnabled) {
            DailyCheckScheduler.schedule(this, prefs.pushHour, prefs.pushMinute)
        }
    }
}
