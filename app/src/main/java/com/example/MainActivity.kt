package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.AppTab
import com.example.ui.MainUiState
import com.example.ui.MainViewModel
import com.example.ui.screens.DashboardScreen
import com.example.ui.screens.LiveBrowserScreen
import com.example.ui.screens.ScraperScreen
import com.example.ui.theme.VidHarvestTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingShareIntent(intent)

        setContent {
            VidHarvestTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                RequestRuntimePermissionsIfNeeded()
                VidHarvestAppShell(
                    uiState = uiState,
                    viewModel = viewModel
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let { sharedText ->
                viewModel.applyIncomingSharedUrl(sharedText)
            }
        }
    }
}

@Composable
private fun RequestRuntimePermissionsIfNeeded() {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    LaunchedEffect(Unit) {
        val missing = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                missing += Manifest.permission.POST_NOTIFICATIONS
            }
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                missing += Manifest.permission.WRITE_EXTERNAL_STORAGE
            }
        }
        if (missing.isNotEmpty()) {
            launcher.launch(missing.toTypedArray())
        }
    }
}

@Composable
private fun VidHarvestAppShell(
    uiState: MainUiState,
    viewModel: MainViewModel
) {
    if (uiState.selectedTab == AppTab.DASHBOARD) {
        BackHandler {
            viewModel.selectTab(AppTab.SCRAPER)
        }
    }

    val activeBadgeCount = uiState.stats.activeCount + uiState.stats.queuedCount

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                if (!useRail) {
                    NavigationBar {
                        AppTab.entries.forEach { tab ->
                            val selected = uiState.selectedTab == tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(tab) },
                                icon = {
                                    TabIcon(
                                        tab = tab,
                                        selected = selected,
                                        badgeCount = activeBadgeCount
                                    )
                                },
                                label = { Text(tabLabel(tab)) },
                                modifier = Modifier.testTag("nav_${tab.name.lowercase()}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail {
                        AppTab.entries.forEach { tab ->
                            val selected = uiState.selectedTab == tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(tab) },
                                icon = {
                                    TabIcon(
                                        tab = tab,
                                        selected = selected,
                                        badgeCount = activeBadgeCount
                                    )
                                },
                                label = { Text(tabLabel(tab)) },
                                modifier = Modifier.testTag("nav_${tab.name.lowercase()}")
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    when (uiState.selectedTab) {
                        AppTab.SCRAPER -> {
                            ScraperScreen(
                                uiState = uiState,
                                onUrlChanged = viewModel::updateUrlInput,
                                onCountChanged = viewModel::updateRequestedCount,
                                onPreferHdChanged = viewModel::setPreferHd,
                                onSegmentsChanged = viewModel::setSegmentsPerFile,
                                onConcurrentChanged = viewModel::setConcurrentDownloads,
                                onStartScrape = viewModel::startScrapeAndDownload,
                                onOpenLiveBrowser = viewModel::openInLiveBrowser,
                                onViewDashboard = { viewModel.selectTab(AppTab.DASHBOARD) }
                            )
                        }

                        AppTab.DASHBOARD -> {
                            DashboardScreen(
                                uiState = uiState,
                                onSelectFilter = viewModel::setDashboardFilter,
                                onPauseItem = viewModel::pauseDownload,
                                onResumeOrRetryItem = viewModel::resumeOrRetryDownload,
                                onDeleteItem = viewModel::cancelAndDelete,
                                onPauseAll = viewModel::pauseAll,
                                onResumeAll = viewModel::resumeAndRetryAll,
                                onClearCompleted = viewModel::clearCompleted,
                                onGoToScraper = { viewModel.selectTab(AppTab.SCRAPER) }
                            )
                        }

                        AppTab.LIVE_PAGE -> {
                            LiveBrowserScreen(
                                initialUrl = uiState.liveBrowserUrl,
                                requestedCount = uiState.requestedCount,
                                onCaptureAndDownload = viewModel::queueCapturedFromBrowser,
                                onBackToScraper = { viewModel.selectTab(AppTab.SCRAPER) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TabIcon(
    tab: AppTab,
    selected: Boolean,
    badgeCount: Int
) {
    val icon = when (tab) {
        AppTab.SCRAPER -> if (selected) Icons.Filled.Download else Icons.Outlined.Download
        AppTab.DASHBOARD -> if (selected) Icons.Filled.Dashboard else Icons.Outlined.Dashboard
        AppTab.LIVE_PAGE -> if (selected) Icons.Filled.Language else Icons.Outlined.Language
    }

    if (tab == AppTab.DASHBOARD && badgeCount > 0) {
        BadgedBox(
            badge = {
                Badge {
                    Text(text = badgeCount.toString())
                }
            }
        ) {
            Icon(imageVector = icon, contentDescription = tabLabel(tab))
        }
    } else {
        Icon(imageVector = icon, contentDescription = tabLabel(tab))
    }
}

@Composable
private fun tabLabel(tab: AppTab): String {
    return when (tab) {
        AppTab.SCRAPER -> stringResource(R.string.nav_scraper)
        AppTab.DASHBOARD -> stringResource(R.string.nav_dashboard)
        AppTab.LIVE_PAGE -> stringResource(R.string.nav_browser)
    }
}
