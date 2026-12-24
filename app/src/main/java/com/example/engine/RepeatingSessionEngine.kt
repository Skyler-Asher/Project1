package com.example.engine

import com.example.domain.ActiveTimerState
import com.example.domain.TimeFormatter
import com.example.domain.TimerConfig
import com.example.domain.TimerMode
import com.example.domain.TimerPhase

/**
 * Independent repeating interval session engine managing repetitions, waiting/rest periods,
 * cycle transitions, skipping, and O(1) interruption recovery across arbitrary downtime
 * (including unlimited repetition sessions).
 */
class RepeatingSessionEngine {

    fun start(
        previousState: ActiveTimerState,
        config: TimerConfig,
        nowElapsed: Long,
        nowEpoch: Long
    ): TransitionOutcome {
        val workMs = config.safeWorkDurationMs
        val restMs = config.safeRestDurationMs
        val targetReps = if (config.isUnlimited) null else config.safeRepetitions
        val next = ActiveTimerState(
            mode = TimerMode.REPEATING,
            phase = TimerPhase.WORK,
            pausedFromPhase = TimerPhase.WORK,
            label = TimerPhaseMath.normalizeStartLabel(config),
            workDurationMs = workMs,
            restDurationMs = restMs,
            targetRepetitions = targetReps,
            currentCycle = 1,
            completedCycles = 0,
            phaseTotalDurationMs = workMs,
            phaseSegmentDurationMs = workMs,
            phaseSequence = TimerPhaseMath.nextSequence(previousState),
            phaseEndElapsedRealtimeMs = nowElapsed + workMs,
            phaseEndEpochMs = nowEpoch + workMs,
            remainingMsWhenPaused = workMs,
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

    fun skipCurrentPhase(
        cur: ActiveTimerState,
        nowElapsed: Long,
        nowEpoch: Long
    ): TransitionOutcome {
        if (!cur.isActiveOrPaused) return TransitionOutcome.noChange(cur)
        val effectivePhase = if (cur.isPaused) cur.pausedFromPhase else cur.phase
        val elapsedInSegment = cur.elapsedInCurrentSegmentMs(nowElapsed)

        return if (effectivePhase == TimerPhase.WORK) {
            val updated = cur.copy(accumulatedWorkMs = cur.accumulatedWorkMs + elapsedInSegment)
            advanceAfterWork(updated, nowElapsed, nowEpoch, fireAlarm = false)
        } else {
            val updated = cur.copy(accumulatedRestMs = cur.accumulatedRestMs + elapsedInSegment)
            advanceAfterRest(updated, nowElapsed, nowEpoch, fireAlarm = false)
        }
    }

    fun handleTimeout(
        cur: ActiveTimerState,
        nowElapsed: Long,
        nowEpoch: Long,
        expectedSequence: Long? = null
    ): TransitionOutcome {
        if (!cur.isRunning) return TransitionOutcome.noChange(cur)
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

        return if (cur.phase == TimerPhase.WORK) {
            val updated = cur.copy(accumulatedWorkMs = cur.accumulatedWorkMs + cur.effectiveSegmentDurationMs)
            advanceAfterWork(updated, nowElapsed, nowEpoch, fireAlarm = true)
        } else {
            val updated = cur.copy(accumulatedRestMs = cur.accumulatedRestMs + cur.effectiveSegmentDurationMs)
            advanceAfterRest(updated, nowElapsed, nowEpoch, fireAlarm = true)
        }
    }

    /**
     * Fast-forwards through any phases that elapsed during process termination or device reboot
     * in O(1) time without spamming stale intermediate alarms or risking alarm storms on
     * unlimited timers.
     */
    fun recoverAfterInterruption(
        saved: ActiveTimerState,
        nowElapsed: Long,
        nowEpoch: Long,
        isAfterReboot: Boolean
    ): TransitionOutcome {
        if (!saved.isRunning) return TransitionOutcome.noChange(saved)
        var working = TimerPhaseMath.anchorElapsedFromEpoch(saved, nowElapsed, nowEpoch, isAfterReboot)

        if (working.phaseEndElapsedRealtimeMs > nowElapsed) {
            return TransitionOutcome(
                state = working,
                changed = working != saved,
                schedulePhaseAlarm = true,
                startOrUpdateService = true
            )
        }

        val workMs = working.workDurationMs.coerceAtLeast(TimerPhaseMath.MIN_DURATION_MS)
        val restMs = working.restDurationMs.coerceAtLeast(0L)
        val fullCycleMs = workMs + restMs

        // Step 1: Resolve the single in-flight phase that expired first using its true segment length.
        val firstPhaseEndElapsed = working.phaseEndElapsedRealtimeMs
        val firstPhaseEndEpoch = if (working.phaseEndEpochMs > 0L) working.phaseEndEpochMs else nowEpoch

        if (working.phase == TimerPhase.WORK) {
            val doneCycles = working.completedCycles + 1
            val workTotal = working.accumulatedWorkMs + working.effectiveSegmentDurationMs
            val reachedTarget = working.targetRepetitions != null && doneCycles >= working.targetRepetitions
            if (reachedTarget) {
                return buildCompletedOutcome(
                    cur = working.copy(
                        completedCycles = doneCycles,
                        accumulatedWorkMs = workTotal
                    ),
                    finishedEpochMs = firstPhaseEndEpoch
                )
            }
            working = if (restMs > 0L) {
                working.copy(
                    phase = TimerPhase.REST,
                    pausedFromPhase = TimerPhase.REST,
                    completedCycles = doneCycles,
                    accumulatedWorkMs = workTotal,
                    phaseTotalDurationMs = restMs,
                    phaseSegmentDurationMs = restMs,
                    phaseEndElapsedRealtimeMs = firstPhaseEndElapsed + restMs,
                    phaseEndEpochMs = firstPhaseEndEpoch + restMs,
                    remainingMsWhenPaused = restMs
                )
            } else {
                working.copy(
                    phase = TimerPhase.WORK,
                    pausedFromPhase = TimerPhase.WORK,
                    currentCycle = working.currentCycle + 1,
                    completedCycles = doneCycles,
                    accumulatedWorkMs = workTotal,
                    phaseTotalDurationMs = workMs,
                    phaseSegmentDurationMs = workMs,
                    phaseEndElapsedRealtimeMs = firstPhaseEndElapsed + workMs,
                    phaseEndEpochMs = firstPhaseEndEpoch + workMs,
                    remainingMsWhenPaused = workMs
                )
            }
        } else {
            // In-flight REST phase finished -> align to start of next WORK cycle
            val restTotal = working.accumulatedRestMs + working.effectiveSegmentDurationMs
            working = working.copy(
                phase = TimerPhase.WORK,
                pausedFromPhase = TimerPhase.WORK,
                currentCycle = working.currentCycle + 1,
                accumulatedRestMs = restTotal,
                phaseTotalDurationMs = workMs,
                phaseSegmentDurationMs = workMs,
                phaseEndElapsedRealtimeMs = firstPhaseEndElapsed + workMs,
                phaseEndEpochMs = firstPhaseEndEpoch + workMs,
                remainingMsWhenPaused = workMs
            )
        }

        // If already back in the future after resolving the in-flight phase, resume here.
        if (working.phaseEndElapsedRealtimeMs > nowElapsed) {
            val next = working.copy(phaseSequence = TimerPhaseMath.nextSequence(saved))
            return TransitionOutcome(
                state = next,
                changed = true,
                schedulePhaseAlarm = true,
                startOrUpdateService = true
            )
        }

        // Step 2: If currently in REST and it also expired, advance cleanly to the start of a WORK cycle.
        if (working.phase == TimerPhase.REST && working.phaseEndElapsedRealtimeMs <= nowElapsed) {
            val restEndElapsed = working.phaseEndElapsedRealtimeMs
            val restEndEpoch = working.phaseEndEpochMs
            working = working.copy(
                phase = TimerPhase.WORK,
                pausedFromPhase = TimerPhase.WORK,
                currentCycle = working.currentCycle + 1,
                accumulatedRestMs = working.accumulatedRestMs + restMs,
                phaseTotalDurationMs = workMs,
                phaseSegmentDurationMs = workMs,
                phaseEndElapsedRealtimeMs = restEndElapsed + workMs,
                phaseEndEpochMs = restEndEpoch + workMs,
                remainingMsWhenPaused = workMs
            )
            if (working.phaseEndElapsedRealtimeMs > nowElapsed) {
                val next = working.copy(phaseSequence = TimerPhaseMath.nextSequence(saved))
                return TransitionOutcome(
                    state = next,
                    changed = true,
                    schedulePhaseAlarm = true,
                    startOrUpdateService = true
                )
            }
        }

        // Step 3: We are guaranteed to be at the start of a WORK cycle whose end <= nowElapsed.
        // Compute elapsed time since the START of this WORK cycle.
        val workStartElapsed = working.phaseEndElapsedRealtimeMs - workMs
        val workStartEpoch = working.phaseEndEpochMs - workMs
        val overdueFromWorkStart = (nowElapsed - workStartElapsed).coerceAtLeast(0L)

        val remainingReps = working.targetRepetitions?.let { (it - working.completedCycles).coerceAtLeast(1) }
        if (remainingReps != null) {
            // Finite session: last cycle finishes at the end of its WORK phase (no trailing rest).
            val fullCyclesBeforeLast = (remainingReps - 1).toLong()
            val timeToFinishMs = safeMulAdd(fullCyclesBeforeLast, fullCycleMs, workMs)
            if (timeToFinishMs != null && overdueFromWorkStart >= timeToFinishMs) {
                return buildCompletedOutcome(
                    cur = working.copy(
                        currentCycle = working.targetRepetitions,
                        completedCycles = working.targetRepetitions,
                        accumulatedWorkMs = working.accumulatedWorkMs + remainingReps.toLong() * workMs,
                        accumulatedRestMs = working.accumulatedRestMs + fullCyclesBeforeLast * restMs
                    ),
                    finishedEpochMs = workStartEpoch + timeToFinishMs
                )
            }
        }

        val maxSafeCycles = ((Int.MAX_VALUE / 2) - working.currentCycle).coerceAtLeast(0).toLong()
        val fullCyclesToSkip = (overdueFromWorkStart / fullCycleMs)
            .let { if (remainingReps != null) minOf(it, (remainingReps - 1).toLong()) else it }
            .coerceAtMost(maxSafeCycles)

        val skippedMs = fullCyclesToSkip * fullCycleMs
        val remAfterFullCycles = overdueFromWorkStart - skippedMs
        val cycleBaseElapsed = workStartElapsed + skippedMs
        val cycleBaseEpoch = workStartEpoch + skippedMs

        var updated = working.copy(
            currentCycle = working.currentCycle + fullCyclesToSkip.toInt(),
            completedCycles = working.completedCycles + fullCyclesToSkip.toInt(),
            accumulatedWorkMs = working.accumulatedWorkMs + fullCyclesToSkip * workMs,
            accumulatedRestMs = working.accumulatedRestMs + fullCyclesToSkip * restMs
        )

        // At most one partial cycle remains (remAfterFullCycles < fullCycleMs).
        updated = if (remAfterFullCycles >= workMs && restMs > 0L) {
            updated.copy(
                phase = TimerPhase.REST,
                pausedFromPhase = TimerPhase.REST,
                completedCycles = updated.completedCycles + 1,
                accumulatedWorkMs = updated.accumulatedWorkMs + workMs,
                phaseTotalDurationMs = restMs,
                phaseSegmentDurationMs = restMs,
                phaseEndElapsedRealtimeMs = cycleBaseElapsed + fullCycleMs,
                phaseEndEpochMs = cycleBaseEpoch + fullCycleMs,
                remainingMsWhenPaused = restMs
            )
        } else {
            // Ensure phaseEnd is strictly in the future even if cycle count hit maxSafeCycles
            val endElapsed = (cycleBaseElapsed + workMs).coerceAtLeast(nowElapsed + TimerPhaseMath.MIN_DURATION_MS)
            val deltaToFuture = endElapsed - (cycleBaseElapsed + workMs)
            updated.copy(
                phase = TimerPhase.WORK,
                pausedFromPhase = TimerPhase.WORK,
                phaseTotalDurationMs = workMs,
                phaseSegmentDurationMs = workMs,
                phaseEndElapsedRealtimeMs = endElapsed,
                phaseEndEpochMs = cycleBaseEpoch + workMs + deltaToFuture,
                remainingMsWhenPaused = workMs
            )
        }

        val finalState = updated.copy(phaseSequence = TimerPhaseMath.nextSequence(saved))
        return TransitionOutcome(
            state = finalState,
            changed = true,
            schedulePhaseAlarm = true,
            startOrUpdateService = true
        )
    }

    fun stopAndReset(cur: ActiveTimerState): TransitionOutcome = TransitionOutcome(
        state = TimerPhaseMath.resetToIdle(cur),
        changed = true,
        cancelPhaseAlarm = true,
        stopService = true
    )

    fun dismissCompleted(cur: ActiveTimerState): TransitionOutcome =
        TimerPhaseMath.dismissCompleted(cur)

    private fun advanceAfterWork(
        cur: ActiveTimerState,
        nowElapsed: Long,
        nowEpoch: Long,
        fireAlarm: Boolean
    ): TransitionOutcome {
        val doneCycles = cur.completedCycles + 1
        val reachedTarget = cur.targetRepetitions != null && doneCycles >= cur.targetRepetitions
        if (reachedTarget) {
            return buildCompletedOutcome(
                cur = cur.copy(completedCycles = doneCycles),
                finishedEpochMs = nowEpoch,
                fireAlarm = fireAlarm
            )
        }

        val cycleLabel = "Cycle ${cur.currentCycle} completed"
        return if (cur.restDurationMs > 0L) {
            val restNext = cur.copy(
                phase = TimerPhase.REST,
                pausedFromPhase = TimerPhase.REST,
                completedCycles = doneCycles,
                phaseTotalDurationMs = cur.restDurationMs,
                phaseSegmentDurationMs = cur.restDurationMs,
                phaseSequence = TimerPhaseMath.nextSequence(cur),
                phaseEndElapsedRealtimeMs = nowElapsed + cur.restDurationMs,
                phaseEndEpochMs = nowEpoch + cur.restDurationMs,
                remainingMsWhenPaused = cur.restDurationMs
            )
            TransitionOutcome(
                state = restNext,
                changed = true,
                alert = if (fireAlarm) TimerAlertType.CYCLE_COMPLETE else null,
                alertTitle = cycleLabel,
                alertSubtitle = "Starting ${TimeFormatter.formatDurationCompact(cur.restDurationMs)} rest",
                schedulePhaseAlarm = true,
                startOrUpdateService = true
            )
        } else {
            val nextCycle = cur.copy(
                phase = TimerPhase.WORK,
                pausedFromPhase = TimerPhase.WORK,
                currentCycle = cur.currentCycle + 1,
                completedCycles = doneCycles,
                phaseTotalDurationMs = cur.workDurationMs,
                phaseSegmentDurationMs = cur.workDurationMs,
                phaseSequence = TimerPhaseMath.nextSequence(cur),
                phaseEndElapsedRealtimeMs = nowElapsed + cur.workDurationMs,
                phaseEndEpochMs = nowEpoch + cur.workDurationMs,
                remainingMsWhenPaused = cur.workDurationMs
            )
            TransitionOutcome(
                state = nextCycle,
                changed = true,
                alert = if (fireAlarm) TimerAlertType.CYCLE_COMPLETE else null,
                alertTitle = cycleLabel,
                alertSubtitle = "Starting cycle ${nextCycle.cycleBadgeText}",
                schedulePhaseAlarm = true,
                startOrUpdateService = true
            )
        }
    }

    private fun advanceAfterRest(
        cur: ActiveTimerState,
        nowElapsed: Long,
        nowEpoch: Long,
        fireAlarm: Boolean
    ): TransitionOutcome {
        val nextWork = cur.copy(
            phase = TimerPhase.WORK,
            pausedFromPhase = TimerPhase.WORK,
            currentCycle = cur.currentCycle + 1,
            phaseTotalDurationMs = cur.workDurationMs,
            phaseSegmentDurationMs = cur.workDurationMs,
            phaseSequence = TimerPhaseMath.nextSequence(cur),
            phaseEndElapsedRealtimeMs = nowElapsed + cur.workDurationMs,
            phaseEndEpochMs = nowEpoch + cur.workDurationMs,
            remainingMsWhenPaused = cur.workDurationMs
        )
        return TransitionOutcome(
            state = nextWork,
            changed = true,
            alert = if (fireAlarm) TimerAlertType.REST_COMPLETE else null,
            alertTitle = "Rest period ended",
            alertSubtitle = "Starting cycle ${nextWork.cycleBadgeText}",
            schedulePhaseAlarm = true,
            startOrUpdateService = true
        )
    }

    private fun buildCompletedOutcome(
        cur: ActiveTimerState,
        finishedEpochMs: Long,
        fireAlarm: Boolean = true
    ): TransitionOutcome {
        val finished = cur.copy(
            phase = TimerPhase.COMPLETED,
            pausedFromPhase = TimerPhase.WORK,
            remainingMsWhenPaused = 0L,
            phaseSegmentDurationMs = 0L,
            phaseSequence = TimerPhaseMath.nextSequence(cur),
            sessionFinishedEpochMs = finishedEpochMs
        )
        val total = finished.accumulatedWorkMs + finished.accumulatedRestMs
        return TransitionOutcome(
            state = finished,
            changed = true,
            alert = if (fireAlarm) TimerAlertType.SESSION_COMPLETE else null,
            alertTitle = "Session Completed!",
            alertSubtitle = TimerPhaseMath.buildSessionCompletedSubtitle(finished.completedCycles, total),
            recordCompletedHistory = true,
            cancelPhaseAlarm = true,
            stopService = true
        )
    }

    private fun safeMulAdd(a: Long, b: Long, c: Long): Long? {
        if (a == 0L || b == 0L) return c
        if (a > (Long.MAX_VALUE - c) / b) return null
        return a * b + c
    }
}
