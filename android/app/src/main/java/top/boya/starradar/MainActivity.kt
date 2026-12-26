package top.boya.starradar

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import top.boya.starradar.data.AppPrefs
import top.boya.starradar.data.HistoryItem
import top.boya.starradar.data.LocalCache
import top.boya.starradar.data.OtaInstallResult
import top.boya.starradar.data.OtaReleaseInfo
import top.boya.starradar.data.OtaUpdateManager
import top.boya.starradar.data.RadarApiClient
import top.boya.starradar.data.RepoItem
import top.boya.starradar.notify.NotificationHelper
import top.boya.starradar.security.DeviceIdentity
import top.boya.starradar.security.EndpointVault
import top.boya.starradar.ui.InAppBrowserScreen
import top.boya.starradar.worker.DailyCheckScheduler
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFFF59E0B),
                    secondary = Color(0xFF38BDF8),
                    background = Color(0xFF0B1120),
                    surface = Color(0xFF111827)
                )
            ) {
                StarRadarMainScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StarRadarMainScreen() {
    val context = LocalContext.current
    val prefs = remember { AppPrefs(context) }
    val localCache = remember { LocalCache(context) }
    val deviceId = remember { DeviceIdentity.getDeviceId(context) }
    val api = remember { RadarApiClient() }
    val otaManager = remember { OtaUpdateManager(context) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    val initialCached = remember { localCache.loadDaily() }
    val initialHistory = remember { localCache.loadHistory() }
    var currentTab by remember { mutableIntStateOf(0) }
    var collectionSubTab by remember { mutableIntStateOf(0) } // 0 = 收藏, 1 = 浏览历史
    var favorites by remember { mutableStateOf<List<RepoItem>>(emptyList()) }
    var favoritesLoading by remember { mutableStateOf(true) }
    val favoriteNames = remember(favorites) { favorites.map { it.fullName.lowercase() }.toSet() }
    var historyItems by remember { mutableStateOf(initialHistory) }
    var historyLoading by remember { mutableStateOf(initialHistory.isEmpty()) }
    val pendingHistoryUploads = remember { mutableMapOf<String, HistoryItem>() }
    var showClearHistoryDialog by remember { mutableStateOf(false) }
    var repos by remember { mutableStateOf(initialCached?.repos ?: emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<RepoItem>>(emptyList()) }
    var searchLoading by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var searchHasQueried by remember { mutableStateOf(false) }
    var searchFromCache by remember { mutableStateOf(false) }
    var languages by remember {
        mutableStateOf(
            if (initialCached != null && initialCached.languages.isNotEmpty()) {
                listOf("全部") + initialCached.languages
            } else {
                emptyList()
            }
        )
    }
    var selectedLang by remember { mutableStateOf("全部") }
    var snapshotDate by remember { mutableStateOf(initialCached?.date) }
    var lastEtag by remember { mutableStateOf(initialCached?.etag) }
    var loading by remember { mutableStateOf(initialCached == null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var translateToZh by remember { mutableStateOf(prefs.translateToZh) }
    var activeBrowserRepo by remember { mutableStateOf<RepoItem?>(null) }

    var startupUpdateRelease by remember { mutableStateOf<OtaReleaseInfo?>(null) }
    var startupOtaDownloading by remember { mutableStateOf(false) }
    var startupOtaProgress by remember { mutableFloatStateOf(0f) }
    var startupOtaStatus by remember { mutableStateOf("") }
    var showShareDialog by remember { mutableStateOf(false) }

    val promoText = remember { buildPromoShareText(EndpointVault.promoDownloadUrl) }

    fun loadDaily(lang: String = selectedLang, forceShowSpinner: Boolean = false) {
        scope.launch {
            if (forceShowSpinner || repos.isEmpty()) {
                loading = true
            }
            errorMsg = null
            try {
                val etagToUse = if (lang == "全部") lastEtag else null
                val resp = api.fetchDaily(
                    language = if (lang == "全部") null else lang,
                    ifNoneMatch = etagToUse,
                    onRawResponse = { raw, etag ->
                        if (lang == "全部") {
                            localCache.saveDaily(raw, etag)
                        }
                    }
                )
                if (resp != null) {
                    snapshotDate = resp.date
                    repos = resp.repos
                    if (lang == "全部") {
                        lastEtag = resp.etag
                        languages = listOf("全部") + resp.languages
                    }
                }
            } catch (e: Exception) {
                if (repos.isEmpty()) {
                    errorMsg = e.message ?: "无法连接到数据服务"
                }
            } finally {
                loading = false
            }
        }
    }

    fun loadCloudFavorites() {
        scope.launch {
            favoritesLoading = true
            try {
                favorites = api.fetchFavorites(deviceId)
            } catch (_: Exception) {
            } finally {
                favoritesLoading = false
            }
        }
    }

    fun loadCloudHistory() {
        scope.launch {
            if (historyItems.isEmpty()) {
                historyLoading = true
            }
            try {
                if (pendingHistoryUploads.isNotEmpty()) {
                    val pendingSnapshot = pendingHistoryUploads.values.sortedBy { it.viewedAtMillis }
                    for (pending in pendingSnapshot) {
                        runCatching {
                            api.recordHistory(deviceId, pending.repo)
                        }.onSuccess {
                            pendingHistoryUploads.remove(pending.repo.fullName.lowercase())
                        }
                    }
                }
                val remote = api.fetchHistory(deviceId, limit = 100)
                val merged = if (pendingHistoryUploads.isEmpty()) {
                    remote
                } else {
                    val pendingKeys = pendingHistoryUploads.keys
                    val combined = pendingHistoryUploads.values.toList() +
                        remote.filterNot { it.repo.fullName.lowercase() in pendingKeys }
                    combined.sortedByDescending { it.viewedAtMillis }.take(100)
                }
                historyItems = merged
                localCache.saveHistory(merged)
            } catch (_: Exception) {
            } finally {
                historyLoading = false
            }
        }
    }

    fun recordRepoHistory(repo: RepoItem) {
        val nowMs = System.currentTimeMillis()
        val key = repo.fullName.lowercase()
        val existing = historyItems.firstOrNull { it.repo.fullName.equals(repo.fullName, ignoreCase = true) }
        val mergedRepo = if (repo.descriptionZh.isBlank() && !existing?.repo?.descriptionZh.isNullOrBlank()) {
            repo.copy(descriptionZh = existing!!.repo.descriptionZh)
        } else {
            repo
        }
        val optimisticItem = HistoryItem(
            repo = mergedRepo,
            viewedAt = "",
            viewedAtMillis = nowMs
        )
        val updated = (listOf(optimisticItem) + historyItems.filterNot {
            it.repo.fullName.equals(repo.fullName, ignoreCase = true)
        }).take(100)
        historyItems = updated
        localCache.saveHistory(updated)

        scope.launch {
            try {
                val (serverViewedAt, serverMs) = api.recordHistory(deviceId, mergedRepo)
                pendingHistoryUploads.remove(key)
                val synced = historyItems.map { item ->
                    if (item.repo.fullName.equals(repo.fullName, ignoreCase = true) && item.viewedAtMillis == nowMs) {
                        item.copy(viewedAt = serverViewedAt, viewedAtMillis = serverMs)
                    } else {
                        item
                    }
                }
                historyItems = synced
                localCache.saveHistory(synced)
            } catch (_: Exception) {
                pendingHistoryUploads[key] = optimisticItem
            }
        }
    }

    fun openRepo(repo: RepoItem) {
        recordRepoHistory(repo)
        activeBrowserRepo = repo
    }

    fun deleteHistoryItem(item: HistoryItem) {
        val prev = historyItems
        val key = item.repo.fullName.lowercase()
        val prevPending = pendingHistoryUploads.remove(key)
        val updated = historyItems.filterNot { it.repo.fullName.equals(item.repo.fullName, ignoreCase = true) }
        historyItems = updated
        localCache.saveHistory(updated)

        scope.launch {
            try {
                api.removeHistoryItem(deviceId, item.repo.fullName)
            } catch (e: Exception) {
                historyItems = prev
                if (prevPending != null) pendingHistoryUploads[key] = prevPending
                localCache.saveHistory(prev)
                snackbar.showSnackbar(e.message ?: "删除浏览历史失败")
            }
        }
    }

    fun clearAllHistory() {
        val prev = historyItems
        val prevPending = pendingHistoryUploads.toMap()
        pendingHistoryUploads.clear()
        historyItems = emptyList()
        localCache.saveHistory(emptyList())

        scope.launch {
            try {
                api.clearHistory(deviceId)
                snackbar.showSnackbar("已清空全部浏览历史")
            } catch (e: Exception) {
                historyItems = prev
                pendingHistoryUploads.putAll(prevPending)
                localCache.saveHistory(prev)
                snackbar.showSnackbar(e.message ?: "清空浏览历史失败")
            }
        }
    }

    LaunchedEffect(Unit) {
        // Remove any legacy local favorites file so favorites live strictly in the cloud
        runCatching { java.io.File(context.filesDir, "favorites_v1.json").delete() }
        loadDaily("全部")
        loadCloudFavorites()
        loadCloudHistory()
        otaManager.checkLatestRelease().onSuccess { check ->
            if (check.hasUpdate) {
                startupUpdateRelease = check.release
                startupOtaStatus = ""
            }
        }
    }

    val pendingUpdate = startupUpdateRelease
    if (pendingUpdate != null) {
        AlertDialog(
            onDismissRequest = {
                if (!startupOtaDownloading) startupUpdateRelease = null
            },
            title = {
                Text(
                    text = "发现新版本 v${pendingUpdate.versionName}",
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = pendingUpdate.releaseNotes.ifBlank { "包含性能优化与体验改进，建议立即更新。" },
                        style = MaterialTheme.typography.bodyMedium,
                        lineHeight = 20.sp
                    )
                    if (startupOtaStatus.isNotBlank()) {
                        Text(
                            text = startupOtaStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                    if (startupOtaDownloading) {
                        LinearProgressIndicator(
                            progress = { startupOtaProgress },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !startupOtaDownloading,
                    onClick = {
                        scope.launch {
                            startupOtaDownloading = true
                            startupOtaProgress = 0f
                            val res = otaManager.downloadFastestApk(
                                release = pendingUpdate,
                                onStatus = { startupOtaStatus = it },
                                onProgress = { startupOtaProgress = it }
                            )
                            startupOtaDownloading = false
                            res.onSuccess { file ->
                                val installRes = otaManager.installApk(file)
                                if (installRes == OtaInstallResult.PERMISSION_REQUIRED) {
                                    startupOtaStatus = "请授予安装未知应用权限后再次点击「立即更新」"
                                } else {
                                    startupUpdateRelease = null
                                }
                            }.onFailure { err ->
                                startupOtaStatus = "下载失败：${err.message}"
                            }
                        }
                    }
                ) {
                    Text(
                        text = if (startupOtaDownloading) "下载中..." else "立即更新",
                        maxLines = 1,
                        softWrap = false
                    )
                }
            },
            dismissButton = {
                if (!startupOtaDownloading) {
                    TextButton(onClick = { startupUpdateRelease = null }) {
                        Text("稍后再说", maxLines = 1, softWrap = false)
                    }
                }
            }
        )
    }

    if (showShareDialog) {
        AlertDialog(
            onDismissRequest = { showShareDialog = false },
            title = { Text("推荐给好友", fontWeight = FontWeight.Bold, maxLines = 1) },
            text = {
                Surface(
                    color = Color(0xFF0F172A),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, Color(0xFF1E293B)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = promoText,
                        style = MaterialTheme.typography.bodySmall,
                        lineHeight = 19.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            },
            confirmButton = {
                Button(
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    onClick = {
                        shareTextToOtherApps(context, promoText)
                        showShareDialog = false
                    }
                ) {
                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("立即分享", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                OutlinedButton(
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    onClick = {
                        copyTextToClipboard(context, promoText)
                        showShareDialog = false
                        scope.launch { snackbar.showSnackbar("已复制推广文案与下载链接") }
                    }
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("复制文案", maxLines = 1, softWrap = false)
                }
            }
        )
    }

    fun runCloudSearch(rawQuery: String = searchQuery) {
        val q = rawQuery.trim()
        if (q.isBlank()) return
        searchQuery = q
        scope.launch {
            searchLoading = true
            searchError = null
            searchHasQueried = true
            try {
                val res = api.searchRepos(q, limit = 12)
                searchResults = res.repos
                searchFromCache = res.cached
            } catch (e: Exception) {
                searchError = e.message ?: "云端搜索失败，请稍后重试"
            } finally {
                searchLoading = false
            }
        }
    }

    fun toggleFavorite(repo: RepoItem) {
        val exists = favorites.any { it.fullName.equals(repo.fullName, ignoreCase = true) }
        val prev = favorites
        val optimistic = if (exists) {
            favorites.filterNot { it.fullName.equals(repo.fullName, ignoreCase = true) }
        } else {
            listOf(repo.copy(rank = 1)) + favorites
        }.mapIndexed { idx, item -> item.copy(rank = idx + 1) }
        favorites = optimistic

        scope.launch {
            try {
                if (exists) {
                    api.removeFavorite(deviceId, repo.fullName)
                    snackbar.showSnackbar("已从云端取消收藏")
                } else {
                    api.addFavorite(deviceId, repo)
                    snackbar.showSnackbar("已同步收藏至云端")
                }
            } catch (e: Exception) {
                favorites = prev
                snackbar.showSnackbar(e.message ?: "云端收藏同步失败")
            }
        }
    }

    if (showClearHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showClearHistoryDialog = false },
            title = { Text("清空浏览历史", fontWeight = FontWeight.Bold, maxLines = 1) },
            text = {
                Text(
                    text = "确定清空全部浏览历史吗？将同步清除本地与云端记录，操作不可恢复。",
                    style = MaterialTheme.typography.bodyMedium,
                    lineHeight = 20.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearHistoryDialog = false
                        clearAllHistory()
                    }
                ) {
                    Text("确认清空", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearHistoryDialog = false }) {
                    Text("取消", maxLines = 1, softWrap = false)
                }
            }
        )
    }

    val browsing = activeBrowserRepo
    if (browsing != null) {
        InAppBrowserScreen(
            repo = browsing,
            initialUseChinese = translateToZh,
            isBookmarked = browsing.fullName.lowercase() in favoriteNames,
            onToggleBookmark = { toggleFavorite(browsing) },
            api = api,
            onClose = { activeBrowserRepo = null }
        )
        return
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = when (currentTab) {
                                0 -> "Star 飙升榜"
                                1 -> "云端搜索"
                                2 -> if (collectionSubTab == 0) "我的收藏" else "浏览历史"
                                else -> "设置"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (currentTab == 0 && snapshotDate != null) {
                            Text(
                                text = "$snapshotDate · 共 ${repos.size} 项",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        } else if (currentTab == 1 && searchHasQueried && !searchLoading) {
                            Text(
                                text = if (searchFromCache) "云端缓存命中 · 共 ${searchResults.size} 项" else "云端实时检索 · 共 ${searchResults.size} 项",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        } else if (currentTab == 2) {
                            Text(
                                text = if (collectionSubTab == 0) {
                                    "云端同步 · 已收藏 ${favorites.size} 个项目"
                                } else {
                                    "本地秒开 + 云端同步 · 最近 ${historyItems.size} 条"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                },
                actions = {
                    if (currentTab == 0 || currentTab == 1 || currentTab == 2) {
                        Surface(
                            onClick = {
                                translateToZh = !translateToZh
                                prefs.translateToZh = translateToZh
                            },
                            shape = RoundedCornerShape(999.dp),
                            color = if (translateToZh) Color(0xFF422006) else Color(0xFF1E293B),
                            border = BorderStroke(
                                1.dp,
                                if (translateToZh) MaterialTheme.colorScheme.primary else Color(0xFF334155)
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.Translate,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = if (translateToZh) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = if (translateToZh) "中文" else "原文",
                                    maxLines = 1,
                                    softWrap = false,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (translateToZh) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                        if (currentTab == 0) {
                            IconButton(onClick = { showShareDialog = true }) {
                                Icon(Icons.Default.Share, contentDescription = "分享推广")
                            }
                            IconButton(onClick = { loadDaily(selectedLang, forceShowSpinner = true) }) {
                                Icon(Icons.Default.Refresh, contentDescription = "刷新")
                            }
                        } else if (currentTab == 2 && collectionSubTab == 1 && historyItems.isNotEmpty()) {
                            IconButton(onClick = { showClearHistoryDialog = true }) {
                                Icon(Icons.Default.DeleteSweep, contentDescription = "清空浏览历史")
                            }
                        }
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = currentTab == 0,
                    onClick = { currentTab = 0 },
                    icon = { Icon(Icons.Default.Star, contentDescription = null) },
                    label = { Text("飙升榜", maxLines = 1, softWrap = false) }
                )
                NavigationBarItem(
                    selected = currentTab == 1,
                    onClick = { currentTab = 1 },
                    icon = { Icon(Icons.Default.Search, contentDescription = null) },
                    label = { Text("搜索", maxLines = 1, softWrap = false) }
                )
                NavigationBarItem(
                    selected = currentTab == 2,
                    onClick = {
                        currentTab = 2
                        loadCloudFavorites()
                        loadCloudHistory()
                    },
                    icon = { Icon(Icons.Default.Bookmark, contentDescription = null) },
                    label = { Text("收藏", maxLines = 1, softWrap = false) }
                )
                NavigationBarItem(
                    selected = currentTab == 3,
                    onClick = { currentTab = 3 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                    label = { Text("设置", maxLines = 1, softWrap = false) }
                )
            }
        }
    ) { padding ->
        when (currentTab) {
            0 -> LeaderboardView(
                modifier = Modifier.padding(padding),
                repos = repos,
                languages = languages,
                selectedLang = selectedLang,
                useChinese = translateToZh,
                favoriteNames = favoriteNames,
                loading = loading,
                errorMsg = errorMsg,
                onSelectLang = { lang ->
                    selectedLang = lang
                    loadDaily(lang)
                },
                onRetry = { loadDaily(selectedLang, forceShowSpinner = true) },
                onToggleFavorite = { repo -> toggleFavorite(repo) },
                onOpenRepo = { repo -> openRepo(repo) }
            )
            1 -> SearchView(
                modifier = Modifier.padding(padding),
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                onSearch = { q -> runCloudSearch(q) },
                results = searchResults,
                loading = searchLoading,
                errorMsg = searchError,
                hasQueried = searchHasQueried,
                useChinese = translateToZh,
                favoriteNames = favoriteNames,
                onToggleFavorite = { repo -> toggleFavorite(repo) },
                onOpenRepo = { repo -> openRepo(repo) }
            )
            2 -> FavoritesAndHistoryView(
                modifier = Modifier.padding(padding),
                subTab = collectionSubTab,
                onSelectSubTab = { idx ->
                    collectionSubTab = idx
                    if (idx == 0) loadCloudFavorites() else loadCloudHistory()
                },
                favorites = favorites,
                favoritesLoading = favoritesLoading,
                historyItems = historyItems,
                historyLoading = historyLoading,
                favoriteNames = favoriteNames,
                useChinese = translateToZh,
                onToggleFavorite = { repo -> toggleFavorite(repo) },
                onDeleteHistory = { item -> deleteHistoryItem(item) },
                onOpenRepo = { repo -> openRepo(repo) }
            )
            else -> SettingsView(
                modifier = Modifier.padding(padding),
                prefs = prefs,
                api = api,
                otaManager = otaManager,
                translateToZh = translateToZh,
                onTranslateToggle = {
                    translateToZh = it
                    prefs.translateToZh = it
                },
                onNotifyMessage = { msg -> scope.launch { snackbar.showSnackbar(msg) } }
            )
        }
    }
}

@Composable
private fun LeaderboardView(
    modifier: Modifier,
    repos: List<RepoItem>,
    languages: List<String>,
    selectedLang: String,
    useChinese: Boolean,
    favoriteNames: Set<String>,
    loading: Boolean,
    errorMsg: String?,
    onSelectLang: (String) -> Unit,
    onRetry: () -> Unit,
    onToggleFavorite: (RepoItem) -> Unit,
    onOpenRepo: (RepoItem) -> Unit
) {
    Column(modifier = modifier.fillMaxSize()) {
        if (languages.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                languages.forEach { lang ->
                    FilterChip(
                        selected = lang == selectedLang,
                        onClick = { onSelectLang(lang) },
                        label = {
                            Text(
                                text = lang,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    )
                }
            }
        }

        when {
            loading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            errorMsg != null -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(errorMsg, color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = onRetry) { Text("重试", maxLines = 1) }
                    }
                }
            }
            repos.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("暂无数据，请稍后刷新重试")
                }
            }
            else -> {
                LazyColumn(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(repos, key = { it.fullName }) { repo ->
                        RepoCard(
                            repo = repo,
                            useChinese = useChinese,
                            isBookmarked = repo.fullName.lowercase() in favoriteNames,
                            onToggleBookmark = { onToggleFavorite(repo) },
                            onClick = { onOpenRepo(repo) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchView(
    modifier: Modifier,
    query: String,
    onQueryChange: (String) -> Unit,
    onSearch: (String) -> Unit,
    results: List<RepoItem>,
    loading: Boolean,
    errorMsg: String?,
    hasQueried: Boolean,
    useChinese: Boolean,
    favoriteNames: Set<String>,
    onToggleFavorite: (RepoItem) -> Unit,
    onOpenRepo: (RepoItem) -> Unit
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val hotTags = remember { listOf("AI Agent", "MCP", "Android", "Rust", "LLM", "Docker") }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text("输入项目名、关键词（支持中英文）", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                singleLine = true,
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { onQueryChange("") }) {
                            Icon(Icons.Default.Close, contentDescription = "清空")
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        keyboard?.hide()
                        onSearch(query)
                    }
                ),
                modifier = Modifier.weight(1f)
            )
            Button(
                enabled = !loading && query.isNotBlank(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                onClick = {
                    keyboard?.hide()
                    onSearch(query)
                }
            ) {
                Text("搜索", maxLines = 1, softWrap = false)
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            hotTags.forEach { tag ->
                FilterChip(
                    selected = query.equals(tag, ignoreCase = true),
                    onClick = {
                        keyboard?.hide()
                        onSearch(tag)
                    },
                    label = { Text(tag, maxLines = 1, softWrap = false) }
                )
            }
        }

        when {
            loading -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "云端正在检索项目...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            errorMsg != null -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(errorMsg, color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = { onSearch(query) }) { Text("重试", maxLines = 1) }
                    }
                }
            }
            !hasQueried -> {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(44.dp)
                        )
                        Spacer(Modifier.height(10.dp))
                        Text("搜索全站 GitHub 项目", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "搜索结果极速展示，点开任意项目后云端自动开始翻译",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            results.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("未找到相关项目，换个关键词试试")
                }
            }
            else -> {
                LazyColumn(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(results, key = { it.fullName }) { repo ->
                        RepoCard(
                            repo = repo,
                            useChinese = useChinese,
                            isBookmarked = repo.fullName.lowercase() in favoriteNames,
                            onToggleBookmark = { onToggleFavorite(repo) },
                            onClick = { onOpenRepo(repo) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FavoritesAndHistoryView(
    modifier: Modifier,
    subTab: Int,
    onSelectSubTab: (Int) -> Unit,
    favorites: List<RepoItem>,
    favoritesLoading: Boolean,
    historyItems: List<HistoryItem>,
    historyLoading: Boolean,
    favoriteNames: Set<String>,
    useChinese: Boolean,
    onToggleFavorite: (RepoItem) -> Unit,
    onDeleteHistory: (HistoryItem) -> Unit,
    onOpenRepo: (RepoItem) -> Unit
) {
    Column(modifier = modifier.fillMaxSize()) {
        // Segmented switcher between Favorites and Browsing History
        Surface(
            color = Color(0xFF0F172A),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, Color(0xFF1E293B)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val tabs = listOf(
                    Triple(0, "我的收藏 (${favorites.size})", Icons.Default.Bookmark),
                    Triple(1, "浏览历史 (${historyItems.size})", Icons.Default.History)
                )
                tabs.forEach { (idx, label, icon) ->
                    val selected = subTab == idx
                    Surface(
                        onClick = { onSelectSubTab(idx) },
                        shape = RoundedCornerShape(9.dp),
                        color = if (selected) Color(0xFF422006) else Color.Transparent,
                        border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
                        modifier = Modifier.weight(1f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        if (subTab == 0) {
            FavoritesListContent(
                modifier = Modifier.weight(1f),
                favorites = favorites,
                loading = favoritesLoading,
                useChinese = useChinese,
                onToggleFavorite = onToggleFavorite,
                onOpenRepo = onOpenRepo
            )
        } else {
            HistoryListContent(
                modifier = Modifier.weight(1f),
                historyItems = historyItems,
                loading = historyLoading,
                favoriteNames = favoriteNames,
                useChinese = useChinese,
                onToggleFavorite = onToggleFavorite,
                onDeleteHistory = onDeleteHistory,
                onOpenRepo = onOpenRepo
            )
        }
    }
}

@Composable
private fun FavoritesListContent(
    modifier: Modifier,
    favorites: List<RepoItem>,
    loading: Boolean,
    useChinese: Boolean,
    onToggleFavorite: (RepoItem) -> Unit,
    onOpenRepo: (RepoItem) -> Unit
) {
    if (loading && favorites.isEmpty()) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    if (favorites.isEmpty()) {
        Box(
            modifier = modifier.fillMaxSize().padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Default.BookmarkBorder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(44.dp)
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "还没有收藏项目",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "点击榜单卡片右下角或详情页顶栏的书签图标即可收藏",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(favorites, key = { it.fullName }) { repo ->
            RepoCard(
                repo = repo,
                useChinese = useChinese,
                isBookmarked = true,
                onToggleBookmark = { onToggleFavorite(repo) },
                onClick = { onOpenRepo(repo) }
            )
        }
    }
}

@Composable
private fun HistoryListContent(
    modifier: Modifier,
    historyItems: List<HistoryItem>,
    loading: Boolean,
    favoriteNames: Set<String>,
    useChinese: Boolean,
    onToggleFavorite: (RepoItem) -> Unit,
    onDeleteHistory: (HistoryItem) -> Unit,
    onOpenRepo: (RepoItem) -> Unit
) {
    if (loading && historyItems.isEmpty()) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    if (historyItems.isEmpty()) {
        Box(
            modifier = modifier.fillMaxSize().padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Default.History,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(44.dp)
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "暂无浏览历史",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "打开任意 GitHub 项目后会自动记录在此并同步至云端",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    val grouped = remember(historyItems) { groupHistoryByDate(historyItems) }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        grouped.forEach { (sectionTitle, sectionItems) ->
            item(key = "header_$sectionTitle") {
                Text(
                    text = sectionTitle,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 2.dp)
                )
            }
            items(sectionItems, key = { "hist_${it.repo.fullName.lowercase()}" }) { item ->
                HistoryRepoCard(
                    item = item,
                    useChinese = useChinese,
                    isBookmarked = item.repo.fullName.lowercase() in favoriteNames,
                    onToggleBookmark = { onToggleFavorite(item.repo) },
                    onDelete = { onDeleteHistory(item) },
                    onClick = { onOpenRepo(item.repo) }
                )
            }
        }
    }
}

@Composable
private fun HistoryRepoCard(
    item: HistoryItem,
    useChinese: Boolean,
    isBookmarked: Boolean,
    onToggleBookmark: () -> Unit,
    onDelete: () -> Unit,
    onClick: () -> Unit
) {
    val repo = item.repo
    val timeLabel = formatRelativeViewedTime(item.viewedAtMillis)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Color(0xFF1E293B)),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = repo.fullName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (timeLabel.isNotBlank()) {
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        color = Color(0xFF0F172A),
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(1.dp, Color(0xFF1E293B))
                    ) {
                        Text(
                            text = timeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            val shownDesc = repo.displayDescription(useChinese)
            if (shownDesc.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = shownDesc,
                    style = MaterialTheme.typography.bodySmall,
                    lineHeight = 19.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = Color(0xFF0F172A),
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = repo.language,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
                Text(
                    text = "★ ${formatCompactCount(repo.totalStars)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false
                )
                Text(
                    text = "Fork ${formatCompactCount(repo.forks)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false
                )
                Spacer(Modifier.weight(1f))
                Surface(
                    onClick = onToggleBookmark,
                    shape = RoundedCornerShape(8.dp),
                    color = if (isBookmarked) Color(0xFF422006) else Color.Transparent
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (isBookmarked) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                            contentDescription = if (isBookmarked) "已收藏" else "收藏",
                            tint = if (isBookmarked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = if (isBookmarked) "已藏" else "收藏",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isBookmarked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                Surface(
                    onClick = onDelete,
                    shape = RoundedCornerShape(8.dp),
                    color = Color.Transparent
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = "删除记录",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RepoCard(
    repo: RepoItem,
    useChinese: Boolean,
    isBookmarked: Boolean,
    onToggleBookmark: () -> Unit,
    onClick: () -> Unit
) {
    val badgeColor = when (repo.rank) {
        1 -> Color(0xFFF59E0B)
        2 -> Color(0xFF94A3B8)
        3 -> Color(0xFFD97706)
        else -> Color(0xFF334155)
    }
    val badgeTextColor = if (repo.rank <= 3) Color.Black else Color(0xFFE2E8F0)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Color(0xFF1E293B)),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = badgeColor,
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = "#${repo.rank}",
                        color = badgeTextColor,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = repo.fullName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .background(
                            if (repo.starsToday > 0) Color(0xFF064E3B) else Color(0xFF422006),
                            RoundedCornerShape(999.dp)
                        )
                        .padding(horizontal = 9.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = if (repo.starsToday > 0) {
                            "+${formatCompactCount(repo.starsToday)} ★"
                        } else {
                            "★ ${formatCompactCount(repo.totalStars)}"
                        },
                        color = if (repo.starsToday > 0) Color(0xFF34D399) else Color(0xFFF59E0B),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }

            val shownDesc = repo.displayDescription(useChinese)
            if (shownDesc.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = shownDesc,
                    style = MaterialTheme.typography.bodySmall,
                    lineHeight = 19.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = Color(0xFF0F172A),
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = repo.language,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
                Text(
                    text = "★ ${formatCompactCount(repo.totalStars)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false
                )
                Text(
                    text = "Fork ${formatCompactCount(repo.forks)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false
                )
                Spacer(Modifier.weight(1f))
                Surface(
                    onClick = onToggleBookmark,
                    shape = RoundedCornerShape(8.dp),
                    color = if (isBookmarked) Color(0xFF422006) else Color.Transparent
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (isBookmarked) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                            contentDescription = if (isBookmarked) "已收藏" else "收藏",
                            tint = if (isBookmarked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = if (isBookmarked) "已藏" else "收藏",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isBookmarked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsView(
    modifier: Modifier,
    prefs: AppPrefs,
    api: RadarApiClient,
    otaManager: OtaUpdateManager,
    translateToZh: Boolean,
    onTranslateToggle: (Boolean) -> Unit,
    onNotifyMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var pushEnabled by remember { mutableStateOf(prefs.pushEnabled) }
    var pushHour by remember { mutableStateOf(prefs.pushHour.toString()) }

    var otaChecking by remember { mutableStateOf(false) }
    var otaDownloading by remember { mutableStateOf(false) }
    var otaProgress by remember { mutableFloatStateOf(0f) }
    var otaStatusText by remember { mutableStateOf("当前版本：v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})") }
    var availableRelease by remember { mutableStateOf<OtaReleaseInfo?>(null) }

    val sharePromoText = remember { buildPromoShareText(EndpointVault.promoDownloadUrl) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Section 1: Display & Push settings
        Card(
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, Color(0xFF1E293B)),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "项目简介自动翻译中文",
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "榜单与通知优先显示中文（首页可随时切换）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = translateToZh, onCheckedChange = onTranslateToggle)
                }

                HorizontalDivider(color = Color(0xFF1E293B))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "每日定时推送通知",
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "后台自动检查今日新榜单并弹出提醒",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = pushEnabled, onCheckedChange = { pushEnabled = it })
                }

                OutlinedTextField(
                    value = pushHour,
                    onValueChange = { if (it.length <= 2 && it.all(Char::isDigit)) pushHour = it },
                    label = { Text("每日推送小时（0-23，建议 9）", maxLines = 1) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    onClick = {
                        prefs.pushEnabled = pushEnabled
                        val hour = pushHour.toIntOrNull()?.coerceIn(0, 23) ?: 9
                        prefs.pushHour = hour
                        if (pushEnabled) {
                            DailyCheckScheduler.schedule(context, hour, 0)
                            onNotifyMessage("已保存，将在每天 ${"%02d".format(hour)}:00 检查并推送")
                        } else {
                            DailyCheckScheduler.cancel(context)
                            onNotifyMessage("已保存（已关闭每日推送）")
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("保存推送设置", maxLines = 1, softWrap = false)
                }
            }
        }

        // Section 2: Diagnostics & Sync
        Card(
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, Color(0xFF1E293B)),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("服务检测与同步", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        onClick = {
                            scope.launch {
                                try {
                                    onNotifyMessage(api.checkHealth())
                                } catch (e: Exception) {
                                    onNotifyMessage(e.message ?: "连接异常")
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("测试连接", maxLines = 1, softWrap = false)
                    }

                    OutlinedButton(
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        onClick = {
                            scope.launch {
                                try {
                                    val summary = api.fetchLatestSummary()
                                    if (!summary.hasData) {
                                        onNotifyMessage("暂无可推送的数据")
                                    } else {
                                        val ok = NotificationHelper.showDigestNotification(context, summary)
                                        onNotifyMessage(if (ok) "已发送测试通知" else "请先授予通知权限")
                                    }
                                } catch (e: Exception) {
                                    onNotifyMessage(e.message ?: "拉取失败")
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Notifications, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("测试推送", maxLines = 1, softWrap = false)
                    }
                }

                OutlinedButton(
                    onClick = {
                        scope.launch {
                            try {
                                onNotifyMessage(api.triggerRemoteRefresh())
                            } catch (e: Exception) {
                                onNotifyMessage(e.message ?: "同步失败")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("立即同步云端最新榜单", maxLines = 1, softWrap = false)
                }

                OutlinedButton(
                    onClick = {
                        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        context.startActivity(intent)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("电池优化白名单设置", maxLines = 1, softWrap = false)
                }
            }
        }

        // Section 3: Referral & Promo Share
        Card(
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, Color(0xFF1E293B)),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Share, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("推荐与推广分享", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                }
                Surface(
                    color = Color(0xFF0F172A),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, Color(0xFF1E293B)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = sharePromoText,
                        style = MaterialTheme.typography.bodySmall,
                        lineHeight = 19.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        onClick = {
                            copyTextToClipboard(context, sharePromoText)
                            onNotifyMessage("已复制推广文案与下载链接")
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("复制文案", maxLines = 1, softWrap = false)
                    }
                    Button(
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        onClick = { shareTextToOtherApps(context, sharePromoText) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("分享推广", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // Section 4: OTA Update
        Card(
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, Color(0xFF1E293B)),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.SystemUpdate, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("应用更新（三平台测速）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                }
                Text(
                    text = otaStatusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (otaDownloading) {
                    LinearProgressIndicator(
                        progress = { otaProgress },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                val rel = availableRelease
                if (rel != null) {
                    Button(
                        enabled = !otaDownloading,
                        onClick = {
                            scope.launch {
                                otaDownloading = true
                                otaProgress = 0f
                                val res = otaManager.downloadFastestApk(
                                    release = rel,
                                    onStatus = { otaStatusText = it },
                                    onProgress = { otaProgress = it }
                                )
                                otaDownloading = false
                                res.onSuccess { file ->
                                    val installRes = otaManager.installApk(file)
                                    otaStatusText = if (installRes == OtaInstallResult.PERMISSION_REQUIRED) {
                                        "请允许安装未知应用权限后再次点击更新"
                                    } else {
                                        "下载并校验完成，正在调起安装器"
                                    }
                                }.onFailure { err ->
                                    otaStatusText = "下载失败：${err.message}"
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("下载并安装 v${rel.versionName}", maxLines = 1, softWrap = false)
                    }
                } else {
                    OutlinedButton(
                        enabled = !otaChecking,
                        onClick = {
                            scope.launch {
                                otaChecking = true
                                otaStatusText = "正在检测最新版本..."
                                val res = otaManager.checkLatestRelease()
                                otaChecking = false
                                res.onSuccess { check ->
                                    if (check.hasUpdate) {
                                        availableRelease = check.release
                                        otaStatusText = "发现新版本 v${check.release.versionName}：${check.release.releaseNotes}"
                                    } else {
                                        otaStatusText = "已是最新版本 v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})"
                                    }
                                }.onFailure {
                                    otaStatusText = "检测更新失败，请稍后重试"
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (otaChecking) "检测中..." else "检查应用更新", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

private fun groupHistoryByDate(items: List<HistoryItem>): List<Pair<String, List<HistoryItem>>> {
    val todayStart = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    val yesterdayStart = todayStart - 24L * 60L * 60L * 1000L

    val today = mutableListOf<HistoryItem>()
    val yesterday = mutableListOf<HistoryItem>()
    val earlier = mutableListOf<HistoryItem>()

    items.forEach { item ->
        when {
            item.viewedAtMillis >= todayStart -> today.add(item)
            item.viewedAtMillis >= yesterdayStart -> yesterday.add(item)
            else -> earlier.add(item)
        }
    }

    return buildList {
        if (today.isNotEmpty()) add("今天" to today)
        if (yesterday.isNotEmpty()) add("昨天" to yesterday)
        if (earlier.isNotEmpty()) add("更早" to earlier)
    }
}

private fun formatRelativeViewedTime(viewedAtMillis: Long): String {
    if (viewedAtMillis <= 0L) return ""
    val now = System.currentTimeMillis()
    val diffSec = ((now - viewedAtMillis) / 1000L).coerceAtLeast(0L)
    if (diffSec < 60L) return "刚刚"
    val diffMin = diffSec / 60L
    if (diffMin < 60L) return "${diffMin}分钟前"

    val todayStart = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    val yesterdayStart = todayStart - 24L * 60L * 60L * 1000L

    val date = Date(viewedAtMillis)
    return when {
        viewedAtMillis >= todayStart -> SimpleDateFormat("HH:mm", Locale.US).format(date)
        viewedAtMillis >= yesterdayStart -> "昨天 " + SimpleDateFormat("HH:mm", Locale.US).format(date)
        else -> SimpleDateFormat("MM-dd HH:mm", Locale.US).format(date)
    }
}

private fun formatCompactCount(n: Int): String = when {
    n >= 100_000 -> "${n / 1000}k"
    n >= 10_000 -> String.format(Locale.US, "%.1fk", n / 1000.0)
    n >= 1_000 -> String.format(Locale.US, "%.1fk", n / 1000.0)
    else -> n.toString()
}

private fun buildPromoShareText(downloadUrl: String): String {
    val linkLine = if (downloadUrl.isNotBlank()) "\n官方极速下载（自动测速最快线路）：$downloadUrl" else ""
    return "推荐一个超好用的开源雷达 App「GitHub Star Radar」！\n" +
        "每天自动推送 GitHub 24 小时 Star 飙升最快的宝藏项目，支持云端全文中文预译、冷启动秒开、内置浏览器直看项目，无需谷歌框架也能定时提醒。$linkLine"
}

private fun copyTextToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("GitHub Star Radar 推广文案", text))
}

private fun shareTextToOtherApps(context: Context, text: String) {
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "推荐：GitHub Star Radar 每日开源飙升榜")
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(sendIntent, "分享 GitHub Star Radar 到"))
}
