package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

enum class DownloadStatus {
    QUEUED,
    DOWNLOADING,
    MERGING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELED
}

@Entity(tableName = "video_downloads")
data class VideoDownloadEntity(
    @PrimaryKey val id: String,
    val sourcePageUrl: String,
    val sourcePageTitle: String,
    val postUrl: String,
    val videoStreamUrl: String,
    val hdStreamUrl: String? = null,
    val sdStreamUrl: String? = null,
    val thumbnailUrl: String? = null,
    val title: String,
    val qualityLabel: String = "HD",
    val fileName: String,
    val status: String = DownloadStatus.QUEUED.name,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val parallelSegments: Int = 1,
    val mediaStoreUri: String? = null,
    val errorMessage: String? = null,
    val orderIndex: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null
) {
    val downloadStatus: DownloadStatus
        get() = runCatching { DownloadStatus.valueOf(status) }.getOrDefault(DownloadStatus.QUEUED)

    val progressFraction: Float
        get() = when {
            downloadStatus == DownloadStatus.COMPLETED -> 1f
            totalBytes > 0L -> (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
}

@Entity(tableName = "scrape_history")
data class ScrapeHistoryEntity(
    @PrimaryKey val url: String,
    val pageName: String,
    val requestedCount: Int,
    val foundCount: Int,
    val lastScrapedAt: Long = System.currentTimeMillis()
)
