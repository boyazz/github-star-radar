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
    val fetchedAt: String
) {
    fun displayDescription(useChinese: Boolean): String {
        return if (useChinese && descriptionZh.isNotBlank()) descriptionZh else description
    }
}

data class DailyResponse(
    val date: String?,
    val count: Int,
    val languages: List<String>,
    val repos: List<RepoItem>
)

data class LatestSummary(
    val hasData: Boolean,
    val digestId: String,
    val date: String?,
    val topRepos: List<RepoItem>
)
