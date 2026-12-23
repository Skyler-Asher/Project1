package com.example.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AllInclusive
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.domain.ActiveTimerState
import com.example.domain.CompletionSummary
import com.example.domain.TimeFormatter
import com.example.domain.TimerConfig
import com.example.domain.TimerMode
import com.example.domain.TimerPhase
import com.example.ui.components.CircularCountdownDial
import com.example.ui.components.DurationPickerDialog
import com.example.ui.components.ModeSegmentedToggle
import com.example.ui.components.SavePresetDialog
import com.example.ui.theme.TimerDisplayMedium
import com.example.ui.theme.TimerNumericSmall

@Composable
fun TimerScreen(
    timerState: ActiveTimerState,
    setupDraft: TimerConfig,
    remainingMs: Long,
    onSelectMode: (TimerMode) -> Unit,
    onWorkDurationChange: (Long) -> Unit,
    onRestDurationChange: (Long) -> Unit,
    onRepetitionsChange: (Int) -> Unit,
    onUnlimitedChange: (Boolean) -> Unit,
    onStartFromDraft: () -> Unit,
    onTogglePauseResume: () -> Unit,
    onSkipPhase: () -> Unit,
    onAdjustTime: (Long) -> Unit,
    onStop: () -> Unit,
    onQuickRestart: () -> Unit,
    onDismissSummary: () -> Unit,
    onSavePreset: (String, TimerConfig) -> Unit,
    modifier: Modifier = Modifier
) {
    val screenKind = when (timerState.phase) {
        TimerPhase.IDLE -> "idle"
        TimerPhase.COMPLETED -> "completed"
        else -> "running"
    }

    var showWorkPicker by remember { mutableStateOf(false) }
    var showRestPicker by remember { mutableStateOf(false) }
    var presetConfigToSave by remember { mutableStateOf<TimerConfig?>(null) }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        AnimatedContent(
            targetState = screenKind,
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "timer_screen_state"
        ) { kind ->
            when (kind) {
                "idle" -> TimerSetupContent(
                    draft = setupDraft,
                    onSelectMode = onSelectMode,
                    onOpenWorkPicker = { showWorkPicker = true },
                    onOpenRestPicker = { showRestPicker = true },
                    onSelectStandardPreset = onWorkDurationChange,
                    onRepetitionsChange = onRepetitionsChange,
                    onUnlimitedChange = onUnlimitedChange,
                    onStart = onStartFromDraft,
                    onSavePreset = { presetConfigToSave = setupDraft }
                )

                "running" -> TimerActiveContent(
                    state = timerState,
                    remainingMs = remainingMs,
                    onTogglePauseResume = onTogglePauseResume,
                    onSkipPhase = onSkipPhase,
                    onAdjustTime = onAdjustTime,
                    onStop = onStop
                )

                "completed" -> TimerCompletionContent(
                    summary = timerState.toCompletionSummary(),
                    onRestart = onQuickRestart,
                    onSavePreset = { presetConfigToSave = timerState.toConfig() },
                    onDone = onDismissSummary
                )
            }
        }
    }

    if (showWorkPicker) {
        DurationPickerDialog(
            title = if (setupDraft.mode == TimerMode.REPEATING) "Cycle Duration" else "Timer Duration",
            initialDurationMs = setupDraft.safeWorkDurationMs,
            allowZero = false,
            onDismiss = { showWorkPicker = false },
            onConfirm = {
                onWorkDurationChange(it)
                showWorkPicker = false
            }
        )
    }

    if (showRestPicker) {
        DurationPickerDialog(
            title = "Waiting / Rest Period",
            initialDurationMs = setupDraft.safeRestDurationMs,
            allowZero = true,
            onDismiss = { showRestPicker = false },
            onConfirm = {
                onRestDurationChange(it)
                showRestPicker = false
            }
        )
    }

    presetConfigToSave?.let { config ->
        SavePresetDialog(
            initialName = config.label,
            onDismiss = { presetConfigToSave = null },
            onSave = { name ->
                onSavePreset(name, config)
                presetConfigToSave = null
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimerSetupContent(
    draft: TimerConfig,
    onSelectMode: (TimerMode) -> Unit,
    onOpenWorkPicker: () -> Unit,
    onOpenRestPicker: () -> Unit,
    onSelectStandardPreset: (Long) -> Unit,
    onRepetitionsChange: (Int) -> Unit,
    onUnlimitedChange: (Boolean) -> Unit,
    onStart: () -> Unit,
    onSavePreset: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    val standardPresets = listOf(1, 5, 10, 15, 30, 60)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .widthIn(max = 520.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        ModeSegmentedToggle(
            selectedMode = draft.mode,
            onSelect = onSelectMode
        )

        Spacer(modifier = Modifier.height(24.dp))

        CircularCountdownDial(
            progress = 1f,
            timeText = TimeFormatter.formatCountdown(draft.safeWorkDurationMs),
            accentColor = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            modifier = Modifier
                .clip(CircleShape)
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onOpenWorkPicker()
                }
                .testTag("setup_dial_button"),
            topBadge = {
                Surface(
                    shape = RoundedCornerShape(99.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = if (draft.mode == TimerMode.REPEATING) Icons.Outlined.Repeat else Icons.Outlined.Timer,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (draft.mode == TimerMode.REPEATING) "CYCLE" else "COUNTDOWN",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            },
            bottomSubtitle = {
                Text(
                    text = "Tap to set duration",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        )

        Spacer(modifier = Modifier.height(24.dp))

        if (draft.mode == TimerMode.REPEATING) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                    // Cycle duration row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onOpenWorkPicker() }
                            .padding(vertical = 10.dp)
                            .testTag("config_cycle_duration_row"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Cycle duration", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Work interval before alert",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                        ) {
                            Text(
                                text = TimeFormatter.formatDurationCompact(draft.safeWorkDurationMs),
                                style = TimerNumericSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))

                    // Waiting / Rest period row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onOpenRestPicker() }
                            .padding(vertical = 10.dp)
                            .testTag("config_rest_duration_row"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Waiting / rest", style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (draft.safeRestDurationMs == 0L) "No rest between cycles" else "Auto-starts next cycle",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.8f)
                        ) {
                            Text(
                                text = if (draft.safeRestDurationMs == 0L) "Off" else TimeFormatter.formatDurationCompact(draft.safeRestDurationMs),
                                style = TimerNumericSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))

                    // Repetitions row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Repetitions", style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (draft.isUnlimited) "Repeats until stopped" else "Total cycles to run",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!draft.isUnlimited) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onRepetitionsChange(draft.safeRepetitions - 1)
                                    },
                                    modifier = Modifier.testTag("reps_decrement_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Remove,
                                        contentDescription = "Decrease repetitions",
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Text(
                                    text = "×${draft.safeRepetitions}",
                                    style = TimerNumericSmall.copy(fontWeight = FontWeight.SemiBold),
                                    modifier = Modifier.widthIn(min = 36.dp),
                                    textAlign = TextAlign.Center
                                )
                                IconButton(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onRepetitionsChange(draft.safeRepetitions + 1)
                                    },
                                    modifier = Modifier.testTag("reps_increment_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Add,
                                        contentDescription = "Increase repetitions",
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        } else {
                            Icon(
                                imageVector = Icons.Filled.AllInclusive,
                                contentDescription = "Unlimited repetitions",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .padding(end = 12.dp)
                                    .size(24.dp)
                            )
                        }
                    }

                    // Unlimited toggle
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Unlimited repetitions",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Switch(
                            checked = draft.isUnlimited,
                            onCheckedChange = onUnlimitedChange,
                            modifier = Modifier.testTag("unlimited_reps_switch")
                        )
                    }
                }
            }
        } else {
            // Standard Timer Quick Presets (1m, 5m, 10m, 15m, 30m, 60m)
            Text(
                text = "QUICK PRESETS",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp, start = 4.dp)
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                maxItemsInEachRow = 3
            ) {
                standardPresets.forEach { mins ->
                    val presetMs = mins * 60L * 1000L
                    val selected = draft.safeWorkDurationMs == presetMs
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelectStandardPreset(presetMs)
                            }
                            .testTag("quick_preset_${mins}m"),
                        shape = RoundedCornerShape(14.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(
                            1.dp,
                            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                        )
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "${mins}m",
                                style = TimerNumericSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(26.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilledTonalIconButton(
                onClick = onSavePreset,
                modifier = Modifier
                    .size(56.dp)
                    .testTag("save_current_preset_button"),
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface
                )
            ) {
                Icon(
                    imageVector = Icons.Filled.BookmarkAdd,
                    contentDescription = "Save as preset",
                    modifier = Modifier.size(22.dp)
                )
            }

            Button(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onStart()
                },
                modifier = Modifier
                    .weight(1f)
                    .height(56.dp)
                    .testTag("start_timer_button"),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
            ) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Start Timer",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun TimerActiveContent(
    state: ActiveTimerState,
    remainingMs: Long,
    onTogglePauseResume: () -> Unit,
    onSkipPhase: () -> Unit,
    onAdjustTime: (Long) -> Unit,
    onStop: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    val isRest = state.isRestPhase
    val isPaused = state.phase == TimerPhase.PAUSED
    val accentColor = if (isRest) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
    val badgeBg = if (isRest) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.primaryContainer
    val badgeFg = if (isRest) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onPrimaryContainer

    val totalMs = state.phaseTotalDurationMs.coerceAtLeast(1L)
    val progress = (remainingMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)

    val phaseLabel = when {
        isPaused && isRest -> "REST • PAUSED"
        isPaused -> "PAUSED"
        isRest -> "WAITING / REST"
        state.mode == TimerMode.REPEATING -> "WORK CYCLE"
        else -> "COUNTDOWN"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp)
            .widthIn(max = 520.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        if (state.label.isNotBlank()) {
            Text(
                text = state.label,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))
        }

        Spacer(modifier = Modifier.height(16.dp))

        CircularCountdownDial(
            progress = progress,
            timeText = TimeFormatter.formatCountdown(remainingMs),
            accentColor = if (isPaused) accentColor.copy(alpha = 0.55f) else accentColor,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            strokeWidth = 14.dp,
            topBadge = {
                Surface(
                    shape = RoundedCornerShape(99.dp),
                    color = badgeBg
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = if (isRest) Icons.Outlined.HourglassEmpty else Icons.Outlined.Timer,
                            contentDescription = null,
                            tint = badgeFg,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = phaseLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = badgeFg
                        )
                    }
                }
            },
            bottomSubtitle = {
                if (state.mode == TimerMode.REPEATING) {
                    Surface(
                        shape = RoundedCornerShape(99.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Text(
                            text = "Cycle ${state.cycleBadgeText}",
                            style = TimerNumericSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                    }
                } else {
                    Text(
                        text = if (isPaused) "Tap resume to continue" else "Running in background",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        )

        Spacer(modifier = Modifier.height(28.dp))

        // Quick time adjusters while running/paused
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf(
                -60_000L to "-1m",
                60_000L to "+1m",
                300_000L to "+5m"
            ).forEach { (delta, label) ->
                FilledTonalButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onAdjustTime(delta)
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("adjust_time_${label.replace("+", "plus_").replace("-", "minus_")}")
                ) {
                    Text(text = label, style = TimerNumericSmall)
                }
            }
        }

        Spacer(modifier = Modifier.height(28.dp))

        // Primary Transport Controls
        Row(
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Stop
            FilledTonalIconButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onStop()
                },
                modifier = Modifier
                    .size(60.dp)
                    .testTag("stop_timer_button"),
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.8f),
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                )
            ) {
                Icon(
                    imageVector = Icons.Filled.Stop,
                    contentDescription = "Stop timer",
                    modifier = Modifier.size(26.dp)
                )
            }

            // Pause / Resume
            Button(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onTogglePauseResume()
                },
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = accentColor,
                    contentColor = if (isRest) MaterialTheme.colorScheme.onSecondary else MaterialTheme.colorScheme.onPrimary
                ),
                modifier = Modifier
                    .size(80.dp)
                    .testTag("pause_resume_button")
            ) {
                Icon(
                    imageVector = if (isPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                    contentDescription = if (isPaused) "Resume timer" else "Pause timer",
                    modifier = Modifier.size(36.dp)
                )
            }

            // Skip Cycle / Skip Rest (visible in Repeating mode)
            if (state.mode == TimerMode.REPEATING) {
                FilledTonalIconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSkipPhase()
                    },
                    modifier = Modifier
                        .size(60.dp)
                        .testTag("skip_phase_button"),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    )
                ) {
                    Icon(
                        imageVector = Icons.Filled.SkipNext,
                        contentDescription = if (isRest) "Skip waiting period" else "Skip cycle",
                        modifier = Modifier.size(28.dp)
                    )
                }
            } else {
                Spacer(modifier = Modifier.size(60.dp))
            }
        }

        if (state.mode == TimerMode.REPEATING) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = if (isRest) "Skip button jumps straight into next cycle" else "Skip button moves ahead to rest / next cycle",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun TimerCompletionContent(
    summary: CompletionSummary,
    onRestart: () -> Unit,
    onSavePreset: () -> Unit,
    onDone: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 32.dp)
            .widthIn(max = 480.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(84.dp)
                .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = "Session completed",
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(40.dp)
            )
        }

        Spacer(modifier = Modifier.height(20.dp))

        Text(
            text = "Session Completed",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = summary.label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(28.dp))

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "TOTAL ELAPSED",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = TimeFormatter.formatElapsedExact(summary.totalElapsedMs),
                        style = TimerDisplayMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    SummaryStatColumn("CYCLES", "${summary.completedCycles}")
                    SummaryStatColumn("WORK", TimeFormatter.formatDurationCompact(summary.totalWorkElapsedMs))
                    SummaryStatColumn("REST", TimeFormatter.formatDurationCompact(summary.totalRestElapsedMs))
                }
            }
        }

        Spacer(modifier = Modifier.height(28.dp))

        Button(
            onClick = onRestart,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .testTag("completion_restart_button"),
            shape = RoundedCornerShape(16.dp)
        ) {
            Icon(Icons.Filled.Replay, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text("Quick Restart")
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onSavePreset,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("completion_save_preset_button"),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text("Save Preset")
            }
            FilledTonalButton(
                onClick = onDone,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("completion_done_button"),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text("Done")
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        TextButton(onClick = onDone) {
            Text("Back to timer setup")
        }
    }
}

@Composable
private fun SummaryStatColumn(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value,
            style = TimerNumericSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
