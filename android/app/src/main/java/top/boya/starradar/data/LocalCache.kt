package top.boya.starradar.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

class LocalCache(private val context: Context) {

    private fun dailyFile(): File = File(context.filesDir, "daily_cache_v2.json")

    private fun historyFile(): File = File(context.filesDir, "history_v1.json")

    private fun readmeFile(fullName: String): File {
        val dir = File(context.cacheDir, "readmes").apply { mkdirs() }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(fullName.lowercase().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        return File(dir, "$hash.json")
    }

    fun loadDaily(): DailyResponse? = runCatching {
        val f = dailyFile()
        if (!f.exists()) return@runCatching null
        val obj = JSONObject(f.readText(Charsets.UTF_8))
        val etag = obj.optString("etag", "").ifBlank { null }
        val raw = obj.getJSONObject("payload")
        val repos = RadarApiClient.parseReposJson(raw.optJSONArray("repos"))
        val langArr = raw.optJSONArray("languages")
        val langs = if (langArr != null) List(langArr.length()) { langArr.optString(it) } else emptyList()
        DailyResponse(
            date = raw.optString("date").takeIf { it.isNotBlank() && it != "null" },
            count = raw.optInt("count", repos.size),
            languages = langs,
            repos = repos,
            etag = etag
        )
    }.getOrNull()

    fun saveDaily(rawJsonBody: String, etag: String?) {
        runCatching {
            val wrapper = JSONObject().apply {
                put("etag", etag.orEmpty())
                put("payload", JSONObject(rawJsonBody))
            }
            dailyFile().writeText(wrapper.toString(), Charsets.UTF_8)
        }
    }

    fun loadReadme(fullName: String): RepoReadme? = runCatching {
        val f = readmeFile(fullName)
        if (!f.exists()) return@runCatching null
        val obj = JSONObject(f.readText(Charsets.UTF_8))
        val etag = obj.optString("etag", "").ifBlank { null }
        val raw = obj.getJSONObject("payload")
        RepoReadme(
            fullName = raw.optString("full_name", fullName),
            url = raw.optString("url", "https://github.com/$fullName"),
            hasReadme = raw.optBoolean("has_readme", false),
            hasZh = raw.optBoolean("has_zh", false),
            translating = raw.optBoolean("translating", false),
            readmeHtml = raw.optString("readme_html", ""),
            readmeZhHtml = raw.optString("readme_zh_html", ""),
            updatedAt = raw.optString("updated_at", ""),
            etag = etag
        )
    }.getOrNull()

    fun saveReadme(fullName: String, rawJsonBody: String, etag: String?) {
        runCatching {
            val wrapper = JSONObject().apply {
                put("etag", etag.orEmpty())
                put("payload", JSONObject(rawJsonBody))
            }
            readmeFile(fullName).writeText(wrapper.toString(), Charsets.UTF_8)
        }
    }

    fun loadHistory(): List<HistoryItem> = runCatching {
        val f = historyFile()
        if (!f.exists()) return@runCatching emptyList()
        val arr = JSONArray(f.readText(Charsets.UTF_8))
        val out = mutableListOf<HistoryItem>()
        for (i in 0 until arr.length()) {
            val itemObj = arr.optJSONObject(i) ?: continue
            val repoObj = itemObj.optJSONObject("repo") ?: continue
            val repo = RadarApiClient.parseRepoJson(repoObj, i + 1)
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
    }.getOrDefault(emptyList())

    fun saveHistory(items: List<HistoryItem>) {
        runCatching {
            val arr = JSONArray()
            items.take(100).forEach { item ->
                val obj = JSONObject().apply {
                    put("viewed_at", item.viewedAt)
                    put("viewed_at_ms", item.viewedAtMillis)
                    put("repo", RadarApiClient.repoToJson(item.repo))
                }
                arr.put(obj)
            }
            historyFile().writeText(arr.toString(), Charsets.UTF_8)
        }
    }
}
