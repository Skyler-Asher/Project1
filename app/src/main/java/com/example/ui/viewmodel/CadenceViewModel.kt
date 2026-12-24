package com.example.ui.viewmodel

import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.CadenceApp
import com.example.data.local.SessionHistoryEntity
import com.example.data.local.TimerPresetEntity
import com.example.domain.ActiveAlarmBanner
import com.example.domain.ActiveTimerState
import com.example.domain.AlarmConfig
import com.example.domain.AlarmLevel
import com.example.domain.AppSettings
import com.example.domain.ThemeMode
import com.example.domain.TimerConfig
import com.example.domain.TimerMode
import com.example.domain.TimerPhase
import com.example.engine.AudioPlaybackStatus
import com.example.service.TimerNotificationHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ReliabilityStatus(
    val notificationsEnabled: Boolean = true,
    val exactAlarmsAllowed: Boolean = true,
    val batteryUnrestricted: Boolean = false,
    val dndActive: Boolean = false
)

class CadenceViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as CadenceApp
    private val repository = app.repository
    private val timerController = app.timerController
    private val alarmAudio = app.alarmAudio
    private val alarmScheduler = app.alarmScheduler

    val timerState: StateFlow<ActiveTimerState> = timerController.state
    val activeAlarmBanner: StateFlow<ActiveAlarmBanner?> = alarmAudio.activeBanner
    val previewingLevel: StateFlow<AlarmLevel?> = alarmAudio.previewingLevel
    val audioStatus: StateFlow<AudioPlaybackStatus> = alarmAudio.audioStatus

    val settings: StateFlow<AppSettings> = repository.settings.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AppSettings()
    )

    val presets: StateFlow<List<TimerPresetEntity>> = repository.presets.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val history: StateFlow<List<SessionHistoryEntity>> = repository.history.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val lastConfig: StateFlow<TimerConfig> = repository.lastConfig.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = TimerConfig()
    )

    // Setup draft defaults directly to Repeating timer (15m cycle, x1 rep, 1m rest)
    private val _setupDraft = MutableStateFlow(TimerConfig())
    val setupDraft: StateFlow<TimerConfig> = _setupDraft.asStateFlow()

    // Live remaining milliseconds derived from absolute monotonic timestamps while running
    private val _displayRemainingMs = MutableStateFlow(15L * 60L * 1000L)
    val displayRemainingMs: StateFlow<Long> = _displayRemainingMs.asStateFlow()

    private val _reliabilityStatus = MutableStateFlow(ReliabilityStatus())
    val reliabilityStatus: StateFlow<ReliabilityStatus> = _reliabilityStatus.asStateFlow()

    private var draftInitialized = false

    init {
        viewModelScope.launch {
            timerController.ensureHydrated()
            val savedConfig = repository.getLastConfigOnce()
            if (!draftInitialized) {
                draftInitialized = true
                _setupDraft.value = savedConfig
            }
            refreshReliabilityStatus()
        }

        // Reactive UI display projection: runs zero loops while IDLE, PAUSED, or COMPLETED.
        // While running, computes remaining strictly from phaseEndElapsedRealtimeMs.
        viewModelScope.launch {
            combine(timerState, _setupDraft) { cur, draft -> cur to draft }
                .collectLatest { (cur, draft) ->
                    when (cur.phase) {
                        TimerPhase.WORK, TimerPhase.REST -> {
                            while (isActive) {
                                val remaining = cur.remainingMs(SystemClock.elapsedRealtime())
                                _displayRemainingMs.value = remaining
                                if (remaining == 0L) {
                                    timerController.onPhaseBoundaryReached(expectedSequence = cur.phaseSequence)
                                    break
                                }
                                // Align tick cleanly with displayed countdown cadence without drift
                                val msUntilNextTick = ((remaining % 100L).takeIf { it > 0L } ?: 100L)
                                    .coerceAtMost(120L)
                                delay(msUntilNextTick)
                            }
                        }
                        TimerPhase.PAUSED -> {
                            _displayRemainingMs.value = cur.remainingMsWhenPaused.coerceAtLeast(0L)
                        }
                        TimerPhase.COMPLETED -> {
                            _displayRemainingMs.value = 0L
                        }
                        TimerPhase.IDLE -> {
                            _displayRemainingMs.value = draft.safeWorkDurationMs
                        }
                    }
                }
        }
    }

    fun onForegroundResume() {
        timerController.syncNow()
        refreshReliabilityStatus()
    }

    fun refreshReliabilityStatus() {
        val ctx = getApplication<Application>()
        val notifOk = TimerNotificationHelper.canPostNotifications(ctx)
        val exactOk = alarmScheduler.canScheduleExactAlarms()
        val pm = ctx.getSystemService(PowerManager::class.java)
        val batteryOk = pm?.isIgnoringBatteryOptimizations(ctx.packageName) ?: false
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val dnd = nm != null && nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        _reliabilityStatus.value = ReliabilityStatus(
            notificationsEnabled = notifOk,
            exactAlarmsAllowed = exactOk,
            batteryUnrestricted = batteryOk,
            dndActive = dnd
        )
        alarmAudio.refreshAudioStatus(respectDnd = settings.value.alarms.respectDoNotDisturb)
    }

    // --- Draft Configuration ---
    fun setDraftMode(mode: TimerMode) {
        _setupDraft.value = _setupDraft.value.copy(mode = mode)
    }

    fun setDraftWorkDuration(durationMs: Long) {
        val safe = durationMs.coerceAtLeast(1000L)
        _setupDraft.value = _setupDraft.value.copy(workDurationMs = safe)
        if (timerState.value.phase == TimerPhase.IDLE) {
            _displayRemainingMs.value = safe
        }
    }

    fun setDraftRestDuration(durationMs: Long) {
        _setupDraft.value = _setupDraft.value.copy(restDurationMs = durationMs.coerceAtLeast(0L))
    }

    fun setDraftRepetitions(reps: Int) {
        _setupDraft.value = _setupDraft.value.copy(repetitions = reps.coerceIn(1, 999))
    }

    fun setDraftUnlimited(unlimited: Boolean) {
        _setupDraft.value = _setupDraft.value.copy(isUnlimited = unlimited)
    }

    fun loadConfigIntoDraft(config: TimerConfig) {
        _setupDraft.value = config
        if (timerState.value.phase == TimerPhase.IDLE) {
            _displayRemainingMs.value = config.safeWorkDurationMs
        }
    }

    // --- Timer Transport Actions ---
    fun startFromDraft() {
        timerController.startTimer(_setupDraft.value)
    }

    fun startConfig(config: TimerConfig, presetId: Long? = null) {
        _setupDraft.value = config
        timerController.startTimer(config, presetId)
    }

    fun quickRestartLast() {
        viewModelScope.launch {
            val cfg = repository.getLastConfigOnce()
            _setupDraft.value = cfg
            timerController.startTimer(cfg)
        }
    }

    fun togglePauseResume() = timerController.togglePauseResume()
    fun skipCurrentPhase() = timerController.skipCurrentPhase()
    fun adjustRunningTime(deltaMs: Long) = timerController.adjustTime(deltaMs)
    fun stopTimer() = timerController.stopAndReset(recordPartialHistory = true)
    fun dismissCompletedSummary() = timerController.dismissCompletedSummary()

    // --- Alarm Actions (decoupled from timer state) ---
    fun dismissAlarm() = timerController.dismissAlarmOnly()
    fun snoozeAlarm() = timerController.snoozeSessionAlarm()
    fun previewAlarm(config: AlarmConfig) = alarmAudio.previewSound(config)
    fun stopPreview() = alarmAudio.stopPreview()
    fun testAudioOutput() = alarmAudio.playTestTone()
    fun raiseAudioVolume() = alarmAudio.raiseMutedStreamsToAudible(
        respectDnd = settings.value.alarms.respectDoNotDisturb
    )

    // --- Presets & History ---
    fun savePreset(name: String, config: TimerConfig, existingId: Long = 0L) {
        val cleanName = name.trim().ifBlank {
            if (config.mode == TimerMode.REPEATING) "Interval Preset" else "Timer Preset"
        }
        viewModelScope.launch {
            repository.upsertPreset(
                TimerPresetEntity(
                    id = existingId,
                    name = cleanName,
                    mode = config.mode.name,
                    workDurationMs = config.safeWorkDurationMs,
                    restDurationMs = if (config.mode == TimerMode.REPEATING) config.safeRestDurationMs else 0L,
                    repetitions = config.safeRepetitions,
                    isUnlimited = config.mode == TimerMode.REPEATING && config.isUnlimited,
                    lastUsedEpochMs = System.currentTimeMillis()
                )
            )
        }
    }

    fun deletePreset(id: Long) {
        viewModelScope.launch { repository.deletePreset(id) }
    }

    fun deleteHistoryItem(id: Long) {
        viewModelScope.launch { repository.deleteHistoryItem(id) }
    }

    fun clearHistory() {
        viewModelScope.launch { repository.clearHistory() }
    }

    // --- Settings & Three-Level Alarm Config ---
    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { repository.setThemeMode(mode) }
    }

    fun setKeepScreenAwake(enabled: Boolean) {
        viewModelScope.launch { repository.setKeepScreenAwake(enabled) }
    }

    fun setRespectDoNotDisturb(enabled: Boolean) {
        viewModelScope.launch { repository.setRespectDoNotDisturb(enabled) }
        alarmAudio.refreshAudioStatus(respectDnd = enabled)
    }

    fun updateAlarmConfig(config: AlarmConfig) {
        viewModelScope.launch { repository.saveAlarmConfig(config) }
    }

    fun attachCustomAudio(level: AlarmLevel, uri: Uri) {
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val result = withContext(Dispatchers.IO) {
                val resolver = ctx.contentResolver
                val permError = try {
                    resolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                    null
                } catch (e: SecurityException) {
                    "Permission could not be persisted for selected audio file"
                } catch (e: Exception) {
                    "Unable to access selected audio file: ${e.message}"
                }
                if (permError != null) {
                    return@withContext Result.failure<String>(IllegalStateException(permError))
                }

                val hasPersistedRead = runCatching {
                    resolver.persistedUriPermissions.any { perm ->
                        perm.uri == uri && perm.isReadPermission
                    }
                }.getOrDefault(false)
                if (!hasPersistedRead) {
                    return@withContext Result.failure<String>(
                        IllegalStateException("Selected provider does not grant persistent read access")
                    )
                }

                val readable = runCatching {
                    resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        afd.length != 0L
                    } ?: resolver.openInputStream(uri)?.use { stream ->
                        stream.read() >= 0
                    } ?: false
                }.getOrDefault(false)
                if (!readable) {
                    runCatching {
                        resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    return@withContext Result.failure<String>(
                        IllegalStateException("Selected audio file could not be read")
                    )
                }

                val displayName = resolveDisplayName(uri) ?: "Custom Audio"
                Result.success(displayName)
            }

            result.onFailure { err ->
                alarmAudio.reportCustomAudioError(err.message ?: "Custom audio could not be attached")
            }.onSuccess { displayName ->
                val currentSettings = repository.getSettingsOnce()
                val current = currentSettings.alarms.forLevel(level)
                val previousUri = current.customAudioUri
                val updatedSettings = currentSettings.alarms.update(
                    current.copy(
                        soundEnabled = true,
                        customAudioUri = uri.toString(),
                        customAudioName = displayName
                    )
                )
                repository.saveAlarmConfig(updatedSettings.forLevel(level))
                releaseUnusedPersistedUri(previousUri, updatedSettings)
            }
        }
    }

    fun clearCustomAudio(level: AlarmLevel) {
        viewModelScope.launch {
            val currentSettings = repository.getSettingsOnce()
            val current = currentSettings.alarms.forLevel(level)
            val previousUri = current.customAudioUri
            val updated = current.copy(customAudioUri = null, customAudioName = null)
            val updatedSettings = currentSettings.alarms.update(updated)
            repository.saveAlarmConfig(updated)
            releaseUnusedPersistedUri(previousUri, updatedSettings)
        }
    }

    private fun releaseUnusedPersistedUri(
        candidateUriString: String?,
        updatedSettings: com.example.domain.ThreeLevelAlarmSettings
    ) {
        if (candidateUriString.isNullOrBlank()) return
        val stillUsed = AlarmLevel.entries.any { lvl ->
            updatedSettings.forLevel(lvl).customAudioUri == candidateUriString
        }
        if (stillUsed) return
        val ctx = getApplication<Application>()
        runCatching {
            ctx.contentResolver.releasePersistableUriPermission(
                Uri.parse(candidateUriString),
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            val resolver = getApplication<Application>().contentResolver
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx)?.substringBeforeLast(".") else null
                } else null
            }
        }.getOrNull()
    }

    override fun onCleared() {
        alarmAudio.stopPreview()
        super.onCleared()
    }
}
