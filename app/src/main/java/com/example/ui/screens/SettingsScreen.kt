package com.example.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.DoNotDisturbOn
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.domain.AlarmConfig
import com.example.domain.AlarmLevel
import com.example.domain.AppSettings
import com.example.domain.BuiltInSound
import com.example.domain.ThemeMode
import com.example.domain.VibrationIntensity
import com.example.engine.AudioPlaybackStatus
import com.example.ui.theme.TimerNumericSmall
import com.example.ui.viewmodel.ReliabilityStatus
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    settings: AppSettings,
    previewingLevel: AlarmLevel?,
    reliabilityStatus: ReliabilityStatus,
    audioStatus: AudioPlaybackStatus,
    onThemeModeChange: (ThemeMode) -> Unit,
    onKeepScreenAwakeChange: (Boolean) -> Unit,
    onRespectDndChange: (Boolean) -> Unit,
    onUpdateAlarmConfig: (AlarmConfig) -> Unit,
    onAttachCustomAudio: (AlarmLevel, Uri) -> Unit,
    onClearCustomAudio: (AlarmLevel) -> Unit,
    onPreviewAlarm: (AlarmConfig) -> Unit,
    onTestAudio: () -> Unit,
    onRaiseAudioVolume: () -> Unit,
    onRefreshReliability: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var expandedLevel by remember { mutableStateOf<AlarmLevel?>(AlarmLevel.CYCLE_COMPLETE) }
    var pendingAudioLevel by remember { mutableStateOf<AlarmLevel?>(null) }

    val audioPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val level = pendingAudioLevel
        pendingAudioLevel = null
        if (uri != null && level != null) {
            onAttachCustomAudio(level, uri)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        onRefreshReliability()
    }

    LaunchedEffect(Unit) {
        onRefreshReliability()
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text(
                    text = "Settings",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            // Appearance & Display
            item {
                SectionLabel("APPEARANCE & DISPLAY")
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Theme", style = MaterialTheme.typography.titleSmall)
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(
                                ThemeMode.SYSTEM to "System",
                                ThemeMode.LIGHT to "Light",
                                ThemeMode.DARK to "Dark"
                            ).forEach { (mode, label) ->
                                val selected = settings.themeMode == mode
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { onThemeModeChange(mode) }
                                        .testTag("theme_mode_${mode.name.lowercase()}"),
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                    border = BorderStroke(
                                        1.dp,
                                        if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
                                    )
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))
                        Spacer(modifier = Modifier.height(8.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Keep screen awake", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "Prevents dimming while Cadence is open",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.keepScreenAwake,
                                onCheckedChange = onKeepScreenAwakeChange,
                                modifier = Modifier.testTag("keep_screen_awake_switch")
                            )
                        }
                    }
                }
            }

            // Three-Level Alarm Studio
            item {
                Spacer(modifier = Modifier.height(6.dp))
                SectionLabel("THREE-LEVEL ALARM SYSTEM")
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DoNotDisturbOn,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                            Column {
                                Text("Respect Do Not Disturb", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    if (reliabilityStatus.dndActive) "DND is currently active on this device"
                                    else "Silences alerts according to system DND filter",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(
                            checked = settings.alarms.respectDoNotDisturb,
                            onCheckedChange = onRespectDndChange,
                            modifier = Modifier.testTag("respect_dnd_switch")
                        )
                    }
                }
            }

            item {
                AlarmLevelCard(
                    title = "1. Cycle Completion Alarm",
                    subtitle = "Work cycle ends → transitions into waiting period",
                    config = settings.alarms.cycleComplete,
                    expanded = expandedLevel == AlarmLevel.CYCLE_COMPLETE,
                    isPreviewing = previewingLevel == AlarmLevel.CYCLE_COMPLETE,
                    onToggleExpand = {
                        expandedLevel = if (expandedLevel == AlarmLevel.CYCLE_COMPLETE) null else AlarmLevel.CYCLE_COMPLETE
                    },
                    onUpdate = onUpdateAlarmConfig,
                    onPreview = { onPreviewAlarm(settings.alarms.cycleComplete) },
                    onImportAudio = {
                        pendingAudioLevel = AlarmLevel.CYCLE_COMPLETE
                        audioPickerLauncher.launch(arrayOf("audio/*"))
                    },
                    onClearCustomAudio = { onClearCustomAudio(AlarmLevel.CYCLE_COMPLETE) }
                )
            }

            item {
                AlarmLevelCard(
                    title = "2. Rest Completion Alarm",
                    subtitle = "Waiting period ends → auto-starts next cycle",
                    config = settings.alarms.restComplete,
                    expanded = expandedLevel == AlarmLevel.REST_COMPLETE,
                    isPreviewing = previewingLevel == AlarmLevel.REST_COMPLETE,
                    onToggleExpand = {
                        expandedLevel = if (expandedLevel == AlarmLevel.REST_COMPLETE) null else AlarmLevel.REST_COMPLETE
                    },
                    onUpdate = onUpdateAlarmConfig,
                    onPreview = { onPreviewAlarm(settings.alarms.restComplete) },
                    onImportAudio = {
                        pendingAudioLevel = AlarmLevel.REST_COMPLETE
                        audioPickerLauncher.launch(arrayOf("audio/*"))
                    },
                    onClearCustomAudio = { onClearCustomAudio(AlarmLevel.REST_COMPLETE) }
                )
            }

            item {
                AlarmLevelCard(
                    title = "3. Session Completion Alarm",
                    subtitle = "Final alert with optional repeat and snooze",
                    config = settings.alarms.sessionComplete,
                    expanded = expandedLevel == AlarmLevel.SESSION_COMPLETE,
                    isPreviewing = previewingLevel == AlarmLevel.SESSION_COMPLETE,
                    onToggleExpand = {
                        expandedLevel = if (expandedLevel == AlarmLevel.SESSION_COMPLETE) null else AlarmLevel.SESSION_COMPLETE
                    },
                    onUpdate = onUpdateAlarmConfig,
                    onPreview = { onPreviewAlarm(settings.alarms.sessionComplete) },
                    onImportAudio = {
                        pendingAudioLevel = AlarmLevel.SESSION_COMPLETE
                        audioPickerLauncher.launch(arrayOf("audio/*"))
                    },
                    onClearCustomAudio = { onClearCustomAudio(AlarmLevel.SESSION_COMPLETE) }
                )
            }

            // Background Reliability Card
            item {
                Spacer(modifier = Modifier.height(6.dp))
                SectionLabel("BACKGROUND RELIABILITY")
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        ReliabilityRow(
                            icon = Icons.Outlined.Notifications,
                            title = "Notifications",
                            ok = reliabilityStatus.notificationsEnabled,
                            statusText = if (reliabilityStatus.notificationsEnabled) "Allowed" else "Disabled — tap to enable",
                            actionLabel = if (reliabilityStatus.notificationsEnabled) null else "Enable",
                            onAction = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                    }
                                    runCatching { context.startActivity(intent) }
                                }
                            }
                        )

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

                        ReliabilityRow(
                            icon = Icons.Outlined.Schedule,
                            title = "Exact alarms",
                            ok = reliabilityStatus.exactAlarmsAllowed,
                            statusText = if (reliabilityStatus.exactAlarmsAllowed) "Precise timing active" else "Fallback timing active",
                            actionLabel = if (reliabilityStatus.exactAlarmsAllowed) null else "Allow",
                            onAction = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    val intent = Intent(
                                        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                    runCatching { context.startActivity(intent) }
                                }
                            }
                        )

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

                        ReliabilityRow(
                            icon = Icons.Outlined.BatteryChargingFull,
                            title = "Battery optimization",
                            ok = reliabilityStatus.batteryUnrestricted,
                            statusText = if (reliabilityStatus.batteryUnrestricted) "Unrestricted background run" else "Recommended for long sessions",
                            actionLabel = if (reliabilityStatus.batteryUnrestricted) null else "Review",
                            onAction = {
                                val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                runCatching { context.startActivity(intent) }
                            }
                        )

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

                        AudioStatusRow(
                            status = audioStatus,
                            onTestAudio = onTestAudio,
                            onRaiseAudioVolume = onRaiseAudioVolume
                        )
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlarmLevelCard(
    title: String,
    subtitle: String,
    config: AlarmConfig,
    expanded: Boolean,
    isPreviewing: Boolean,
    onToggleExpand: () -> Unit,
    onUpdate: (AlarmConfig) -> Unit,
    onPreview: () -> Unit,
    onImportAudio: () -> Unit,
    onClearCustomAudio: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            1.dp,
            if (expanded) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onToggleExpand() }
                    .padding(vertical = 4.dp)
                    .testTag("alarm_card_header_${config.level.name.lowercase()}"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "$subtitle • ${if (config.soundEnabled) config.activeSoundLabel else "Muted"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onPreview,
                    modifier = Modifier.testTag("alarm_preview_${config.level.name.lowercase()}")
                ) {
                    Icon(
                        imageVector = if (isPreviewing) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                        contentDescription = if (isPreviewing) "Stop preview" else "Preview alarm sound",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "Collapse" else "Expand",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))

                    // Sound toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Play sound", style = MaterialTheme.typography.bodyLarge)
                        Switch(
                            checked = config.soundEnabled,
                            onCheckedChange = { onUpdate(config.copy(soundEnabled = it)) },
                            modifier = Modifier.testTag("alarm_sound_switch_${config.level.name.lowercase()}")
                        )
                    }

                    // Built-in sound chips
                    if (config.soundEnabled) {
                        Text(
                            text = "SOUND",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            BuiltInSound.entries.forEach { sound ->
                                val selected = config.customAudioUri.isNullOrBlank() && config.soundId == sound.id
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        onUpdate(
                                            config.copy(
                                                soundId = sound.id,
                                                customAudioUri = null,
                                                customAudioName = null
                                            )
                                        )
                                    },
                                    label = { Text(sound.label, style = MaterialTheme.typography.labelMedium) }
                                )
                            }
                        }

                        // Custom audio import via zero-permission SAF OpenDocument
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = onImportAudio,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("import_audio_button_${config.level.name.lowercase()}"),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Outlined.AudioFile, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = config.customAudioName ?: "Import audio file",
                                    maxLines = 1
                                )
                            }
                            if (!config.customAudioUri.isNullOrBlank()) {
                                IconButton(onClick = onClearCustomAudio) {
                                    Icon(Icons.Filled.Close, contentDescription = "Remove custom audio")
                                }
                            }
                        }

                        // Volume slider
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("Volume", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = "${(config.volume * 100).roundToInt()}%",
                                    style = TimerNumericSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Slider(
                                value = config.volume,
                                onValueChange = { onUpdate(config.copy(volume = it)) },
                                valueRange = 0.05f..1f
                            )
                        }

                        // Gradual volume increase
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Gradual volume increase", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    "Smoothly fades in instead of starting abruptly",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = config.gradualVolumeIncrease,
                                onCheckedChange = { onUpdate(config.copy(gradualVolumeIncrease = it)) }
                            )
                        }

                        // Duration stepper
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Alarm duration", style = MaterialTheme.typography.bodyLarge)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = { onUpdate(config.copy(durationSeconds = (config.durationSeconds - 1).coerceAtLeast(1))) }
                                ) {
                                    Icon(Icons.Filled.Remove, contentDescription = "Decrease duration", modifier = Modifier.size(18.dp))
                                }
                                Text(
                                    text = "${config.durationSeconds}s",
                                    style = TimerNumericSmall.copy(fontWeight = FontWeight.SemiBold)
                                )
                                IconButton(
                                    onClick = { onUpdate(config.copy(durationSeconds = (config.durationSeconds + 1).coerceAtMost(60))) }
                                ) {
                                    Icon(Icons.Filled.Add, contentDescription = "Increase duration", modifier = Modifier.size(18.dp))
                                }
                            }
                        }

                        // Repeat until dismissed
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Repeat until dismissed", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    "Loops alarm sound continuously until stopped",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = config.repeatUntilDismissed,
                                onCheckedChange = { onUpdate(config.copy(repeatUntilDismissed = it)) }
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))

                    // Vibration toggle & intensity
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Vibration", style = MaterialTheme.typography.bodyLarge)
                        Switch(
                            checked = config.vibrationEnabled,
                            onCheckedChange = { onUpdate(config.copy(vibrationEnabled = it)) },
                            modifier = Modifier.testTag("alarm_vibe_switch_${config.level.name.lowercase()}")
                        )
                    }

                    if (config.vibrationEnabled) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            VibrationIntensity.entries.forEach { intensity ->
                                FilterChip(
                                    selected = config.vibrationIntensity == intensity,
                                    onClick = { onUpdate(config.copy(vibrationIntensity = intensity)) },
                                    label = {
                                        Text(
                                            text = intensity.name.lowercase().replaceFirstChar { it.uppercase() },
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                    }
                                )
                            }
                        }
                    }

                    // Snooze duration for Session Completion only
                    if (config.level == AlarmLevel.SESSION_COMPLETE) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))
                        Text(
                            text = "SNOOZE DURATION",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(1, 5, 10, 15).forEach { mins ->
                                FilterChip(
                                    selected = config.snoozeMinutes == mins,
                                    onClick = { onUpdate(config.copy(snoozeMinutes = mins)) },
                                    label = { Text("${mins}m", style = MaterialTheme.typography.labelMedium) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReliabilityRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    ok: Boolean,
    statusText: String,
    actionLabel: String?,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (ok) {
            Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = "Configured",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
        } else if (actionLabel != null) {
            TextButton(onClick = onAction) {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(actionLabel)
            }
        }
    }
}

@Composable
private fun AudioStatusRow(
    status: AudioPlaybackStatus,
    onTestAudio: () -> Unit,
    onRaiseAudioVolume: () -> Unit
) {
    val hasError = status.lastError != null
    val isWarning = !hasError && status.hasWarning
    val volumeLine = "Alarm ${status.alarmVolumePercent}% • Media ${status.mediaVolumePercent}% • ${status.ringerModeLabel}"
    val stateLabel = when (status.playbackState) {
        com.example.engine.PlaybackState.PREPARING -> "Preparing"
        com.example.engine.PlaybackState.PLAYING -> "Playing"
        com.example.engine.PlaybackState.COMPLETED -> "Completed"
        com.example.engine.PlaybackState.STOPPED -> "Stopped"
        com.example.engine.PlaybackState.FAILED -> "Failed"
        com.example.engine.PlaybackState.IDLE -> "Ready"
    }
    val detailLine = when {
        status.lastError != null -> status.lastError
        status.dndBlocking -> "Muted by Do Not Disturb (${status.dndFilterLabel})"
        status.dndBlocksTransitionAlarms -> "DND (${status.dndFilterLabel}): silences cycle & rest alerts"
        status.isAlarmMuted && status.isMediaMuted -> "Alarm and Media streams are muted"
        status.isAlarmMuted -> "Alarm stream muted — alarms use Media fallback"
        status.isMediaMuted -> "Media stream muted — previews may be silent"
        status.usedFallback && status.actualEngine != com.example.engine.AudioEngineKind.NONE ->
            "$stateLabel fallback: ${status.actualSoundLabel} via ${status.actualEngine.label} (${status.lastStream})"
        status.audioFocusStatus == com.example.engine.AudioFocusStatus.DENIED ->
            "$stateLabel • Audio focus denied (${status.lastStream})"
        status.isPreparing ->
            "Preparing ${status.selectedSoundLabel} via ${status.actualEngine.label} (${status.lastStream})"
        status.isPlaying ->
            "Playing ${status.actualSoundLabel} via ${status.actualEngine.label} (${status.lastStream})"
        status.actualEngine != com.example.engine.AudioEngineKind.NONE ->
            "$stateLabel • ${status.actualEngine.label} (${status.lastStream})"
        else -> status.lastEventLabel
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("audio_status_section"),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = if (hasError || status.dndBlocking || status.isAlarmMuted) {
                    Icons.AutoMirrored.Outlined.VolumeOff
                } else {
                    Icons.AutoMirrored.Outlined.VolumeUp
                },
                contentDescription = null,
                tint = if (hasError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "Audio output", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = volumeLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = detailLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        hasError -> MaterialTheme.colorScheme.error
                        isWarning -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            when {
                hasError -> Icon(
                    imageVector = Icons.Outlined.ErrorOutline,
                    contentDescription = "Audio playback error",
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp)
                )
                isWarning -> Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = "Audio output needs attention",
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(20.dp)
                )
                else -> Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = "Audio output ready",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (status.isAlarmMuted || status.isMediaMuted) {
                TextButton(
                    onClick = onRaiseAudioVolume,
                    modifier = Modifier.testTag("audio_status_raise_volume_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.VolumeUp,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Unmute")
                }
            }
            TextButton(
                onClick = onTestAudio,
                modifier = Modifier.testTag("audio_status_test_button")
            ) {
                Icon(
                    imageVector = if (status.isActive) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(if (status.isActive) "Stop" else "Test")
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
    )
}
