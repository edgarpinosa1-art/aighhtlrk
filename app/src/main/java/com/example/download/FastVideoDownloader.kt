package com.example.download

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import com.example.scraper.WebViewCookieJar
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class DownloadProgressSnapshot(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val parallelSegments: Int
)

class FastVideoDownloader(private val context: Context) {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(WebViewCookieJar())
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 16
            }
        )
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    suspend fun downloadVideo(
        id: String,
        streamUrl: String,
        displayFileName: String,
        preferredSegments: Int,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit,
        onMerging: suspend () -> Unit
    ): Pair<Uri, Long> = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "dl_work_$id").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        try {
            val probe = probeRemoteFile(streamUrl)
            val useMultiSegment = probe.supportsRanges &&
                probe.contentLength >= 1_500_000L &&
                preferredSegments > 1

            val mergedFile = File(workDir, "final.mp4")

            if (useMultiSegment) {
                downloadMultiSegment(
                    streamUrl = streamUrl,
                    totalBytes = probe.contentLength,
                    segments = preferredSegments.coerceIn(2, 6),
                    workDir = workDir,
                    mergedFile = mergedFile,
                    onProgress = onProgress,
                    onMerging = onMerging
                )
            } else {
                downloadSingleStream(
                    streamUrl = streamUrl,
                    knownTotalBytes = probe.contentLength,
                    destFile = mergedFile,
                    onProgress = onProgress
                )
            }

            val finalLength = mergedFile.length()
            if (finalLength <= 0L) {
                throw IOException("Downloaded video file is empty.")
            }

            val savedUri = MediaStoreVideoSaver.saveVideoToGallery(
                context = context,
                sourceFile = mergedFile,
                displayName = displayFileName
            )
            savedUri to finalLength
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }

    private data class RemoteProbe(
        val contentLength: Long,
        val supportsRanges: Boolean
    )

    private fun probeRemoteFile(url: String): RemoteProbe {
        val headReq = Request.Builder()
            .url(url)
            .head()
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://www.facebook.com/")
            .build()

        runCatching {
            client.newCall(headReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val acceptRanges = resp.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
                    if (len > 0L) {
                        return RemoteProbe(len, acceptRanges)
                    }
                }
            }
        }

        // Fallback 1-byte range probe
        val rangeReq = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://www.facebook.com/")
            .header("Range", "bytes=0-0")
            .build()

        return runCatching {
            client.newCall(rangeReq).execute().use { resp ->
                val contentRange = resp.header("Content-Range")
                val totalFromRange = contentRange?.substringAfterLast("/")?.toLongOrNull() ?: -1L
                if (resp.code == 206 && totalFromRange > 0L) {
                    RemoteProbe(totalFromRange, true)
                } else {
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    RemoteProbe(len, false)
                }
            }
        }.getOrDefault(RemoteProbe(-1L, false))
    }

    private suspend fun downloadMultiSegment(
        streamUrl: String,
        totalBytes: Long,
        segments: Int,
        workDir: File,
        mergedFile: File,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit,
        onMerging: suspend () -> Unit
    ) = coroutineScope {
        val downloadedAtomic = AtomicLong(0L)
        val lastReportTime = AtomicLong(System.currentTimeMillis())
        val lastReportBytes = AtomicLong(0L)

        val chunkSize = totalBytes / segments
        val partFiles = List(segments) { index -> File(workDir, "part_$index.tmp") }

        val jobs = (0 until segments).map { index ->
            val start = index * chunkSize
            val end = if (index == segments - 1) totalBytes - 1 else ((index + 1) * chunkSize) - 1
            val partFile = partFiles[index]

            async(Dispatchers.IO) {
                val request = Request.Builder()
                    .url(streamUrl)
                    .header("User-Agent", USER_AGENT)
                    .header("Referer", "https://www.facebook.com/")
                    .header("Range", "bytes=$start-$end")
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful && response.code != 206) {
                        throw IOException("HTTP ${response.code} on segment $index")
                    }
                    val body = response.body ?: throw IOException("Empty body on segment $index")
                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var read: Int
                            while (input.read(buffer).also { read = it } != -1) {
                                if (!isActive) throw CancellationException()
                                output.write(buffer, 0, read)
                                val currentTotal = downloadedAtomic.addAndGet(read.toLong())

                                val now = System.currentTimeMillis()
                                val prevTime = lastReportTime.get()
                                val elapsed = now - prevTime
                                if (elapsed >= 320L && lastReportTime.compareAndSet(prevTime, now)) {
                                    val prevBytes = lastReportBytes.getAndSet(currentTotal)
                                    val deltaBytes = (currentTotal - prevBytes).coerceAtLeast(0L)
                                    val speed = if (elapsed > 0) (deltaBytes * 1000L) / elapsed else 0L
                                    onProgress(
                                        DownloadProgressSnapshot(
                                            downloadedBytes = currentTotal.coerceAtMost(totalBytes),
                                            totalBytes = totalBytes,
                                            speedBytesPerSec = speed,
                                            parallelSegments = segments
                                        )
                                    )
                                }
                            }
                            output.flush()
                        }
                    }
                }
            }
        }

        jobs.awaitAll()

        onProgress(
            DownloadProgressSnapshot(
                downloadedBytes = totalBytes,
                totalBytes = totalBytes,
                speedBytesPerSec = 0L,
                parallelSegments = segments
            )
        )
        onMerging()

        FileOutputStream(mergedFile).use { out ->
            val buffer = ByteArray(128 * 1024)
            for (part in partFiles) {
                FileInputStream(part).use { input ->
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        out.write(buffer, 0, read)
                    }
                }
                part.delete()
            }
            out.flush()
        }
    }

    private suspend fun downloadSingleStream(
        streamUrl: String,
        knownTotalBytes: Long,
        destFile: File,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ) = coroutineScope {
        val request = Request.Builder()
            .url(streamUrl)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://www.facebook.com/")
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Download failed with HTTP ${response.code}")
            }
            val body = response.body ?: throw IOException("Empty response body")
            val total = body.contentLength().takeIf { it > 0L } ?: knownTotalBytes.coerceAtLeast(0L)

            var downloaded = 0L
            var lastTime = System.currentTimeMillis()
            var lastBytes = 0L

            body.byteStream().use { input ->
                FileOutputStream(destFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        if (!isActive) throw CancellationException()
                        output.write(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        val elapsed = now - lastTime
                        if (elapsed >= 320L) {
                            val speed = if (elapsed > 0) ((downloaded - lastBytes) * 1000L) / elapsed else 0L
                            lastTime = now
                            lastBytes = downloaded
                            onProgress(
                                DownloadProgressSnapshot(
                                    downloadedBytes = downloaded,
                                    totalBytes = total.coerceAtLeast(downloaded),
                                    speedBytesPerSec = speed,
                                    parallelSegments = 1
                                )
                            )
                        }
                    }
                    output.flush()
                }
            }

            onProgress(
                DownloadProgressSnapshot(
                    downloadedBytes = downloaded,
                    totalBytes = downloaded,
                    speedBytesPerSec = 0L,
                    parallelSegments = 1
                )
            )
        }
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
