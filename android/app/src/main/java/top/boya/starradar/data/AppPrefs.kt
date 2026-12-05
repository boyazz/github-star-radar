package top.boya.starradar.data

import android.content.Context

class AppPrefs(context: Context) {
    private val sp = context.getSharedPreferences("star_radar_prefs", Context.MODE_PRIVATE)

    var pushEnabled: Boolean
        get() = sp.getBoolean("push_enabled", true)
        set(value) {
            sp.edit().putBoolean("push_enabled", value).apply()
        }

    var pushHour: Int
        get() = sp.getInt("push_hour", 9)
        set(value) {
            sp.edit().putInt("push_hour", value.coerceIn(0, 23)).apply()
        }

    var pushMinute: Int
        get() = sp.getInt("push_minute", 0)
        set(value) {
            sp.edit().putInt("push_minute", value.coerceIn(0, 59)).apply()
        }

    var translateToZh: Boolean
        get() = sp.getBoolean("translate_to_zh", true)
        set(value) {
            sp.edit().putBoolean("translate_to_zh", value).apply()
        }

    var lastNotifiedDigestId: String
        get() = sp.getString("last_digest_id", "").orEmpty()
        set(value) {
            sp.edit().putString("last_digest_id", value).apply()
        }
}
