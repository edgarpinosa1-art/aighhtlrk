package com.example

import android.app.Application
import com.example.data.PreferencesRepository
import com.example.data.local.AppDatabase
import com.example.download.DownloadCoordinator

class VidHarvestApp : Application() {
    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }
    val preferencesRepository: PreferencesRepository by lazy { PreferencesRepository(this) }
    val downloadCoordinator: DownloadCoordinator by lazy {
        DownloadCoordinator(
            context = this,
            dao = database.downloadDao(),
            prefs = preferencesRepository
        )
    }
}
