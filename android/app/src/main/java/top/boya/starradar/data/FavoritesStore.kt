package top.boya.starradar.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class FavoritesStore(private val context: Context) {

    private fun favFile(): File = File(context.filesDir, "favorites_v1.json")

    fun loadAll(): List<RepoItem> = runCatching {
        val f = favFile()
        if (!f.exists()) return@runCatching emptyList()
        val arr = JSONArray(f.readText(Charsets.UTF_8))
        List(arr.length()) { idx ->
            val obj = arr.getJSONObject(idx)
            RepoItem(
                rank = idx + 1,
                fullName = obj.optString("full_name", ""),
                url = obj.optString("url", ""),
                description = obj.optString("description", ""),
                descriptionZh = obj.optString("description_zh", ""),
                language = obj.optString("language", "Unknown"),
                totalStars = obj.optInt("total_stars", 0),
                forks = obj.optInt("forks", 0),
                starsToday = obj.optInt("stars_today", 0),
                fetchedAt = obj.optString("fetched_at", ""),
                hasReadme = obj.optBoolean("has_readme", true)
            )
        }.filter { it.fullName.isNotBlank() }
    }.getOrDefault(emptyList())

    fun saveAll(items: List<RepoItem>) {
        runCatching {
            val arr = JSONArray()
            items.forEach { repo ->
                arr.put(
                    JSONObject().apply {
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
                )
            }
            favFile().writeText(arr.toString(), Charsets.UTF_8)
        }
    }

    fun toggle(current: List<RepoItem>, repo: RepoItem): Pair<List<RepoItem>, Boolean> {
        val exists = current.any { it.fullName.equals(repo.fullName, ignoreCase = true) }
        val updated = if (exists) {
            current.filterNot { it.fullName.equals(repo.fullName, ignoreCase = true) }
        } else {
            listOf(repo.copy(rank = 1)) + current
        }.mapIndexed { idx, item -> item.copy(rank = idx + 1) }
        saveAll(updated)
        return updated to !exists
    }
}
