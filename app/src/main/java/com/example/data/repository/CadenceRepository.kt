package com.example.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.data.local.ActiveTimerStateDao
import com.example.data.local.ActiveTimerStateEntity
import com.example.data.local.SessionHistoryDao
import com.example.data.local.SessionHistoryEntity
import com.example.data.local.TimerPresetDao
import com.example.data.local.TimerPresetEntity
import com.example.domain.ActiveTimerState
import com.example.domain.AlarmConfig
import com.example.domain.AlarmLevel
import com.example.domain.AppSettings
import com.example.domain.ThemeMode
import com.example.domain.ThreeLevelAlarmSettings
import com.example.domain.TimerConfig
import com.example.domain.TimerMode
import com.example.domain.VibrationIntensity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.cadenceDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "cadence_preferences"
)

class CadenceRepository(
    context: Context,
    private val presetDao: TimerPresetDao,
    private val historyDao: SessionHistoryDao,
    private val activeStateDao: ActiveTimerStateDao
) {
    private val dataStore = context.applicationContext.cadenceDataStore

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val KEEP_SCREEN_AWAKE = booleanPreferencesKey("keep_screen_awake")
        val RESPECT_DND = booleanPreferencesKey("respect_dnd")

        val LAST_LABEL = stringPreferencesKey("last_label")
        val LAST_MODE = stringPreferencesKey("last_mode")
        val LAST_WORK_MS = longPreferencesKey("last_work_ms")
        val LAST_REST_MS = longPreferencesKey("last_rest_ms")
        val LAST_REPS = intPreferencesKey("last_reps")
        val LAST_UNLIMITED = booleanPreferencesKey("last_unlimited")
    }

    private fun alarmPrefix(level: AlarmLevel): String = when (level) {
        AlarmLevel.CYCLE_COMPLETE -> "alarm_cycle_"
        AlarmLevel.REST_COMPLETE -> "alarm_rest_"
        AlarmLevel.SESSION_COMPLETE -> "alarm_session_"
    }

    val presets: Flow<List<TimerPresetEntity>> = presetDao.observeAll()
    val history: Flow<List<SessionHistoryEntity>> = historyDao.observeRecent()
    val activeTimerState: Flow<ActiveTimerState?> = activeStateDao.observeState().map { it?.toDomain() }

    val settings: Flow<AppSettings> = dataStore.data.map { prefs ->
        AppSettings(
            themeMode = runCatching {
                ThemeMode.valueOf(prefs[Keys.THEME_MODE] ?: ThemeMode.SYSTEM.name)
            }.getOrDefault(ThemeMode.SYSTEM),
            keepScreenAwake = prefs[Keys.KEEP_SCREEN_AWAKE] ?: false,
            alarms = ThreeLevelAlarmSettings(
                cycleComplete = readAlarmConfig(prefs, AlarmLevel.CYCLE_COMPLETE),
                restComplete = readAlarmConfig(prefs, AlarmLevel.REST_COMPLETE),
                sessionComplete = readAlarmConfig(prefs, AlarmLevel.SESSION_COMPLETE),
                respectDoNotDisturb = prefs[Keys.RESPECT_DND] ?: true
            )
        )
    }

    val lastConfig: Flow<TimerConfig> = dataStore.data.map { prefs ->
        TimerConfig(
            label = prefs[Keys.LAST_LABEL] ?: "",
            mode = runCatching {
                TimerMode.valueOf(prefs[Keys.LAST_MODE] ?: TimerMode.REPEATING.name)
            }.getOrDefault(TimerMode.REPEATING),
            workDurationMs = prefs[Keys.LAST_WORK_MS] ?: (15L * 60L * 1000L),
            restDurationMs = prefs[Keys.LAST_REST_MS] ?: (60L * 1000L),
            repetitions = prefs[Keys.LAST_REPS] ?: 1,
            isUnlimited = prefs[Keys.LAST_UNLIMITED] ?: false
        )
    }

    private fun readAlarmConfig(prefs: Preferences, level: AlarmLevel): AlarmConfig {
        val defaults = AlarmConfig.defaultFor(level)
        val p = alarmPrefix(level)
        return AlarmConfig(
            level = level,
            soundEnabled = prefs[booleanPreferencesKey("${p}sound_enabled")] ?: defaults.soundEnabled,
            soundId = prefs[stringPreferencesKey("${p}sound_id")] ?: defaults.soundId,
            customAudioUri = prefs[stringPreferencesKey("${p}custom_uri")]?.takeIf { it.isNotBlank() },
            customAudioName = prefs[stringPreferencesKey("${p}custom_name")]?.takeIf { it.isNotBlank() },
            volume = (prefs[floatPreferencesKey("${p}volume")] ?: defaults.volume).coerceIn(0f, 1f),
            gradualVolumeIncrease = prefs[booleanPreferencesKey("${p}gradual")] ?: defaults.gradualVolumeIncrease,
            durationSeconds = (prefs[intPreferencesKey("${p}duration_sec")] ?: defaults.durationSeconds).coerceIn(1, 120),
            repeatUntilDismissed = prefs[booleanPreferencesKey("${p}repeat")] ?: defaults.repeatUntilDismissed,
            vibrationEnabled = prefs[booleanPreferencesKey("${p}vibe_enabled")] ?: defaults.vibrationEnabled,
            vibrationIntensity = runCatching {
                VibrationIntensity.valueOf(
                    prefs[stringPreferencesKey("${p}vibe_intensity")] ?: defaults.vibrationIntensity.name
                )
            }.getOrDefault(defaults.vibrationIntensity),
            snoozeMinutes = (prefs[intPreferencesKey("${p}snooze_min")] ?: defaults.snoozeMinutes).coerceIn(1, 30)
        )
    }

    suspend fun getSettingsOnce(): AppSettings = settings.first()
    suspend fun getLastConfigOnce(): TimerConfig = lastConfig.first()
    suspend fun getActiveStateOnce(): ActiveTimerState? = activeStateDao.getState()?.toDomain()

    suspend fun saveActiveState(state: ActiveTimerState) {
        activeStateDao.saveState(ActiveTimerStateEntity.fromDomain(state))
    }

    suspend fun clearActiveState() {
        activeStateDao.clear()
    }

    suspend fun saveLastConfig(config: TimerConfig) {
        dataStore.edit { prefs ->
            prefs[Keys.LAST_LABEL] = config.label
            prefs[Keys.LAST_MODE] = config.mode.name
            prefs[Keys.LAST_WORK_MS] = config.safeWorkDurationMs
            prefs[Keys.LAST_REST_MS] = config.safeRestDurationMs
            prefs[Keys.LAST_REPS] = config.safeRepetitions
            prefs[Keys.LAST_UNLIMITED] = config.isUnlimited
        }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun setKeepScreenAwake(enabled: Boolean) {
        dataStore.edit { it[Keys.KEEP_SCREEN_AWAKE] = enabled }
    }

    suspend fun setRespectDoNotDisturb(enabled: Boolean) {
        dataStore.edit { it[Keys.RESPECT_DND] = enabled }
    }

    suspend fun saveAlarmConfig(config: AlarmConfig) {
        val p = alarmPrefix(config.level)
        dataStore.edit { prefs ->
            prefs[booleanPreferencesKey("${p}sound_enabled")] = config.soundEnabled
            prefs[stringPreferencesKey("${p}sound_id")] = config.soundId
            prefs[stringPreferencesKey("${p}custom_uri")] = config.customAudioUri.orEmpty()
            prefs[stringPreferencesKey("${p}custom_name")] = config.customAudioName.orEmpty()
            prefs[floatPreferencesKey("${p}volume")] = config.volume.coerceIn(0f, 1f)
            prefs[booleanPreferencesKey("${p}gradual")] = config.gradualVolumeIncrease
            prefs[intPreferencesKey("${p}duration_sec")] = config.durationSeconds.coerceIn(1, 120)
            prefs[booleanPreferencesKey("${p}repeat")] = config.repeatUntilDismissed
            prefs[booleanPreferencesKey("${p}vibe_enabled")] = config.vibrationEnabled
            prefs[stringPreferencesKey("${p}vibe_intensity")] = config.vibrationIntensity.name
            prefs[intPreferencesKey("${p}snooze_min")] = config.snoozeMinutes.coerceIn(1, 30)
        }
    }

    suspend fun upsertPreset(preset: TimerPresetEntity): Long = presetDao.upsert(preset)
    suspend fun touchPreset(id: Long) = presetDao.touchLastUsed(id)
    suspend fun deletePreset(id: Long) = presetDao.deleteById(id)

    suspend fun recordHistory(entry: SessionHistoryEntity): Long = historyDao.insert(entry)
    suspend fun deleteHistoryItem(id: Long) = historyDao.deleteById(id)
    suspend fun clearHistory() = historyDao.clearAll()
}
