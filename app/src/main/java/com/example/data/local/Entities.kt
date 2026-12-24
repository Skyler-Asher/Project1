package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.example.domain.ActiveTimerState
import com.example.domain.TimerConfig
import com.example.domain.TimerMode
import com.example.domain.TimerPhase

@Entity(tableName = "timer_presets")
data class TimerPresetEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val mode: String, // TimerMode name
    val workDurationMs: Long,
    val restDurationMs: Long,
    val repetitions: Int,
    val isUnlimited: Boolean,
    val lastUsedEpochMs: Long = System.currentTimeMillis()
) {
    fun toConfig(): TimerConfig = TimerConfig(
        label = name,
        mode = runCatching { TimerMode.valueOf(mode) }.getOrDefault(TimerMode.REPEATING),
        workDurationMs = workDurationMs,
        restDurationMs = restDurationMs,
        repetitions = repetitions,
        isUnlimited = isUnlimited
    )
}

@Entity(tableName = "session_history")
data class SessionHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val label: String,
    val mode: String,
    val workDurationMs: Long,
    val restDurationMs: Long,
    val targetRepetitions: Int?, // null = unlimited
    val completedCycles: Int,
    val totalWorkElapsedMs: Long,
    val totalRestElapsedMs: Long,
    val totalElapsedMs: Long,
    val completedFully: Boolean,
    val finishedAtEpochMs: Long = System.currentTimeMillis()
) {
    fun toConfig(): TimerConfig = TimerConfig(
        label = label,
        mode = runCatching { TimerMode.valueOf(mode) }.getOrDefault(TimerMode.REPEATING),
        workDurationMs = workDurationMs,
        restDurationMs = restDurationMs,
        repetitions = targetRepetitions ?: 1,
        isUnlimited = targetRepetitions == null
    )
}

@Entity(tableName = "active_timer_state")
data class ActiveTimerStateEntity(
    @PrimaryKey val id: Int = 1,
    val mode: String,
    val phase: String,
    val pausedFromPhase: String,
    val label: String,
    val workDurationMs: Long,
    val restDurationMs: Long,
    val targetRepetitions: Int?,
    val currentCycle: Int,
    val completedCycles: Int,
    val phaseTotalDurationMs: Long,
    val phaseSegmentDurationMs: Long = 0L,
    val phaseSequence: Long = 0L,
    val phaseEndElapsedRealtimeMs: Long,
    val phaseEndEpochMs: Long,
    val remainingMsWhenPaused: Long,
    val accumulatedWorkMs: Long,
    val accumulatedRestMs: Long,
    val sessionStartedEpochMs: Long,
    val sessionFinishedEpochMs: Long,
    val isSnoozeActive: Boolean,
    val snoozeEndElapsedRealtimeMs: Long = 0L,
    val snoozeEndEpochMs: Long = 0L
) {
    fun toDomain(): ActiveTimerState = ActiveTimerState(
        mode = runCatching { TimerMode.valueOf(mode) }.getOrDefault(TimerMode.REPEATING),
        phase = runCatching { TimerPhase.valueOf(phase) }.getOrDefault(TimerPhase.IDLE),
        pausedFromPhase = runCatching { TimerPhase.valueOf(pausedFromPhase) }.getOrDefault(TimerPhase.WORK),
        label = label,
        workDurationMs = workDurationMs,
        restDurationMs = restDurationMs,
        targetRepetitions = targetRepetitions,
        currentCycle = currentCycle,
        completedCycles = completedCycles,
        phaseTotalDurationMs = phaseTotalDurationMs,
        phaseSegmentDurationMs = if (phaseSegmentDurationMs > 0L) phaseSegmentDurationMs else phaseTotalDurationMs,
        phaseSequence = phaseSequence,
        phaseEndElapsedRealtimeMs = phaseEndElapsedRealtimeMs,
        phaseEndEpochMs = phaseEndEpochMs,
        remainingMsWhenPaused = remainingMsWhenPaused,
        accumulatedWorkMs = accumulatedWorkMs,
        accumulatedRestMs = accumulatedRestMs,
        sessionStartedEpochMs = sessionStartedEpochMs,
        sessionFinishedEpochMs = sessionFinishedEpochMs,
        isSnoozeActive = isSnoozeActive,
        snoozeEndElapsedRealtimeMs = snoozeEndElapsedRealtimeMs,
        snoozeEndEpochMs = snoozeEndEpochMs
    )

    companion object {
        fun fromDomain(state: ActiveTimerState): ActiveTimerStateEntity = ActiveTimerStateEntity(
            id = 1,
            mode = state.mode.name,
            phase = state.phase.name,
            pausedFromPhase = state.pausedFromPhase.name,
            label = state.label,
            workDurationMs = state.workDurationMs,
            restDurationMs = state.restDurationMs,
            targetRepetitions = state.targetRepetitions,
            currentCycle = state.currentCycle,
            completedCycles = state.completedCycles,
            phaseTotalDurationMs = state.phaseTotalDurationMs,
            phaseSegmentDurationMs = state.phaseSegmentDurationMs,
            phaseSequence = state.phaseSequence,
            phaseEndElapsedRealtimeMs = state.phaseEndElapsedRealtimeMs,
            phaseEndEpochMs = state.phaseEndEpochMs,
            remainingMsWhenPaused = state.remainingMsWhenPaused,
            accumulatedWorkMs = state.accumulatedWorkMs,
            accumulatedRestMs = state.accumulatedRestMs,
            sessionStartedEpochMs = state.sessionStartedEpochMs,
            sessionFinishedEpochMs = state.sessionFinishedEpochMs,
            isSnoozeActive = state.isSnoozeActive,
            snoozeEndElapsedRealtimeMs = state.snoozeEndElapsedRealtimeMs,
            snoozeEndEpochMs = state.snoozeEndEpochMs
        )
    }
}
