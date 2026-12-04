package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "vidharvest_prefs")

data class DownloaderSettings(
    val preferHd: Boolean = true,
    val concurrentDownloads: Int = 3,
    val segmentsPerFile: Int = 4,
    val defaultVideoCount: Int = 10
)

class PreferencesRepository(private val context: Context) {
    private object Keys {
        val PREFER_HD = booleanPreferencesKey("prefer_hd")
        val CONCURRENT_DOWNLOADS = intPreferencesKey("concurrent_downloads")
        val SEGMENTS_PER_FILE = intPreferencesKey("segments_per_file")
        val DEFAULT_VIDEO_COUNT = intPreferencesKey("default_video_count")
    }

    val settingsFlow: Flow<DownloaderSettings> = context.dataStore.data.map { prefs ->
        DownloaderSettings(
            preferHd = prefs[Keys.PREFER_HD] ?: true,
            concurrentDownloads = (prefs[Keys.CONCURRENT_DOWNLOADS] ?: 3).coerceIn(1, 5),
            segmentsPerFile = (prefs[Keys.SEGMENTS_PER_FILE] ?: 4).coerceIn(1, 6),
            defaultVideoCount = (prefs[Keys.DEFAULT_VIDEO_COUNT] ?: 10).coerceIn(1, 50)
        )
    }

    suspend fun updatePreferHd(preferHd: Boolean) {
        context.dataStore.edit { it[Keys.PREFER_HD] = preferHd }
    }

    suspend fun updateConcurrentDownloads(count: Int) {
        context.dataStore.edit { it[Keys.CONCURRENT_DOWNLOADS] = count.coerceIn(1, 5) }
    }

    suspend fun updateSegmentsPerFile(segments: Int) {
        context.dataStore.edit { it[Keys.SEGMENTS_PER_FILE] = segments.coerceIn(1, 6) }
    }

    suspend fun updateDefaultVideoCount(count: Int) {
        context.dataStore.edit { it[Keys.DEFAULT_VIDEO_COUNT] = count.coerceIn(1, 50) }
    }
}
