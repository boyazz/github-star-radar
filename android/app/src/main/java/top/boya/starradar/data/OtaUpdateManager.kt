package top.boya.starradar.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.boya.starradar.BuildConfig
import top.boya.starradar.security.EndpointVault
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class OtaReleaseInfo(
    val versionCode: Int,
    val versionName: String,
    val apkFileName: String,
    val sha256: String,
    val fileSizeBytes: Long,
    val releaseNotes: String,
    val publishedAt: String
)

data class OtaCheckResult(
    val release: OtaReleaseInfo,
    val hasUpdate: Boolean
)

enum class OtaInstallResult {
    LAUNCHED,
    PERMISSION_REQUIRED
}

class OtaUpdateManager(private val context: Context) {

    private data class SpeedProbeResult(
        val url: String,
        val channelName: String,
        val bytesPerSec: Double
    )

    companion object {
        private const val SPEED_PROBE_BYTES = 64 * 1024
    }

    suspend fun checkLatestRelease(): Result<OtaCheckResult> = withContext(Dispatchers.IO) {
        var lastError: Throwable? = null
        for (manifestUrl in EndpointVault.otaManifestUrls) {
            val attempt = runCatching {
                val conn = (URL(manifestUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 4000
                    readTimeout = 6000
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "StarRadar-Android/${BuildConfig.VERSION_NAME}")
                }
                try {
                    if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val obj = JSONObject(body)
                    val info = OtaReleaseInfo(
                        versionCode = obj.getInt("versionCode"),
                        versionName = obj.getString("versionName"),
                        apkFileName = obj.getString("apkFileName"),
                        sha256 = obj.optString("sha256", ""),
                        fileSizeBytes = obj.optLong("fileSizeBytes", 0L),
                        releaseNotes = obj.optString("releaseNotes", ""),
                        publishedAt = obj.optString("publishedAt", "")
                    )
                    OtaCheckResult(
                        release = info,
                        hasUpdate = info.versionCode > BuildConfig.VERSION_CODE
                    )
                } finally {
                    conn.disconnect()
                }
            }
            if (attempt.isSuccess) return@withContext attempt
            lastError = attempt.exceptionOrNull()
        }
        Result.failure(lastError ?: IllegalStateException("暂时无法连接更新通道"))
    }

    private fun channelLabel(url: String): String = when {
        url.contains("gitee") -> "Gitee"
        url.contains("gitcode") -> "GitCode"
        url.contains("ghfast") -> "GitHub 加速"
        else -> "GitHub"
    }

    private fun probeSpeed(candidateUrl: String): SpeedProbeResult? = runCatching {
        val startNs = System.nanoTime()
        val conn = (URL(candidateUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 4000
            readTimeout = 7000
            setRequestProperty("Range", "bytes=0-${SPEED_PROBE_BYTES - 1}")
            setRequestProperty("User-Agent", "StarRadar-Android/${BuildConfig.VERSION_NAME}")
        }
        try {
            if (conn.responseCode !in listOf(200, 206)) return@runCatching null
            if (conn.contentType?.lowercase()?.contains("text/html") == true) return@runCatching null

            val buf = ByteArray(16 * 1024)
            var totalRead = 0
            var first = -1
            var second = -1
            conn.inputStream.use { input ->
                while (totalRead < SPEED_PROBE_BYTES) {
                    val n = input.read(buf, 0, minOf(buf.size, SPEED_PROBE_BYTES - totalRead))
                    if (n <= 0) break
                    if (totalRead == 0) {
                        first = buf[0].toInt() and 0xFF
                        if (n >= 2) second = buf[1].toInt() and 0xFF
                    } else if (totalRead == 1 && second == -1) {
                        second = buf[0].toInt() and 0xFF
                    }
                    totalRead += n
                }
            }
            // Verify APK/ZIP magic bytes ("PK")
            if (totalRead < 256 || first != 0x50 || second != 0x4B) return@runCatching null
            val elapsedSec = ((System.nanoTime() - startNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
            SpeedProbeResult(candidateUrl, channelLabel(candidateUrl), totalRead / elapsedSec)
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    suspend fun downloadFastestApk(
        release: OtaReleaseInfo,
        onStatus: (String) -> Unit,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        val safeName = File(release.apkFileName).name.ifBlank { "GitHubStarRadar-v${release.versionName}.apk" }
        val candidates = EndpointVault.otaApkDownloadUrls("v${release.versionName}", safeName)

        onStatus("正在并发测速三平台下载通道...")
        val ranked = coroutineScope {
            candidates.map { url -> async { probeSpeed(url) } }.awaitAll()
                .filterNotNull()
                .sortedByDescending { it.bytesPerSec }
        }
        val orderedUrls = if (ranked.isNotEmpty()) {
            ranked.map { it.url }
        } else {
            candidates
        }

        val otaDir = File(context.cacheDir, "ota").apply { mkdirs() }
        val targetFile = File(otaDir, safeName)
        var lastError: Throwable? = null

        for (downloadUrl in orderedUrls) {
            val label = channelLabel(downloadUrl)
            val speedInfo = ranked.firstOrNull { it.url == downloadUrl }
                ?.let { " (${(it.bytesPerSec / 1024.0).toInt()} KB/s)" }
                .orEmpty()
            onStatus("已选定最快通道：$label$speedInfo，下载中...")

            val attempt = runCatching {
                val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 8000
                    readTimeout = 30000
                    setRequestProperty("User-Agent", "StarRadar-Android/${BuildConfig.VERSION_NAME}")
                }
                try {
                    if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
                    val totalLen = conn.contentLengthLong.takeIf { it > 0 } ?: release.fileSizeBytes
                    val md = MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(16 * 1024)
                    var downloaded = 0L

                    conn.inputStream.use { input ->
                        FileOutputStream(targetFile).use { output ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                md.update(buf, 0, n)
                                downloaded += n
                                if (totalLen > 0) {
                                    onProgress((downloaded.toFloat() / totalLen.toFloat()).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }

                    if (release.sha256.isNotBlank()) {
                        val actualSha = md.digest().joinToString("") { "%02x".format(it) }
                        if (!actualSha.equals(release.sha256, ignoreCase = true)) {
                            targetFile.delete()
                            error("安装包校验失败")
                        }
                    }
                    targetFile
                } finally {
                    conn.disconnect()
                }
            }
            if (attempt.isSuccess) return@withContext attempt
            lastError = attempt.exceptionOrNull()
        }
        Result.failure(lastError ?: IllegalStateException("所有通道下载失败"))
    }

    fun installApk(apkFile: File): OtaInstallResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            return OtaInstallResult.PERMISSION_REQUIRED
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return OtaInstallResult.LAUNCHED
    }
}
