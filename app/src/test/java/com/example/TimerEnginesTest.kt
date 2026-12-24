package com.example

import com.example.domain.ActiveTimerState
import com.example.domain.TimerConfig
import com.example.domain.TimerMode
import com.example.domain.TimerPhase
import com.example.engine.RepeatingSessionEngine
import com.example.engine.StandardCountdownEngine
import com.example.engine.TimerAlertType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerEnginesTest {

    private val standard = StandardCountdownEngine()
    private val repeating = RepeatingSessionEngine()

    @Test
    fun standard_pauseResume_preservesTotalDurationAndAccurateElapsed() {
        val cfg = TimerConfig(label = "Focus", mode = TimerMode.STANDARD, workDurationMs = 600_000L)
        val started = standard.start(ActiveTimerState(), cfg, nowElapsed = 1_000L, nowEpoch = 10_000L)
        assertEquals(TimerPhase.WORK, started.state.phase)
        assertEquals(600_000L, started.state.phaseTotalDurationMs)
        assertEquals(600_000L, started.state.phaseSegmentDurationMs)

        // Pause after 4 minutes
        val paused = standard.pause(started.state, nowElapsed = 241_000L)
        assertTrue(paused.changed)
        assertEquals(TimerPhase.PAUSED, paused.state.phase)
        assertEquals(360_000L, paused.state.remainingMsWhenPaused)
        assertEquals(240_000L, paused.state.accumulatedWorkMs)
        assertEquals(600_000L, paused.state.phaseTotalDurationMs)

        // Adjust +1m while paused -> must NOT add phantom elapsed time
        val adjusted = standard.adjustTime(paused.state, deltaMs = 60_000L, nowElapsed = 300_000L, nowEpoch = 310_000L)
        assertEquals(420_000L, adjusted.state.remainingMsWhenPaused)
        assertEquals(240_000L, adjusted.state.accumulatedWorkMs)
        assertEquals(600_000L, adjusted.state.phaseTotalDurationMs)

        // Resume -> progress ring total stays 10m, segment tracks 7m
        val resumed = standard.resume(adjusted.state, nowElapsed = 500_000L, nowEpoch = 510_000L)
        assertEquals(TimerPhase.WORK, resumed.state.phase)
        assertEquals(600_000L, resumed.state.phaseTotalDurationMs)
        assertEquals(420_000L, resumed.state.phaseSegmentDurationMs)
        assertEquals(240_000L, resumed.state.accumulatedWorkMs)

        // Complete at exact end
        val completed = standard.handleTimeout(
            resumed.state,
            nowElapsed = 920_000L,
            nowEpoch = 930_000L,
            expectedSequence = resumed.state.phaseSequence
        )
        assertEquals(TimerPhase.COMPLETED, completed.state.phase)
        assertEquals(660_000L, completed.state.accumulatedWorkMs) // 4m + 7m = 11m exact
        assertEquals(1, completed.state.completedCycles)
        assertEquals(TimerAlertType.SESSION_COMPLETE, completed.alert)
        assertTrue(completed.recordCompletedHistory)
    }

    @Test
    fun standard_staleSequenceAndInvalidTransitions_areIgnored() {
        val idle = ActiveTimerState(mode = TimerMode.STANDARD, phase = TimerPhase.IDLE)
        assertFalse(standard.pause(idle, nowElapsed = 1_000L).changed)
        assertFalse(standard.resume(idle, nowElapsed = 1_000L, nowEpoch = 1_000L).changed)

        val cfg = TimerConfig(mode = TimerMode.STANDARD, workDurationMs = 10_000L)
        val started = standard.start(idle, cfg, nowElapsed = 1_000L, nowEpoch = 10_000L)
        val staleSeq = started.state.phaseSequence - 1L
        val staleResult = standard.handleTimeout(
            started.state,
            nowElapsed = 11_000L,
            nowEpoch = 20_000L,
            expectedSequence = staleSeq
        )
        assertFalse(staleResult.changed)
        assertEquals(TimerPhase.WORK, staleResult.state.phase)

        // Early alarm reschedules instead of completing
        val earlyResult = standard.handleTimeout(
            started.state,
            nowElapsed = 8_000L,
            nowEpoch = 17_000L,
            expectedSequence = started.state.phaseSequence
        )
        assertFalse(earlyResult.changed)
        assertTrue(earlyResult.schedulePhaseAlarm)
    }

    @Test
    fun standard_adjustWhileRunning_tracksExactElapsed() {
        val cfg = TimerConfig(mode = TimerMode.STANDARD, workDurationMs = 120_000L)
        val started = standard.start(ActiveTimerState(), cfg, nowElapsed = 0L, nowEpoch = 0L)

        // After 30s (remaining 90s), add 60s -> new remaining 150s, total expands to 150s
        val adjusted = standard.adjustTime(started.state, deltaMs = 60_000L, nowElapsed = 30_000L, nowEpoch = 30_000L)
        assertEquals(30_000L, adjusted.state.accumulatedWorkMs)
        assertEquals(150_000L, adjusted.state.phaseSegmentDurationMs)
        assertEquals(150_000L, adjusted.state.phaseTotalDurationMs)
        assertNotEquals(started.state.phaseSequence, adjusted.state.phaseSequence)

        val finished = standard.handleTimeout(adjusted.state, nowElapsed = 180_000L, nowEpoch = 180_000L)
        assertEquals(180_000L, finished.state.accumulatedWorkMs)
    }

    @Test
    fun repeating_fullCycleTransitions_noTrailingRestAfterLastCycle() {
        val cfg = TimerConfig(
            label = "Intervals",
            mode = TimerMode.REPEATING,
            workDurationMs = 60_000L,
            restDurationMs = 30_000L,
            repetitions = 2,
            isUnlimited = false
        )
        val s0 = repeating.start(ActiveTimerState(), cfg, nowElapsed = 0L, nowEpoch = 1_000L).state
        assertEquals(TimerPhase.WORK, s0.phase)
        assertEquals("1 / 2", s0.cycleBadgeText)

        // End cycle 1 work -> enters REST (Waiting)
        val r1 = repeating.handleTimeout(s0, nowElapsed = 60_000L, nowEpoch = 61_000L)
        assertEquals(TimerPhase.REST, r1.state.phase)
        assertTrue(r1.state.isWaiting)
        assertEquals(1, r1.state.completedCycles)
        assertEquals(60_000L, r1.state.accumulatedWorkMs)
        assertEquals(TimerAlertType.CYCLE_COMPLETE, r1.alert)

        // End rest -> enters cycle 2 WORK
        val w2 = repeating.handleTimeout(r1.state, nowElapsed = 90_000L, nowEpoch = 91_000L)
        assertEquals(TimerPhase.WORK, w2.state.phase)
        assertEquals(2, w2.state.currentCycle)
        assertEquals(30_000L, w2.state.accumulatedRestMs)
        assertEquals(TimerAlertType.REST_COMPLETE, w2.alert)

        // End cycle 2 work -> completes immediately with no trailing rest
        val done = repeating.handleTimeout(w2.state, nowElapsed = 150_000L, nowEpoch = 151_000L)
        assertEquals(TimerPhase.COMPLETED, done.state.phase)
        assertEquals(2, done.state.completedCycles)
        assertEquals(120_000L, done.state.accumulatedWorkMs)
        assertEquals(30_000L, done.state.accumulatedRestMs)
        assertEquals(TimerAlertType.SESSION_COMPLETE, done.alert)
        assertTrue(done.recordCompletedHistory)
    }

    @Test
    fun repeating_zeroRestAndSkip_transitionAccurately() {
        val cfg = TimerConfig(
            mode = TimerMode.REPEATING,
            workDurationMs = 30_000L,
            restDurationMs = 0L,
            repetitions = 3,
            isUnlimited = false
        )
        val s0 = repeating.start(ActiveTimerState(), cfg, nowElapsed = 0L, nowEpoch = 0L).state
        val skipped = repeating.skipCurrentPhase(s0, nowElapsed = 10_000L, nowEpoch = 10_000L)
        assertEquals(TimerPhase.WORK, skipped.state.phase)
        assertEquals(2, skipped.state.currentCycle)
        assertEquals(1, skipped.state.completedCycles)
        assertEquals(10_000L, skipped.state.accumulatedWorkMs)
        assertNull(skipped.alert)
    }

    @Test
    fun repeating_unlimitedFastForwardAcrossThreeDays_isInstantAndExact() {
        val cfg = TimerConfig(
            mode = TimerMode.REPEATING,
            workDurationMs = 1_000L,
            restDurationMs = 1_000L,
            repetitions = 1,
            isUnlimited = true
        )
        val start = repeating.start(ActiveTimerState(), cfg, nowElapsed = 0L, nowEpoch = 1_000_000L).state
        // 3 days = 259,200 seconds = 129,600 full 2s cycles + 1.5s into cycle 129,601 (in REST with 500ms left)
        val downtimeMs = 3L * 24L * 60L * 60L * 1000L + 1_500L
        val recovered = repeating.recoverAfterInterruption(
            saved = start,
            nowElapsed = downtimeMs,
            nowEpoch = 1_000_000L + downtimeMs,
            isAfterReboot = false
        )
        assertEquals(TimerPhase.REST, recovered.state.phase)
        assertEquals(129_601, recovered.state.currentCycle)
        assertEquals(129_601, recovered.state.completedCycles)
        assertEquals(129_601_000L, recovered.state.accumulatedWorkMs)
        assertEquals(129_600_000L, recovered.state.accumulatedRestMs)
        assertEquals(500L, recovered.state.remainingMs(downtimeMs))
        assertTrue(recovered.state.phaseEndElapsedRealtimeMs > downtimeMs)
        assertTrue(recovered.schedulePhaseAlarm)
    }

    @Test
    fun repeating_finiteRecoveryAcrossReboot_reanchorsFromEpochAndCompletes() {
        val cfg = TimerConfig(
            mode = TimerMode.REPEATING,
            workDurationMs = 60_000L,
            restDurationMs = 30_000L,
            repetitions = 2,
            isUnlimited = false
        )
        val startEpoch = 1_700_000_000_000L
        val start = repeating.start(ActiveTimerState(), cfg, nowElapsed = 500_000L, nowEpoch = startEpoch).state

        // Simulate reboot: elapsedRealtime reset to 5_000L, epoch moved forward 50 seconds (still in cycle 1 WORK)
        val midReboot = repeating.recoverAfterInterruption(
            saved = start,
            nowElapsed = 5_000L,
            nowEpoch = startEpoch + 50_000L,
            isAfterReboot = true
        )
        assertEquals(TimerPhase.WORK, midReboot.state.phase)
        assertEquals(10_000L, midReboot.state.remainingMs(5_000L))
        assertEquals(15_000L, midReboot.state.phaseEndElapsedRealtimeMs)

        // Simulate reboot after full session expired (start + 2m30s = finish; check at +5m)
        val afterReboot = repeating.recoverAfterInterruption(
            saved = start,
            nowElapsed = 10_000L,
            nowEpoch = startEpoch + 300_000L,
            isAfterReboot = true
        )
        assertEquals(TimerPhase.COMPLETED, afterReboot.state.phase)
        assertEquals(2, afterReboot.state.completedCycles)
        assertEquals(120_000L, afterReboot.state.accumulatedWorkMs)
        assertEquals(30_000L, afterReboot.state.accumulatedRestMs)
        assertEquals(startEpoch + 150_000L, afterReboot.state.sessionFinishedEpochMs)
        assertTrue(afterReboot.recordCompletedHistory)
    }

    @Test
    fun repeating_finiteRecoveryLandingInLastWork_usesExactRemainingTime() {
        val cfg = TimerConfig(
            mode = TimerMode.REPEATING,
            workDurationMs = 60_000L,
            restDurationMs = 30_000L,
            repetitions = 3,
            isUnlimited = false
        )
        val start = repeating.start(ActiveTimerState(), cfg, nowElapsed = 0L, nowEpoch = 0L).state
        // 2 full cycles = 180s, plus 20s into cycle 3 WORK = 200s
        val recovered = repeating.recoverAfterInterruption(start, nowElapsed = 200_000L, nowEpoch = 200_000L, isAfterReboot = false)
        assertEquals(TimerPhase.WORK, recovered.state.phase)
        assertEquals(3, recovered.state.currentCycle)
        assertEquals(2, recovered.state.completedCycles)
        assertEquals(40_000L, recovered.state.remainingMs(200_000L))
        assertEquals(120_000L, recovered.state.accumulatedWorkMs)
        assertEquals(60_000L, recovered.state.accumulatedRestMs)
    }
}
