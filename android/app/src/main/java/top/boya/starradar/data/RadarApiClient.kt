package top.boya.starradar.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import top.boya.starradar.security.EndpointVault
import java.io.IOException
import java.util.concurrent.TimeUnit

class RadarApiClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private fun baseUrl(): String {
        val url = EndpointVault.apiBaseUrl.trimEnd('/')
        if (url.isBlank() || !url.startsWith("https://")) {
            throw IOException("安全通道未配置")
        }
        return url
    }

    suspend fun fetchDaily(
        date: String? = null,
        language: String? = null,
        limit: Int = 30
    ): DailyResponse = withContext(Dispatchers.IO) {
        val target = "${baseUrl()}${EndpointVault.pathDaily}".toHttpUrlOrNull()?.newBuilder()
            ?: throw IOException("请求初始化失败")
        target.addQueryParameter("limit", limit.toString())
        if (!date.isNullOrBlank()) target.addQueryParameter("date", date)
        if (!language.isNullOrBlank() && language != "全部") {
            target.addQueryParameter("lang", language)
        }

        val req = Request.Builder().url(target.build()).get().build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("服务响应异常 (${resp.code})")
                val json = JSONObject(resp.body?.string().orEmpty())
                val repos = parseRepos(json.optJSONArray("repos"))
                val langs = mutableListOf<String>()
                val langArr = json.optJSONArray("languages")
                if (langArr != null) {
                    for (i in 0 until langArr.length()) {
                        langs.add(langArr.optString(i))
                    }
                }
                DailyResponse(
                    date = json.optString("date").takeIf { it.isNotBlank() && it != "null" },
                    count = json.optInt("count", repos.size),
                    languages = langs,
                    repos = repos
                )
            }
        } catch (e: IOException) {
            throw IOException("无法连接数据服务，请检查网络后重试")
        }
    }

    suspend fun fetchLatestSummary(): LatestSummary = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("${baseUrl()}${EndpointVault.pathLatestSummary}").get().build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("服务响应异常 (${resp.code})")
                val json = JSONObject(resp.body?.string().orEmpty())
                LatestSummary(
                    hasData = json.optBoolean("has_data", false),
                    digestId = json.optString("digest_id", ""),
                    date = json.optString("date").takeIf { it.isNotBlank() && it != "null" },
                    topRepos = parseRepos(json.optJSONArray("top_repos"))
                )
            }
        } catch (_: IOException) {
            throw IOException("拉取最新榜单失败，请检查网络")
        }
    }

    suspend fun checkHealth(): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("${baseUrl()}${EndpointVault.pathHealth}").get().build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val json = JSONObject(resp.body?.string().orEmpty())
                val count = json.optInt("available_dates_count", 0)
                "HTTPS 加密通道正常（已缓存 $count 天快照）"
            }
        } catch (_: IOException) {
            throw IOException("无法连接云端服务，请检查网络")
        }
    }

    suspend fun triggerRemoteRefresh(): String = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url("${baseUrl()}${EndpointVault.pathRefresh}")
            .post("".toRequestBody(null))
        val key = EndpointVault.apiKey
        if (key.isNotBlank()) {
            builder.header("X-API-Key", key)
        }
        try {
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val json = JSONObject(resp.body?.string().orEmpty())
                "已同步 ${json.optInt("count", 0)} 个项目（榜首: ${json.optString("top_repo", "-")}）"
            }
        } catch (_: IOException) {
            throw IOException("触发同步失败，请稍后重试")
        }
    }

    suspend fun translateTexts(texts: List<String>): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val payload = JSONObject().apply {
            put("texts", JSONArray(texts))
        }
        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder()
            .url("${baseUrl()}${EndpointVault.pathTranslate}")
            .post(body)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("翻译服务暂时不可用")
            val json = JSONObject(resp.body?.string().orEmpty())
            val arr = json.optJSONArray("translations") ?: return@use texts
            List(arr.length()) { idx -> arr.optString(idx, texts.getOrElse(idx) { "" }) }
        }
    }

    private fun parseRepos(arr: JSONArray?): List<RepoItem> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val obj = arr.getJSONObject(i)
            RepoItem(
                rank = obj.optInt("rank", i + 1),
                fullName = obj.optString("full_name", ""),
                url = obj.optString("url", ""),
                description = obj.optString("description", ""),
                descriptionZh = obj.optString("description_zh", ""),
                language = obj.optString("language", "Unknown"),
                totalStars = obj.optInt("total_stars", 0),
                forks = obj.optInt("forks", 0),
                starsToday = obj.optInt("stars_today", 0),
                fetchedAt = obj.optString("fetched_at", "")
            )
        }
    }
}
