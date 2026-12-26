package top.boya.starradar.data

data class RepoItem(
    val rank: Int,
    val fullName: String,
    val url: String,
    val description: String,
    val descriptionZh: String,
    val language: String,
    val totalStars: Int,
    val forks: Int,
    val starsToday: Int,
    val fetchedAt: String,
    val hasReadme: Boolean = false
) {
    fun displayDescription(useChinese: Boolean): String {
        return if (useChinese && descriptionZh.isNotBlank()) descriptionZh else description
    }
}

data class DailyResponse(
    val date: String?,
    val count: Int,
    val languages: List<String>,
    val repos: List<RepoItem>,
    val etag: String? = null
)

data class RepoReadme(
    val fullName: String,
    val url: String,
    val hasReadme: Boolean,
    val hasZh: Boolean,
    val translating: Boolean = false,
    val readmeHtml: String,
    val readmeZhHtml: String,
    val updatedAt: String,
    val etag: String? = null
)

data class LatestSummary(
    val hasData: Boolean,
    val digestId: String,
    val date: String?,
    val topRepos: List<RepoItem>
)

data class SearchResponse(
    val query: String,
    val count: Int,
    val cached: Boolean,
    val repos: List<RepoItem>
)

data class ReleaseAsset(
    val name: String,
    val size: Long,
    val downloadCount: Int,
    val downloadUrl: String
)

data class RepoReleaseInfo(
    val fullName: String,
    val hasRelease: Boolean,
    val tagName: String,
    val name: String,
    val publishedAt: String,
    val htmlUrl: String,
    val prerelease: Boolean,
    val assets: List<ReleaseAsset>
)

data class HistoryItem(
    val repo: RepoItem,
    val viewedAt: String = "",
    val viewedAtMillis: Long = 0L
)
