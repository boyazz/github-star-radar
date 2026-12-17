package top.boya.starradar.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import top.boya.starradar.data.LocalCache
import top.boya.starradar.data.RadarApiClient
import top.boya.starradar.data.ReleaseAsset
import top.boya.starradar.data.RepoItem
import top.boya.starradar.data.RepoReadme
import top.boya.starradar.data.RepoReleaseInfo
import java.util.Locale

private fun openUrlInExternalBrowser(context: Context, url: String): Boolean {
    if (url.isBlank()) return false
    return try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }
}

private fun isReleaseDownloadUrl(url: String): Boolean {
    val lower = url.lowercase(Locale.US)
    if ("/releases/download/" in lower) return true
    val clean = lower.substringBefore('?').substringBefore('#')
    return clean.endsWith(".apk") ||
        clean.endsWith(".zip") ||
        clean.endsWith(".tar.gz") ||
        clean.endsWith(".tgz") ||
        clean.endsWith(".7z") ||
        clean.endsWith(".exe") ||
        clean.endsWith(".msi") ||
        clean.endsWith(".dmg") ||
        clean.endsWith(".deb") ||
        clean.endsWith(".rpm") ||
        clean.endsWith(".appimage")
}

private fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InAppBrowserScreen(
    repo: RepoItem,
    initialUseChinese: Boolean,
    isBookmarked: Boolean,
    onToggleBookmark: () -> Unit,
    api: RadarApiClient,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val cache = remember { LocalCache(context) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var pageTitle by remember { mutableStateOf(repo.fullName.substringAfter('/')) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }

    var useCachedMode by remember { mutableStateOf(true) }
    var cachedReadme by remember { mutableStateOf<RepoReadme?>(cache.loadReadme(repo.fullName)) }
    var useChinese by remember { mutableStateOf(initialUseChinese && (cachedReadme?.hasZh == true)) }
    var loadingCache by remember { mutableStateOf(cachedReadme == null) }
    var livePageTranslated by remember { mutableStateOf(false) }
    var translatingLive by remember { mutableStateOf(false) }
    var releaseInfo by remember { mutableStateOf<RepoReleaseInfo?>(null) }
    var showReleaseDialog by remember { mutableStateOf(false) }

    fun renderCachedIntoWebView(wv: WebView?, readme: RepoReadme?, zh: Boolean) {
        if (wv == null || readme == null || !readme.hasReadme) return
        val html = if (zh && readme.readmeZhHtml.isNotBlank()) readme.readmeZhHtml else readme.readmeHtml
        wv.loadDataWithBaseURL(repo.url, html, "text/html", "UTF-8", null)
    }

    // Reactive render: guarantees WebView always displays cached Chinese README once both are ready
    LaunchedEffect(cachedReadme, useChinese, useCachedMode, webViewRef) {
        val wv = webViewRef
        val rd = cachedReadme
        if (useCachedMode && wv != null && rd != null && rd.hasReadme) {
            renderCachedIntoWebView(wv, rd, useChinese)
        }
    }

    LaunchedEffect(repo.fullName) {
        releaseInfo = null
        try {
            releaseInfo = api.fetchRelease(repo.fullName)
        } catch (_: Exception) {
            // Silently ignore if release info is unavailable
        }
    }

    LaunchedEffect(repo.fullName) {
        val local = cachedReadme
        if (local != null && local.hasReadme) {
            loadingCache = false
        }
        try {
            val remote = api.fetchReadme(
                fullName = repo.fullName,
                ifNoneMatch = if (local?.hasZh == true) local.etag else null,
                onRawResponse = { raw, etag -> cache.saveReadme(repo.fullName, raw, etag) }
            )
            if (remote != null) {
                cachedReadme = remote
                if (remote.hasZh && local == null) {
                    useChinese = initialUseChinese
                } else if (!remote.hasZh) {
                    useChinese = false
                }
                if (!remote.hasReadme) {
                    useCachedMode = false
                    webViewRef?.loadUrl(repo.url)
                }
            }
        } catch (_: Exception) {
            if (cachedReadme == null) {
                useCachedMode = false
                webViewRef?.loadUrl(repo.url)
            }
        } finally {
            loadingCache = false
        }
    }

    // Background polling while cloud translation is running; reveals translate button once ready
    LaunchedEffect(repo.fullName, cachedReadme?.hasZh, cachedReadme?.translating, useCachedMode) {
        val current = cachedReadme
        if (!useCachedMode || current == null || !current.hasReadme || current.hasZh || !current.translating) {
            return@LaunchedEffect
        }
        repeat(30) {
            delay(2000L)
            try {
                val polled = api.fetchReadme(
                    fullName = repo.fullName,
                    ifNoneMatch = null,
                    onRawResponse = { raw, etag -> cache.saveReadme(repo.fullName, raw, etag) }
                )
                if (polled != null) {
                    cachedReadme = polled
                    if (polled.hasZh || !polled.translating) {
                        return@LaunchedEffect
                    }
                }
            } catch (_: Exception) {
                // Keep polling silently on transient error
            }
        }
    }

    BackHandler {
        val wv = webViewRef
        if (!useCachedMode && wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onClose()
        }
    }

    fun toggleLivePageTranslation() {
        val wv = webViewRef ?: return
        if (translatingLive) return
        if (livePageTranslated) {
            wv.evaluateJavascript(
                "(function(){document.querySelectorAll('[data-sr-orig]').forEach(function(e){e.textContent=e.getAttribute('data-sr-orig');e.removeAttribute('data-sr-orig');});})();",
                null
            )
            livePageTranslated = false
            return
        }
        translatingLive = true
        val extractJs = """
            (function() {
                var nodes = Array.from(document.querySelectorAll('article p, article h1, article h2, article h3, article li, p.f4'));
                var picked = [];
                var idx = 0;
                for (var i = 0; i < nodes.length && picked.length < 25; i++) {
                    var el = nodes[i];
                    var txt = (el.textContent || '').trim();
                    if (txt.length >= 12 && txt.length <= 500 && !/[\u4e00-\u9fff]{6,}/.test(txt)) {
                        el.setAttribute('data-sr-id', String(idx));
                        el.setAttribute('data-sr-orig', txt);
                        picked.push(txt);
                        idx++;
                    }
                }
                return JSON.stringify(picked);
            })();
        """.trimIndent()
        wv.evaluateJavascript(extractJs) { rawResult ->
            scope.launch {
                try {
                    val unescaped = JSONObject("{\"v\":$rawResult}").getString("v")
                    val arr = JSONArray(unescaped)
                    val texts = List(arr.length()) { arr.getString(it) }
                    if (texts.isEmpty()) {
                        snackbar.showSnackbar("当前页面暂无可翻译的英文段落")
                    } else {
                        val translated = api.translateTexts(texts)
                        val jsonArr = JSONArray(translated).toString()
                        wv.evaluateJavascript(
                            "(function(l){for(var i=0;i<l.length;i++){var e=document.querySelector('[data-sr-id=\"'+i+'\"]');if(e&&l[i])e.textContent=l[i];}})($jsonArr);",
                            null
                        )
                        livePageTranslated = true
                    }
                } catch (_: Exception) {
                    snackbar.showSnackbar("实时翻译失败，请稍后重试")
                } finally {
                    translatingLive = false
                }
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = {
                        val wv = webViewRef
                        if (!useCachedMode && wv != null && wv.canGoBack()) {
                            wv.goBack()
                        } else {
                            onClose()
                        }
                    }) {
                        Icon(
                            imageVector = if (!useCachedMode && canGoBack) Icons.AutoMirrored.Filled.ArrowBack else Icons.Default.Close,
                            contentDescription = "返回"
                        )
                    }
                },
                title = {
                    Column {
                        Text(
                            text = pageTitle,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = when {
                                !useCachedMode -> "GitHub 原页"
                                cachedReadme?.hasZh == true -> "云端秒开 · 译文就绪"
                                cachedReadme?.translating == true -> "云端原文 · 正在翻译..."
                                else -> "云端秒开 · 原文"
                            },
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                },
                actions = {
                    val showTranslateBtn = !useCachedMode || (cachedReadme?.hasZh == true)
                    if (showTranslateBtn) {
                        val activeZh = if (useCachedMode) useChinese else livePageTranslated
                        Surface(
                            onClick = {
                                if (useCachedMode) {
                                    useChinese = !useChinese
                                    renderCachedIntoWebView(webViewRef, cachedReadme, useChinese)
                                } else {
                                    toggleLivePageTranslation()
                                }
                            },
                            shape = RoundedCornerShape(999.dp),
                            color = if (activeZh) Color(0xFF422006) else Color(0xFF1E293B),
                            border = BorderStroke(
                                1.dp,
                                if (activeZh) MaterialTheme.colorScheme.primary else Color(0xFF334155)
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
                                    tint = if (activeZh) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = if (useCachedMode) {
                                        if (useChinese) "中文" else "翻译"
                                    } else {
                                        if (livePageTranslated) "还原" else "译"
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (activeZh) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }

                    IconButton(onClick = onToggleBookmark) {
                        Icon(
                            imageVector = if (isBookmarked) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                            contentDescription = if (isBookmarked) "取消收藏" else "收藏项目",
                            tint = if (isBookmarked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }

                    IconButton(onClick = {
                        if (useCachedMode) {
                            useCachedMode = false
                            livePageTranslated = false
                            webViewRef?.loadUrl(repo.url)
                        } else if (cachedReadme?.hasReadme == true) {
                            useCachedMode = true
                            pageTitle = repo.fullName.substringAfter('/')
                            renderCachedIntoWebView(webViewRef, cachedReadme, useChinese)
                        } else {
                            scope.launch { snackbar.showSnackbar("该项目暂无云端 README 缓存") }
                        }
                    }) {
                        Icon(
                            imageVector = Icons.Default.Language,
                            contentDescription = if (useCachedMode) "打开原页" else "切回缓存",
                            tint = if (!useCachedMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }

                    if (!useCachedMode) {
                        IconButton(onClick = {
                            livePageTranslated = false
                            webViewRef?.reload()
                        }) {
                            Icon(Icons.Default.Refresh, contentDescription = "刷新")
                        }
                    }
                }
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(Modifier.fillMaxSize()) {
                val activeRelease = releaseInfo?.takeIf { it.hasRelease }
                if (activeRelease != null) {
                    Surface(
                        color = Color(0xFF111827),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = Color(0xFF38BDF8)
                                )
                                Spacer(Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Release ${activeRelease.tagName.ifBlank { activeRelease.name }}",
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFFF8FAFC)
                                    )
                                    val subText = when {
                                        activeRelease.assets.size == 1 -> {
                                            val a = activeRelease.assets.first()
                                            val sz = formatFileSize(a.size)
                                            if (sz.isNotBlank()) "${a.name} · $sz" else a.name
                                        }
                                        activeRelease.assets.size > 1 -> "${activeRelease.assets.size} 个安装包可下载"
                                        else -> "点击前往浏览器下载 Release"
                                    }
                                    Text(
                                        text = subText,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF94A3B8)
                                    )
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            Surface(
                                onClick = {
                                    when {
                                        activeRelease.assets.size == 1 -> {
                                            val ok = openUrlInExternalBrowser(context, activeRelease.assets.first().downloadUrl)
                                            if (!ok) scope.launch { snackbar.showSnackbar("未找到可用浏览器") }
                                        }
                                        activeRelease.assets.size > 1 -> {
                                            showReleaseDialog = true
                                        }
                                        else -> {
                                            val ok = openUrlInExternalBrowser(context, activeRelease.htmlUrl)
                                            if (!ok) scope.launch { snackbar.showSnackbar("未找到可用浏览器") }
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(999.dp),
                                color = Color(0xFF0284C7)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Download,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = Color.White
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = if (activeRelease.assets.size > 1) "选择下载" else "浏览器下载",
                                        maxLines = 1,
                                        softWrap = false,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color.White
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = Color(0xFF1E293B))
                }
                if (!useCachedMode && loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            setBackgroundColor(0xFF0B1120.toInt())
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            settings.builtInZoomControls = true
                            settings.displayZoomControls = false
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    val targetUrl = request?.url?.toString().orEmpty()
                                    val scheme = request?.url?.scheme?.lowercase().orEmpty()
                                    if (scheme != "https" && scheme != "http") return true
                                    if (isReleaseDownloadUrl(targetUrl)) {
                                        val ok = openUrlInExternalBrowser(ctx, targetUrl)
                                        if (!ok) scope.launch { snackbar.showSnackbar("未找到可用浏览器") }
                                        return true
                                    }
                                    if (useCachedMode && targetUrl.isNotBlank()) {
                                        useCachedMode = false
                                        livePageTranslated = false
                                    }
                                    return false
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    canGoBack = view?.canGoBack() == true
                                    if (!useCachedMode) {
                                        livePageTranslated = false
                                        view?.title?.takeIf { it.isNotBlank() }?.let { pageTitle = it }
                                    }
                                }
                            }

                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    loadProgress = newProgress
                                }
                            }

                            setDownloadListener { url, _, _, _, _ ->
                                val ok = openUrlInExternalBrowser(ctx, url)
                                if (!ok) scope.launch { snackbar.showSnackbar("未找到可用浏览器") }
                            }

                            webViewRef = this
                            val initial = cachedReadme
                            if (useCachedMode && initial != null && initial.hasReadme) {
                                renderCachedIntoWebView(this, initial, useChinese)
                            }
                        }
                    }
                )
            }

            if (loadingCache) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CircularProgressIndicator()
                    Text(
                        text = "正在加载云端中文译文...",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                }
            }

            val dlgRelease = releaseInfo
            if (showReleaseDialog && dlgRelease != null && dlgRelease.hasRelease) {
                ReleaseAssetsDialog(
                    release = dlgRelease,
                    onDownloadAsset = { asset ->
                        showReleaseDialog = false
                        val ok = openUrlInExternalBrowser(context, asset.downloadUrl)
                        if (!ok) scope.launch { snackbar.showSnackbar("未找到可用浏览器") }
                    },
                    onOpenReleasePage = {
                        showReleaseDialog = false
                        val ok = openUrlInExternalBrowser(context, dlgRelease.htmlUrl)
                        if (!ok) scope.launch { snackbar.showSnackbar("未找到可用浏览器") }
                    },
                    onDismiss = { showReleaseDialog = false }
                )
            }
        }
    }
}

@Composable
private fun ReleaseAssetsDialog(
    release: RepoReleaseInfo,
    onDownloadAsset: (ReleaseAsset) -> Unit,
    onOpenReleasePage: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(
                    text = "下载 Release ${release.tagName}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "点击文件将直接拉起系统浏览器下载",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(release.assets, key = { it.downloadUrl }) { asset ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xFF1E293B),
                        border = BorderStroke(1.dp, Color(0xFF334155)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onDownloadAsset(asset) }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = Color(0xFF38BDF8)
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = asset.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = Color(0xFFF8FAFC),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val metaParts = buildList {
                                    formatFileSize(asset.size).takeIf { it.isNotBlank() }?.let { add(it) }
                                    if (asset.downloadCount > 0) add("${asset.downloadCount} 次下载")
                                }
                                if (metaParts.isNotEmpty()) {
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = metaParts.joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF94A3B8)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onOpenReleasePage) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text("浏览器看全部")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        }
    )
}
