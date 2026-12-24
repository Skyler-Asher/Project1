package com.example.engine

import com.example.domain.ActiveTimerState
import com.example.domain.TimerConfig
import com.example.domain.TimerMode
import com.example.domain.TimerPhase

/**
 * Pure timestamp-based state machine for single-shot Standard countdown timers.
 * Kept intentionally independent of repeating cycle/waiting logic.
 */
class StandardCountdownEngine {

    fun start(
        previousState: ActiveTimerState,
        config: TimerConfig,
        nowElapsed: Long,
        nowEpoch: Long
    ): TransitionOutcome {
        val durationMs = config.safeWorkDurationMs
        val next = ActiveTimerState(
            mode = TimerMode.STANDARD,
            phase = TimerPhase.WORK,
            pausedFromPhase = TimerPhase.WORK,
            label = TimerPhaseMath.normalizeStartLabel(config),
            workDurationMs = durationMs,
            restDurationMs = 0L,
            targetRepetitions = 1,
            currentCycle = 1,
            completedCycles = 0,
            phaseTotalDurationMs = durationMs,
            phaseSegmentDurationMs = durationMs,
            phaseSequence = TimerPhaseMath.nextSequence(previousState),
            phaseEndElapsedRealtimeMs = nowElapsed + durationMs,
            phaseEndEpochMs = nowEpoch + durationMs,
            remainingMsWhenPaused = durationMs,
            accumulatedWorkMs = 0L,
            accumulatedRestMs = 0L,
            sessionStartedEpochMs = nowEpoch,
            sessionFinishedEpochMs = 0L,
            isSnoozeActive = false,
            snoozeEndElapsedRealtimeMs = 0L,
            snoozeEndEpochMs = 0L
        )
        return TransitionOutcome(
            state = next,
            changed = true,
            schedulePhaseAlarm = true,
            startOrUpdateService = true
        )
    }

    fun pause(cur: ActiveTimerState, nowElapsed: Long): TransitionOutcome =
        TimerPhaseMath.pause(cur, nowElapsed)

    fun resume(cur: ActiveTimerState, nowElapsed: Long, nowEpoch: Long): TransitionOutcome =
        TimerPhaseMath.resume(cur, nowElapsed, nowEpoch)

    fun adjustTime(
        cur: ActiveTimerState,
        deltaMs: Long,
        nowElapsed: Long,
        nowEpoch: Long
    ): TransitionOutcome = TimerPhaseMath.adjustTime(cur, deltaMs, nowElapsed, nowEpoch)

    fun handleTimeout(
        cur: ActiveTimerState,
        nowElapsed: Long,
        nowEpoch: Long,
        expectedSequence: Long? = null
    ): TransitionOutcome {
        if (cur.phase != TimerPhase.WORK) return TransitionOutcome.noChange(cur)
        if (TimerPhaseMath.isStaleAlarmSequence(cur, expectedSequence)) {
            return TransitionOutcome.noChange(cur)
        }
        val remaining = cur.phaseEndElapsedRealtimeMs - nowElapsed
        if (remaining > TimerPhaseMath.EARLY_ALARM_TOLERANCE_MS) {
            return TransitionOutcome(
                state = cur,
                changed = false,
                schedulePhaseAlarm = true
            )
        }
        val finished = completeState(cur, finishedEpochMs = nowEpoch)
        return TransitionOutcome(
            state = finished,
            changed = true,
            alert = TimerAlertType.SESSION_COMPLETE,
            alertTitle = "Session Completed!",
            alertSubtitle = TimerPhaseMath.buildSessionCompletedSubtitle(
                completedCycles = finished.completedCycles,
                totalElapsedMs = finished.accumulatedWorkMs
            ),
            recordCompletedHistory = true,
            cancelPhaseAlarm = true,
            stopService = true
        )
    }

    fun recoverAfterInterruption(
        saved: ActiveTimerState,
        nowElapsed: Long,
        nowEpoch: Long,
        isAfterReboot: Boolean
    ): TransitionOutcome {
        if (saved.phase != TimerPhase.WORK) return TransitionOutcome.noChange(saved)
        val anchored = TimerPhaseMath.anchorElapsedFromEpoch(saved, nowElapsed, nowEpoch, isAfterReboot)
        return if (anchored.phaseEndElapsedRealtimeMs <= nowElapsed) {
            val finishedEpoch = if (anchored.phaseEndEpochMs > 0L) anchored.phaseEndEpochMs else nowEpoch
            val finished = completeState(anchored, finishedEpochMs = finishedEpoch)
            TransitionOutcome(
                state = finished,
                changed = true,
                alert = TimerAlertType.SESSION_COMPLETE,
                alertTitle = "Session Completed!",
                alertSubtitle = TimerPhaseMath.buildSessionCompletedSubtitle(
                    completedCycles = finished.completedCycles,
                    totalElapsedMs = finished.accumulatedWorkMs
                ),
                recordCompletedHistory = true,
                cancelPhaseAlarm = true,
                stopService = true
            )
        } else {
            TransitionOutcome(
                state = anchored,
                changed = anchored != saved,
                schedulePhaseAlarm = true,
                startOrUpdateService = true
            )
        }
    }

    fun stopAndReset(cur: ActiveTimerState): TransitionOutcome = TransitionOutcome(
        state = TimerPhaseMath.resetToIdle(cur),
        changed = true,
        cancelPhaseAlarm = true,
        stopService = true
    )

    fun dismissCompleted(cur: ActiveTimerState): TransitionOutcome =
        TimerPhaseMath.dismissCompleted(cur)

    private fun completeState(cur: ActiveTimerState, finishedEpochMs: Long): ActiveTimerState {
        val totalWork = cur.accumulatedWorkMs + cur.effectiveSegmentDurationMs
        return cur.copy(
            phase = TimerPhase.COMPLETED,
            pausedFromPhase = TimerPhase.WORK,
            completedCycles = 1,
            accumulatedWorkMs = totalWork,
            remainingMsWhenPaused = 0L,
            phaseSegmentDurationMs = 0L,
            phaseSequence = TimerPhaseMath.nextSequence(cur),
            sessionFinishedEpochMs = finishedEpochMs
        )
    }
}
