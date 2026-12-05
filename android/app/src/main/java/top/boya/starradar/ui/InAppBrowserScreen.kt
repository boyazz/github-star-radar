package top.boya.starradar.ui

import android.annotation.SuppressLint
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import top.boya.starradar.data.RadarApiClient

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InAppBrowserScreen(
    title: String,
    initialUrl: String,
    api: RadarApiClient,
    onClose: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var pageTitle by remember { mutableStateOf(title) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var isTranslated by remember { mutableStateOf(false) }
    var translating by remember { mutableStateOf(false) }

    BackHandler {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onClose()
        }
    }

    fun togglePageTranslation() {
        val wv = webViewRef ?: return
        if (translating) return

        if (isTranslated) {
            val restoreJs = """
                (function() {
                    document.querySelectorAll('[data-sr-orig]').forEach(function(el) {
                        el.textContent = el.getAttribute('data-sr-orig');
                        el.removeAttribute('data-sr-orig');
                    });
                })();
            """.trimIndent()
            wv.evaluateJavascript(restoreJs, null)
            isTranslated = false
            return
        }

        translating = true
        val extractJs = """
            (function() {
                var nodes = Array.from(document.querySelectorAll('article p, article h1, article h2, article h3, article li, p.f4'));
                var picked = [];
                var idx = 0;
                for (var i = 0; i < nodes.length && picked.length < 20; i++) {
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
                        val applyJs = """
                            (function(list) {
                                for (var i = 0; i < list.length; i++) {
                                    var el = document.querySelector('[data-sr-id="' + i + '"]');
                                    if (el && list[i]) { el.textContent = list[i]; }
                                }
                            })($jsonArr);
                        """.trimIndent()
                        wv.evaluateJavascript(applyJs, null)
                        isTranslated = true
                        snackbar.showSnackbar("已将页面主要内容翻译为中文")
                    }
                } catch (_: Exception) {
                    snackbar.showSnackbar("页面翻译失败，请稍后重试")
                } finally {
                    translating = false
                }
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Default.Close, contentDescription = "关闭")
                    }
                },
                title = {
                    Text(
                        text = pageTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium
                    )
                },
                actions = {
                    IconButton(onClick = { togglePageTranslation() }) {
                        Icon(
                            imageVector = Icons.Default.Translate,
                            contentDescription = "中英翻译",
                            tint = if (isTranslated) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(onClick = {
                        val wv = webViewRef
                        if (wv != null && wv.canGoBack()) wv.goBack()
                    }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "后退")
                    }
                    IconButton(onClick = {
                        isTranslated = false
                        webViewRef?.reload()
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (loadProgress in 1..99) {
                LinearProgressIndicator(
                    progress = { loadProgress / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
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
                                val scheme = request?.url?.scheme?.lowercase().orEmpty()
                                // Keep all http/https navigation inside the app; block external app jumps
                                return scheme != "https" && scheme != "http"
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                isTranslated = false
                                view?.title?.takeIf { it.isNotBlank() }?.let { pageTitle = it }
                            }
                        }

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                loadProgress = newProgress
                            }
                        }

                        loadUrl(initialUrl)
                        webViewRef = this
                    }
                }
            )
        }
    }
}
