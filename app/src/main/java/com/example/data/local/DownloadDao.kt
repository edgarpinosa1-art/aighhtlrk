package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadDao {
    @Query("SELECT * FROM video_downloads ORDER BY createdAt DESC, orderIndex ASC")
    fun observeAllDownloads(): Flow<List<VideoDownloadEntity>>

    @Query("SELECT * FROM video_downloads WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): VideoDownloadEntity?

    @Query("SELECT * FROM video_downloads WHERE status IN (:statuses) ORDER BY createdAt ASC, orderIndex ASC")
    suspend fun getByStatuses(statuses: List<String>): List<VideoDownloadEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<VideoDownloadEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: VideoDownloadEntity)

    @Query(
        "UPDATE video_downloads SET status = :status, downloadedBytes = :downloadedBytes, " +
            "totalBytes = :totalBytes, speedBytesPerSec = :speedBytesPerSec, " +
            "parallelSegments = :parallelSegments, errorMessage = :errorMessage WHERE id = :id"
    )
    suspend fun updateProgress(
        id: String,
        status: String,
        downloadedBytes: Long,
        totalBytes: Long,
        speedBytesPerSec: Long,
        parallelSegments: Int,
        errorMessage: String? = null
    )

    @Query(
        "UPDATE video_downloads SET status = :status, downloadedBytes = :totalBytes, " +
            "totalBytes = :totalBytes, speedBytesPerSec = 0, mediaStoreUri = :mediaStoreUri, " +
            "errorMessage = NULL, completedAt = :completedAt WHERE id = :id"
    )
    suspend fun markCompleted(
        id: String,
        status: String = DownloadStatus.COMPLETED.name,
        totalBytes: Long,
        mediaStoreUri: String,
        completedAt: Long = System.currentTimeMillis()
    )

    @Query("UPDATE video_downloads SET status = :status, speedBytesPerSec = 0, errorMessage = :errorMessage WHERE id = :id")
    suspend fun updateStatus(id: String, status: String, errorMessage: String? = null)

    @Query("UPDATE video_downloads SET status = 'QUEUED', errorMessage = NULL WHERE status IN ('FAILED', 'PAUSED', 'CANCELED')")
    suspend fun requeuePausedAndFailed()

    @Query("UPDATE video_downloads SET status = 'PAUSED', speedBytesPerSec = 0 WHERE status IN ('QUEUED', 'DOWNLOADING', 'MERGING')")
    suspend fun pauseAllActive()

    @Query("DELETE FROM video_downloads WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM video_downloads WHERE status IN ('COMPLETED', 'CANCELED')")
    suspend fun clearCompletedAndCanceled()

    @Query("SELECT * FROM scrape_history ORDER BY lastScrapedAt DESC LIMIT 12")
    fun observeHistory(): Flow<List<ScrapeHistoryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHistory(item: ScrapeHistoryEntity)
}
