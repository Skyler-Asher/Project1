package com.example.domain

import com.example.R
import java.util.Locale

enum class TimerMode {
    REPEATING,
    STANDARD
}

/**
 * Lifecycle state for both standard countdown and repeating interval timers.
 * - [IDLE]: Ready to configure or start.
 * - [WORK]: Running an active countdown or work cycle.
 * - [REST]: Waiting period between cycles in repeating timer mode.
 * - [PAUSED]: Running phase temporarily halted with preserved remaining duration.
 * - [COMPLETED]: All target cycles (or standard countdown) finished.
 */
enum class TimerPhase {
    IDLE,
    WORK,
    REST,
    PAUSED,
    COMPLETED;

    val isWaitingState: Boolean
        get() = this == REST

    fun canTransitionTo(target: TimerPhase): Boolean = when (this) {
        IDLE -> target == IDLE || target == WORK
        WORK -> target == WORK || target == REST || target == PAUSED || target == COMPLETED || target == IDLE
        REST -> target == WORK || target == PAUSED || target == COMPLETED || target == IDLE
        PAUSED -> target == WORK || target == REST || target == COMPLETED || target == IDLE
        COMPLETED -> target == COMPLETED || target == WORK || target == IDLE
    }
}

enum class AlarmLevel {
    CYCLE_COMPLETE,
    REST_COMPLETE,
    SESSION_COMPLETE
}

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK
}

enum class VibrationIntensity {
    LIGHT,
    MEDIUM,
    STRONG
}

enum class BuiltInSound(
    val id: String,
    val label: String,
    val description: String,
    val rawResId: Int
) {
    SOFT_BELL(
        id = "soft_bell",
        label = "Soft Bell",
        description = "Clear, calm two-tone chime",
        rawResId = R.raw.chime_soft_bell
    ),
    WARM_MARIMBA(
        id = "warm_marimba",
        label = "Warm Marimba",
        description = "Subtle rising fifth wooden tap",
        rawResId = R.raw.chime_warm_marimba
    ),
    CRYSTAL_PING(
        id = "crystal_ping",
        label = "Crystal Ping",
        description = "Minimal pure airy tone",
        rawResId = R.raw.chime_crystal_ping
    ),
    DUAL_PULSE(
        id = "dual_pulse",
        label = "Dual Pulse",
        description = "Gentle rhythmic double chime",
        rawResId = R.raw.chime_dual_pulse
    ),
    HORIZON_CHORD(
        id = "horizon_chord",
        label = "Horizon Chord",
        description = "Warm ascending finish chord",
        rawResId = R.raw.chime_horizon_chord
    ),
    ZEN_GONG(
        id = "zen_gong",
        label = "Zen Gong",
        description = "Deep resonant slate bell",
        rawResId = R.raw.chime_zen_gong
    );

    companion object {
        fun fromId(id: String): BuiltInSound =
            entries.find { it.id == id } ?: SOFT_BELL
    }
}

data class AlarmConfig(
    val level: AlarmLevel,
    val soundEnabled: Boolean,
    val soundId: String,
    val customAudioUri: String? = null,
    val customAudioName: String? = null,
    val volume: Float,
    val gradualVolumeIncrease: Boolean,
    val durationSeconds: Int,
    val repeatUntilDismissed: Boolean,
    val vibrationEnabled: Boolean,
    val vibrationIntensity: VibrationIntensity,
    val snoozeMinutes: Int = 5
) {
    val activeSoundLabel: String
        get() = if (!customAudioUri.isNullOrBlank()) {
            customAudioName?.takeIf { it.isNotBlank() } ?: "Custom Audio"
        } else {
            BuiltInSound.fromId(soundId).label
        }

    companion object {
        fun defaultFor(level: AlarmLevel): AlarmConfig = when (level) {
            AlarmLevel.CYCLE_COMPLETE -> AlarmConfig(
                level = AlarmLevel.CYCLE_COMPLETE,
                soundEnabled = true,
                soundId = BuiltInSound.SOFT_BELL.id,
                volume = 0.72f,
                gradualVolumeIncrease = false,
                durationSeconds = 3,
                repeatUntilDismissed = false,
                vibrationEnabled = true,
                vibrationIntensity = VibrationIntensity.LIGHT,
                snoozeMinutes = 5
            )
            AlarmLevel.REST_COMPLETE -> AlarmConfig(
                level = AlarmLevel.REST_COMPLETE,
                soundEnabled = true,
                soundId = BuiltInSound.WARM_MARIMBA.id,
                volume = 0.58f,
                gradualVolumeIncrease = false,
                durationSeconds = 2,
                repeatUntilDismissed = false,
                vibrationEnabled = true,
                vibrationIntensity = VibrationIntensity.LIGHT,
                snoozeMinutes = 5
            )
            AlarmLevel.SESSION_COMPLETE -> AlarmConfig(
                level = AlarmLevel.SESSION_COMPLETE,
                soundEnabled = true,
                soundId = BuiltInSound.HORIZON_CHORD.id,
                volume = 0.90f,
                gradualVolumeIncrease = true,
                durationSeconds = 15,
                repeatUntilDismissed = true,
                vibrationEnabled = true,
                vibrationIntensity = VibrationIntensity.STRONG,
                snoozeMinutes = 5
            )
        }
    }
}

data class ThreeLevelAlarmSettings(
    val cycleComplete: AlarmConfig = AlarmConfig.defaultFor(AlarmLevel.CYCLE_COMPLETE),
    val restComplete: AlarmConfig = AlarmConfig.defaultFor(AlarmLevel.REST_COMPLETE),
    val sessionComplete: AlarmConfig = AlarmConfig.defaultFor(AlarmLevel.SESSION_COMPLETE),
    val respectDoNotDisturb: Boolean = true
) {
    fun forLevel(level: AlarmLevel): AlarmConfig = when (level) {
        AlarmLevel.CYCLE_COMPLETE -> cycleComplete
        AlarmLevel.REST_COMPLETE -> restComplete
        AlarmLevel.SESSION_COMPLETE -> sessionComplete
    }

    fun update(config: AlarmConfig): ThreeLevelAlarmSettings = when (config.level) {
        AlarmLevel.CYCLE_COMPLETE -> copy(cycleComplete = config)
        AlarmLevel.REST_COMPLETE -> copy(restComplete = config)
        AlarmLevel.SESSION_COMPLETE -> copy(sessionComplete = config)
    }
}

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val keepScreenAwake: Boolean = false,
    val alarms: ThreeLevelAlarmSettings = ThreeLevelAlarmSettings()
)

data class TimerConfig(
    val label: String = "",
    val mode: TimerMode = TimerMode.REPEATING,
    val workDurationMs: Long = 15L * 60L * 1000L, // Default: 15 minutes
    val restDurationMs: Long = 60L * 1000L,        // Default: 1 minute (adjustable to 0)
    val repetitions: Int = 1,                      // Default: x1
    val isUnlimited: Boolean = false
) {
    val safeWorkDurationMs: Long get() = workDurationMs.coerceAtLeast(1000L)
    val safeRestDurationMs: Long get() = restDurationMs.coerceAtLeast(0L)
    val safeRepetitions: Int get() = repetitions.coerceIn(1, 999)
}

data class ActiveAlarmBanner(
    val level: AlarmLevel,
    val title: String,
    val subtitle: String,
    val canSnooze: Boolean,
    val triggeredAtEpochMs: Long = System.currentTimeMillis()
)

data class CompletionSummary(
    val label: String,
    val mode: TimerMode,
    val completedCycles: Int,
    val targetRepetitions: Int?,
    val totalWorkElapsedMs: Long,
    val totalRestElapsedMs: Long,
    val finishedAtEpochMs: Long,
    val sourceConfig: TimerConfig
) {
    val totalElapsedMs: Long get() = totalWorkElapsedMs + totalRestElapsedMs
}

data class ActiveTimerState(
    val mode: TimerMode = TimerMode.REPEATING,
    val phase: TimerPhase = TimerPhase.IDLE,
    val pausedFromPhase: TimerPhase = TimerPhase.WORK,
    val label: String = "",
    val workDurationMs: Long = 15L * 60L * 1000L,
    val restDurationMs: Long = 60L * 1000L,
    val targetRepetitions: Int? = 1, // null means unlimited
    val currentCycle: Int = 1,
    val completedCycles: Int = 0,
    val phaseTotalDurationMs: Long = 15L * 60L * 1000L,
    /**
     * Remaining milliseconds captured when the current continuous running segment started.
     * Kept separate from [phaseTotalDurationMs] so pausing, resuming, and adjusting time
     * never reset the progress ring or double-count elapsed time.
     */
    val phaseSegmentDurationMs: Long = 15L * 60L * 1000L,
    /**
     * Monotonic transition counter used to reject stale AlarmManager broadcasts from earlier phases.
     */
    val phaseSequence: Long = 0L,
    val phaseEndElapsedRealtimeMs: Long = 0L,
    val phaseEndEpochMs: Long = 0L,
    val remainingMsWhenPaused: Long = 15L * 60L * 1000L,
    val accumulatedWorkMs: Long = 0L,
    val accumulatedRestMs: Long = 0L,
    val sessionStartedEpochMs: Long = 0L,
    val sessionFinishedEpochMs: Long = 0L,
    val isSnoozeActive: Boolean = false,
    val snoozeEndElapsedRealtimeMs: Long = 0L,
    val snoozeEndEpochMs: Long = 0L
) {
    val isIdle: Boolean
        get() = phase == TimerPhase.IDLE

    val isRunning: Boolean
        get() = phase == TimerPhase.WORK || phase == TimerPhase.REST

    val isWaiting: Boolean
        get() = phase == TimerPhase.REST

    val isPaused: Boolean
        get() = phase == TimerPhase.PAUSED

    val isCompleted: Boolean
        get() = phase == TimerPhase.COMPLETED

    val isActiveOrPaused: Boolean
        get() = phase == TimerPhase.WORK || phase == TimerPhase.REST || phase == TimerPhase.PAUSED

    val isRestPhase: Boolean
        get() = phase == TimerPhase.REST || (phase == TimerPhase.PAUSED && pausedFromPhase == TimerPhase.REST)

    val effectiveSegmentDurationMs: Long
        get() = if (phaseSegmentDurationMs > 0L) phaseSegmentDurationMs else phaseTotalDurationMs.coerceAtLeast(0L)

    val cycleBadgeText: String
        get() = if (targetRepetitions == null) {
            "$currentCycle / ∞"
        } else {
            "$currentCycle / $targetRepetitions"
        }

    fun toConfig(): TimerConfig = TimerConfig(
        label = label,
        mode = mode,
        workDurationMs = workDurationMs,
        restDurationMs = restDurationMs,
        repetitions = targetRepetitions ?: 1,
        isUnlimited = targetRepetitions == null
    )

    fun remainingMs(nowElapsedRealtimeMs: Long): Long = when (phase) {
        TimerPhase.WORK, TimerPhase.REST -> (phaseEndElapsedRealtimeMs - nowElapsedRealtimeMs).coerceAtLeast(0L)
        TimerPhase.PAUSED -> remainingMsWhenPaused.coerceAtLeast(0L)
        TimerPhase.COMPLETED -> 0L
        TimerPhase.IDLE -> workDurationMs
    }

    fun elapsedInCurrentSegmentMs(nowElapsedRealtimeMs: Long): Long = when (phase) {
        TimerPhase.WORK, TimerPhase.REST -> {
            val remaining = remainingMs(nowElapsedRealtimeMs)
            (effectiveSegmentDurationMs - remaining).coerceAtLeast(0L)
        }
        else -> 0L
    }

    fun remainingMsByEpoch(nowEpochMs: Long): Long = when (phase) {
        TimerPhase.WORK, TimerPhase.REST -> (phaseEndEpochMs - nowEpochMs).coerceAtLeast(0L)
        TimerPhase.PAUSED -> remainingMsWhenPaused.coerceAtLeast(0L)
        TimerPhase.COMPLETED -> 0L
        TimerPhase.IDLE -> workDurationMs
    }

    fun toCompletionSummary(): CompletionSummary = CompletionSummary(
        label = label.ifBlank { if (mode == TimerMode.REPEATING) "Repeating Session" else "Standard Timer" },
        mode = mode,
        completedCycles = completedCycles,
        targetRepetitions = targetRepetitions,
        totalWorkElapsedMs = accumulatedWorkMs,
        totalRestElapsedMs = accumulatedRestMs,
        finishedAtEpochMs = if (sessionFinishedEpochMs > 0L) sessionFinishedEpochMs else System.currentTimeMillis(),
        sourceConfig = toConfig()
    )
}

object TimeFormatter {
    fun formatCountdown(millis: Long): String {
        val totalSeconds = ((millis + 999L) / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.getDefault(), "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds)
        }
    }

    fun formatDurationCompact(millis: Long): String {
        val totalSeconds = (millis / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return buildString {
            if (hours > 0L) append("${hours}h ")
            if (minutes > 0L) append("${minutes}m ")
            if (seconds > 0L || (hours == 0L && minutes == 0L)) append("${seconds}s")
        }.trim()
    }

    fun formatElapsedExact(millis: Long): String {
        val totalSeconds = (millis / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.getDefault(), "%dh %02dm %02ds", hours, minutes, seconds)
        } else if (minutes > 0L) {
            String.format(Locale.getDefault(), "%dm %02ds", minutes, seconds)
        } else {
            String.format(Locale.getDefault(), "%ds", seconds)
        }
    }
}
