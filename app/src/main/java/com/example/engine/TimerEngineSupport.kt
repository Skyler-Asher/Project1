package com.example.engine

import com.example.domain.ActiveTimerState
import com.example.domain.TimeFormatter
import com.example.domain.TimerConfig
import com.example.domain.TimerPhase
import kotlin.math.abs

enum class TimerAlertType {
    CYCLE_COMPLETE,
    REST_COMPLETE,
    SESSION_COMPLETE
}

/**
 * Pure side-effect description returned by timer and session engines.
 * [TimerController] applies the state update, persists it, and dispatches alerts/services.
 */
data class TransitionOutcome(
    val state: ActiveTimerState,
    val changed: Boolean,
    val alert: TimerAlertType? = null,
    val alertTitle: String = "",
    val alertSubtitle: String = "",
    val recordCompletedHistory: Boolean = false,
    val schedulePhaseAlarm: Boolean = false,
    val cancelPhaseAlarm: Boolean = false,
    val startOrUpdateService: Boolean = false,
    val stopService: Boolean = false
) {
    companion object {
        fun noChange(state: ActiveTimerState): TransitionOutcome =
            TransitionOutcome(state = state, changed = false)
    }
}

/**
 * Shared timestamp-based state math reused by both [StandardCountdownEngine] and
 * [RepeatingSessionEngine] so pause, resume, adjust, reset, and reboot clock-anchoring
 * stay consistent with zero duplicated logic.
 */
internal object TimerPhaseMath {

    private const val CLOCK_DRIFT_REANCHOR_MS = 60_000L
    const val EARLY_ALARM_TOLERANCE_MS = 500L
    const val MIN_DURATION_MS = 1_000L

    fun nextSequence(cur: ActiveTimerState): Long = cur.phaseSequence + 1L

    fun pause(
        cur: ActiveTimerState,
        nowElapsed: Long
    ): TransitionOutcome {
        if (!cur.isRunning || !cur.phase.canTransitionTo(TimerPhase.PAUSED)) {
            return TransitionOutcome.noChange(cur)
        }
        val remaining = cur.remainingMs(nowElapsed)
        val elapsedInSegment = cur.elapsedInCurrentSegmentMs(nowElapsed)
        val next = cur.copy(
            phase = TimerPhase.PAUSED,
            pausedFromPhase = cur.phase,
            remainingMsWhenPaused = remaining,
            phaseSegmentDurationMs = 0L,
            phaseSequence = nextSequence(cur),
            accumulatedWorkMs = if (cur.phase == TimerPhase.WORK) {
                cur.accumulatedWorkMs + elapsedInSegment
            } else cur.accumulatedWorkMs,
            accumulatedRestMs = if (cur.phase == TimerPhase.REST) {
                cur.accumulatedRestMs + elapsedInSegment
            } else cur.accumulatedRestMs,
            phaseTotalDurationMs = cur.phaseTotalDurationMs.coerceAtLeast(remaining)
        )
        return TransitionOutcome(
            state = next,
            changed = true,
            cancelPhaseAlarm = true,
            startOrUpdateService = true
        )
    }

    fun resume(
        cur: ActiveTimerState,
        nowElapsed: Long,
        nowEpoch: Long
    ): TransitionOutcome {
        val resumePhase = cur.pausedFromPhase.takeIf { it == TimerPhase.WORK || it == TimerPhase.REST }
            ?: TimerPhase.WORK
        if (!cur.isPaused || !cur.phase.canTransitionTo(resumePhase)) {
            return TransitionOutcome.noChange(cur)
        }
        val remaining = cur.remainingMsWhenPaused.coerceAtLeast(MIN_DURATION_MS)
        // Keep phaseTotalDurationMs intact so the visual progress arc continues from where it paused,
        // while phaseSegmentDurationMs tracks only the newly resumed segment to avoid double-counting.
        val next = cur.copy(
            phase = resumePhase,
            pausedFromPhase = resumePhase,
            phaseTotalDurationMs = cur.phaseTotalDurationMs.coerceAtLeast(remaining),
            phaseSegmentDurationMs = remaining,
            phaseSequence = nextSequence(cur),
            phaseEndElapsedRealtimeMs = nowElapsed + remaining,
            phaseEndEpochMs = nowEpoch + remaining
        )
        return TransitionOutcome(
            state = next,
            changed = true,
            schedulePhaseAlarm = true,
            startOrUpdateService = true
        )
    }

    fun adjustTime(
        cur: ActiveTimerState,
        deltaMs: Long,
        nowElapsed: Long,
        nowEpoch: Long
    ): TransitionOutcome = when (cur.phase) {
        TimerPhase.WORK, TimerPhase.REST -> {
            val currentRemaining = cur.remainingMs(nowElapsed)
            val elapsedInSegment = cur.elapsedInCurrentSegmentMs(nowElapsed)
            val newRemaining = (currentRemaining + deltaMs).coerceAtLeast(MIN_DURATION_MS)
            val newTotal = cur.phaseTotalDurationMs.coerceAtLeast(newRemaining)
            val next = cur.copy(
                phaseTotalDurationMs = newTotal,
                phaseSegmentDurationMs = newRemaining,
                phaseSequence = nextSequence(cur),
                phaseEndElapsedRealtimeMs = nowElapsed + newRemaining,
                phaseEndEpochMs = nowEpoch + newRemaining,
                accumulatedWorkMs = if (cur.phase == TimerPhase.WORK) {
                    cur.accumulatedWorkMs + elapsedInSegment
                } else cur.accumulatedWorkMs,
                accumulatedRestMs = if (cur.phase == TimerPhase.REST) {
                    cur.accumulatedRestMs + elapsedInSegment
                } else cur.accumulatedRestMs
            )
            TransitionOutcome(
                state = next,
                changed = true,
                schedulePhaseAlarm = true,
                startOrUpdateService = true
            )
        }
        TimerPhase.PAUSED -> {
            val newRemaining = (cur.remainingMsWhenPaused + deltaMs).coerceAtLeast(MIN_DURATION_MS)
            val newTotal = cur.phaseTotalDurationMs.coerceAtLeast(newRemaining)
            val next = cur.copy(
                remainingMsWhenPaused = newRemaining,
                phaseTotalDurationMs = newTotal,
                phaseSequence = nextSequence(cur)
            )
            TransitionOutcome(
                state = next,
                changed = true,
                startOrUpdateService = true
            )
        }
        else -> TransitionOutcome.noChange(cur)
    }

    fun resetToIdle(cur: ActiveTimerState): ActiveTimerState = ActiveTimerState(
        mode = cur.mode,
        phase = TimerPhase.IDLE,
        pausedFromPhase = TimerPhase.WORK,
        label = cur.label,
        workDurationMs = cur.workDurationMs,
        restDurationMs = cur.restDurationMs,
        targetRepetitions = cur.targetRepetitions,
        currentCycle = 1,
        completedCycles = 0,
        phaseTotalDurationMs = cur.workDurationMs,
        phaseSegmentDurationMs = cur.workDurationMs,
        phaseSequence = nextSequence(cur),
        remainingMsWhenPaused = cur.workDurationMs,
        accumulatedWorkMs = 0L,
        accumulatedRestMs = 0L,
        sessionStartedEpochMs = 0L,
        sessionFinishedEpochMs = 0L,
        isSnoozeActive = false,
        snoozeEndElapsedRealtimeMs = 0L,
        snoozeEndEpochMs = 0L
    )

    fun dismissCompleted(cur: ActiveTimerState): TransitionOutcome {
        if (!cur.isCompleted && !cur.isSnoozeActive) {
            return TransitionOutcome.noChange(cur)
        }
        // Only clear back to IDLE if completed; if somehow active with snooze flag, just clear snooze fields.
        return if (cur.isCompleted) {
            TransitionOutcome(
                state = resetToIdle(cur),
                changed = true,
                cancelPhaseAlarm = true,
                stopService = false
            )
        } else {
            TransitionOutcome(
                state = cur.copy(
                    isSnoozeActive = false,
                    snoozeEndElapsedRealtimeMs = 0L,
                    snoozeEndEpochMs = 0L
                ),
                changed = true
            )
        }
    }

    fun anchorElapsedFromEpoch(
        state: ActiveTimerState,
        nowElapsed: Long,
        nowEpoch: Long,
        isAfterReboot: Boolean
    ): ActiveTimerState {
        if (!state.isRunning) return state
        val remainingByEpoch = state.phaseEndEpochMs - nowEpoch
        val monotonicRemaining = state.phaseEndElapsedRealtimeMs - nowElapsed
        val shouldReanchor = isAfterReboot ||
            state.phaseEndElapsedRealtimeMs <= 0L ||
            (state.phaseEndEpochMs > 0L && abs(monotonicRemaining - remainingByEpoch) > CLOCK_DRIFT_REANCHOR_MS)

        return if (shouldReanchor && state.phaseEndEpochMs > 0L) {
            state.copy(phaseEndElapsedRealtimeMs = nowElapsed + remainingByEpoch)
        } else {
            state
        }
    }

    fun buildSessionCompletedSubtitle(completedCycles: Int, totalElapsedMs: Long): String {
        val plural = if (completedCycles == 1) "" else "s"
        return "$completedCycles cycle$plural • ${TimeFormatter.formatElapsedExact(totalElapsedMs)}"
    }

    fun normalizeStartLabel(config: TimerConfig): String = config.label.trim()

    fun isStaleAlarmSequence(cur: ActiveTimerState, expectedSequence: Long?): Boolean {
        return expectedSequence != null && expectedSequence != cur.phaseSequence
    }

    fun computeElapsedTotals(cur: ActiveTimerState, nowElapsed: Long): Pair<Long, Long> {
        val elapsedInSegment = cur.elapsedInCurrentSegmentMs(nowElapsed)
        val totalWork = cur.accumulatedWorkMs + if (cur.phase == TimerPhase.WORK) elapsedInSegment else 0L
        val totalRest = cur.accumulatedRestMs + if (cur.phase == TimerPhase.REST) elapsedInSegment else 0L
        return totalWork to totalRest
    }
}
