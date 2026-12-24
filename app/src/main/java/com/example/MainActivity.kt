package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.components.ActiveAlarmBannerOverlay
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.TimerScreen
import com.example.ui.theme.CadenceTheme
import com.example.ui.viewmodel.CadenceViewModel

private enum class CadenceDestination(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
) {
    TIMER("Timer", Icons.Filled.Timer, Icons.Outlined.Timer, "nav_timer"),
    LIBRARY("Library", Icons.Filled.Bookmarks, Icons.Outlined.Bookmarks, "nav_library"),
    SETTINGS("Settings", Icons.Filled.Tune, Icons.Outlined.Tune, "nav_settings")
}

class MainActivity : ComponentActivity() {

    private val viewModel: CadenceViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = android.media.AudioManager.STREAM_ALARM
        enableEdgeToEdge()

        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            val audioStatus by viewModel.audioStatus.collectAsStateWithLifecycle()

            LaunchedEffect(audioStatus.activeStreamType) {
                volumeControlStream = audioStatus.activeStreamType
            }

            LaunchedEffect(settings.keepScreenAwake) {
                if (settings.keepScreenAwake) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            CadenceTheme(themeMode = settings.themeMode) {
                CadenceRootScreen(viewModel = viewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onForegroundResume()
    }
}

@Composable
private fun CadenceRootScreen(viewModel: CadenceViewModel) {
    val context = LocalContext.current
    val timerState by viewModel.timerState.collectAsStateWithLifecycle()
    val setupDraft by viewModel.setupDraft.collectAsStateWithLifecycle()
    val remainingMs by viewModel.displayRemainingMs.collectAsStateWithLifecycle()
    val activeBanner by viewModel.activeAlarmBanner.collectAsStateWithLifecycle()
    val previewingLevel by viewModel.previewingLevel.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val presets by viewModel.presets.collectAsStateWithLifecycle()
    val history by viewModel.history.collectAsStateWithLifecycle()
    val lastConfig by viewModel.lastConfig.collectAsStateWithLifecycle()
    val reliability by viewModel.reliabilityStatus.collectAsStateWithLifecycle()
    val audioStatus by viewModel.audioStatus.collectAsStateWithLifecycle()

    var currentTab by rememberSaveable { mutableStateOf(CadenceDestination.TIMER) }
    var askedNotifOnce by remember { mutableStateOf(false) }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshReliabilityStatus()
    }

    fun requestNotificationsIfNeeded() {
        if (!askedNotifOnce && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                askedNotifOnce = true
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    // Ensure secondary tabs navigate cleanly back to Timer screen on system Back press
    if (currentTab != CadenceDestination.TIMER) {
        BackHandler { currentTab = CadenceDestination.TIMER }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isWideScreen = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                if (!isWideScreen) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        tonalElevation = 0.dp,
                        windowInsets = WindowInsets.navigationBars
                    ) {
                        CadenceDestination.entries.forEach { dest ->
                            val selected = currentTab == dest
                            NavigationBarItem(
                                selected = selected,
                                onClick = { currentTab = dest },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = dest.label
                                    )
                                },
                                label = { Text(dest.label) },
                                modifier = Modifier.testTag(dest.testTag)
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
                if (isWideScreen) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars)
                    ) {
                        CadenceDestination.entries.forEach { dest ->
                            val selected = currentTab == dest
                            NavigationRailItem(
                                selected = selected,
                                onClick = { currentTab = dest },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = dest.label
                                    )
                                },
                                label = { Text(dest.label) },
                                modifier = Modifier.testTag(dest.testTag)
                            )
                        }
                    }
                }

                Column(modifier = Modifier.weight(1f).fillMaxSize()) {
                    // Persistent non-blocking alarm banner decoupled from active timer controls
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        ActiveAlarmBannerOverlay(
                            banner = activeBanner,
                            onDismiss = { viewModel.dismissAlarm() },
                            onSnooze = { viewModel.snoozeAlarm() }
                        )
                    }

                    when (currentTab) {
                        CadenceDestination.TIMER -> TimerScreen(
                            timerState = timerState,
                            setupDraft = setupDraft,
                            remainingMs = remainingMs,
                            onSelectMode = viewModel::setDraftMode,
                            onWorkDurationChange = viewModel::setDraftWorkDuration,
                            onRestDurationChange = viewModel::setDraftRestDuration,
                            onRepetitionsChange = viewModel::setDraftRepetitions,
                            onUnlimitedChange = viewModel::setDraftUnlimited,
                            onStartFromDraft = {
                                requestNotificationsIfNeeded()
                                viewModel.startFromDraft()
                            },
                            onTogglePauseResume = viewModel::togglePauseResume,
                            onSkipPhase = viewModel::skipCurrentPhase,
                            onAdjustTime = viewModel::adjustRunningTime,
                            onStop = viewModel::stopTimer,
                            onQuickRestart = {
                                requestNotificationsIfNeeded()
                                viewModel.quickRestartLast()
                            },
                            onDismissSummary = viewModel::dismissCompletedSummary,
                            onSavePreset = { name, cfg -> viewModel.savePreset(name, cfg) }
                        )

                        CadenceDestination.LIBRARY -> LibraryScreen(
                            lastConfig = lastConfig,
                            currentDraft = setupDraft,
                            presets = presets,
                            history = history,
                            onStartConfig = { cfg, presetId ->
                                requestNotificationsIfNeeded()
                                viewModel.startConfig(cfg, presetId)
                                currentTab = CadenceDestination.TIMER
                            },
                            onQuickRestart = {
                                requestNotificationsIfNeeded()
                                viewModel.quickRestartLast()
                                currentTab = CadenceDestination.TIMER
                            },
                            onSavePreset = viewModel::savePreset,
                            onDeletePreset = viewModel::deletePreset,
                            onDeleteHistoryItem = viewModel::deleteHistoryItem,
                            onClearHistory = viewModel::clearHistory
                        )

                        CadenceDestination.SETTINGS -> SettingsScreen(
                            settings = settings,
                            previewingLevel = previewingLevel,
                            reliabilityStatus = reliability,
                            audioStatus = audioStatus,
                            onThemeModeChange = viewModel::setThemeMode,
                            onKeepScreenAwakeChange = viewModel::setKeepScreenAwake,
                            onRespectDndChange = viewModel::setRespectDoNotDisturb,
                            onUpdateAlarmConfig = viewModel::updateAlarmConfig,
                            onAttachCustomAudio = viewModel::attachCustomAudio,
                            onClearCustomAudio = viewModel::clearCustomAudio,
                            onPreviewAlarm = viewModel::previewAlarm,
                            onTestAudio = viewModel::testAudioOutput,
                            onRaiseAudioVolume = viewModel::raiseAudioVolume,
                            onRefreshReliability = viewModel::refreshReliabilityStatus
                        )
                    }
                }
            }
        }
    }
}
