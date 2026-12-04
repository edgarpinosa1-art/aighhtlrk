package com.example.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.scraper.FacebookVideoExtractor
import com.example.scraper.ScrapedVideoItem
import kotlinx.coroutines.delay
import org.json.JSONArray

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LiveBrowserScreen(
    initialUrl: String,
    requestedCount: Int,
    onCaptureAndDownload: (pageUrl: String, pageName: String, items: List<ScrapedVideoItem>) -> Unit,
    onBackToScraper: () -> Unit,
    modifier: Modifier = Modifier
) {
    val mobilePreferredUrl = remember(initialUrl) {
        initialUrl
            .replace("://www.facebook.com", "://m.facebook.com")
            .replace("://web.facebook.com", "://m.facebook.com")
    }

    var currentUrl by remember(mobilePreferredUrl) { mutableStateOf(mobilePreferredUrl) }
    var pageTitle by remember { mutableStateOf("Facebook") }
    var isLoading by remember { mutableStateOf(true) }
    var isAutoScrolling by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var rendererCrashCount by remember { mutableIntStateOf(0) }
    var useSoftwareLayer by remember { mutableStateOf(false) }
    var rendererFailedPermanently by remember { mutableStateOf(false) }

    val threadSafeState = remember {
        object {
            @Volatile var url: String = mobilePreferredUrl
            @Volatile var title: String = "Facebook"
        }
    }

    val capturedItems = remember { mutableStateListOf<ScrapedVideoItem>() }
    var capturedCount by remember { mutableIntStateOf(0) }

    fun mergeCapturedItem(item: ScrapedVideoItem) {
        val existingIdx = capturedItems.indexOfFirst { it.id == item.id || it.postUrl == item.postUrl }
        if (existingIdx >= 0) {
            val existing = capturedItems[existingIdx]
            capturedItems[existingIdx] = existing.copy(
                hdStreamUrl = existing.hdStreamUrl ?: item.hdStreamUrl,
                sdStreamUrl = existing.sdStreamUrl ?: item.sdStreamUrl,
                thumbnailUrl = existing.thumbnailUrl ?: item.thumbnailUrl,
                title = if (existing.title.startsWith("Facebook Video")) item.title else existing.title
            )
        } else {
            capturedItems.add(item.copy(orderIndex = capturedItems.size))
            capturedCount = capturedItems.size
        }
    }

    fun safelyDestroyWebView(wv: WebView?) {
        if (wv == null) return
        runCatching {
            wv.stopLoading()
            wv.onPause()
            wv.removeJavascriptInterface("VidHarvestBridge")
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.removeAllViews()
            wv.destroy()
        }
    }

    // Auto-scroll loop to reveal newest videos in feed order and trigger JS DOM scan
    LaunchedEffect(isAutoScrolling, rendererCrashCount) {
        while (isAutoScrolling && !rendererFailedPermanently) {
            val wv = webViewRef ?: break
            wv.evaluateJavascript(SCAN_PAGE_JS, null)
            wv.evaluateJavascript("window.scrollBy({top: 680, behavior: 'smooth'});", null)
            delay(1600L)
            webViewRef?.evaluateJavascript(SCAN_PAGE_JS, null)
            if (capturedItems.size >= requestedCount) {
                isAutoScrolling = false
            }
        }
    }

    BackHandler {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onBackToScraper()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            isAutoScrolling = false
            runCatching { CookieManager.getInstance().flush() }
            webViewRef = null
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Browser control bar
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            tonalElevation = 2.dp
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    IconButton(
                        onClick = {
                            val wv = webViewRef
                            if (wv != null && wv.canGoBack()) wv.goBack() else onBackToScraper()
                        },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("browser_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = pageTitle,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = currentUrl,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = "$capturedCount found",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }

                    IconButton(
                        onClick = {
                            if (rendererFailedPermanently) {
                                rendererFailedPermanently = false
                                rendererCrashCount++
                            } else {
                                webViewRef?.reload()
                            }
                        },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("browser_reload_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Reload page"
                        )
                    }
                }

                if (isLoading && !rendererFailedPermanently) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        // Live WebView or safe recovery UI if Chromium renderer crashes repeatedly
        Box(modifier = Modifier.weight(1f)) {
            if (rendererFailedPermanently) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Card(
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(36.dp)
                            )
                            Text(
                                text = "Browser Renderer Reset",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = "The embedded browser renderer ran out of memory on this page. Tap Reload to resume safely.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = {
                                    rendererFailedPermanently = false
                                    useSoftwareLayer = true
                                    rendererCrashCount++
                                },
                                modifier = Modifier.testTag("recover_webview_button")
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Reload Live Page")
                            }
                        }
                    }
                }
            } else {
                key(rendererCrashCount) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                if (useSoftwareLayer) {
                                    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                                }
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    setRendererPriorityPolicy(
                                        WebView.RENDERER_PRIORITY_IMPORTANT,
                                        false
                                    )
                                }

                                val cm = CookieManager.getInstance()
                                cm.setAcceptCookie(true)
                                cm.setAcceptThirdPartyCookies(this, true)

                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.mediaPlaybackRequiresUserGesture = true
                                settings.loadsImagesAutomatically = true
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                settings.cacheMode = WebSettings.LOAD_DEFAULT
                                settings.setSupportMultipleWindows(false)
                                settings.userAgentString =
                                    "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

                                addJavascriptInterface(
                                    object {
                                        @JavascriptInterface
                                        fun onVideosScanned(jsonArrayStr: String) {
                                            runCatching {
                                                val arr = JSONArray(jsonArrayStr)
                                                val parsed = mutableListOf<ScrapedVideoItem>()
                                                for (i in 0 until arr.length()) {
                                                    val obj = arr.getJSONObject(i)
                                                    val id = obj.optString("id").takeIf { it.isNotBlank() }
                                                        ?: continue
                                                    val postUrl = obj.optString("postUrl")
                                                    val hd = obj.optString("hdUrl").takeIf { it.startsWith("http") }
                                                    val sd = obj.optString("sdUrl").takeIf { it.startsWith("http") }
                                                    val thumb = obj.optString("thumb").takeIf { it.startsWith("http") }
                                                    val title = obj.optString("title")
                                                        .takeIf { it.isNotBlank() } ?: "Facebook Video ${i + 1}"
                                                    parsed += ScrapedVideoItem(
                                                        id = id,
                                                        postUrl = postUrl,
                                                        hdStreamUrl = hd,
                                                        sdStreamUrl = sd,
                                                        thumbnailUrl = thumb,
                                                        title = title,
                                                        orderIndex = i
                                                    )
                                                }
                                                post {
                                                    parsed.forEach(::mergeCapturedItem)
                                                }
                                            }
                                        }
                                    },
                                    "VidHarvestBridge"
                                )

                                webChromeClient = object : WebChromeClient() {
                                    override fun onReceivedTitle(view: WebView?, title: String?) {
                                        if (!title.isNullOrBlank()) {
                                            val clean = title.replace(" | Facebook", "").trim()
                                            pageTitle = clean
                                            threadSafeState.title = clean
                                        }
                                    }
                                }

                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        isLoading = true
                                        if (!url.isNullOrBlank()) {
                                            currentUrl = url
                                            threadSafeState.url = url
                                        }
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        isLoading = false
                                        if (!url.isNullOrBlank()) {
                                            currentUrl = url
                                            threadSafeState.url = url
                                        }
                                        runCatching { CookieManager.getInstance().flush() }
                                        view?.evaluateJavascript(SCAN_PAGE_JS, null)
                                    }

                                    override fun shouldInterceptRequest(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): WebResourceResponse? {
                                        val reqUrl = request?.url?.toString() ?: return null
                                        if (reqUrl.contains("fbcdn.net") &&
                                            reqUrl.contains(".mp4") &&
                                            !reqUrl.contains("bytestart=") &&
                                            !reqUrl.contains("byteend=") &&
                                            !reqUrl.contains("mime_type=audio") &&
                                            !reqUrl.contains("dash_")
                                        ) {
                                            val cleanId = FacebookVideoExtractor.stableId(reqUrl.substringBefore("?"))
                                            val item = ScrapedVideoItem(
                                                id = cleanId,
                                                postUrl = threadSafeState.url,
                                                hdStreamUrl = reqUrl,
                                                sdStreamUrl = reqUrl,
                                                thumbnailUrl = null,
                                                title = "${threadSafeState.title} Video",
                                                orderIndex = capturedItems.size
                                            )
                                            view?.post { mergeCapturedItem(item) }
                                        }
                                        return null
                                    }

                                    override fun onRenderProcessGone(
                                        view: WebView?,
                                        detail: RenderProcessGoneDetail?
                                    ): Boolean {
                                        isAutoScrolling = false
                                        isLoading = false
                                        webViewRef = null
                                        safelyDestroyWebView(view)
                                        useSoftwareLayer = true
                                        if (rendererCrashCount < 2) {
                                            rendererCrashCount++
                                        } else {
                                            rendererFailedPermanently = true
                                        }
                                        return true
                                    }
                                }

                                loadUrl(currentUrl)
                                webViewRef = this
                            }
                        },
                        onRelease = { wv ->
                            if (webViewRef === wv) {
                                webViewRef = null
                            }
                            safelyDestroyWebView(wv)
                        }
                    )
                }
            }
        }

        // Bottom Capture Bar
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 4.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalButton(
                    onClick = {
                        webViewRef?.evaluateJavascript(SCAN_PAGE_JS, null)
                        isAutoScrolling = !isAutoScrolling
                    },
                    enabled = !rendererFailedPermanently,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("auto_scroll_capture_button")
                ) {
                    Icon(
                        imageVector = if (isAutoScrolling) Icons.Filled.Stop else Icons.Filled.Autorenew,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (isAutoScrolling) "Stop Scan" else "Auto-Scan")
                }

                Button(
                    onClick = {
                        isAutoScrolling = false
                        webViewRef?.evaluateJavascript(SCAN_PAGE_JS, null)
                        val takeList = capturedItems.take(requestedCount)
                        onCaptureAndDownload(currentUrl, pageTitle, takeList)
                    },
                    enabled = capturedCount > 0,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("capture_download_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Download,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (capturedCount > 0) {
                            "Download Top ${minOf(capturedCount, requestedCount)}"
                        } else {
                            "Scroll or Auto-Scan"
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

private const val SCAN_PAGE_JS = """
(function() {
  try {
    var items = [];
    var seen = {};
    function pushItem(id, postUrl, hdUrl, sdUrl, thumb, title) {
      var key = id || postUrl || hdUrl || sdUrl;
      if (!key || seen[key] || items.length >= 60) return;
      seen[key] = true;
      items.push({
        id: String(key),
        postUrl: postUrl || window.location.href,
        hdUrl: hdUrl || '',
        sdUrl: sdUrl || '',
        thumb: thumb || '',
        title: title || ''
      });
    }

    function decodeFbUrl(raw) {
      if (!raw) return '';
      return raw
        .replace(/\\\//g, '/')
        .replace(/\\u0025/gi, '%')
        .replace(/\\u0026/gi, '&')
        .replace(/\\u003C/gi, '<')
        .replace(/\\u003E/gi, '>')
        .replace(/\\u003D/gi, '=')
        .replace(/&amp;/g, '&');
    }

    var scripts = document.querySelectorAll('script');
    for (var s = 0; s < scripts.length; s++) {
      var txt = scripts[s].textContent || '';
      if (txt.length > 500000) continue;
      if (txt.indexOf('playable_url') === -1 && txt.indexOf('browser_native_') === -1) continue;
      var hdMatches = txt.match(/"(?:browser_native_hd_url|playable_url_quality_hd)"\s*:\s*"(https?:[^"]+)"/g) || [];
      var sdMatches = txt.match(/"(?:browser_native_sd_url|playable_url)"\s*:\s*"(https?:[^"]+)"/g) || [];
      var maxLen = Math.min(Math.max(hdMatches.length, sdMatches.length), 30);
      for (var k = 0; k < maxLen; k++) {
        var hdRaw = hdMatches[k] ? hdMatches[k].replace(/^[^:]+:\s*"/, '').replace(/"$/, '') : '';
        var sdRaw = sdMatches[k] ? sdMatches[k].replace(/^[^:]+:\s*"/, '').replace(/"$/, '') : '';
        var hd = decodeFbUrl(hdRaw);
        var sd = decodeFbUrl(sdRaw);
        var u = hd || sd;
        if (u) pushItem('script_' + s + '_' + k, window.location.href, hd, sd, '', document.title);
      }
    }

    var videos = document.querySelectorAll('video');
    for (var v = 0; v < videos.length && v < 30; v++) {
      var src = videos[v].currentSrc || videos[v].src || '';
      if (src && src.indexOf('http') === 0 && src.indexOf('blob:') !== 0) {
        pushItem('vid_' + v + '_' + src.slice(-16), window.location.href, src, src, videos[v].poster || '', document.title);
      }
    }

    var anchors = document.querySelectorAll('a[href*="/videos/"], a[href*="/reel/"], a[href*="watch/?v="]');
    for (var a = 0; a < anchors.length && a < 80; a++) {
      var href = anchors[a].href;
      var match = href.match(/(?:videos\/|reel\/|v=)(\d{6,})/);
      if (match) {
        var img = anchors[a].querySelector('img');
        var label = (anchors[a].innerText || anchors[a].getAttribute('aria-label') || '').trim();
        pushItem(match[1], href, '', '', img ? img.src : '', label);
      }
    }

    if (items.length > 0 && window.VidHarvestBridge) {
      window.VidHarvestBridge.onVideosScanned(JSON.stringify(items));
    }
  } catch (e) {}
})();
"""
