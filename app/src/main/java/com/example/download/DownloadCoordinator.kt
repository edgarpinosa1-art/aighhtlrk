package com.example.download

import android.content.Context
import com.example.data.DownloaderSettings
import com.example.data.PreferencesRepository
import com.example.data.local.DownloadDao
import com.example.data.local.DownloadStatus
import com.example.data.local.ScrapeHistoryEntity
import com.example.data.local.VideoDownloadEntity
import com.example.scraper.FacebookVideoExtractor
import com.example.scraper.ScrapeOutcome
import com.example.scraper.ScrapedVideoItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

data class ScraperState(
    val isScraping: Boolean = false,
    val statusText: String = "",
    val errorText: String? = null,
    val needsBrowserUrl: String? = null,
    val lastScrapedPageName: String? = null,
    val lastFoundCount: Int = 0
)

class DownloadCoordinator(
    private val context: Context,
    private val dao: DownloadDao,
    private val prefs: PreferencesRepository,
    private val extractor: FacebookVideoExtractor = FacebookVideoExtractor(),
    private val downloader: FastVideoDownloader = FastVideoDownloader(context)
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val queueMutex = Mutex()
    private var dispatcherJob: Job? = null

    private val _scraperState = MutableStateFlow(ScraperState())
    val scraperState: StateFlow<ScraperState> = _scraperState.asStateFlow()

    val downloadsFlow: Flow<List<VideoDownloadEntity>> = dao.observeAllDownloads()
    val historyFlow: Flow<List<ScrapeHistoryEntity>> = dao.observeHistory()
    val settingsFlow: Flow<DownloaderSettings> = prefs.settingsFlow

    fun scrapeAndQueue(rawUrl: String, requestedCount: Int, preferHd: Boolean) {
        scope.launch {
            _scraperState.value = ScraperState(
                isScraping = true,
                statusText = "Normalizing link & checking page..."
            )
            when (
                val outcome = extractor.scrapePageVideos(rawUrl, requestedCount) { status ->
                    _scraperState.value = _scraperState.value.copy(statusText = status)
                }
            ) {
                is ScrapeOutcome.Success -> {
                    queueScrapedVideos(
                        pageUrl = outcome.normalizedUrl,
                        pageName = outcome.pageName,
                        requestedCount = requestedCount,
                        videos = outcome.videos,
                        preferHd = preferHd
                    )
                    _scraperState.value = ScraperState(
                        isScraping = false,
                        statusText = "Queued ${outcome.videos.size} newest videos from ${outcome.pageName}",
                        lastScrapedPageName = outcome.pageName,
                        lastFoundCount = outcome.videos.size
                    )
                }

                is ScrapeOutcome.NeedsBrowserLogin -> {
                    _scraperState.value = ScraperState(
                        isScraping = false,
                        statusText = outcome.reason,
                        needsBrowserUrl = outcome.targetUrl,
                        lastScrapedPageName = outcome.pageName
                    )
                }

                is ScrapeOutcome.Failure -> {
                    _scraperState.value = ScraperState(
                        isScraping = false,
                        errorText = outcome.message
                    )
                }
            }
        }
    }

    fun queueFromLiveBrowser(
        pageUrl: String,
        pageName: String,
        items: List<ScrapedVideoItem>,
        requestedCount: Int,
        preferHd: Boolean
    ) {
        scope.launch {
            val resolvedItems = mutableListOf<ScrapedVideoItem>()
            _scraperState.value = ScraperState(
                isScraping = true,
                statusText = "Resolving ${items.size} captured videos..."
            )

            for ((idx, item) in items.take(requestedCount).withIndex()) {
                val hasStream = item.hdStreamUrl != null || item.sdStreamUrl != null
                if (hasStream) {
                    resolvedItems += item.copy(orderIndex = idx)
                } else {
                    val resolved = extractor.resolveSinglePost(item.postUrl, idx)
                    if (resolved != null) {
                        resolvedItems += resolved
                    }
                }
            }

            if (resolvedItems.isEmpty()) {
                _scraperState.value = ScraperState(
                    isScraping = false,
                    errorText = "No direct video streams captured yet. Scroll down on the page videos tab and try capturing again."
                )
                return@launch
            }

            queueScrapedVideos(
                pageUrl = pageUrl,
                pageName = pageName,
                requestedCount = requestedCount,
                videos = resolvedItems,
                preferHd = preferHd
            )

            _scraperState.value = ScraperState(
                isScraping = false,
                statusText = "Queued ${resolvedItems.size} newest videos from $pageName",
                lastScrapedPageName = pageName,
                lastFoundCount = resolvedItems.size
            )
        }
    }

    private suspend fun queueScrapedVideos(
        pageUrl: String,
        pageName: String,
        requestedCount: Int,
        videos: List<ScrapedVideoItem>,
        preferHd: Boolean
    ) {
        val now = System.currentTimeMillis()
        val entities = videos.mapIndexedNotNull { idx, item ->
            val stream = item.preferredStream(preferHd) ?: return@mapIndexedNotNull null
            val existing = dao.getById(item.id)
            if (existing != null && existing.downloadStatus == DownloadStatus.COMPLETED) {
                return@mapIndexedNotNull null
            }
            val safeBase = MediaStoreVideoSaver.sanitizeFileName("${pageName}_${idx + 1}_${item.id}")
            VideoDownloadEntity(
                id = item.id,
                sourcePageUrl = pageUrl,
                sourcePageTitle = pageName,
                postUrl = item.postUrl,
                videoStreamUrl = stream,
                hdStreamUrl = item.hdStreamUrl,
                sdStreamUrl = item.sdStreamUrl,
                thumbnailUrl = item.thumbnailUrl,
                title = item.title,
                qualityLabel = item.qualityTag(preferHd),
                fileName = "$safeBase.mp4",
                status = DownloadStatus.QUEUED.name,
                orderIndex = idx,
                createdAt = now
            )
        }

        if (entities.isNotEmpty()) {
            dao.upsertAll(entities)
        }
        dao.upsertHistory(
            ScrapeHistoryEntity(
                url = pageUrl,
                pageName = pageName,
                requestedCount = requestedCount,
                foundCount = videos.size,
                lastScrapedAt = now
            )
        )
        ensureQueueRunning()
    }

    fun ensureQueueRunning() {
        scope.launch {
            queueMutex.withLock {
                if (dispatcherJob?.isActive == true) return@withLock
                dispatcherJob = scope.launch {
                    runDownloadQueue()
                }
            }
        }
    }

    private suspend fun runDownloadQueue() {
        val settings = prefs.settingsFlow.first()
        val semaphore = Semaphore(settings.concurrentDownloads)

        while (true) {
            val queued = dao.getByStatuses(listOf(DownloadStatus.QUEUED.name))
            val availableToLaunch = queued.filter { !activeJobs.containsKey(it.id) }
            if (availableToLaunch.isEmpty() && activeJobs.isEmpty()) {
                DownloadForegroundService.stop(context)
                break
            }

            if (availableToLaunch.isEmpty()) {
                kotlinx.coroutines.delay(450L)
                updateServiceNotification()
                continue
            }

            for (entity in availableToLaunch) {
                if (activeJobs.containsKey(entity.id)) continue
                val job = scope.launch {
                    semaphore.withPermit {
                        executeSingleDownload(entity, settings.segmentsPerFile)
                    }
                }
                activeJobs[entity.id] = job
                job.invokeOnCompletion { activeJobs.remove(entity.id) }
            }

            updateServiceNotification()
            kotlinx.coroutines.delay(500L)
        }
    }

    private suspend fun executeSingleDownload(entity: VideoDownloadEntity, segmentsPerFile: Int) {
        val current = dao.getById(entity.id) ?: return
        if (current.downloadStatus == DownloadStatus.PAUSED ||
            current.downloadStatus == DownloadStatus.CANCELED ||
            current.downloadStatus == DownloadStatus.COMPLETED
        ) {
            return
        }

        dao.updateProgress(
            id = entity.id,
            status = DownloadStatus.DOWNLOADING.name,
            downloadedBytes = 0L,
            totalBytes = 0L,
            speedBytesPerSec = 0L,
            parallelSegments = segmentsPerFile
        )

        try {
            val (uri, totalBytes) = downloader.downloadVideo(
                id = entity.id,
                streamUrl = entity.videoStreamUrl,
                displayFileName = entity.fileName,
                preferredSegments = segmentsPerFile,
                onProgress = { snap ->
                    dao.updateProgress(
                        id = entity.id,
                        status = DownloadStatus.DOWNLOADING.name,
                        downloadedBytes = snap.downloadedBytes,
                        totalBytes = snap.totalBytes,
                        speedBytesPerSec = snap.speedBytesPerSec,
                        parallelSegments = snap.parallelSegments
                    )
                },
                onMerging = {
                    dao.updateStatus(entity.id, DownloadStatus.MERGING.name)
                }
            )

            dao.markCompleted(
                id = entity.id,
                totalBytes = totalBytes,
                mediaStoreUri = uri.toString()
            )
        } catch (_: CancellationException) {
            val latest = dao.getById(entity.id)
            if (latest != null &&
                latest.downloadStatus != DownloadStatus.PAUSED &&
                latest.downloadStatus != DownloadStatus.CANCELED
            ) {
                dao.updateStatus(entity.id, DownloadStatus.PAUSED.name)
            }
        } catch (t: Throwable) {
            // Try fallback SD stream if HD stream failed
            val fallback = entity.sdStreamUrl?.takeIf { it != entity.videoStreamUrl }
            if (fallback != null) {
                try {
                    val (uri, totalBytes) = downloader.downloadVideo(
                        id = entity.id,
                        streamUrl = fallback,
                        displayFileName = entity.fileName,
                        preferredSegments = segmentsPerFile,
                        onProgress = { snap ->
                            dao.updateProgress(
                                id = entity.id,
                                status = DownloadStatus.DOWNLOADING.name,
                                downloadedBytes = snap.downloadedBytes,
                                totalBytes = snap.totalBytes,
                                speedBytesPerSec = snap.speedBytesPerSec,
                                parallelSegments = snap.parallelSegments
                            )
                        },
                        onMerging = {
                            dao.updateStatus(entity.id, DownloadStatus.MERGING.name)
                        }
                    )
                    dao.markCompleted(
                        id = entity.id,
                        totalBytes = totalBytes,
                        mediaStoreUri = uri.toString()
                    )
                    return
                } catch (_: Throwable) {
                }
            }
            dao.updateStatus(
                id = entity.id,
                status = DownloadStatus.FAILED.name,
                errorMessage = t.message ?: "Download failed"
            )
        }
    }

    private suspend fun updateServiceNotification() {
        val all = dao.getByStatuses(
            listOf(
                DownloadStatus.DOWNLOADING.name,
                DownloadStatus.MERGING.name,
                DownloadStatus.QUEUED.name
            )
        )
        if (all.isEmpty()) return

        val downloading = all.filter {
            it.downloadStatus == DownloadStatus.DOWNLOADING || it.downloadStatus == DownloadStatus.MERGING
        }
        val totalSpeed = downloading.sumOf { it.speedBytesPerSec }
        val avgProgress = if (downloading.isNotEmpty()) {
            (downloading.map { it.progressFraction }.average() * 100).toInt()
        } else 0

        val speedMb = totalSpeed / (1024.0 * 1024.0)
        val content = if (downloading.isNotEmpty()) {
            "${downloading.size} active • ${all.size} remaining • %.1f MB/s".format(speedMb)
        } else {
            "${all.size} videos queued..."
        }
        DownloadForegroundService.updateNotification(
            context = context,
            title = "VidHarvest Fast Download",
            content = content,
            progress = avgProgress,
            indeterminate = downloading.none { it.totalBytes > 0L }
        )
    }

    fun pauseDownload(id: String) {
        scope.launch {
            dao.updateStatus(id, DownloadStatus.PAUSED.name)
            activeJobs[id]?.cancel()
        }
    }

    fun resumeOrRetryDownload(id: String) {
        scope.launch {
            dao.updateStatus(id, DownloadStatus.QUEUED.name, null)
            ensureQueueRunning()
        }
    }

    fun cancelAndDelete(id: String) {
        scope.launch {
            dao.updateStatus(id, DownloadStatus.CANCELED.name)
            activeJobs[id]?.cancel()
            dao.deleteById(id)
        }
    }

    fun pauseAll() {
        scope.launch {
            dao.pauseAllActive()
            activeJobs.values.forEach { it.cancel() }
            DownloadForegroundService.stop(context)
        }
    }

    fun resumeAndRetryAll() {
        scope.launch {
            dao.requeuePausedAndFailed()
            ensureQueueRunning()
        }
    }

    fun clearCompleted() {
        scope.launch {
            dao.clearCompletedAndCanceled()
        }
    }

    fun clearScraperNotice() {
        _scraperState.value = _scraperState.value.copy(
            errorText = null,
            needsBrowserUrl = null
        )
    }
}
