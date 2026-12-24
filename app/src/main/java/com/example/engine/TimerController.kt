package com.example.engine

import android.content.Context
import android.util.Log
import com.example.data.local.SessionHistoryEntity
import com.example.data.repository.CadenceRepository
import com.example.domain.ActiveTimerState
import com.example.domain.AlarmLevel
import com.example.domain.TimerConfig
import com.example.domain.TimerMode
import com.example.domain.TimerPhase
import com.example.service.TimerForegroundService
import com.example.widget.CadenceAppWidget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Timestamp-accurate coordinator owning active timer persistence, alarm scheduling,
 * recovery, and alert dispatch. Delegates lifecycle math to [StandardCountdownEngine]
 * and [RepeatingSessionEngine] so standard and repeating timers remain independent.
 */
class TimerController(
    context: Context,
    private val repository: CadenceRepository,
    val alarmAudio: AlarmAudioController,
    val alarmScheduler: ExactAlarmScheduler,
    val alertCoordinator: AlertCoordinator = AlertCoordinator(context, alarmAudio),
    private val timeProvider: TimeProvider = SystemTimeProvider(),
    private val standardEngine: StandardCountdownEngine = StandardCountdownEngine(),
    private val repeatingEngine: RepeatingSessionEngine = RepeatingSessionEngine(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    private val appContext = context.applicationContext
    private val mutex = Mutex()

    private val _state = MutableStateFlow(ActiveTimerState())
    val state: StateFlow<ActiveTimerState> = _state.asStateFlow()

    @Volatile
    private var hydrated = false

    init {
        alarmAudio.setPlaybackActiveListener { active ->
            if (!active) {
                scope.launch {
                    mutex.withLock {
                        if (!_state.value.isActiveOrPaused && !alarmAudio.isPlaybackActiveOrPending()) {
                            stopForegroundServiceSafe()
                        }
                    }
                }
            }
        }
        scope.launch {
            ensureHydrated()
        }
    }

    suspend fun ensureHydrated() {
        mutex.withLock {
            if (hydrated) return@withLock
            hydrated = true
            val saved = runStorageOp("Failed to load saved timer state") {
                repository.getActiveStateOnce()
            }
            if (saved != null) {
                _state.value = saved
                when {
                    saved.isRunning -> recoverRunningStateLocked(saved, isAfterReboot = false)
                    saved.isSnoozeActive -> recoverSnoozeLocked(saved, isAfterReboot = false)
                }
            }
            refreshWidgetsSafe(_state.value)
        }
    }

    fun startTimer(config: TimerConfig, presetId: Long? = null) {
        scope.launch { startTimerNow(config, presetId) }
    }

    suspend fun startTimerNow(config: TimerConfig, presetId: Long? = null) {
        mutex.withLock {
            ensureHydratedUnsafe()
            startTimerLocked(config, presetId)
        }
    }

    private suspend fun startTimerLocked(config: TimerConfig, presetId: Long? = null) {
        alertCoordinator.clearAllAlertsNow()
        alarmScheduler.cancelAll()

        val nowElapsed = timeProvider.elapsedRealtimeMs()
        val nowEpoch = timeProvider.currentTimeEpochMs()
        val cur = _state.value
        val outcome = if (config.mode == TimerMode.STANDARD) {
            standardEngine.start(cur, config, nowElapsed, nowEpoch)
        } else {
            repeatingEngine.start(cur, config, nowElapsed, nowEpoch)
        }

        runStorageOp("Failed to save last timer config") {
            repository.saveLastConfig(config)
        }
        if (presetId != null) {
            runStorageOp("Failed to update preset timestamp") {
                repository.touchPreset(presetId)
            }
        }
        applyOutcomeLocked(outcome)
    }

    fun pause() {
        scope.launch { pauseNow() }
    }

    suspend fun pauseNow() {
        mutex.withLock {
            ensureHydratedUnsafe()
            pauseLocked()
        }
    }

    private suspend fun pauseLocked() {
        val cur = _state.value
        val nowElapsed = timeProvider.elapsedRealtimeMs()
        val outcome = if (cur.mode == TimerMode.STANDARD) {
            standardEngine.pause(cur, nowElapsed)
        } else {
            repeatingEngine.pause(cur, nowElapsed)
        }
        if (outcome.changed) {
            applyOutcomeLocked(outcome)
        }
    }

    fun resume() {
        scope.launch { resumeNow() }
    }

    suspend fun resumeNow() {
        mutex.withLock {
            ensureHydratedUnsafe()
            resumeLocked()
        }
    }

    private suspend fun resumeLocked() {
        val cur = _state.value
        val nowElapsed = timeProvider.elapsedRealtimeMs()
        val nowEpoch = timeProvider.currentTimeEpochMs()
        val outcome = if (cur.mode == TimerMode.STANDARD) {
            standardEngine.resume(cur, nowElapsed, nowEpoch)
        } else {
            repeatingEngine.resume(cur, nowElapsed, nowEpoch)
        }
        if (outcome.changed) {
            applyOutcomeLocked(outcome)
        }
    }

    fun togglePauseResume() {
        scope.launch {
            mutex.withLock {
                ensureHydratedUnsafe()
                val phase = _state.value.phase
                when {
                    phase == TimerPhase.WORK || phase == TimerPhase.REST -> pauseLocked()
                    phase == TimerPhase.PAUSED -> resumeLocked()
                }
            }
        }
    }

    /**
     * Used by home screen widget actions so cold-start broadcasts hydrate before deciding
     * whether to pause, resume, or start the last configured timer.
     */
    suspend fun toggleOrStartLast() {
        mutex.withLock {
            ensureHydratedUnsafe()
            val cur = _state.value
            when {
                cur.isRunning -> pauseLocked()
                cur.isPaused -> resumeLocked()
                else -> {
                    val last = runStorageOp("Failed to load last timer config") {
                        repository.getLastConfigOnce()
                    } ?: TimerConfig()
                    startTimerLocked(last)
                }
            }
        }
    }

    fun adjustTime(deltaMs: Long) {
        scope.launch { adjustTimeNow(deltaMs) }
    }

    suspend fun adjustTimeNow(deltaMs: Long) {
        mutex.withLock {
            ensureHydratedUnsafe()
            val cur = _state.value
            val nowElapsed = timeProvider.elapsedRealtimeMs()
            val nowEpoch = timeProvider.currentTimeEpochMs()
            val outcome = if (cur.mode == TimerMode.STANDARD) {
                standardEngine.adjustTime(cur, deltaMs, nowElapsed, nowEpoch)
            } else {
                repeatingEngine.adjustTime(cur, deltaMs, nowElapsed, nowEpoch)
            }
            if (outcome.changed) {
                applyOutcomeLocked(outcome)
            }
        }
    }

    fun skipCurrentPhase() {
        scope.launch { skipCurrentPhaseNow() }
    }

    suspend fun skipCurrentPhaseNow() {
        mutex.withLock {
            ensureHydratedUnsafe()
            val cur = _state.value
            if (cur.mode != TimerMode.REPEATING || !cur.isActiveOrPaused) return@withLock

            val nowElapsed = timeProvider.elapsedRealtimeMs()
            val nowEpoch = timeProvider.currentTimeEpochMs()
            alarmScheduler.cancelPhaseTimeout()
            alertCoordinator.clearTransientEventNotification()
            val outcome = repeatingEngine.skipCurrentPhase(cur, nowElapsed, nowEpoch)
            if (outcome.changed) {
                applyOutcomeLocked(outcome)
            }
        }
    }

    fun stopAndReset(recordPartialHistory: Boolean = false) {
        scope.launch { stopAndResetNow(recordPartialHistory) }
    }

    suspend fun stopAndResetNow(recordPartialHistory: Boolean = false) {
        mutex.withLock {
            ensureHydratedUnsafe()
            val cur = _state.value
            if (recordPartialHistory && cur.isActiveOrPaused) {
                val (totalWork, totalRest) = TimerPhaseMath.computeElapsedTotals(
                    cur,
                    timeProvider.elapsedRealtimeMs()
                )
                if (totalWork + totalRest >= MIN_PARTIAL_HISTORY_MS) {
                    recordHistory(
                        state = cur,
                        workMs = totalWork,
                        restMs = totalRest,
                        completedFully = false,
                        finishedAtEpochMs = timeProvider.currentTimeEpochMs()
                    )
                }
            }

            alarmScheduler.cancelAll()
            alertCoordinator.clearAllAlertsNow()
            runStorageOp("Failed to clear active timer state") {
                repository.clearActiveState()
            }

            val outcome = if (cur.mode == TimerMode.STANDARD) {
                standardEngine.stopAndReset(cur)
            } else {
                repeatingEngine.stopAndReset(cur)
            }
            _state.value = outcome.state
            refreshWidgetsSafe(outcome.state)
            stopForegroundServiceSafe()
        }
    }

    fun dismissCompletedSummary() {
        scope.launch { dismissCompletedSummaryNow() }
    }

    suspend fun dismissCompletedSummaryNow() {
        mutex.withLock {
            ensureHydratedUnsafe()
            val cur = _state.value
            val outcome = if (cur.mode == TimerMode.STANDARD) {
                standardEngine.dismissCompleted(cur)
            } else {
                repeatingEngine.dismissCompleted(cur)
            }
            if (!outcome.changed) return@withLock

            if (outcome.state.isIdle) {
                alarmScheduler.cancelAll()
                alertCoordinator.clearAllAlertsNow()
                runStorageOp("Failed to clear completed timer state") {
                    repository.clearActiveState()
                }
                _state.value = outcome.state
                refreshWidgetsSafe(outcome.state)
            } else {
                alarmScheduler.cancelSnoozeTimeout()
                alertCoordinator.dismissActiveAlarmOnly()
                applyAndPersistLocked(outcome.state)
            }
        }
    }

    /**
     * Strictly silences active alarms and clears completion/snooze notifications without
     * modifying the running, paused, waiting, or completed timer phase.
     */
    fun dismissAlarmOnly() {
        scope.launch {
            dismissAlarmOnlyNow()
        }
    }

    suspend fun dismissAlarmOnlyNow() {
        alarmScheduler.cancelSnoozeTimeout()
        alertCoordinator.dismissActiveAlarmOnly()
        mutex.withLock {
            ensureHydratedUnsafe()
            val cur = _state.value
            if (cur.isSnoozeActive) {
                applyAndPersistLocked(
                    cur.copy(
                        isSnoozeActive = false,
                        snoozeEndElapsedRealtimeMs = 0L,
                        snoozeEndEpochMs = 0L
                    )
                )
            }
            if (!cur.isActiveOrPaused && !alarmAudio.isPlaybackActiveOrPending()) {
                stopForegroundServiceSafe()
            }
        }
    }

    fun snoozeSessionAlarm() {
        scope.launch { snoozeSessionAlarmNow() }
    }

    suspend fun snoozeSessionAlarmNow() {
        val settings = runStorageOp("Failed to load settings for snooze") {
            repository.getSettingsOnce()
        } ?: return
        val snoozeMin = settings.alarms.sessionComplete.snoozeMinutes.coerceIn(1, 30)
        val delayMs = snoozeMin * 60L * 1000L
        mutex.withLock {
            ensureHydratedUnsafe()
            val cur = _state.value
            val canSnooze = cur.isCompleted || alertCoordinator.activeLevel() == AlarmLevel.SESSION_COMPLETE
            if (!canSnooze) return@withLock

            val nowElapsed = timeProvider.elapsedRealtimeMs()
            val nowEpoch = timeProvider.currentTimeEpochMs()
            val updated = cur.copy(
                isSnoozeActive = true,
                snoozeEndElapsedRealtimeMs = nowElapsed + delayMs,
                snoozeEndEpochMs = nowEpoch + delayMs
            )
            applyAndPersistLocked(updated)
            alarmScheduler.scheduleSnoozeAt(updated.snoozeEndElapsedRealtimeMs)
            alertCoordinator.showSnoozeScheduled(snoozeMin)
        }
    }

    /**
     * Fire-and-forget boundary notification safe to call from UI collectors (like `collectLatest`)
     * so emitting the next timer state can never cancel persistence or alarm dispatch.
     */
    fun onPhaseBoundaryReached(expectedSequence: Long? = null) {
        scope.launch {
            handlePhaseTimeout(expectedSequence = expectedSequence)
        }
    }

    suspend fun handlePhaseTimeout(expectedSequence: Long? = null) {
        withContext(NonCancellable) {
            mutex.withLock {
                ensureHydratedUnsafe()
                val cur = _state.value
                if (!cur.isRunning) return@withLock

                val nowElapsed = timeProvider.elapsedRealtimeMs()
                val nowEpoch = timeProvider.currentTimeEpochMs()
                val outcome = if (cur.mode == TimerMode.STANDARD) {
                    standardEngine.handleTimeout(cur, nowElapsed, nowEpoch, expectedSequence)
                } else {
                    repeatingEngine.handleTimeout(cur, nowElapsed, nowEpoch, expectedSequence)
                }
                if (outcome.changed) {
                    applyOutcomeLocked(outcome)
                } else if (outcome.schedulePhaseAlarm && cur.isRunning) {
                    alarmScheduler.schedulePhaseTimeout(cur.phaseEndElapsedRealtimeMs, cur.phaseSequence)
                }
            }
        }
    }

    suspend fun handleSnoozeTimeout() {
        val settings = runStorageOp("Failed to load settings for snooze timeout") {
            repository.getSettingsOnce()
        } ?: return
        mutex.withLock {
            ensureHydratedUnsafe()
            val cur = _state.value
            if (!cur.isSnoozeActive && !cur.isCompleted) return@withLock

            val updated = cur.copy(
                isSnoozeActive = false,
                snoozeEndElapsedRealtimeMs = 0L,
                snoozeEndEpochMs = 0L
            )
            applyAndPersistLocked(updated)
            val title = "Session Completed!"
            val plural = if (cur.completedCycles == 1) "" else "s"
            val subtitle = "Snooze ended • ${cur.completedCycles} cycle$plural finished"
            alertCoordinator.dispatchTimerAlert(
                alertType = TimerAlertType.SESSION_COMPLETE,
                settings = settings,
                title = title,
                subtitle = subtitle
            )
        }
    }

    /**
     * Reconciles active timers when returning to the foreground or unlocking the device
     * so missed boundaries settle immediately even if AlarmManager delivery was delayed.
     */
    fun syncNow() {
        scope.launch {
            mutex.withLock {
                ensureHydratedUnsafe()
                val cur = _state.value
                when {
                    cur.isRunning -> recoverRunningStateLocked(cur, isAfterReboot = false)
                    cur.isSnoozeActive -> recoverSnoozeLocked(cur, isAfterReboot = false)
                }
            }
        }
    }

    /**
     * Re-registers active exact alarms (for example after the user grants
     * SCHEDULE_EXACT_ALARM permission in system settings).
     */
    suspend fun rescheduleActiveAlarms() {
        mutex.withLock {
            ensureHydratedUnsafe()
            val cur = _state.value
            if (cur.isRunning) {
                alarmScheduler.schedulePhaseTimeout(cur.phaseEndElapsedRealtimeMs, cur.phaseSequence)
            } else if (cur.isSnoozeActive && cur.snoozeEndElapsedRealtimeMs > 0L) {
                alarmScheduler.scheduleSnoozeAt(cur.snoozeEndElapsedRealtimeMs)
            }
        }
    }

    suspend fun recoverAfterBoot() {
        mutex.withLock {
            hydrated = true
            val saved = runStorageOp("Failed to load state during boot recovery") {
                repository.getActiveStateOnce()
            } ?: return@withLock
            _state.value = saved
            when {
                saved.isRunning -> recoverRunningStateLocked(saved, isAfterReboot = true)
                saved.isSnoozeActive -> recoverSnoozeLocked(saved, isAfterReboot = true)
                else -> refreshWidgetsSafe(saved)
            }
        }
    }

    private suspend fun recoverRunningStateLocked(saved: ActiveTimerState, isAfterReboot: Boolean) {
        val nowElapsed = timeProvider.elapsedRealtimeMs()
        val nowEpoch = timeProvider.currentTimeEpochMs()
        val outcome = if (saved.mode == TimerMode.STANDARD) {
            standardEngine.recoverAfterInterruption(saved, nowElapsed, nowEpoch, isAfterReboot)
        } else {
            repeatingEngine.recoverAfterInterruption(saved, nowElapsed, nowEpoch, isAfterReboot)
        }
        applyOutcomeLocked(outcome, alwaysRefreshUi = true)
    }

    private suspend fun recoverSnoozeLocked(saved: ActiveTimerState, isAfterReboot: Boolean) {
        if (!saved.isSnoozeActive || saved.snoozeEndEpochMs <= 0L) return
        val nowElapsed = timeProvider.elapsedRealtimeMs()
        val nowEpoch = timeProvider.currentTimeEpochMs()
        val remainingByEpoch = saved.snoozeEndEpochMs - nowEpoch
        val monotonicRemaining = saved.snoozeEndElapsedRealtimeMs - nowElapsed
        val shouldReanchor = isAfterReboot ||
            saved.snoozeEndElapsedRealtimeMs <= 0L ||
            abs(monotonicRemaining - remainingByEpoch) > 60_000L

        val triggerElapsed = if (shouldReanchor) nowElapsed + remainingByEpoch else saved.snoozeEndElapsedRealtimeMs
        if (triggerElapsed <= nowElapsed) {
            val cleared = saved.copy(
                isSnoozeActive = false,
                snoozeEndElapsedRealtimeMs = 0L,
                snoozeEndEpochMs = 0L
            )
            applyAndPersistLocked(cleared)
            val settings = runStorageOp("Failed to load settings for snooze recovery") {
                repository.getSettingsOnce()
            } ?: return
            val plural = if (cleared.completedCycles == 1) "" else "s"
            alertCoordinator.dispatchTimerAlert(
                alertType = TimerAlertType.SESSION_COMPLETE,
                settings = settings,
                title = "Session Completed!",
                subtitle = "Snooze ended • ${cleared.completedCycles} cycle$plural finished"
            )
        } else {
            val updated = if (triggerElapsed != saved.snoozeEndElapsedRealtimeMs) {
                saved.copy(snoozeEndElapsedRealtimeMs = triggerElapsed)
            } else {
                saved
            }
            if (updated != saved) {
                applyAndPersistLocked(updated)
            }
            alarmScheduler.scheduleSnoozeAt(updated.snoozeEndElapsedRealtimeMs)
        }
    }

    private suspend fun applyOutcomeLocked(
        outcome: TransitionOutcome,
        alwaysRefreshUi: Boolean = false
    ) {
        if (outcome.changed || alwaysRefreshUi) {
            if (outcome.changed) {
                applyAndPersistLocked(outcome.state)
            } else {
                _state.value = outcome.state
                refreshWidgetsSafe(outcome.state)
            }
        }

        if (outcome.cancelPhaseAlarm) {
            alarmScheduler.cancelPhaseTimeout()
        } else if (outcome.schedulePhaseAlarm && outcome.state.isRunning) {
            alarmScheduler.schedulePhaseTimeout(
                triggerAtElapsedRealtimeMs = outcome.state.phaseEndElapsedRealtimeMs,
                phaseSequence = outcome.state.phaseSequence
            )
        }

        if (outcome.recordCompletedHistory) {
            val finished = outcome.state
            recordHistory(
                state = finished,
                workMs = finished.accumulatedWorkMs,
                restMs = finished.accumulatedRestMs,
                completedFully = true,
                finishedAtEpochMs = finished.sessionFinishedEpochMs.takeIf { it > 0L }
                    ?: timeProvider.currentTimeEpochMs()
            )
        }

        val hasAlert = outcome.alert != null
        val keepServiceForAlert = hasAlert || alarmAudio.isPlaybackActiveOrPending()

        // Android 15+ / target SDK 37 requires an active foreground service (or top app) for
        // background audio focus requests. Start/update the FGS BEFORE dispatching alert audio.
        if (outcome.startOrUpdateService || (outcome.stopService && keepServiceForAlert)) {
            startOrUpdateForegroundServiceSafe()
        }

        outcome.alert?.let { alertType ->
            val settings = runStorageOp("Failed to load settings for alert") {
                repository.getSettingsOnce()
            }
            if (settings != null) {
                alertCoordinator.dispatchTimerAlert(
                    alertType = alertType,
                    settings = settings,
                    title = outcome.alertTitle,
                    subtitle = outcome.alertSubtitle
                )
            }
        }

        if (outcome.stopService && !keepServiceForAlert) {
            stopForegroundServiceSafe()
        }
    }

    private suspend fun applyAndPersistLocked(next: ActiveTimerState) {
        withContext(NonCancellable) {
            _state.value = next
            runStorageOp("Failed to persist active timer state") {
                repository.saveActiveState(next)
            }
            refreshWidgetsSafe(next)
        }
    }

    private suspend fun recordHistory(
        state: ActiveTimerState,
        workMs: Long,
        restMs: Long,
        completedFully: Boolean,
        finishedAtEpochMs: Long
    ) {
        val name = state.label.ifBlank {
            if (state.mode == TimerMode.REPEATING) "Repeating Session" else "Standard Timer"
        }
        withContext(NonCancellable) {
            runStorageOp("Failed to record session history") {
                repository.recordHistory(
                    SessionHistoryEntity(
                        label = name,
                        mode = state.mode.name,
                        workDurationMs = state.workDurationMs,
                        restDurationMs = state.restDurationMs,
                        targetRepetitions = state.targetRepetitions,
                        completedCycles = state.completedCycles,
                        totalWorkElapsedMs = workMs,
                        totalRestElapsedMs = restMs,
                        totalElapsedMs = workMs + restMs,
                        completedFully = completedFully,
                        finishedAtEpochMs = finishedAtEpochMs
                    )
                )
            }
        }
    }

    private suspend fun <T> runStorageOp(errorMessage: String, block: suspend () -> T): T? {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, errorMessage, e)
            null
        }
    }

    private suspend fun ensureHydratedUnsafe() {
        if (!hydrated) {
            hydrated = true
            val saved = runStorageOp("Failed to hydrate active timer state") {
                repository.getActiveStateOnce()
            }
            if (saved != null) _state.value = saved
        }
    }

    private fun refreshWidgetsSafe(state: ActiveTimerState) {
        runCatching { CadenceAppWidget.refreshAll(appContext, state) }
            .onFailure { Log.w(TAG, "Widget refresh failed", it) }
    }

    private fun startOrUpdateForegroundServiceSafe() {
        runCatching { TimerForegroundService.startOrUpdate(appContext) }
            .onFailure { Log.w(TAG, "Foreground service update failed", it) }
    }

    private fun stopForegroundServiceSafe() {
        runCatching { TimerForegroundService.stopService(appContext) }
            .onFailure { Log.w(TAG, "Foreground service stop failed", it) }
    }

    companion object {
        private const val TAG = "TimerController"
        private const val MIN_PARTIAL_HISTORY_MS = 5_000L
    }
}
