package com.example.scraper

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class ScrapedVideoItem(
    val id: String,
    val postUrl: String,
    val hdStreamUrl: String?,
    val sdStreamUrl: String?,
    val thumbnailUrl: String?,
    val title: String,
    val orderIndex: Int
) {
    fun preferredStream(preferHd: Boolean): String? =
        if (preferHd) hdStreamUrl ?: sdStreamUrl else sdStreamUrl ?: hdStreamUrl

    fun qualityTag(preferHd: Boolean): String =
        if (preferHd && hdStreamUrl != null) "HD"
        else if (sdStreamUrl != null) "SD"
        else if (hdStreamUrl != null) "HD"
        else "SD"
}

sealed interface ScrapeOutcome {
    data class Success(
        val pageName: String,
        val normalizedUrl: String,
        val videos: List<ScrapedVideoItem>
    ) : ScrapeOutcome

    data class NeedsBrowserLogin(
        val pageName: String,
        val targetUrl: String,
        val reason: String
    ) : ScrapeOutcome

    data class Failure(val message: String) : ScrapeOutcome
}

class FacebookVideoExtractor(
    private val client: OkHttpClient = buildDefaultClient()
) {

    companion object {
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        fun buildDefaultClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .cookieJar(WebViewCookieJar())
                .followRedirects(true)
                .followSslRedirects(true)
                .connectTimeout(18, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .build()
        }

        fun normalizeFacebookUrl(rawInput: String): String? {
            val trimmed = rawInput.trim()
            if (trimmed.isBlank()) return null
            val withScheme = when {
                trimmed.startsWith("http://", ignoreCase = true) ->
                    "https://" + trimmed.substring(7)
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                trimmed.contains("facebook.com", ignoreCase = true) ||
                    trimmed.contains("fb.com", ignoreCase = true) ||
                    trimmed.contains("fb.watch", ignoreCase = true) -> "https://$trimmed"
                !trimmed.contains("/") && !trimmed.contains(" ") ->
                    "https://www.facebook.com/$trimmed"
                else -> return null
            }

            val lower = withScheme.lowercase()
            val isFbDomain = lower.contains("facebook.com") ||
                lower.contains("fb.com") ||
                lower.contains("fb.watch")
            if (!isFbDomain) return null

            return withScheme
                .replace("://m.facebook.com", "://www.facebook.com")
                .replace("://mbasic.facebook.com", "://www.facebook.com")
                .replace("://web.facebook.com", "://www.facebook.com")
        }

        fun toVideosTabUrl(normalizedUrl: String): String {
            val clean = normalizedUrl.substringBefore("#").trimEnd('/')
            val lower = clean.lowercase()
            return when {
                lower.contains("/videos") ||
                    lower.contains("/reels") ||
                    lower.contains("/watch") ||
                    lower.contains("fb.watch") ||
                    lower.contains("/reel/") ||
                    lower.contains("/share/") ||
                    lower.contains("/posts/") ||
                    lower.contains("/video.php") -> clean
                lower.contains("profile.php?id=") -> "$clean&sk=videos"
                else -> "$clean/videos"
            }
        }

        fun extractPageDisplayName(url: String, html: String? = null): String {
            if (!html.isNullOrBlank()) {
                val ogTitle = Regex(
                    """<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""",
                    RegexOption.IGNORE_CASE
                ).find(html)?.groupValues?.getOrNull(1)
                val titleTag = Regex(
                    """<title[^>]*>(.*?)</title>""",
                    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
                ).find(html)?.groupValues?.getOrNull(1)
                val rawTitle = unescapeHtml(ogTitle ?: titleTag ?: "")
                    .replace(" | Facebook", "")
                    .replace(" - Facebook", "")
                    .trim()
                if (rawTitle.isNotBlank() &&
                    !rawTitle.equals("Facebook", ignoreCase = true) &&
                    !rawTitle.contains("Log in", ignoreCase = true)
                ) {
                    return rawTitle
                }
            }

            val path = url.substringAfter("facebook.com/", "")
                .substringBefore("?")
                .trim('/')
                .split("/")
                .firstOrNull { it.isNotBlank() && it != "videos" && it != "reels" && it != "watch" }
            return path?.replace(".", " ")?.replaceFirstChar { it.uppercase() } ?: "Facebook Page"
        }

        fun stableId(seed: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
            return digest.take(12).joinToString("") { "%02x".format(it) }
        }

        fun unescapeFbString(raw: String): String {
            return raw
                .replace("\\/", "/")
                .replace("\\u0025", "%")
                .replace("\\u0026", "&")
                .replace("\\u003C", "<")
                .replace("\\u003c", "<")
                .replace("\\u003E", ">")
                .replace("\\u003e", ">")
                .replace("\\u003D", "=")
                .replace("\\u003d", "=")
                .replace("&amp;", "&")
                .trim()
        }

        private fun unescapeHtml(text: String): String {
            return text
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#039;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .trim()
        }
    }

    suspend fun scrapePageVideos(
        rawUrl: String,
        requestedCount: Int,
        onStatusUpdate: (String) -> Unit = {}
    ): ScrapeOutcome = withContext(Dispatchers.IO) {
        val normalized = normalizeFacebookUrl(rawUrl)
            ?: return@withContext ScrapeOutcome.Failure(
                "Invalid link. Paste a valid Facebook page, profile, reel, or video URL."
            )

        val videosUrl = toVideosTabUrl(normalized)
        val reelsUrl = if (normalized.contains("profile.php?id=")) {
            "${normalized.substringBefore("#")}&sk=reels_tab"
        } else if (!normalized.lowercase().contains("/videos") && !normalized.lowercase().contains("/reel")) {
            "${normalized.trimEnd('/')}/reels"
        } else null

        onStatusUpdate("Connecting to Facebook page...")
        val candidateUrls = listOfNotNull(videosUrl, normalized, reelsUrl).distinct()

        var primaryHtml: String? = null
        var bestPageName = extractPageDisplayName(normalized)
        val collected = LinkedHashMap<String, ScrapedVideoItem>()
        val discoveredPostLinks = LinkedHashSet<String>()
        var loginWallDetected = false

        for (target in candidateUrls) {
            if (collected.size >= requestedCount) break
            onStatusUpdate("Scanning ${target.substringAfter("facebook.com")}...")
            val html = fetchHtml(target, useMobile = false) ?: fetchHtml(target, useMobile = true)
            if (html.isNullOrBlank()) continue
            if (primaryHtml == null) {
                primaryHtml = html
                bestPageName = extractPageDisplayName(normalized, html)
            }

            if (isLoginWall(html)) {
                loginWallDetected = true
            }

            val inlineVideos = extractEmbeddedVideoObjects(html, target)
            for (video in inlineVideos) {
                if (collected.size >= requestedCount) break
                collected.putIfAbsent(video.id, video.copy(orderIndex = collected.size))
            }

            if (collected.size < requestedCount) {
                discoveredPostLinks.addAll(extractVideoPostUrls(html))
            }
        }

        // Resolve discovered individual video/reel permalinks concurrently (newest order preserved)
        if (collected.size < requestedCount && discoveredPostLinks.isNotEmpty()) {
            val remaining = (requestedCount - collected.size).coerceAtLeast(1)
            val linksToResolve = discoveredPostLinks.take(remaining + 4)
            onStatusUpdate("Resolving ${linksToResolve.size} newest video streams...")
            val resolved = resolveVideoLinksParallel(linksToResolve)
            for (item in resolved) {
                if (collected.size >= requestedCount) break
                collected.putIfAbsent(item.id, item.copy(orderIndex = collected.size))
            }
        }

        val finalVideos = collected.values
            .filter { it.hdStreamUrl != null || it.sdStreamUrl != null }
            .take(requestedCount)

        if (finalVideos.isNotEmpty()) {
            return@withContext ScrapeOutcome.Success(
                pageName = bestPageName,
                normalizedUrl = videosUrl,
                videos = finalVideos
            )
        }

        if (loginWallDetected || primaryHtml != null) {
            return@withContext ScrapeOutcome.NeedsBrowserLogin(
                pageName = bestPageName,
                targetUrl = videosUrl,
                reason = "Facebook requested browser verification or login for this page. " +
                    "Use the Live Page browser to load/sign in and auto-capture the newest videos."
            )
        }

        ScrapeOutcome.Failure(
            "Unable to reach Facebook page. Check your internet connection or try opening it in Live Page."
        )
    }

    suspend fun resolveSinglePost(postUrl: String, orderIndex: Int = 0): ScrapedVideoItem? =
        withContext(Dispatchers.IO) {
            val html = fetchHtml(postUrl, useMobile = false) ?: fetchHtml(postUrl, useMobile = true)
                ?: return@withContext null
            val inline = extractEmbeddedVideoObjects(html, postUrl)
            if (inline.isNotEmpty()) {
                return@withContext inline.first().copy(orderIndex = orderIndex)
            }

            val ogVideo = Regex(
                """<meta[^>]+property=["']og:video(?::secure_url|:url)?["'][^>]+content=["']([^"']+)["']""",
                RegexOption.IGNORE_CASE
            ).find(html)?.groupValues?.getOrNull(1)?.let(::unescapeFbString)

            if (!ogVideo.isNullOrBlank() && ogVideo.startsWith("http")) {
                val ogImage = Regex(
                    """<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""",
                    RegexOption.IGNORE_CASE
                ).find(html)?.groupValues?.getOrNull(1)?.let(::unescapeFbString)
                val title = extractPageDisplayName(postUrl, html)
                return@withContext ScrapedVideoItem(
                    id = extractVideoIdFromUrl(postUrl) ?: stableId(postUrl),
                    postUrl = postUrl,
                    hdStreamUrl = ogVideo,
                    sdStreamUrl = ogVideo,
                    thumbnailUrl = ogImage,
                    title = title,
                    orderIndex = orderIndex
                )
            }
            null
        }

    private suspend fun resolveVideoLinksParallel(links: List<String>): List<ScrapedVideoItem> =
        coroutineScope {
            val gate = Semaphore(4)
            links.mapIndexed { idx, link ->
                async {
                    gate.withPermit {
                        runCatching { resolveSinglePost(link, idx) }.getOrNull()
                    }
                }
            }.awaitAll().filterNotNull()
        }

    private fun fetchHtml(url: String, useMobile: Boolean): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", if (useMobile) MOBILE_UA else DESKTOP_UA)
            .header(
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
            )
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Sec-Fetch-Dest", "document")
            .header("Sec-Fetch-Mode", "navigate")
            .header("Sec-Fetch-Site", "none")
            .header("Upgrade-Insecure-Requests", "1")
            .build()

        return runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                response.body?.string()
            }
        }.getOrNull()
    }

    private fun isLoginWall(html: String): Boolean {
        val lower = html.lowercase()
        val hasLoginForm = lower.contains("id=\"login_form\"") ||
            lower.contains("name=\"login\"") ||
            lower.contains("/login/?next=") ||
            lower.contains("you must log in to continue")
        val hasPlayable = lower.contains("playable_url") ||
            lower.contains("browser_native_hd_url") ||
            lower.contains("browser_native_sd_url")
        return hasLoginForm && !hasPlayable
    }

    fun extractEmbeddedVideoObjects(html: String, sourceUrl: String): List<ScrapedVideoItem> {
        val results = LinkedHashMap<String, ScrapedVideoItem>()
        // Scan in document order (newest items appear first in Facebook's Relay / script JSON)
        val urlPatterns = listOf(
            Regex(""""browser_native_hd_url"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""playable_url_quality_hd"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""hd_src_no_ratelimit"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""hd_src"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""browser_native_sd_url"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""playable_url"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""sd_src_no_ratelimit"\s*:\s*"(https?:[^"]+)""""),
            Regex(""""sd_src"\s*:\s*"(https?:[^"]+)"""")
        )

        data class Hit(val pos: Int, val isHd: Boolean, val url: String)
        val hits = mutableListOf<Hit>()

        urlPatterns.forEachIndexed { idx, regex ->
            val isHd = idx <= 3
            regex.findAll(html).forEach { match ->
                val cleanUrl = unescapeFbString(match.groupValues[1])
                if (cleanUrl.startsWith("https://") && !cleanUrl.contains(".jpg")) {
                    hits += Hit(match.range.first, isHd, cleanUrl)
                }
            }
        }

        hits.sortBy { it.pos }

        // Group nearby HD + SD hits belonging to the same JSON object without crossing a video_id boundary
        val consumed = BooleanArray(hits.size)
        val idRegex = Regex(""""(?:video_id|id)"\s*:\s*"(\d{6,})"""")
        val thumbRegex = Regex(""""(?:preferred_thumbnail|thumbnailImage|uri)"\s*:\s*\{?[^{}]*"(?:uri|url)"\s*:\s*"(https?:[^"]+)"""")
        val titleRegex = Regex(""""(?:name|title|text)"\s*:\s*"([^"\\]{4,120})"""")

        for (i in hits.indices) {
            if (consumed[i]) continue
            val anchor = hits[i]
            consumed[i] = true

            var hdUrl: String? = if (anchor.isHd) anchor.url else null
            var sdUrl: String? = if (!anchor.isHd) anchor.url else null

            for (j in (i + 1) until hits.size) {
                if (consumed[j]) continue
                val other = hits[j]
                if (other.pos - anchor.pos > 1200) break
                val between = html.substring(anchor.pos, other.pos)
                if (idRegex.containsMatchIn(between)) break
                if (other.isHd && hdUrl == null) {
                    hdUrl = other.url
                    consumed[j] = true
                } else if (!other.isHd && sdUrl == null) {
                    sdUrl = other.url
                    consumed[j] = true
                }
            }

            val beforeStart = (anchor.pos - 900).coerceAtLeast(0)
            val afterEnd = (anchor.pos + 900).coerceAtMost(html.length)
            val beforeSlice = html.substring(beforeStart, anchor.pos)
            val afterSlice = html.substring(anchor.pos, afterEnd)

            // Prefer the closest preceding video_id; fallback to closest following video_id before next stream
            val videoId = idRegex.findAll(beforeSlice).lastOrNull()?.groupValues?.getOrNull(1)
                ?: idRegex.find(afterSlice)?.groupValues?.getOrNull(1)

            val localWindow = html.substring(
                (anchor.pos - 700).coerceAtLeast(0),
                (anchor.pos + 700).coerceAtMost(html.length)
            )
            val thumb = thumbRegex.find(localWindow)?.groupValues?.getOrNull(1)?.let(::unescapeFbString)
            val rawTitle = titleRegex.find(localWindow)?.groupValues?.getOrNull(1)
                ?.let(::unescapeFbString)
                ?.takeIf { !it.startsWith("http") && !it.contains("fbcdn") }

            val key = videoId ?: stableId(hdUrl ?: sdUrl ?: anchor.url)
            val postPermalink = if (videoId != null) {
                "https://www.facebook.com/watch/?v=$videoId"
            } else {
                sourceUrl
            }

            val existing = results[key]
            if (existing == null) {
                results[key] = ScrapedVideoItem(
                    id = key,
                    postUrl = postPermalink,
                    hdStreamUrl = hdUrl,
                    sdStreamUrl = sdUrl,
                    thumbnailUrl = thumb,
                    title = rawTitle ?: "Facebook Video ${results.size + 1}",
                    orderIndex = results.size
                )
            } else {
                results[key] = existing.copy(
                    hdStreamUrl = existing.hdStreamUrl ?: hdUrl,
                    sdStreamUrl = existing.sdStreamUrl ?: sdUrl,
                    thumbnailUrl = existing.thumbnailUrl ?: thumb
                )
            }
        }

        return results.values.toList()
    }

    fun extractVideoPostUrls(html: String): List<String> {
        val links = LinkedHashSet<String>()
        val patterns = listOf(
            Regex("""https?:\\?/\\?/(?:www\.|m\.)?facebook\.com\\?/[^"'\s<>]+?\\?/videos\\?/\d{6,}[^"'\s<>]*"""),
            Regex("""https?:\\?/\\?/(?:www\.|m\.)?facebook\.com\\?/reel\\?/\d{6,}[^"'\s<>]*"""),
            Regex("""https?:\\?/\\?/(?:www\.|m\.)?facebook\.com\\?/watch\\?/\?v=\d{6,}"""),
            Regex("""href=["'](/(?:[^"']+/videos/\d{6,}|reel/\d{6,}|watch/\?v=\d{6,})[^"']*)["']""")
        )

        patterns.forEach { regex ->
            regex.findAll(html).forEach { match ->
                val raw = match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: match.value
                val unescaped = unescapeFbString(raw)
                val full = if (unescaped.startsWith("/")) "https://www.facebook.com$unescaped" else unescaped
                val clean = full.substringBefore("&amp;").substringBefore("\"")
                links.add(clean)
            }
        }
        return links.toList()
    }

    private fun extractVideoIdFromUrl(url: String): String? {
        return Regex("""(?:videos/|reel/|v=)(\d{6,})""").find(url)?.groupValues?.getOrNull(1)
    }
}
