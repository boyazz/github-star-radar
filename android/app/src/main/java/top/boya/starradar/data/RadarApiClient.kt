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
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    private fun baseUrl(): String {
        val url = EndpointVault.apiBaseUrl.trimEnd('/')
        if (url.isBlank() || !url.startsWith("https://")) {
            throw IOException("安全通道未配置")
        }
        return url
    }

    /**
     * Fetches daily ranking. Returns null when server responds with 304 Not Modified
     * (meaning caller's cached copy is already up to date).
     */
    suspend fun fetchDaily(
        date: String? = null,
        language: String? = null,
        limit: Int = 30,
        ifNoneMatch: String? = null,
        onRawResponse: ((String, String?) -> Unit)? = null
    ): DailyResponse? = withContext(Dispatchers.IO) {
        val target = "${baseUrl()}${EndpointVault.pathDaily}".toHttpUrlOrNull()?.newBuilder()
            ?: throw IOException("请求初始化失败")
        target.addQueryParameter("limit", limit.toString())
        if (!date.isNullOrBlank()) target.addQueryParameter("date", date)
        if (!language.isNullOrBlank() && language != "全部") {
            target.addQueryParameter("lang", language)
        }

        val reqBuilder = Request.Builder().url(target.build()).get()
        if (!ifNoneMatch.isNullOrBlank()) {
            reqBuilder.header("If-None-Match", ifNoneMatch)
        }

        try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 304) return@withContext null
                if (!resp.isSuccessful) throw IOException("服务响应异常 (${resp.code})")
                val raw = resp.body?.string().orEmpty()
                val etag = resp.header("ETag")
                onRawResponse?.invoke(raw, etag)
                val json = JSONObject(raw)
                val repos = parseReposJson(json.optJSONArray("repos"))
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
                    repos = repos,
                    etag = etag
                )
            }
        } catch (_: IOException) {
            throw IOException("无法连接数据服务，请检查网络后重试")
        }
    }

    /**
     * Fetches cloud-cached & pre-translated README HTML. Returns null on 304 Not Modified.
     */
    suspend fun fetchReadme(
        fullName: String,
        ifNoneMatch: String? = null,
        onRawResponse: ((String, String?) -> Unit)? = null
    ): RepoReadme? = withContext(Dispatchers.IO) {
        val target = "${baseUrl()}${EndpointVault.pathReadme}".toHttpUrlOrNull()?.newBuilder()
            ?: throw IOException("请求初始化失败")
        target.addQueryParameter("repo", fullName)

        val reqBuilder = Request.Builder().url(target.build()).get()
        if (!ifNoneMatch.isNullOrBlank()) {
            reqBuilder.header("If-None-Match", ifNoneMatch)
        }

        try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 304) return@withContext null
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val raw = resp.body?.string().orEmpty()
                val etag = resp.header("ETag")
                onRawResponse?.invoke(raw, etag)
                val obj = JSONObject(raw)
                RepoReadme(
                    fullName = obj.optString("full_name", fullName),
                    url = obj.optString("url", "https://github.com/$fullName"),
                    hasReadme = obj.optBoolean("has_readme", false),
                    hasZh = obj.optBoolean("has_zh", false),
                    translating = obj.optBoolean("translating", false),
                    readmeHtml = obj.optString("readme_html", ""),
                    readmeZhHtml = obj.optString("readme_zh_html", ""),
                    updatedAt = obj.optString("updated_at", ""),
                    etag = etag
                )
            }
        } catch (_: IOException) {
            throw IOException("读取云端缓存失败")
        }
    }

    suspend fun fetchRelease(fullName: String): RepoReleaseInfo = withContext(Dispatchers.IO) {
        val target = "${baseUrl()}${EndpointVault.pathReleases}".toHttpUrlOrNull()?.newBuilder()
            ?: throw IOException("请求初始化失败")
        target.addQueryParameter("repo", fullName)
        val req = Request.Builder().url(target.build()).get().build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val obj = JSONObject(resp.body?.string().orEmpty())
                val arr = obj.optJSONArray("assets")
                val assets = if (arr != null) {
                    List(arr.length()) { i ->
                        val a = arr.getJSONObject(i)
                        ReleaseAsset(
                            name = a.optString("name", ""),
                            size = a.optLong("size", 0L),
                            downloadCount = a.optInt("download_count", 0),
                            downloadUrl = a.optString("download_url", "")
                        )
                    }.filter { it.downloadUrl.isNotBlank() }
                } else {
                    emptyList()
                }
                RepoReleaseInfo(
                    fullName = obj.optString("full_name", fullName),
                    hasRelease = obj.optBoolean("has_release", false),
                    tagName = obj.optString("tag_name", ""),
                    name = obj.optString("name", ""),
                    publishedAt = obj.optString("published_at", ""),
                    htmlUrl = obj.optString("html_url", "https://github.com/$fullName/releases"),
                    prerelease = obj.optBoolean("prerelease", false),
                    assets = assets
                )
            }
        } catch (_: IOException) {
            throw IOException("获取 Release 信息失败")
        }
    }

    suspend fun searchRepos(
        query: String,
        limit: Int = 12
    ): SearchResponse = withContext(Dispatchers.IO) {
        val target = "${baseUrl()}${EndpointVault.pathSearch}".toHttpUrlOrNull()?.newBuilder()
            ?: throw IOException("请求初始化失败")
        target.addQueryParameter("q", query.trim())
        target.addQueryParameter("limit", limit.toString())

        val req = Request.Builder().url(target.build()).get().build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("检索服务异常 (${resp.code})")
                val json = JSONObject(resp.body?.string().orEmpty())
                val repos = parseReposJson(json.optJSONArray("repos"))
                SearchResponse(
                    query = json.optString("query", query),
                    count = json.optInt("count", repos.size),
                    cached = json.optBoolean("cached", false),
                    repos = repos
                )
            }
        } catch (_: IOException) {
            throw IOException("云端搜索失败，请检查网络后重试")
        }
    }

    suspend fun fetchFavorites(deviceId: String): List<RepoItem> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${baseUrl()}${EndpointVault.pathFavorites}")
            .header("X-Device-Id", deviceId)
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("读取云端收藏失败 (${resp.code})")
                val json = JSONObject(resp.body?.string().orEmpty())
                parseReposJson(json.optJSONArray("repos"))
            }
        } catch (_: IOException) {
            throw IOException("读取云端收藏失败，请检查网络")
        }
    }

    suspend fun addFavorite(deviceId: String, repo: RepoItem) = withContext(Dispatchers.IO) {
        val payload = repoToJson(repo)
        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder()
            .url("${baseUrl()}${EndpointVault.pathFavorites}")
            .header("X-Device-Id", deviceId)
            .post(body)
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("收藏同步失败 (${resp.code})")
            }
        } catch (_: IOException) {
            throw IOException("收藏同步失败，请检查网络")
        }
    }

    suspend fun removeFavorite(deviceId: String, fullName: String) = withContext(Dispatchers.IO) {
        val target = "${baseUrl()}${EndpointVault.pathFavorites}".toHttpUrlOrNull()?.newBuilder()
            ?: throw IOException("请求初始化失败")
        target.addQueryParameter("repo", fullName)
        val req = Request.Builder()
            .url(target.build())
            .header("X-Device-Id", deviceId)
            .delete()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("取消收藏失败 (${resp.code})")
            }
        } catch (_: IOException) {
            throw IOException("取消收藏失败，请检查网络")
        }
    }

    suspend fun fetchHistory(deviceId: String, limit: Int = 100): List<HistoryItem> = withContext(Dispatchers.IO) {
        val target = "${baseUrl()}${EndpointVault.pathHistory}".toHttpUrlOrNull()?.newBuilder()
            ?: throw IOException("请求初始化失败")
        target.addQueryParameter("limit", limit.toString())
        val req = Request.Builder()
            .url(target.build())
            .header("X-Device-Id", deviceId)
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("读取云端历史失败 (${resp.code})")
                val json = JSONObject(resp.body?.string().orEmpty())
                val arr = json.optJSONArray("items") ?: return@withContext emptyList()
                val out = mutableListOf<HistoryItem>()
                for (i in 0 until arr.length()) {
                    val itemObj = arr.optJSONObject(i) ?: continue
                    val repoObj = itemObj.optJSONObject("repo") ?: continue
                    val repo = parseRepoJson(repoObj, i + 1)
                    if (repo.fullName.isBlank()) continue
                    out.add(
                        HistoryItem(
                            repo = repo,
                            viewedAt = itemObj.optString("viewed_at", ""),
                            viewedAtMillis = itemObj.optLong("viewed_at_ms", 0L)
                        )
                    )
                }
                out
            }
        } catch (_: IOException) {
            throw IOException("读取云端浏览历史失败")
        }
    }

    suspend fun recordHistory(deviceId: String, repo: RepoItem): Pair<String, Long> = withContext(Dispatchers.IO) {
        val payload = repoToJson(repo)
        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder()
            .url("${baseUrl()}${EndpointVault.pathHistory}")
            .header("X-Device-Id", deviceId)
            .post(body)
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("同步历史失败 (${resp.code})")
                val json = JSONObject(resp.body?.string().orEmpty())
                Pair(
                    json.optString("viewed_at", ""),
                    json.optLong("viewed_at_ms", System.currentTimeMillis())
                )
            }
        } catch (_: IOException) {
            throw IOException("同步浏览历史失败")
        }
    }

    suspend fun removeHistoryItem(deviceId: String, fullName: String) = withContext(Dispatchers.IO) {
        val target = "${baseUrl()}${EndpointVault.pathHistory}".toHttpUrlOrNull()?.newBuilder()
            ?: throw IOException("请求初始化失败")
        target.addQueryParameter("repo", fullName)
        val req = Request.Builder()
            .url(target.build())
            .header("X-Device-Id", deviceId)
            .delete()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("删除历史失败 (${resp.code})")
            }
        } catch (_: IOException) {
            throw IOException("删除浏览历史失败，请检查网络")
        }
    }

    suspend fun clearHistory(deviceId: String) = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${baseUrl()}${EndpointVault.pathHistory}")
            .header("X-Device-Id", deviceId)
            .delete()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("清空历史失败 (${resp.code})")
            }
        } catch (_: IOException) {
            throw IOException("清空浏览历史失败，请检查网络")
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
                    topRepos = parseReposJson(json.optJSONArray("top_repos"))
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

    companion object {
        fun repoToJson(repo: RepoItem): JSONObject = JSONObject().apply {
            put("full_name", repo.fullName)
            put("url", repo.url)
            put("description", repo.description)
            put("description_zh", repo.descriptionZh)
            put("language", repo.language)
            put("total_stars", repo.totalStars)
            put("forks", repo.forks)
            put("stars_today", repo.starsToday)
            put("fetched_at", repo.fetchedAt)
            put("has_readme", repo.hasReadme)
        }

        fun parseRepoJson(obj: JSONObject, defaultRank: Int = 1): RepoItem {
            val rawHasReadme = obj.opt("has_readme")
            val hasReadme = when (rawHasReadme) {
                is Boolean -> rawHasReadme
                is Number -> rawHasReadme.toInt() == 1
                else -> false
            }
            return RepoItem(
                rank = obj.optInt("rank", defaultRank),
                fullName = obj.optString("full_name", ""),
                url = obj.optString("url", ""),
                description = obj.optString("description", ""),
                descriptionZh = obj.optString("description_zh", ""),
                language = obj.optString("language", "Unknown"),
                totalStars = obj.optInt("total_stars", 0),
                forks = obj.optInt("forks", 0),
                starsToday = obj.optInt("stars_today", 0),
                fetchedAt = obj.optString("fetched_at", ""),
                hasReadme = hasReadme
            )
        }

        fun parseReposJson(arr: JSONArray?): List<RepoItem> {
            if (arr == null) return emptyList()
            return List(arr.length()) { i ->
                parseRepoJson(arr.getJSONObject(i), i + 1)
            }
        }
    }
}
