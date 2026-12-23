package com.example.engine

import android.content.Context
import android.os.SystemClock
import com.example.data.local.SessionHistoryEntity
import com.example.data.repository.CadenceRepository
import com.example.domain.ActiveTimerState
import com.example.domain.AlarmLevel
import com.example.domain.TimeFormatter
import com.example.domain.TimerConfig
import com.example.domain.TimerMode
import com.example.domain.TimerPhase
import com.example.service.TimerForegroundService
import com.example.service.TimerNotificationHelper
import com.example.widget.CadenceAppWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Timestamp-accurate state machine controlling both Standard and Repeating timers.
 * Stores absolute monotonic (`elapsedRealtime`) and epoch timestamps so countdowns never drift
 * across screen lock, app minimization, process termination, or device restarts.
 */
class TimerController(
    private val context: Context,
    private val repository: CadenceRepository,
    val alarmAudio: AlarmAudioController,
    val alarmScheduler: ExactAlarmScheduler
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    private val _state = MutableStateFlow(ActiveTimerState())
    val state: StateFlow<ActiveTimerState> = _state.asStateFlow()

    @Volatile
    private var hydrated = false

    init {
        scope.launch {
            ensureHydrated()
        }
    }

    suspend fun ensureHydrated() {
        mutex.withLock {
            if (hydrated) return@withLock
            hydrated = true
            val saved = repository.getActiveStateOnce()
            if (saved != null) {
                _state.value = saved
                if (saved.isRunning) {
                    recoverRunningStateLocked(saved, isAfterReboot = false)
                }
            }
            CadenceAppWidget.refreshAll(appContext, _state.value)
        }
    }

    fun startTimer(config: TimerConfig, presetId: Long? = null) {
        scope.launch {
            mutex.withLock {
                ensureHydratedUnsafe()
                val workMs = config.safeWorkDurationMs
                val restMs = if (config.mode == TimerMode.REPEATING) config.safeRestDurationMs else 0L
                val targetReps = when {
                    config.mode == TimerMode.STANDARD -> 1
                    config.isUnlimited -> null
                    else -> config.safeRepetitions
                }

                alarmAudio.dismissAlarm()
                TimerNotificationHelper.cancelCompletionNotification(appContext)
                alarmScheduler.cancelAll()

                val nowElapsed = SystemClock.elapsedRealtime()
                val nowEpoch = System.currentTimeMillis()
                val next = ActiveTimerState(
                    mode = config.mode,
                    phase = TimerPhase.WORK,
                    pausedFromPhase = TimerPhase.WORK,
                    label = config.label.trim(),
                    workDurationMs = workMs,
                    restDurationMs = restMs,
                    targetRepetitions = targetReps,
                    currentCycle = 1,
                    completedCycles = 0,
                    phaseTotalDurationMs = workMs,
                    phaseEndElapsedRealtimeMs = nowElapsed + workMs,
                    phaseEndEpochMs = nowEpoch + workMs,
                    remainingMsWhenPaused = workMs,
                    accumulatedWorkMs = 0L,
                    accumulatedRestMs = 0L,
                    sessionStartedEpochMs = nowEpoch,
                    sessionFinishedEpochMs = 0L,
                    isSnoozeActive = false
                )

                repository.saveLastConfig(config)
                if (presetId != null) {
                    repository.touchPreset(presetId)
                }
                applyAndPersistLocked(next)
                alarmScheduler.schedulePhaseTimeout(next.phaseEndElapsedRealtimeMs)
                TimerForegroundService.startOrUpdate(appContext)
            }
        }
    }

    fun pause() {
        scope.launch {
            mutex.withLock {
                ensureHydratedUnsafe()
                val cur = _state.value
                if (!cur.isRunning) return@withLock

                val nowElapsed = SystemClock.elapsedRealtime()
                val remaining = (cur.phaseEndElapsedRealtimeMs - nowElapsed).coerceAtLeast(0L)
                val elapsedInPhase = (cur.phaseTotalDurationMs - remaining).coerceAtLeast(0L)

                alarmScheduler.cancelPhaseTimeout()
                val next = cur.copy(
                    phase = TimerPhase.PAUSED,
                    pausedFromPhase = cur.phase,
                    remainingMsWhenPaused = remaining,
                    accumulatedWorkMs = if (cur.phase == TimerPhase.WORK) {
                        cur.accumulatedWorkMs + elapsedInPhase
                    } else cur.accumulatedWorkMs,
                    accumulatedRestMs = if (cur.phase == TimerPhase.REST) {
                        cur.accumulatedRestMs + elapsedInPhase
                    } else cur.accumulatedRestMs,
                    phaseTotalDurationMs = cur.phaseTotalDurationMs.coerceAtLeast(remaining)
                )
                applyAndPersistLocked(next)
                TimerForegroundService.startOrUpdate(appContext)
            }
        }
    }

    fun resume() {
        scope.launch {
            mutex.withLock {
                ensureHydratedUnsafe()
                val cur = _state.value
                if (cur.phase != TimerPhase.PAUSED) return@withLock

                val resumePhase = cur.pausedFromPhase
                val remaining = cur.remainingMsWhenPaused.coerceAtLeast(1000L)
                val nowElapsed = SystemClock.elapsedRealtime()
                val nowEpoch = System.currentTimeMillis()

                // Keep phaseTotalDurationMs representative of the remaining segment
                // (we avoid double-counting accumulated time on pause/resume by resetting total to remaining)
                val next = cur.copy(
                    phase = resumePhase,
                    phaseTotalDurationMs = remaining,
                    phaseEndElapsedRealtimeMs = nowElapsed + remaining,
                    phaseEndEpochMs = nowEpoch + remaining
                )
                applyAndPersistLocked(next)
                alarmScheduler.schedulePhaseTimeout(next.phaseEndElapsedRealtimeMs)
                TimerForegroundService.startOrUpdate(appContext)
            }
        }
    }

    fun togglePauseResume() {
        val phase = _state.value.phase
        if (phase == TimerPhase.WORK || phase == TimerPhase.REST) pause()
        else if (phase == TimerPhase.PAUSED) resume()
    }

    fun adjustTime(deltaMs: Long) {
        scope.launch {
            mutex.withLock {
                ensureHydratedUnsafe()
                val cur = _state.value
                when (cur.phase) {
                    TimerPhase.WORK, TimerPhase.REST -> {
                        val nowElapsed = SystemClock.elapsedRealtime()
                        val currentRemaining = (cur.phaseEndElapsedRealtimeMs - nowElapsed).coerceAtLeast(0L)
                        val newRemaining = (currentRemaining + deltaMs).coerceAtLeast(1000L)
                        val newTotal = if (newRemaining > cur.phaseTotalDurationMs) newRemaining else cur.phaseTotalDurationMs
                        val next = cur.copy(
                            phaseTotalDurationMs = newTotal,
                            phaseEndElapsedRealtimeMs = cur.phaseEndElapsedRealtimeMs + (newRemaining - currentRemaining),
                            phaseEndEpochMs = cur.phaseEndEpochMs + (newRemaining - currentRemaining)
                        )
                        applyAndPersistLocked(next)
                        alarmScheduler.schedulePhaseTimeout(next.phaseEndElapsedRealtimeMs)
                        TimerForegroundService.startOrUpdate(appContext)
                    }
                    TimerPhase.PAUSED -> {
                        val newRemaining = (cur.remainingMsWhenPaused + deltaMs).coerceAtLeast(1000L)
                        val newTotal = if (newRemaining > cur.phaseTotalDurationMs) newRemaining else cur.phaseTotalDurationMs
                        val next = cur.copy(
                            remainingMsWhenPaused = newRemaining,
                            phaseTotalDurationMs = newTotal
                        )
                        applyAndPersistLocked(next)
                        TimerForegroundService.startOrUpdate(appContext)
                    }
                    else -> Unit
                }
            }
        }
    }

    fun skipCurrentPhase() {
        scope.launch {
            mutex.withLock {
                ensureHydratedUnsafe()
                val cur = _state.value
                if (!cur.isActiveOrPaused) return@withLock

                val effectivePhase = if (cur.phase == TimerPhase.PAUSED) cur.pausedFromPhase else cur.phase
                val nowElapsed = SystemClock.elapsedRealtime()
                val nowEpoch = System.currentTimeMillis()
                val remaining = cur.remainingMs(nowElapsed)
                val elapsedInPhase = (cur.phaseTotalDurationMs - remaining).coerceAtLeast(0L)

                alarmScheduler.cancelPhaseTimeout()
                TimerNotificationHelper.cancelAllEventNotifications(appContext)
                if (effectivePhase == TimerPhase.WORK) {
                    val updated = cur.copy(accumulatedWorkMs = cur.accumulatedWorkMs + elapsedInPhase)
                    advanceAfterWorkLocked(updated, nowElapsed, nowEpoch, fireAlarm = false)
                } else {
                    val updated = cur.copy(accumulatedRestMs = cur.accumulatedRestMs + elapsedInPhase)
                    advanceAfterRestLocked(updated, nowElapsed, nowEpoch, fireAlarm = false)
                }
            }
        }
    }

    fun stopAndReset(recordPartialHistory: Boolean = false) {
        scope.launch {
            mutex.withLock {
                ensureHydratedUnsafe()
                val cur = _state.value
                if (recordPartialHistory && cur.isActiveOrPaused) {
                    val nowElapsed = SystemClock.elapsedRealtime()
                    val remaining = cur.remainingMs(nowElapsed)
                    val elapsedInPhase = (cur.phaseTotalDurationMs - remaining).coerceAtLeast(0L)
                    val totalWork = cur.accumulatedWorkMs +
                        if (cur.phase == TimerPhase.WORK) elapsedInPhase else 0L
                    val totalRest = cur.accumulatedRestMs +
                        if (cur.phase == TimerPhase.REST) elapsedInPhase else 0L
                    if (totalWork + totalRest >= 5_000L) {
                        recordHistory(cur, totalWork, totalRest, completedFully = false)
                    }
                }

                alarmScheduler.cancelAll()
                alarmAudio.dismissAlarm()
                TimerNotificationHelper.cancelAllEventNotifications(appContext)
                repository.clearActiveState()

                val idle = ActiveTimerState(
                    mode = cur.mode,
                    phase = TimerPhase.IDLE,
                    label = cur.label,
                    workDurationMs = cur.workDurationMs,
                    restDurationMs = cur.restDurationMs,
                    targetRepetitions = cur.targetRepetitions,
                    currentCycle = 1,
                    completedCycles = 0,
                    phaseTotalDurationMs = cur.workDurationMs,
                    remainingMsWhenPaused = cur.workDurationMs
                )
                _state.value = idle
                CadenceAppWidget.refreshAll(appContext, idle)
                TimerForegroundService.stopService(appContext)
            }
        }
    }

    fun dismissCompletedSummary() {
        scope.launch {
            mutex.withLock {
                ensureHydratedUnsafe()
                val cur = _state.value
                if (cur.phase != TimerPhase.COMPLETED && !cur.isSnoozeActive) return@withLock
                val idle = ActiveTimerState(
                    mode = cur.mode,
                    phase = TimerPhase.IDLE,
                    label = cur.label,
                    workDurationMs = cur.workDurationMs,
                    restDurationMs = cur.restDurationMs,
                    targetRepetitions = cur.targetRepetitions,
                    currentCycle = 1,
                    completedCycles = 0,
                    phaseTotalDurationMs = cur.workDurationMs,
                    remainingMsWhenPaused = cur.workDurationMs
                )
                repository.clearActiveState()
                _state.value = idle
                CadenceAppWidget.refreshAll(appContext, idle)
            }
        }
    }

    fun dismissAlarmOnly() {
        // Strictly never modifies or resets active timer state
        alarmScheduler.cancelSnoozeTimeout()
        alarmAudio.dismissAlarm()
        TimerNotificationHelper.cancelCompletionNotification(appContext)
        scope.launch {
            mutex.withLock {
                if (_state.value.isSnoozeActive) {
                    val updated = _state.value.copy(isSnoozeActive = false)
                    applyAndPersistLocked(updated)
                }
            }
        }
    }

    fun snoozeSessionAlarm() {
        scope.launch {
            val settings = repository.getSettingsOnce()
            val snoozeMin = settings.alarms.sessionComplete.snoozeMinutes.coerceIn(1, 30)
            alarmAudio.dismissAlarm()
            TimerNotificationHelper.cancelCompletionNotification(appContext)
            alarmScheduler.scheduleSnoozeTimeout(snoozeMin * 60L * 1000L)
            mutex.withLock {
                val updated = _state.value.copy(isSnoozeActive = true)
                applyAndPersistLocked(updated)
            }
            TimerNotificationHelper.showSnoozeScheduledNotification(appContext, snoozeMin)
        }
    }

    suspend fun handlePhaseTimeout() {
        mutex.withLock {
            ensureHydratedUnsafe()
            val cur = _state.value
            if (!cur.isRunning) return@withLock

            val nowElapsed = SystemClock.elapsedRealtime()
            val nowEpoch = System.currentTimeMillis()
            // Guard against slightly early alarm delivery
            if (cur.phaseEndElapsedRealtimeMs - nowElapsed > 500L) {
                alarmScheduler.schedulePhaseTimeout(cur.phaseEndElapsedRealtimeMs)
                return@withLock
            }

            if (cur.phase == TimerPhase.WORK) {
                val updated = cur.copy(accumulatedWorkMs = cur.accumulatedWorkMs + cur.phaseTotalDurationMs)
                advanceAfterWorkLocked(updated, nowElapsed, nowEpoch, fireAlarm = true)
            } else if (cur.phase == TimerPhase.REST) {
                val updated = cur.copy(accumulatedRestMs = cur.accumulatedRestMs + cur.phaseTotalDurationMs)
                advanceAfterRestLocked(updated, nowElapsed, nowEpoch, fireAlarm = true)
            }
        }
    }

    suspend fun handleSnoozeTimeout() {
        val settings = repository.getSettingsOnce()
        val sessionCfg = settings.alarms.sessionComplete
        mutex.withLock {
            ensureHydratedUnsafe()
            val cur = _state.value
            val updated = cur.copy(isSnoozeActive = false)
            applyAndPersistLocked(updated)
            val title = "Session Completed!"
            val subtitle = "Snooze ended • ${cur.completedCycles} cycle${if (cur.completedCycles == 1) "" else "s"} finished"
            TimerNotificationHelper.showSessionCompletedNotification(appContext, title, subtitle, sessionCfg.snoozeMinutes)
            alarmAudio.triggerAlarm(
                config = sessionCfg,
                respectDnd = settings.alarms.respectDoNotDisturb,
                title = title,
                subtitle = subtitle,
                canSnooze = true
            )
        }
    }

    suspend fun recoverAfterBoot() {
        mutex.withLock {
            hydrated = true
            val saved = repository.getActiveStateOnce() ?: return@withLock
            _state.value = saved
            if (saved.isRunning) {
                recoverRunningStateLocked(saved, isAfterReboot = true)
            } else {
                CadenceAppWidget.refreshAll(appContext, saved)
            }
        }
    }

    private suspend fun recoverRunningStateLocked(saved: ActiveTimerState, isAfterReboot: Boolean) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowEpoch = System.currentTimeMillis()
        var working = saved

        // Anchor monotonic time from epoch if device rebooted (elapsedRealtime resets on boot)
        if (isAfterReboot || working.phaseEndElapsedRealtimeMs <= 0L ||
            kotlin.math.abs((working.phaseEndElapsedRealtimeMs - nowElapsed) - (working.phaseEndEpochMs - nowEpoch)) > 60_000L
        ) {
            val remainingByEpoch = working.phaseEndEpochMs - nowEpoch
            working = working.copy(phaseEndElapsedRealtimeMs = nowElapsed + remainingByEpoch)
        }

        // Fast-forward through any missed phases cleanly without spamming stale alarms
        var safetyIterations = 0
        while (working.isRunning && working.phaseEndElapsedRealtimeMs <= nowElapsed && safetyIterations < 500) {
            safetyIterations++
            if (working.phase == TimerPhase.WORK) {
                val doneCycles = working.completedCycles + 1
                val workTotal = working.accumulatedWorkMs + working.phaseTotalDurationMs
                val reachedTarget = working.targetRepetitions != null && doneCycles >= working.targetRepetitions!!
                if (reachedTarget) {
                    val finished = working.copy(
                        phase = TimerPhase.COMPLETED,
                        completedCycles = doneCycles,
                        accumulatedWorkMs = workTotal,
                        remainingMsWhenPaused = 0L,
                        sessionFinishedEpochMs = working.phaseEndEpochMs
                    )
                    applyAndPersistLocked(finished)
                    recordHistory(finished, finished.accumulatedWorkMs, finished.accumulatedRestMs, completedFully = true)
                    triggerSessionCompletedAlertLocked(finished)
                    TimerForegroundService.stopService(appContext)
                    return
                } else if (working.restDurationMs > 0L) {
                    working = working.copy(
                        phase = TimerPhase.REST,
                        completedCycles = doneCycles,
                        accumulatedWorkMs = workTotal,
                        phaseTotalDurationMs = working.restDurationMs,
                        phaseEndElapsedRealtimeMs = working.phaseEndElapsedRealtimeMs + working.restDurationMs,
                        phaseEndEpochMs = working.phaseEndEpochMs + working.restDurationMs
                    )
                } else {
                    working = working.copy(
                        phase = TimerPhase.WORK,
                        currentCycle = working.currentCycle + 1,
                        completedCycles = doneCycles,
                        accumulatedWorkMs = workTotal,
                        phaseTotalDurationMs = working.workDurationMs,
                        phaseEndElapsedRealtimeMs = working.phaseEndElapsedRealtimeMs + working.workDurationMs,
                        phaseEndEpochMs = working.phaseEndEpochMs + working.workDurationMs
                    )
                }
            } else {
                working = working.copy(
                    phase = TimerPhase.WORK,
                    currentCycle = working.currentCycle + 1,
                    accumulatedRestMs = working.accumulatedRestMs + working.phaseTotalDurationMs,
                    phaseTotalDurationMs = working.workDurationMs,
                    phaseEndElapsedRealtimeMs = working.phaseEndElapsedRealtimeMs + working.workDurationMs,
                    phaseEndEpochMs = working.phaseEndEpochMs + working.workDurationMs
                )
            }
        }

        if (working.isRunning) {
            applyAndPersistLocked(working)
            alarmScheduler.schedulePhaseTimeout(working.phaseEndElapsedRealtimeMs)
            TimerForegroundService.startOrUpdate(appContext)
        }
    }

    private suspend fun advanceAfterWorkLocked(
        cur: ActiveTimerState,
        nowElapsed: Long,
        nowEpoch: Long,
        fireAlarm: Boolean
    ) {
        val doneCycles = cur.completedCycles + 1
        val reachedTarget = cur.targetRepetitions != null && doneCycles >= cur.targetRepetitions

        if (reachedTarget) {
            val finished = cur.copy(
                phase = TimerPhase.COMPLETED,
                completedCycles = doneCycles,
                remainingMsWhenPaused = 0L,
                sessionFinishedEpochMs = nowEpoch
            )
            applyAndPersistLocked(finished)
            alarmScheduler.cancelPhaseTimeout()
            recordHistory(finished, finished.accumulatedWorkMs, finished.accumulatedRestMs, completedFully = true)
            if (fireAlarm) {
                triggerSessionCompletedAlertLocked(finished)
            }
            TimerForegroundService.stopService(appContext)
            return
        }

        val settings = repository.getSettingsOnce()
        val cycleLabel = "Cycle ${cur.currentCycle} completed"

        if (cur.mode == TimerMode.REPEATING && cur.restDurationMs > 0L) {
            val restNext = cur.copy(
                phase = TimerPhase.REST,
                pausedFromPhase = TimerPhase.REST,
                completedCycles = doneCycles,
                phaseTotalDurationMs = cur.restDurationMs,
                phaseEndElapsedRealtimeMs = nowElapsed + cur.restDurationMs,
                phaseEndEpochMs = nowEpoch + cur.restDurationMs,
                remainingMsWhenPaused = cur.restDurationMs
            )
            applyAndPersistLocked(restNext)
            alarmScheduler.schedulePhaseTimeout(restNext.phaseEndElapsedRealtimeMs)
            TimerForegroundService.startOrUpdate(appContext)

            if (fireAlarm) {
                val sub = "Starting ${TimeFormatter.formatDurationCompact(cur.restDurationMs)} rest"
                TimerNotificationHelper.showPhaseTransitionNotification(
                    appContext,
                    TimerNotificationHelper.CHANNEL_CYCLE_ALERT,
                    TimerNotificationHelper.NOTIF_ID_EVENT,
                    cycleLabel,
                    sub
                )
                alarmAudio.triggerAlarm(
                    config = settings.alarms.cycleComplete,
                    respectDnd = settings.alarms.respectDoNotDisturb,
                    title = cycleLabel,
                    subtitle = sub,
                    canSnooze = false
                )
            }
        } else {
            val nextCycle = cur.copy(
                phase = TimerPhase.WORK,
                pausedFromPhase = TimerPhase.WORK,
                currentCycle = cur.currentCycle + 1,
                completedCycles = doneCycles,
                phaseTotalDurationMs = cur.workDurationMs,
                phaseEndElapsedRealtimeMs = nowElapsed + cur.workDurationMs,
                phaseEndEpochMs = nowEpoch + cur.workDurationMs,
                remainingMsWhenPaused = cur.workDurationMs
            )
            applyAndPersistLocked(nextCycle)
            alarmScheduler.schedulePhaseTimeout(nextCycle.phaseEndElapsedRealtimeMs)
            TimerForegroundService.startOrUpdate(appContext)

            if (fireAlarm) {
                val sub = "Starting cycle ${nextCycle.cycleBadgeText}"
                TimerNotificationHelper.showPhaseTransitionNotification(
                    appContext,
                    TimerNotificationHelper.CHANNEL_CYCLE_ALERT,
                    TimerNotificationHelper.NOTIF_ID_EVENT,
                    cycleLabel,
                    sub
                )
                alarmAudio.triggerAlarm(
                    config = settings.alarms.cycleComplete,
                    respectDnd = settings.alarms.respectDoNotDisturb,
                    title = cycleLabel,
                    subtitle = sub,
                    canSnooze = false
                )
            }
        }
    }

    private suspend fun advanceAfterRestLocked(
        cur: ActiveTimerState,
        nowElapsed: Long,
        nowEpoch: Long,
        fireAlarm: Boolean
    ) {
        val nextCycleNumber = cur.currentCycle + 1
        val nextWork = cur.copy(
            phase = TimerPhase.WORK,
            pausedFromPhase = TimerPhase.WORK,
            currentCycle = nextCycleNumber,
            phaseTotalDurationMs = cur.workDurationMs,
            phaseEndElapsedRealtimeMs = nowElapsed + cur.workDurationMs,
            phaseEndEpochMs = nowEpoch + cur.workDurationMs,
            remainingMsWhenPaused = cur.workDurationMs
        )
        applyAndPersistLocked(nextWork)
        alarmScheduler.schedulePhaseTimeout(nextWork.phaseEndElapsedRealtimeMs)
        TimerForegroundService.startOrUpdate(appContext)

        if (fireAlarm) {
            val settings = repository.getSettingsOnce()
            val title = "Rest period ended"
            val sub = "Starting cycle ${nextWork.cycleBadgeText}"
            TimerNotificationHelper.showPhaseTransitionNotification(
                appContext,
                TimerNotificationHelper.CHANNEL_REST_ALERT,
                TimerNotificationHelper.NOTIF_ID_EVENT,
                title,
                sub
            )
            alarmAudio.triggerAlarm(
                config = settings.alarms.restComplete,
                respectDnd = settings.alarms.respectDoNotDisturb,
                title = title,
                subtitle = sub,
                canSnooze = false
            )
        }
    }

    private suspend fun triggerSessionCompletedAlertLocked(finished: ActiveTimerState) {
        val settings = repository.getSettingsOnce()
        val sessionCfg = settings.alarms.sessionComplete
        val title = "Session Completed!"
        val total = finished.accumulatedWorkMs + finished.accumulatedRestMs
        val subtitle = "${finished.completedCycles} cycle${if (finished.completedCycles == 1) "" else "s"} • ${TimeFormatter.formatElapsedExact(total)}"
        TimerNotificationHelper.showSessionCompletedNotification(appContext, title, subtitle, sessionCfg.snoozeMinutes)
        alarmAudio.triggerAlarm(
            config = sessionCfg,
            respectDnd = settings.alarms.respectDoNotDisturb,
            title = title,
            subtitle = subtitle,
            canSnooze = true
        )
    }

    private suspend fun applyAndPersistLocked(next: ActiveTimerState) {
        _state.value = next
        repository.saveActiveState(next)
        CadenceAppWidget.refreshAll(appContext, next)
    }

    private suspend fun recordHistory(
        state: ActiveTimerState,
        workMs: Long,
        restMs: Long,
        completedFully: Boolean
    ) {
        val name = state.label.ifBlank {
            if (state.mode == TimerMode.REPEATING) "Repeating Session" else "Standard Timer"
        }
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
                finishedAtEpochMs = System.currentTimeMillis()
            )
        )
    }

    private suspend fun ensureHydratedUnsafe() {
        if (!hydrated) {
            hydrated = true
            val saved = repository.getActiveStateOnce()
            if (saved != null) _state.value = saved
        }
    }
}
