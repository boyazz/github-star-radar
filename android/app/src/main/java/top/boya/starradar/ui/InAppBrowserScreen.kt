package top.boya.starradar.ui

import android.annotation.SuppressLint
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import top.boya.starradar.data.LocalCache
import top.boya.starradar.data.RadarApiClient
import top.boya.starradar.data.RepoItem
import top.boya.starradar.data.RepoReadme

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
    var useChinese by remember { mutableStateOf(initialUseChinese) }
    var cachedReadme by remember { mutableStateOf<RepoReadme?>(cache.loadReadme(repo.fullName)) }
    var loadingCache by remember { mutableStateOf(cachedReadme == null) }
    var livePageTranslated by remember { mutableStateOf(false) }
    var translatingLive by remember { mutableStateOf(false) }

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
        val local = cachedReadme
        if (local != null && local.hasReadme) {
            loadingCache = false
        }
        try {
            val remote = api.fetchReadme(
                fullName = repo.fullName,
                ifNoneMatch = local?.etag,
                onRawResponse = { raw, etag -> cache.saveReadme(repo.fullName, raw, etag) }
            )
            if (remote != null) {
                cachedReadme = remote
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
                            text = if (useCachedMode) "云端秒开 · 完整预译" else "GitHub 原页",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                },
                actions = {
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
                                    if (useChinese) "中文" else "原文"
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
        }
    }
}
