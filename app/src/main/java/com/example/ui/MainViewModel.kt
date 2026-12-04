package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.VidHarvestApp
import com.example.data.DownloaderSettings
import com.example.data.local.DownloadStatus
import com.example.data.local.ScrapeHistoryEntity
import com.example.data.local.VideoDownloadEntity
import com.example.download.ScraperState
import com.example.scraper.FacebookVideoExtractor
import com.example.scraper.ScrapedVideoItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class AppTab {
    SCRAPER,
    DASHBOARD,
    LIVE_PAGE
}

enum class DashboardFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    COMPLETED("Saved"),
    FAILED("Paused / Failed")
}

data class DashboardStats(
    val totalCount: Int = 0,
    val activeCount: Int = 0,
    val queuedCount: Int = 0,
    val completedCount: Int = 0,
    val failedOrPausedCount: Int = 0,
    val aggregateSpeedBytesPerSec: Long = 0L,
    val overallProgress: Float = 0f,
    val totalDownloadedBytes: Long = 0L
)

data class MainUiState(
    val selectedTab: AppTab = AppTab.SCRAPER,
    val urlInput: String = "",
    val requestedCount: Int = 10,
    val liveBrowserUrl: String = "https://www.facebook.com/",
    val dashboardFilter: DashboardFilter = DashboardFilter.ALL,
    val settings: DownloaderSettings = DownloaderSettings(),
    val scraperState: ScraperState = ScraperState(),
    val downloads: List<VideoDownloadEntity> = emptyList(),
    val filteredDownloads: List<VideoDownloadEntity> = emptyList(),
    val stats: DashboardStats = DashboardStats(),
    val history: List<ScrapeHistoryEntity> = emptyList()
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as VidHarvestApp
    private val coordinator = app.downloadCoordinator
    private val prefs = app.preferencesRepository

    private val selectedTab = MutableStateFlow(AppTab.SCRAPER)
    private val urlInput = MutableStateFlow("")
    private val requestedCount = MutableStateFlow(10)
    private val liveBrowserUrl = MutableStateFlow("https://www.facebook.com/")
    private val dashboardFilter = MutableStateFlow(DashboardFilter.ALL)

    init {
        viewModelScope.launch {
            prefs.settingsFlow.collect { s ->
                if (requestedCount.value == 10 && s.defaultVideoCount != 10) {
                    requestedCount.value = s.defaultVideoCount
                }
            }
        }
    }

    private data class NavDraft(
        val tab: AppTab,
        val url: String,
        val count: Int,
        val browserUrl: String,
        val filter: DashboardFilter
    )

    private val navDraftFlow = combine(
        selectedTab,
        urlInput,
        requestedCount,
        liveBrowserUrl,
        dashboardFilter
    ) { tab, url, count, browserUrl, filter ->
        NavDraft(tab, url, count, browserUrl, filter)
    }

    val uiState: StateFlow<MainUiState> = combine(
        navDraftFlow,
        coordinator.settingsFlow,
        coordinator.scraperState,
        coordinator.downloadsFlow,
        coordinator.historyFlow
    ) { draft, settings, scraper, downloads, history ->
        val stats = computeStats(downloads)
        val filtered = when (draft.filter) {
            DashboardFilter.ALL -> downloads
            DashboardFilter.ACTIVE -> downloads.filter {
                it.downloadStatus == DownloadStatus.DOWNLOADING ||
                    it.downloadStatus == DownloadStatus.MERGING ||
                    it.downloadStatus == DownloadStatus.QUEUED
            }
            DashboardFilter.COMPLETED -> downloads.filter {
                it.downloadStatus == DownloadStatus.COMPLETED
            }
            DashboardFilter.FAILED -> downloads.filter {
                it.downloadStatus == DownloadStatus.FAILED ||
                    it.downloadStatus == DownloadStatus.PAUSED
            }
        }

        MainUiState(
            selectedTab = draft.tab,
            urlInput = draft.url,
            requestedCount = draft.count,
            liveBrowserUrl = draft.browserUrl,
            dashboardFilter = draft.filter,
            settings = settings,
            scraperState = scraper,
            downloads = downloads,
            filteredDownloads = filtered,
            stats = stats,
            history = history
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = MainUiState()
    )

    private fun computeStats(downloads: List<VideoDownloadEntity>): DashboardStats {
        if (downloads.isEmpty()) return DashboardStats()
        val active = downloads.count {
            it.downloadStatus == DownloadStatus.DOWNLOADING || it.downloadStatus == DownloadStatus.MERGING
        }
        val queued = downloads.count { it.downloadStatus == DownloadStatus.QUEUED }
        val completed = downloads.count { it.downloadStatus == DownloadStatus.COMPLETED }
        val failedOrPaused = downloads.count {
            it.downloadStatus == DownloadStatus.FAILED || it.downloadStatus == DownloadStatus.PAUSED
        }
        val totalSpeed = downloads
            .filter { it.downloadStatus == DownloadStatus.DOWNLOADING }
            .sumOf { it.speedBytesPerSec }
        val totalDownloaded = downloads.sumOf { it.downloadedBytes }
        val avgProgress = downloads.map { it.progressFraction }.average().toFloat().coerceIn(0f, 1f)

        return DashboardStats(
            totalCount = downloads.size,
            activeCount = active,
            queuedCount = queued,
            completedCount = completed,
            failedOrPausedCount = failedOrPaused,
            aggregateSpeedBytesPerSec = totalSpeed,
            overallProgress = avgProgress,
            totalDownloadedBytes = totalDownloaded
        )
    }

    fun selectTab(tab: AppTab) {
        selectedTab.value = tab
    }

    fun updateUrlInput(value: String) {
        urlInput.value = value
        coordinator.clearScraperNotice()
    }

    fun updateRequestedCount(count: Int) {
        val clamped = count.coerceIn(1, 50)
        requestedCount.value = clamped
        viewModelScope.launch { prefs.updateDefaultVideoCount(clamped) }
    }

    fun setPreferHd(preferHd: Boolean) {
        viewModelScope.launch { prefs.updatePreferHd(preferHd) }
    }

    fun setSegmentsPerFile(segments: Int) {
        viewModelScope.launch { prefs.updateSegmentsPerFile(segments) }
    }

    fun setConcurrentDownloads(concurrent: Int) {
        viewModelScope.launch { prefs.updateConcurrentDownloads(concurrent) }
    }

    fun setDashboardFilter(filter: DashboardFilter) {
        dashboardFilter.value = filter
    }

    fun startScrapeAndDownload() {
        val raw = urlInput.value.trim()
        if (raw.isBlank()) return
        val settings = uiState.value.settings
        coordinator.scrapeAndQueue(
            rawUrl = raw,
            requestedCount = requestedCount.value,
            preferHd = settings.preferHd
        )
    }

    fun openInLiveBrowser(customUrl: String? = null) {
        val target = customUrl ?: FacebookVideoExtractor.normalizeFacebookUrl(urlInput.value)
            ?.let { FacebookVideoExtractor.toVideosTabUrl(it) }
            ?: "https://www.facebook.com/"
        liveBrowserUrl.value = target
        coordinator.clearScraperNotice()
        selectedTab.value = AppTab.LIVE_PAGE
    }

    fun queueCapturedFromBrowser(
        pageUrl: String,
        pageName: String,
        captured: List<ScrapedVideoItem>
    ) {
        val settings = uiState.value.settings
        coordinator.queueFromLiveBrowser(
            pageUrl = pageUrl,
            pageName = pageName,
            items = captured,
            requestedCount = requestedCount.value,
            preferHd = settings.preferHd
        )
        selectedTab.value = AppTab.DASHBOARD
    }

    fun applyIncomingSharedUrl(sharedText: String) {
        val urlRegex = Regex("""https?://\S+""")
        val matched = urlRegex.find(sharedText)?.value ?: sharedText
        urlInput.value = matched
        selectedTab.value = AppTab.SCRAPER
    }

    fun pauseDownload(id: String) = coordinator.pauseDownload(id)
    fun resumeOrRetryDownload(id: String) = coordinator.resumeOrRetryDownload(id)
    fun cancelAndDelete(id: String) = coordinator.cancelAndDelete(id)
    fun pauseAll() = coordinator.pauseAll()
    fun resumeAndRetryAll() = coordinator.resumeAndRetryAll()
    fun clearCompleted() = coordinator.clearCompleted()
}
