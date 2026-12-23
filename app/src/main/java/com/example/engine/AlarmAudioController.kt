package com.example.engine

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.example.domain.ActiveAlarmBanner
import com.example.domain.AlarmConfig
import com.example.domain.AlarmLevel
import com.example.domain.BuiltInSound
import com.example.domain.VibrationIntensity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Single-owner alarm audio and vibration controller.
 * Prevents overlapping alarms, supports gradual volume fade-in, looping, custom SAF audio URIs
 * with graceful built-in fallback, and respects Android Do Not Disturb settings.
 * Strictly decoupled from timer state so dismissing an alarm never affects an active timer.
 */
class AlarmAudioController(private val context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutex = Mutex()

    private var mediaPlayer: MediaPlayer? = null
    private var fadeJob: Job? = null
    private var stopJob: Job? = null
    private var currentPriority: Int = 0
    private var isPreviewPlaying: Boolean = false

    private val _activeBanner = MutableStateFlow<ActiveAlarmBanner?>(null)
    val activeBanner: StateFlow<ActiveAlarmBanner?> = _activeBanner.asStateFlow()

    private val _previewingLevel = MutableStateFlow<AlarmLevel?>(null)
    val previewingLevel: StateFlow<AlarmLevel?> = _previewingLevel.asStateFlow()

    private val _isAlarmRinging = MutableStateFlow(false)
    val isAlarmRinging: StateFlow<Boolean> = _isAlarmRinging.asStateFlow()

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private fun priorityFor(level: AlarmLevel): Int = when (level) {
        AlarmLevel.REST_COMPLETE -> 1
        AlarmLevel.CYCLE_COMPLETE -> 2
        AlarmLevel.SESSION_COMPLETE -> 3
    }

    fun isSoundAllowedByDnd(level: AlarmLevel, respectDnd: Boolean): Boolean {
        if (!respectDnd) return true
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return true
        return when (nm.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL,
            NotificationManager.INTERRUPTION_FILTER_UNKNOWN -> true
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> level == AlarmLevel.SESSION_COMPLETE
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> level == AlarmLevel.SESSION_COMPLETE
            NotificationManager.INTERRUPTION_FILTER_NONE -> false
            else -> true
        }
    }

    fun isVibrationAllowedByDnd(level: AlarmLevel, respectDnd: Boolean): Boolean {
        if (!respectDnd) return true
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return true
        return when (nm.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE -> false
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> level == AlarmLevel.SESSION_COMPLETE
            else -> true
        }
    }

    fun triggerAlarm(
        config: AlarmConfig,
        respectDnd: Boolean,
        title: String,
        subtitle: String,
        canSnooze: Boolean,
        onAutoFinished: (() -> Unit)? = null
    ) {
        scope.launch {
            mutex.withLock {
                val incomingPriority = priorityFor(config.level)
                // Do not let a lower-priority chime interrupt an active higher-priority alarm
                if (!isPreviewPlaying && _isAlarmRinging.value && incomingPriority < currentPriority) {
                    Log.d(TAG, "Ignoring lower-priority alarm ${config.level} while higher priority rings")
                    return@withLock
                }

                releaseLocked()
                currentPriority = incomingPriority
                isPreviewPlaying = false
                _previewingLevel.value = null
                _activeBanner.value = ActiveAlarmBanner(
                    level = config.level,
                    title = title,
                    subtitle = subtitle,
                    canSnooze = canSnooze
                )
                _isAlarmRinging.value = true

                val allowSound = config.soundEnabled && isSoundAllowedByDnd(config.level, respectDnd)
                val allowVibration = config.vibrationEnabled && isVibrationAllowedByDnd(config.level, respectDnd)

                if (allowVibration) {
                    startVibration(
                        level = config.level,
                        intensity = config.vibrationIntensity,
                        loop = config.repeatUntilDismissed && config.level == AlarmLevel.SESSION_COMPLETE
                    )
                }

                if (allowSound) {
                    startPlaybackLocked(
                        config = config,
                        isPreview = false,
                        onComplete = {
                            scope.launch {
                                mutex.withLock {
                                    if (!config.repeatUntilDismissed) {
                                        stopVibration()
                                        if (config.level != AlarmLevel.SESSION_COMPLETE) {
                                            _isAlarmRinging.value = false
                                            currentPriority = 0
                                        }
                                        releasePlayerLocked()
                                        onAutoFinished?.invoke()
                                    }
                                }
                            }
                        }
                    )
                } else {
                    // No audio (muted or DND) — auto-release transient alerts after brief banner
                    val autoMs = if (config.level == AlarmLevel.SESSION_COMPLETE && config.repeatUntilDismissed) {
                        null
                    } else {
                        (config.durationSeconds.coerceIn(2, 6) * 1000L)
                    }
                    if (autoMs != null) {
                        stopJob = scope.launch {
                            delay(autoMs)
                            mutex.withLock {
                                if (!isPreviewPlaying && _activeBanner.value?.level == config.level) {
                                    stopVibration()
                                    if (config.level != AlarmLevel.SESSION_COMPLETE) {
                                        _activeBanner.value = null
                                    }
                                    _isAlarmRinging.value = false
                                    currentPriority = 0
                                    onAutoFinished?.invoke()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun previewSound(config: AlarmConfig) {
        scope.launch {
            mutex.withLock {
                // Never interrupt a real active session alarm during preview
                if (_isAlarmRinging.value && !isPreviewPlaying) {
                    return@withLock
                }
                if (_previewingLevel.value == config.level) {
                    releaseLocked()
                    return@withLock
                }

                releaseLocked()
                isPreviewPlaying = true
                _previewingLevel.value = config.level

                if (config.vibrationEnabled) {
                    startVibration(config.level, config.vibrationIntensity, loop = false)
                }

                val previewConfig = config.copy(
                    repeatUntilDismissed = false,
                    durationSeconds = config.durationSeconds.coerceIn(2, 5)
                )
                startPlaybackLocked(
                    config = previewConfig,
                    isPreview = true,
                    onComplete = {
                        scope.launch {
                            mutex.withLock {
                                if (isPreviewPlaying) {
                                    releaseLocked()
                                }
                            }
                        }
                    }
                )
            }
        }
    }

    fun dismissAlarm() {
        scope.launch {
            mutex.withLock {
                releaseLocked()
            }
        }
    }

    fun stopPreview() {
        scope.launch {
            mutex.withLock {
                if (isPreviewPlaying) {
                    releaseLocked()
                }
            }
        }
    }

    private fun startPlaybackLocked(
        config: AlarmConfig,
        isPreview: Boolean,
        onComplete: () -> Unit
    ) {
        val usage = if (config.level == AlarmLevel.SESSION_COMPLETE && !isPreview) {
            AudioAttributes.USAGE_ALARM
        } else {
            AudioAttributes.USAGE_NOTIFICATION_EVENT
        }

        val attrs = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val player = createPreparedPlayer(config, attrs) ?: run {
            onComplete()
            return
        }

        mediaPlayer = player
        val shouldLoop = config.repeatUntilDismissed && !isPreview
        player.isLooping = shouldLoop

        val targetVolume = config.volume.coerceIn(0.05f, 1f)
        val initialVolume = if (config.gradualVolumeIncrease) (targetVolume * 0.12f).coerceAtLeast(0.02f) else targetVolume
        player.setVolume(initialVolume, initialVolume)

        player.setOnCompletionListener {
            if (!shouldLoop) {
                onComplete()
            }
        }
        player.setOnErrorListener { _, what, extra ->
            Log.w(TAG, "MediaPlayer error what=$what extra=$extra")
            onComplete()
            true
        }

        runCatching { player.start() }.onFailure {
            Log.w(TAG, "Failed to start MediaPlayer", it)
            onComplete()
            return
        }

        if (config.gradualVolumeIncrease) {
            val rampDurationMs = (config.durationSeconds * 1000L).coerceIn(1500L, 6000L)
            fadeJob = scope.launch {
                val steps = 20
                val stepDelay = rampDurationMs / steps
                for (i in 1..steps) {
                    if (!isActive) break
                    delay(stepDelay)
                    val frac = i.toFloat() / steps.toFloat()
                    val vol = initialVolume + (targetVolume - initialVolume) * frac
                    runCatching { mediaPlayer?.setVolume(vol, vol) }
                }
            }
        }

        if (!shouldLoop) {
            val maxPlayMs = config.durationSeconds.coerceIn(1, 120) * 1000L
            stopJob = scope.launch {
                delay(maxPlayMs)
                onComplete()
            }
        }
    }

    private fun createPreparedPlayer(config: AlarmConfig, attrs: AudioAttributes): MediaPlayer? {
        // Attempt custom SAF audio URI first if configured
        val customUri = config.customAudioUri?.takeIf { it.isNotBlank() }
        if (customUri != null) {
            try {
                val player = MediaPlayer()
                player.setAudioAttributes(attrs)
                player.setDataSource(appContext, Uri.parse(customUri))
                player.prepare()
                return player
            } catch (e: Exception) {
                Log.w(TAG, "Custom audio unavailable, falling back to built-in sound", e)
            }
        }

        // Fallback to bundled raw WAV chime
        val rawRes = BuiltInSound.fromId(config.soundId).rawResId
        return try {
            val afd = appContext.resources.openRawResourceFd(rawRes) ?: return null
            val player = MediaPlayer()
            player.setAudioAttributes(attrs)
            player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            afd.close()
            player.prepare()
            player
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare built-in chime", e)
            null
        }
    }

    private fun startVibration(level: AlarmLevel, intensity: VibrationIntensity, loop: Boolean) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return

        val amp = when (intensity) {
            VibrationIntensity.LIGHT -> 95
            VibrationIntensity.MEDIUM -> 170
            VibrationIntensity.STRONG -> 255
        }

        val timings: LongArray = when (level) {
            AlarmLevel.REST_COMPLETE -> longArrayOf(0, 120)
            AlarmLevel.CYCLE_COMPLETE -> longArrayOf(0, 180, 120, 180)
            AlarmLevel.SESSION_COMPLETE -> longArrayOf(0, 420, 200, 420, 200, 520, 700)
        }

        val repeatIndex = if (loop) 0 else -1
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val amps = IntArray(timings.size) { idx -> if (idx % 2 == 1) amp else 0 }
                val effect = if (v.hasAmplitudeControl()) {
                    VibrationEffect.createWaveform(timings, amps, repeatIndex)
                } else {
                    VibrationEffect.createWaveform(timings, repeatIndex)
                }
                v.vibrate(effect)
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(timings, repeatIndex)
            }
        }
    }

    private fun stopVibration() {
        runCatching { vibrator?.cancel() }
    }

    private fun releasePlayerLocked() {
        fadeJob?.cancel()
        fadeJob = null
        stopJob?.cancel()
        stopJob = null
        runCatching {
            mediaPlayer?.let { mp ->
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
        }
        mediaPlayer = null
    }

    private fun releaseLocked() {
        releasePlayerLocked()
        stopVibration()
        currentPriority = 0
        isPreviewPlaying = false
        _previewingLevel.value = null
        _isAlarmRinging.value = false
        _activeBanner.value = null
    }

    companion object {
        private const val TAG = "AlarmAudioController"
    }
}
