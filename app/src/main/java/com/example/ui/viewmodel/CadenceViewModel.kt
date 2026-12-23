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
import com.example.service.TimerNotificationHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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

    // Live remaining milliseconds computed purely from monotonic system timestamp while running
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

        // Reactive UI tick purely derived from absolute phaseEndElapsedRealtimeMs
        viewModelScope.launch {
            while (isActive) {
                val cur = timerState.value
                val nowElapsed = SystemClock.elapsedRealtime()
                val remaining = when (cur.phase) {
                    TimerPhase.WORK, TimerPhase.REST -> (cur.phaseEndElapsedRealtimeMs - nowElapsed).coerceAtLeast(0L)
                    TimerPhase.PAUSED -> cur.remainingMsWhenPaused.coerceAtLeast(0L)
                    TimerPhase.COMPLETED -> 0L
                    TimerPhase.IDLE -> _setupDraft.value.safeWorkDurationMs
                }
                _displayRemainingMs.value = remaining

                // Safety net in case UI is open right at phase boundary before AlarmManager broadcast arrives
                if (cur.isRunning && remaining == 0L) {
                    timerController.handlePhaseTimeout()
                }
                delay(if (cur.isRunning) 120L else 300L)
            }
        }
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
    }

    fun updateAlarmConfig(config: AlarmConfig) {
        viewModelScope.launch { repository.saveAlarmConfig(config) }
    }

    fun attachCustomAudio(level: AlarmLevel, uri: Uri) {
        val ctx = getApplication<Application>()
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val displayName = resolveDisplayName(uri) ?: "Custom Audio"
        val current = settings.value.alarms.forLevel(level)
        updateAlarmConfig(
            current.copy(
                soundEnabled = true,
                customAudioUri = uri.toString(),
                customAudioName = displayName
            )
        )
    }

    fun clearCustomAudio(level: AlarmLevel) {
        val current = settings.value.alarms.forLevel(level)
        updateAlarmConfig(
            current.copy(customAudioUri = null, customAudioName = null)
        )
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
