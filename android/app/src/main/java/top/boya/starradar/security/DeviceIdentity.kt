package top.boya.starradar.security

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaDrm
import android.os.Build
import android.provider.Settings
import java.security.MessageDigest
import java.util.UUID

/**
 * Derives a stable, privacy-safe SHA-256 device fingerprint that survives complete app uninstall & reinstall
 * without requiring any runtime permissions.
 *
 * Priority:
 * 1. Hardware-backed Widevine MediaDrm deviceUniqueId (stable across uninstall/reinstall).
 * 2. Settings.Secure.ANDROID_ID (scoped to device + our fixed release signing key, survives uninstall/reinstall).
 */
object DeviceIdentity {
    private val WIDEVINE_UUID = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)

    @Volatile
    private var cachedHash: String? = null

    fun getDeviceId(context: Context): String {
        cachedHash?.let { return it }
        synchronized(this) {
            cachedHash?.let { return it }
            val raw = readWidevineId() ?: readAndroidId(context)
            val hashed = sha256Hex("sr_dev_v1:$raw")
            cachedHash = hashed
            return hashed
        }
    }

    private fun readWidevineId(): String? {
        var drm: MediaDrm? = null
        return try {
            drm = MediaDrm(WIDEVINE_UUID)
            val bytes = drm.getPropertyByteArray(MediaDrm.PROPERTY_DEVICE_UNIQUE_ID)
            if (bytes.isNotEmpty()) {
                bytes.joinToString("") { "%02x".format(it) }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    drm?.close()
                } else {
                    @Suppress("DEPRECATION")
                    drm?.release()
                }
            } catch (_: Throwable) {
            }
        }
    }

    @SuppressLint("HardwareIds")
    private fun readAndroidId(context: Context): String {
        val aid = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        return if (!aid.isNullOrBlank()) {
            "aid:$aid"
        } else {
            "fb:${Build.BRAND}:${Build.MODEL}:${Build.FINGERPRINT}"
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
