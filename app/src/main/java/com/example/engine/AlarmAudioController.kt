package com.example.engine

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.util.Log
import com.example.domain.ActiveAlarmBanner
import com.example.domain.AlarmConfig
import com.example.domain.AlarmLevel
import com.example.domain.BuiltInSound
import com.example.domain.VibrationIntensity
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Single-owner alarm audio and vibration controller.
 *
 * Design guarantees:
 * - All session state, [AudioTrackHandle], [MediaPlayerHandle], focus, and job mutations are
 *   confined to [mainDispatcher] (no mutex held across async preparation or platform callbacks).
 * - Every playback request creates an immutable-ID [PlaybackSession] with strictly exactly-once
 *   completion semantics. Stale callbacks from dismissed/replaced sessions are rejected by identity.
 * - Bundled chimes stream directly via uncompressed PCM [AudioTrack] (`MODE_STATIC`) with full-buffer
 *   write verification and strict loop-point validation, falling back to async [MediaPlayer] on error.
 * - Custom SAF URIs use async [MediaPlayer] preparation with timeout and explicit fallback diagnostics.
 * - Audio focus, volume routing, and vibration follow explicit, testable lifecycles.
 */
class AlarmAudioController(
    context: Context,
    private val trackFactory: AudioTrackFactory = AndroidAudioTrackFactory(),
    private val mediaPlayerFactory: MediaPlayerFactory = AndroidMediaPlayerFactory(),
    private val focusHandle: AudioFocusHandle = AndroidAudioFocusHandle(context.applicationContext),
    private val vibrationHandle: VibrationHandle = AndroidVibrationHandle(context.applicationContext),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val timeProvider: TimeProvider = SystemTimeProvider(),
    private val onPlaybackActiveChanged: ((Boolean) -> Unit)? = null
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val sessionIdGen = AtomicLong(0L)
    private val pcmCache = mutableMapOf<Int, WavPcmData>()

    private var activeSession: PlaybackSession? = null
    private var lastPlaybackActiveReported: Boolean = false
    private var activePlaybackCallback: ((Boolean) -> Unit)? = onPlaybackActiveChanged

    private val _activeBanner = MutableStateFlow<ActiveAlarmBanner?>(null)
    val activeBanner: StateFlow<ActiveAlarmBanner?> = _activeBanner.asStateFlow()

    private val _previewingLevel = MutableStateFlow<AlarmLevel?>(null)
    val previewingLevel: StateFlow<AlarmLevel?> = _previewingLevel.asStateFlow()

    private val _isAlarmRinging = MutableStateFlow(false)
    val isAlarmRinging: StateFlow<Boolean> = _isAlarmRinging.asStateFlow()

    private val _audioStatus = MutableStateFlow(AudioPlaybackStatus())
    val audioStatus: StateFlow<AudioPlaybackStatus> = _audioStatus.asStateFlow()

    private val audioManager: AudioManager? by lazy {
        appContext.getSystemService(AudioManager::class.java)
    }

    init {
        refreshAudioStatus()
    }

    fun setPlaybackActiveListener(listener: ((Boolean) -> Unit)?) {
        activePlaybackCallback = listener
    }

    /**
     * Returns true while an alarm (non-preview) audio/vibration session is preparing or playing.
     * Used by [TimerForegroundService] to satisfy Android 15+/target SDK 37 background audio rules.
     */
    fun isPlaybackActiveOrPending(): Boolean {
        val s = activeSession
        return s != null && !s.finished && !s.isPreview && (
            s.state == PlaybackState.PREPARING ||
                s.state == PlaybackState.PLAYING ||
                s.vibrationActive
            )
    }

    fun refreshAudioStatus(respectDnd: Boolean = true) {
        val am = audioManager
        val alarmPct = streamPercent(am, AudioManager.STREAM_ALARM)
        val mediaPct = streamPercent(am, AudioManager.STREAM_MUSIC)
        val ringerLabel = when (am?.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "Silent"
            AudioManager.RINGER_MODE_VIBRATE -> "Vibrate"
            else -> "Normal"
        }
        val sessionDnd = evaluateDndPolicy(AlarmLevel.SESSION_COMPLETE, respectDnd)
        val transitionDnd = evaluateDndPolicy(AlarmLevel.CYCLE_COMPLETE, respectDnd)
        val cur = _audioStatus.value
        _audioStatus.value = cur.copy(
            alarmVolumePercent = alarmPct,
            mediaVolumePercent = mediaPct,
            ringerModeLabel = ringerLabel,
            dndFilterLabel = sessionDnd.filterLabel,
            dndBlocking = !sessionDnd.soundAllowed,
            dndBlocksTransitionAlarms = !transitionDnd.soundAllowed
        )
    }

    /**
     * Raises any muted output stream (Alarm or Media) to 70% without altering non-muted streams.
     */
    fun raiseMutedStreamsToAudible(respectDnd: Boolean = true) {
        val am = audioManager ?: return
        runCatching {
            val alarmMax = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            if (alarmMax > 0 && am.getStreamVolume(AudioManager.STREAM_ALARM) == 0) {
                am.setStreamVolume(
                    AudioManager.STREAM_ALARM,
                    (alarmMax * 0.7f).roundToInt().coerceIn(1, alarmMax),
                    0
                )
            }
            val mediaMax = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (mediaMax > 0 && am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                am.setStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    (mediaMax * 0.7f).roundToInt().coerceIn(1, mediaMax),
                    0
                )
            }
        }.onFailure {
            Log.w(TAG, "Unable to adjust stream volume", it)
            updateStatus { copy(lastError = "Could not adjust device volume: ${it.message}") }
        }
        refreshAudioStatus(respectDnd)
    }

    fun reportCustomAudioError(message: String) {
        runOnOwner {
            updateStatus { copy(lastError = message) }
        }
    }

    /**
     * Explicit, consistent Do Not Disturb matrix for Cadence:
     * - `respectDnd == false` or `ALL`/`UNKNOWN`: sound & vibration allowed for all levels.
     * - `PRIORITY` or `ALARMS`: `SESSION_COMPLETE` allowed (sound & vibration); cycle/rest suppressed.
     * - `NONE` (Total Silence): sound & vibration suppressed for all levels.
     */
    fun evaluateDndPolicy(level: AlarmLevel, respectDnd: Boolean): DndDecision {
        val nm = appContext.getSystemService(NotificationManager::class.java)
        val filter = nm?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL
        val filterLabel = when (filter) {
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "Priority"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "Alarms only"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "Total silence"
            NotificationManager.INTERRUPTION_FILTER_ALL,
            NotificationManager.INTERRUPTION_FILTER_UNKNOWN -> "Off"
            else -> "Active"
        }
        if (!respectDnd) {
            return DndDecision(soundAllowed = true, vibrationAllowed = true, filterLabel = filterLabel)
        }
        return when (filter) {
            NotificationManager.INTERRUPTION_FILTER_ALL,
            NotificationManager.INTERRUPTION_FILTER_UNKNOWN ->
                DndDecision(soundAllowed = true, vibrationAllowed = true, filterLabel = filterLabel)
            NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> {
                val allowed = level == AlarmLevel.SESSION_COMPLETE
                DndDecision(soundAllowed = allowed, vibrationAllowed = allowed, filterLabel = filterLabel)
            }
            NotificationManager.INTERRUPTION_FILTER_NONE ->
                DndDecision(soundAllowed = false, vibrationAllowed = false, filterLabel = filterLabel)
            else -> DndDecision(soundAllowed = true, vibrationAllowed = true, filterLabel = filterLabel)
        }
    }

    fun isSoundAllowedByDnd(level: AlarmLevel, respectDnd: Boolean): Boolean =
        evaluateDndPolicy(level, respectDnd).soundAllowed

    fun isVibrationAllowedByDnd(level: AlarmLevel, respectDnd: Boolean): Boolean =
        evaluateDndPolicy(level, respectDnd).vibrationAllowed

    fun triggerAlarm(
        config: AlarmConfig,
        respectDnd: Boolean,
        title: String,
        subtitle: String,
        canSnooze: Boolean,
        onAutoFinished: (() -> Unit)? = null
    ) {
        runOnOwner {
            val incomingPriority = priorityFor(config.level)
            val existing = activeSession
            if (existing != null && !existing.finished && !existing.isPreview && incomingPriority < existing.priority) {
                Log.d(TAG, "Ignoring lower-priority alarm ${config.level} while ${existing.level} is active")
                return@runOnOwner
            }

            replaceActiveSession(PlaybackEndReason.REPLACED)

            val dnd = evaluateDndPolicy(config.level, respectDnd)
            val allowSound = config.soundEnabled && dnd.soundAllowed
            val allowVibration = config.vibrationEnabled && dnd.vibrationAllowed
            val shouldLoop = config.repeatUntilDismissed
            val route = computeRoute(isPreview = false)
            val session = createSession(
                config = config,
                isPreview = false,
                respectDnd = respectDnd,
                route = route,
                shouldLoop = shouldLoop,
                eventLabel = config.activeSoundLabel,
                onAutoFinished = onAutoFinished
            )

            activeSession = session
            _previewingLevel.value = null
            _activeBanner.value = ActiveAlarmBanner(
                level = config.level,
                title = title,
                subtitle = subtitle,
                canSnooze = canSnooze
            )
            _isAlarmRinging.value = true
            refreshAudioStatus(respectDnd)

            if (allowVibration) {
                startVibration(session, loop = shouldLoop && config.level == AlarmLevel.SESSION_COMPLETE)
            }

            if (allowSound) {
                notifyPlaybackActiveIfChanged()
                startAudioForSession(session)
            } else {
                val reason = when {
                    !config.soundEnabled -> "Muted in settings"
                    !dnd.soundAllowed -> "Muted by Do Not Disturb (${dnd.filterLabel})"
                    else -> "Silent"
                }
                updateStatus {
                    copy(
                        playbackState = PlaybackState.STOPPED,
                        activeStreamType = route.streamType,
                        selectedSource = session.selectedSource,
                        actualSource = AudioSourceKind.NONE,
                        selectedSoundLabel = session.selectedSoundLabel,
                        actualSoundLabel = "",
                        selectedEngine = AudioEngineKind.NONE,
                        actualEngine = AudioEngineKind.NONE,
                        lastStream = route.streamLabel,
                        usedFallback = false,
                        fallbackReason = null,
                        lastEventLabel = reason,
                        lastError = null
                    )
                }
                if (allowVibration) {
                    notifyPlaybackActiveIfChanged()
                    if (!(config.level == AlarmLevel.SESSION_COMPLETE && config.repeatUntilDismissed)) {
                        scheduleVibrationOnlyTimeout(
                            session = session,
                            durationMs = (config.durationSeconds.coerceIn(2, 6) * 1000L)
                        )
                    }
                } else {
                    // Nothing audible or vibrating — keep session-complete banner visible, clear audio session.
                    if (config.level != AlarmLevel.SESSION_COMPLETE) {
                        scheduleAlertOnlyTimeout(
                            session = session,
                            durationMs = (config.durationSeconds.coerceIn(2, 6) * 1000L)
                        )
                    } else {
                        finishSession(
                            session = session,
                            reason = PlaybackEndReason.COMPLETED_SILENT,
                            clearBanner = false,
                            stopVibration = false,
                            notifyAutoFinished = false
                        )
                    }
                }
            }
        }
    }

    /**
     * Explicit user preview from Settings. Always interrupts any active alarm audio so the user
     * can test audio output immediately.
     */
    fun previewSound(config: AlarmConfig) {
        runOnOwner {
            val existing = activeSession
            if (existing != null && !existing.finished && existing.isPreview && existing.level == config.level) {
                finishSession(
                    session = existing,
                    reason = PlaybackEndReason.DISMISSED,
                    clearBanner = true,
                    stopVibration = true,
                    notifyAutoFinished = false
                )
                return@runOnOwner
            }

            replaceActiveSession(PlaybackEndReason.REPLACED)

            val previewConfig = config.copy(
                repeatUntilDismissed = false,
                durationSeconds = config.durationSeconds.coerceIn(2, 5)
            )
            val route = computeRoute(isPreview = true)
            val session = createSession(
                config = previewConfig,
                isPreview = true,
                respectDnd = false,
                route = route,
                shouldLoop = false,
                eventLabel = "Preview: ${config.activeSoundLabel}",
                onAutoFinished = null
            )

            activeSession = session
            _previewingLevel.value = config.level
            _isAlarmRinging.value = false
            _activeBanner.value = null
            refreshAudioStatus(respectDnd = true)

            if (previewConfig.vibrationEnabled) {
                startVibration(session, loop = false)
            }

            if (previewConfig.soundEnabled) {
                startAudioForSession(session)
            } else {
                updateStatus {
                    copy(
                        playbackState = PlaybackState.STOPPED,
                        activeStreamType = route.streamType,
                        selectedSource = session.selectedSource,
                        actualSource = AudioSourceKind.NONE,
                        selectedSoundLabel = session.selectedSoundLabel,
                        actualSoundLabel = "",
                        selectedEngine = AudioEngineKind.NONE,
                        actualEngine = AudioEngineKind.NONE,
                        lastStream = route.streamLabel,
                        lastEventLabel = "Preview: Muted in settings",
                        lastError = null
                    )
                }
                if (previewConfig.vibrationEnabled) {
                    scheduleVibrationOnlyTimeout(session, 1_500L)
                } else {
                    finishSession(
                        session = session,
                        reason = PlaybackEndReason.DISMISSED,
                        clearBanner = false,
                        stopVibration = false,
                        notifyAutoFinished = false
                    )
                }
            }
        }
    }

    fun playTestTone() {
        previewSound(
            AlarmConfig.defaultFor(AlarmLevel.CYCLE_COMPLETE).copy(
                soundEnabled = true,
                soundId = BuiltInSound.SOFT_BELL.id,
                volume = 0.85f,
                gradualVolumeIncrease = false,
                durationSeconds = 3,
                repeatUntilDismissed = false
            )
        )
    }

    fun dismissAlarm() {
        runOnOwner {
            dismissInternal()
        }
    }

    suspend fun dismissAlarmNow() {
        withContext(mainDispatcher) {
            dismissInternal()
        }
    }

    fun stopPreview() {
        runOnOwner {
            val s = activeSession
            if (s != null && !s.finished && s.isPreview) {
                finishSession(
                    session = s,
                    reason = PlaybackEndReason.DISMISSED,
                    clearBanner = false,
                    stopVibration = true,
                    notifyAutoFinished = false
                )
            }
        }
    }

    private fun dismissInternal() {
        val s = activeSession
        if (s != null && !s.finished) {
            finishSession(
                session = s,
                reason = PlaybackEndReason.DISMISSED,
                clearBanner = true,
                stopVibration = true,
                notifyAutoFinished = false
            )
        } else {
            vibrationHandle.cancel()
            focusHandle.abandon()
            _previewingLevel.value = null
            _isAlarmRinging.value = false
            _activeBanner.value = null
            updateStatus {
                copy(
                    playbackState = if (playbackState.isActiveOrPreparing()) PlaybackState.STOPPED else playbackState,
                    activeStreamType = AudioManager.STREAM_ALARM,
                    audioFocusStatus = if (audioFocusStatus == AudioFocusStatus.GRANTED ||
                        audioFocusStatus == AudioFocusStatus.DELAYED ||
                        audioFocusStatus == AudioFocusStatus.DUCKED
                    ) AudioFocusStatus.NONE else audioFocusStatus
                )
            }
            notifyPlaybackActiveIfChanged()
        }
    }

    private fun replaceActiveSession(reason: PlaybackEndReason) {
        val prev = activeSession
        if (prev != null && !prev.finished) {
            finishSession(
                session = prev,
                reason = reason,
                clearBanner = true,
                stopVibration = true,
                notifyAutoFinished = false
            )
        }
    }

    private fun startAudioForSession(session: PlaybackSession) {
        if (!isCurrent(session)) return

        val attrs = AudioAttributes.Builder()
            .setUsage(session.route.usage)
            .setContentType(session.route.contentType)
            .build()

        val focusGain = when {
            session.isPreview -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            session.level == AlarmLevel.SESSION_COMPLETE && session.shouldLoop -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            else -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        }

        val focusResult = runCatching {
            focusHandle.request(attrs, session.route.streamType, focusGain) { change ->
                runOnOwner { handleAudioFocusChange(session, change) }
            }
        }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)

        val focusStatus = when (focusResult) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                session.focusOwned = true
                session.focusGranted = true
                AudioFocusStatus.GRANTED
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                session.focusOwned = true
                session.focusGranted = false
                AudioFocusStatus.DELAYED
            }
            else -> {
                session.focusOwned = false
                session.focusGranted = false
                AudioFocusStatus.DENIED
            }
        }
        session.focusStatus = focusStatus

        if (focusStatus == AudioFocusStatus.DENIED && session.isPreview) {
            updateStatusForSession(
                session = session,
                state = PlaybackState.FAILED,
                error = "Audio focus denied by another app"
            )
            finishSession(
                session = session,
                reason = PlaybackEndReason.ERROR,
                errorMessage = "Audio focus denied by another app",
                clearBanner = false,
                stopVibration = false,
                notifyAutoFinished = true
            )
            return
        }

        val hasCustomUri = !session.config.customAudioUri.isNullOrBlank()
        if (hasCustomUri) {
            session.state = PlaybackState.PREPARING
            updateStatusForSession(session, PlaybackState.PREPARING)
            startMediaPlayerAsync(
                session = session,
                attrs = attrs,
                uriString = session.config.customAudioUri,
                rawResId = null,
                isFallback = false,
                fallbackReason = null
            )
        } else {
            val rawRes = BuiltInSound.fromId(session.config.soundId).rawResId
            session.state = PlaybackState.PREPARING
            session.selectedEngine = AudioEngineKind.AUDIO_TRACK
            updateStatusForSession(session, PlaybackState.PREPARING)
            startAudioTrackForBuiltIn(
                session = session,
                attrs = attrs,
                rawRes = rawRes,
                isCustomFallback = false,
                fallbackReason = null
            )
        }
    }

    private fun startAudioTrackForBuiltIn(
        session: PlaybackSession,
        attrs: AudioAttributes,
        rawRes: Int,
        isCustomFallback: Boolean,
        fallbackReason: String?
    ) {
        val builtInLabel = BuiltInSound.fromId(session.config.soundId).label
        val cached = pcmCache[rawRes]
        if (cached != null) {
            launchAudioTrackWithPcm(session, attrs, cached, builtInLabel, isCustomFallback, fallbackReason)
            return
        }

        scope.launch {
            val parsedResult = withContext(ioDispatcher) {
                runCatching {
                    appContext.resources.openRawResource(rawRes).use { stream ->
                        WavPcmParser.parse(stream) ?: error("Invalid PCM WAV resource")
                    }
                }
            }
            if (!isCurrent(session)) return@launch

            parsedResult.onSuccess { pcm ->
                pcmCache[rawRes] = pcm
                launchAudioTrackWithPcm(session, attrs, pcm, builtInLabel, isCustomFallback, fallbackReason)
            }.onFailure { err ->
                Log.w(TAG, "PCM load failed for $builtInLabel, falling back to MediaPlayer", err)
                val reason = fallbackReason ?: "AudioTrack load failed: ${err.message}"
                startMediaPlayerAsync(
                    session = session,
                    attrs = attrs,
                    uriString = null,
                    rawResId = rawRes,
                    isFallback = true,
                    fallbackReason = reason
                )
            }
        }
    }

    private fun launchAudioTrackWithPcm(
        session: PlaybackSession,
        attrs: AudioAttributes,
        pcmData: WavPcmData,
        builtInLabel: String,
        isCustomFallback: Boolean,
        fallbackReason: String?
    ) {
        if (!isCurrent(session)) return

        val rawRes = BuiltInSound.fromId(session.config.soundId).rawResId
        var createdTrack: AudioTrackHandle? = null
        try {
            val track = trackFactory.create(pcmData, attrs)
            createdTrack = track
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                error("AudioTrack not initialized (state=${track.state})")
            }
            writeAllPcm(track, pcmData.pcmBytes)

            if (session.shouldLoop) {
                val loopCode = track.setLoopPoints(0, pcmData.frameCount, -1)
                if (loopCode != AudioTrack.SUCCESS) {
                    error("AudioTrack loop configuration failed (code=$loopCode)")
                }
            }

            val startVol = effectiveGain(session)
            track.setVolume(startVol)

            session.track = track
            session.actualEngine = AudioEngineKind.AUDIO_TRACK
            session.actualSource = AudioSourceKind.BUILT_IN
            session.actualSoundLabel = builtInLabel
            session.usedFallback = isCustomFallback
            session.fallbackReason = fallbackReason

            if (session.focusStatus == AudioFocusStatus.DELAYED ||
                session.focusStatus == AudioFocusStatus.LOST_TRANSIENT
            ) {
                session.pausedByFocusLoss = true
                session.state = PlaybackState.PREPARING
                refreshAudioStatus(session.respectDnd)
                updateStatusForSession(
                    session = session,
                    state = PlaybackState.PREPARING,
                    error = mutedRouteErrorMessage(session.route)
                )
                return
            }

            track.play()
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                error("AudioTrack failed to enter PLAYING state (state=${track.playState})")
            }

            session.state = PlaybackState.PLAYING
            session.startedAtElapsedMs = timeProvider.elapsedRealtimeMs()

            refreshAudioStatus(session.respectDnd)
            updateStatusForSession(
                session = session,
                state = PlaybackState.PLAYING,
                error = mutedRouteErrorMessage(session.route)
            )

            if (session.config.gradualVolumeIncrease) {
                startVolumeRamp(session)
            }

            if (!session.shouldLoop) {
                val maxPlayMs = minOf(
                    session.config.durationSeconds.coerceIn(1, 120) * 1000L,
                    pcmData.durationMs.coerceAtLeast(300L) + 150L
                )
                session.remainingDurationMs = maxPlayMs
                scheduleDurationTimeout(session, maxPlayMs)
            }
        } catch (e: Exception) {
            createdTrack?.let { releaseTrackSafely(it) }
            Log.w(TAG, "AudioTrack failed, falling back to MediaPlayer", e)
            val reason = when {
                fallbackReason != null -> "$fallbackReason; AudioTrack: ${e.message}"
                else -> "AudioTrack failed: ${e.message}"
            }
            startMediaPlayerAsync(
                session = session,
                attrs = attrs,
                uriString = null,
                rawResId = rawRes,
                isFallback = true,
                fallbackReason = reason
            )
        }
    }

    private fun writeAllPcm(track: AudioTrackHandle, bytes: ByteArray) {
        var totalWritten = 0
        var zeroWriteAttempts = 0
        while (totalWritten < bytes.size) {
            val written = track.write(bytes, totalWritten, bytes.size - totalWritten)
            when {
                written < 0 -> error("AudioTrack write failed (code=$written)")
                written == 0 -> {
                    zeroWriteAttempts++
                    if (zeroWriteAttempts >= MAX_ZERO_WRITES) {
                        error("AudioTrack partial write stalled at $totalWritten/${bytes.size} bytes")
                    }
                }
                else -> {
                    totalWritten += written
                    zeroWriteAttempts = 0
                }
            }
        }
    }

    private fun startMediaPlayerAsync(
        session: PlaybackSession,
        attrs: AudioAttributes,
        uriString: String?,
        rawResId: Int?,
        isFallback: Boolean,
        fallbackReason: String?
    ) {
        if (!isCurrent(session)) return

        val isCustomAttempt = !uriString.isNullOrBlank()
        val builtInLabel = BuiltInSound.fromId(session.config.soundId).label
        session.selectedEngine = if (isCustomAttempt) AudioEngineKind.MEDIA_PLAYER else session.selectedEngine
        session.actualEngine = AudioEngineKind.MEDIA_PLAYER
        session.actualSource = if (isCustomAttempt) AudioSourceKind.CUSTOM_URI else AudioSourceKind.BUILT_IN
        session.actualSoundLabel = if (isCustomAttempt) session.selectedSoundLabel else builtInLabel
        session.usedFallback = isFallback
        session.fallbackReason = fallbackReason
        session.state = PlaybackState.PREPARING
        updateStatusForSession(session, PlaybackState.PREPARING)

        var createdPlayer: MediaPlayerHandle? = null
        try {
            val player = mediaPlayerFactory.create()
            createdPlayer = player
            session.player = player
            player.setAudioAttributes(attrs)

            if (isCustomAttempt) {
                player.setDataSourceUri(appContext, Uri.parse(uriString))
            } else {
                val resId = rawResId ?: BuiltInSound.fromId(session.config.soundId).rawResId
                val ok = player.setDataSourceRaw(appContext, resId)
                if (!ok) error("Raw audio resource unavailable")
            }

            player.isLooping = session.shouldLoop

            player.setOnPreparedListener {
                runOnOwner {
                    if (!isCurrent(session) || session.player !== player) {
                        releasePlayerSafely(player)
                        return@runOnOwner
                    }
                    session.prepareTimeoutJob?.cancel()
                    session.prepareTimeoutJob = null
                    try {
                        val gain = effectiveGain(session)
                        player.setVolume(gain, gain)
                        if (session.focusStatus == AudioFocusStatus.LOST_TRANSIENT ||
                            session.focusStatus == AudioFocusStatus.DELAYED
                        ) {
                            session.pausedByFocusLoss = true
                            session.state = PlaybackState.PREPARING
                            updateStatusForSession(session, PlaybackState.PREPARING)
                            return@runOnOwner
                        }
                        player.start()
                        session.state = PlaybackState.PLAYING
                        session.startedAtElapsedMs = timeProvider.elapsedRealtimeMs()
                        refreshAudioStatus(session.respectDnd)
                        updateStatusForSession(
                            session = session,
                            state = PlaybackState.PLAYING,
                            error = mutedRouteErrorMessage(session.route)
                        )
                        if (session.config.gradualVolumeIncrease) {
                            startVolumeRamp(session)
                        }
                        if (!session.shouldLoop) {
                            val maxPlayMs = session.config.durationSeconds.coerceIn(1, 120) * 1000L
                            session.remainingDurationMs = maxPlayMs
                            scheduleDurationTimeout(session, maxPlayMs)
                        }
                    } catch (e: Exception) {
                        handleMediaPlayerFailure(session, player, isCustomAttempt, "MediaPlayer start failed: ${e.message}", attrs, fallbackReason)
                    }
                }
            }

            player.setOnCompletionListener {
                runOnOwner {
                    if (!isCurrent(session) || session.player !== player) return@runOnOwner
                    if (!session.shouldLoop) {
                        finishSession(
                            session = session,
                            reason = PlaybackEndReason.NATURAL_COMPLETION,
                            clearBanner = session.level != AlarmLevel.SESSION_COMPLETE,
                            stopVibration = true,
                            notifyAutoFinished = true
                        )
                    }
                }
            }

            player.setOnErrorListener { what, extra ->
                runOnOwner {
                    if (!isCurrent(session) || session.player !== player) {
                        releasePlayerSafely(player)
                        return@runOnOwner
                    }
                    handleMediaPlayerFailure(
                        session = session,
                        failedPlayer = player,
                        wasCustomAttempt = isCustomAttempt,
                        message = "MediaPlayer error ($what/$extra)",
                        attrs = attrs,
                        existingFallbackReason = fallbackReason
                    )
                }
                true
            }

            session.prepareTimeoutJob?.cancel()
            session.prepareTimeoutJob = scope.launch {
                delay(PREPARE_TIMEOUT_MS)
                if (!isCurrent(session) || session.player !== player || session.state != PlaybackState.PREPARING) {
                    return@launch
                }
                handleMediaPlayerFailure(
                    session = session,
                    failedPlayer = player,
                    wasCustomAttempt = isCustomAttempt,
                    message = "Audio preparation timed out",
                    attrs = attrs,
                    existingFallbackReason = fallbackReason
                )
            }

            player.prepareAsync()
        } catch (e: Exception) {
            if (createdPlayer != null) {
                handleMediaPlayerFailure(
                    session = session,
                    failedPlayer = createdPlayer,
                    wasCustomAttempt = isCustomAttempt,
                    message = "MediaPlayer init failed: ${e.message}",
                    attrs = attrs,
                    existingFallbackReason = fallbackReason
                )
            } else {
                handleMediaPlayerFailure(
                    session = session,
                    failedPlayer = null,
                    wasCustomAttempt = isCustomAttempt,
                    message = "MediaPlayer create failed: ${e.message}",
                    attrs = attrs,
                    existingFallbackReason = fallbackReason
                )
            }
        }
    }

    private fun handleMediaPlayerFailure(
        session: PlaybackSession,
        failedPlayer: MediaPlayerHandle?,
        wasCustomAttempt: Boolean,
        message: String,
        attrs: AudioAttributes,
        existingFallbackReason: String?
    ) {
        session.prepareTimeoutJob?.cancel()
        session.prepareTimeoutJob = null
        if (failedPlayer != null) {
            if (session.player === failedPlayer) {
                session.player = null
            }
            releasePlayerSafely(failedPlayer)
        }
        if (!isCurrent(session)) return

        // If custom URI failed before/during playback, fall back cleanly to built-in chime.
        if (wasCustomAttempt) {
            val rawRes = BuiltInSound.fromId(session.config.soundId).rawResId
            val reason = "Custom audio unavailable ($message); using built-in sound"
            Log.w(TAG, reason)
            startAudioTrackForBuiltIn(
                session = session,
                attrs = attrs,
                rawRes = rawRes,
                isCustomFallback = true,
                fallbackReason = reason
            )
            return
        }

        // All audio engines failed: release audio resources & focus while preserving active vibration/banner.
        val combinedError = if (existingFallbackReason != null) {
            "$message ($existingFallbackReason)"
        } else {
            message
        }
        Log.e(TAG, "Audio playback failed: $combinedError")
        if (session.vibrationActive) {
            releaseAudioOnly(session)
            session.state = PlaybackState.FAILED
            updateStatusForSession(session, PlaybackState.FAILED, error = combinedError)
            if (!session.shouldLoop && session.vibrationOnlyTimeoutJob == null) {
                scheduleVibrationOnlyTimeout(
                    session,
                    (session.config.durationSeconds.coerceIn(1, 30) * 1000L)
                )
            }
        } else {
            finishSession(
                session = session,
                reason = PlaybackEndReason.ERROR,
                errorMessage = combinedError,
                clearBanner = session.level != AlarmLevel.SESSION_COMPLETE,
                stopVibration = false,
                notifyAutoFinished = true
            )
        }
    }

    private fun handleAudioFocusChange(session: PlaybackSession, focusChange: Int) {
        if (!isCurrent(session)) return

        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                session.focusStatus = AudioFocusStatus.LOST
                session.focusOwned = false
                session.focusGranted = false
                finishSession(
                    session = session,
                    reason = PlaybackEndReason.FOCUS_LOST,
                    clearBanner = session.level != AlarmLevel.SESSION_COMPLETE,
                    stopVibration = session.isPreview,
                    notifyAutoFinished = false
                )
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                session.focusStatus = AudioFocusStatus.LOST_TRANSIENT
                if (session.isPreview) {
                    finishSession(
                        session = session,
                        reason = PlaybackEndReason.FOCUS_LOST,
                        clearBanner = false,
                        stopVibration = true,
                        notifyAutoFinished = false
                    )
                } else {
                    pauseForFocusLoss(session)
                    updateStatusForSession(session, session.state)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                session.focusStatus = AudioFocusStatus.DUCKED
                session.focusDucking = true
                applyCurrentGain(session)
                updateStatusForSession(session, session.state)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                session.focusStatus = AudioFocusStatus.GRANTED
                session.focusGranted = true
                session.focusDucking = false
                if (session.pausedByFocusLoss) {
                    resumeAfterFocusGain(session)
                } else {
                    applyCurrentGain(session)
                }
                updateStatusForSession(session, session.state)
            }
        }
    }

    private fun pauseForFocusLoss(session: PlaybackSession) {
        if (session.pausedByFocusLoss || session.state != PlaybackState.PLAYING) return
        session.pausedByFocusLoss = true
        val elapsed = (timeProvider.elapsedRealtimeMs() - session.startedAtElapsedMs).coerceAtLeast(0L)
        if (session.remainingDurationMs > 0L) {
            session.remainingDurationMs = (session.remainingDurationMs - elapsed).coerceAtLeast(250L)
        }
        session.durationTimeoutJob?.cancel()
        session.durationTimeoutJob = null
        session.fadeJob?.cancel()
        session.fadeJob = null
        runCatching { session.track?.pause() }
        runCatching { session.player?.pause() }
    }

    private fun resumeAfterFocusGain(session: PlaybackSession) {
        if (!session.pausedByFocusLoss) return
        session.pausedByFocusLoss = false
        session.startedAtElapsedMs = timeProvider.elapsedRealtimeMs()
        applyCurrentGain(session)
        val resumeResult = runCatching {
            session.track?.play()
            session.player?.start()
        }
        if (resumeResult.isFailure) {
            finishSession(
                session = session,
                reason = PlaybackEndReason.ERROR,
                errorMessage = "Failed to resume audio after interruption: ${resumeResult.exceptionOrNull()?.message}",
                clearBanner = session.level != AlarmLevel.SESSION_COMPLETE,
                stopVibration = false,
                notifyAutoFinished = true
            )
            return
        }
        session.state = PlaybackState.PLAYING
        if (session.config.gradualVolumeIncrease && session.currentVolume < session.targetVolume) {
            startVolumeRamp(session)
        }
        if (!session.shouldLoop) {
            if (session.remainingDurationMs <= 0L) {
                session.remainingDurationMs = session.config.durationSeconds.coerceIn(1, 120) * 1000L
            }
            scheduleDurationTimeout(session, session.remainingDurationMs)
        }
    }

    private fun startVolumeRamp(session: PlaybackSession) {
        session.fadeJob?.cancel()
        val rampDurationMs = (session.config.durationSeconds * 1000L).coerceIn(1500L, 6000L)
        val startVol = session.currentVolume
        session.fadeJob = scope.launch {
            val steps = 20
            val stepDelay = rampDurationMs / steps
            for (i in 1..steps) {
                if (!isActive) break
                delay(stepDelay)
                if (!isCurrent(session) || session.pausedByFocusLoss) return@launch
                val frac = i.toFloat() / steps.toFloat()
                session.currentVolume = startVol + (session.targetVolume - startVol) * frac
                applyCurrentGain(session)
            }
        }
    }

    private fun applyCurrentGain(session: PlaybackSession) {
        val gain = effectiveGain(session)
        runCatching { session.track?.setVolume(gain) }
        runCatching { session.player?.setVolume(gain, gain) }
    }

    private fun effectiveGain(session: PlaybackSession): Float =
        if (session.focusDucking) (session.currentVolume * DUCK_FACTOR).coerceIn(0.05f, 1f)
        else session.currentVolume.coerceIn(0.05f, 1f)

    private fun scheduleDurationTimeout(session: PlaybackSession, durationMs: Long) {
        session.durationTimeoutJob?.cancel()
        session.durationTimeoutJob = scope.launch {
            delay(durationMs)
            if (!isCurrent(session)) return@launch
            finishSession(
                session = session,
                reason = PlaybackEndReason.TIMEOUT,
                clearBanner = session.level != AlarmLevel.SESSION_COMPLETE,
                stopVibration = true,
                notifyAutoFinished = true
            )
        }
    }

    private fun scheduleVibrationOnlyTimeout(session: PlaybackSession, durationMs: Long) {
        session.vibrationOnlyTimeoutJob?.cancel()
        session.vibrationOnlyTimeoutJob = scope.launch {
            delay(durationMs)
            if (!isCurrent(session)) return@launch
            finishSession(
                session = session,
                reason = PlaybackEndReason.TIMEOUT,
                clearBanner = session.level != AlarmLevel.SESSION_COMPLETE,
                stopVibration = true,
                notifyAutoFinished = true
            )
        }
    }

    private fun scheduleAlertOnlyTimeout(session: PlaybackSession, durationMs: Long) {
        session.durationTimeoutJob?.cancel()
        session.durationTimeoutJob = scope.launch {
            delay(durationMs)
            if (!isCurrent(session)) return@launch
            finishSession(
                session = session,
                reason = PlaybackEndReason.TIMEOUT,
                clearBanner = true,
                stopVibration = false,
                notifyAutoFinished = true
            )
        }
    }

    private fun startVibration(session: PlaybackSession, loop: Boolean) {
        session.vibrationActive = true
        vibrationHandle.start(session.level, session.config.vibrationIntensity, loop)
    }

    private fun finishSession(
        session: PlaybackSession,
        reason: PlaybackEndReason,
        errorMessage: String? = null,
        clearBanner: Boolean,
        stopVibration: Boolean,
        notifyAutoFinished: Boolean
    ) {
        if (session.finished) return
        session.finished = true

        session.prepareTimeoutJob?.cancel()
        session.prepareTimeoutJob = null
        session.durationTimeoutJob?.cancel()
        session.durationTimeoutJob = null
        session.fadeJob?.cancel()
        session.fadeJob = null
        session.vibrationOnlyTimeoutJob?.cancel()
        session.vibrationOnlyTimeoutJob = null

        releaseAudioOnly(session)

        if (stopVibration && session.vibrationActive) {
            vibrationHandle.cancel()
            session.vibrationActive = false
        }

        val terminalState = when (reason) {
            PlaybackEndReason.NATURAL_COMPLETION,
            PlaybackEndReason.TIMEOUT,
            PlaybackEndReason.COMPLETED_SILENT -> PlaybackState.COMPLETED
            PlaybackEndReason.ERROR -> PlaybackState.FAILED
            PlaybackEndReason.DISMISSED,
            PlaybackEndReason.REPLACED,
            PlaybackEndReason.FOCUS_LOST -> PlaybackState.STOPPED
        }
        session.state = terminalState

        if (activeSession === session) {
            activeSession = null
            if (session.isPreview && _previewingLevel.value == session.level) {
                _previewingLevel.value = null
            }
            if (!session.isPreview) {
                _isAlarmRinging.value = false
                if (clearBanner) {
                    _activeBanner.value = null
                }
            }

            val nextFocusStatus = when (reason) {
                PlaybackEndReason.FOCUS_LOST -> session.focusStatus
                else -> if (session.focusStatus == AudioFocusStatus.DENIED) {
                    AudioFocusStatus.DENIED
                } else {
                    AudioFocusStatus.NONE
                }
            }
            session.focusStatus = nextFocusStatus

            updateStatus {
                copy(
                    playbackState = terminalState,
                    activeStreamType = AudioManager.STREAM_ALARM,
                    audioFocusStatus = nextFocusStatus,
                    selectedSource = session.selectedSource,
                    actualSource = session.actualSource,
                    selectedSoundLabel = session.selectedSoundLabel,
                    actualSoundLabel = session.actualSoundLabel,
                    selectedEngine = session.selectedEngine,
                    actualEngine = session.actualEngine,
                    lastStream = session.route.streamLabel,
                    usedFallback = session.usedFallback,
                    fallbackReason = session.fallbackReason,
                    lastEventLabel = session.eventLabel,
                    lastError = errorMessage ?: if (reason == PlaybackEndReason.DISMISSED) null else lastError
                )
            }
            notifyPlaybackActiveIfChanged()
        }

        if (notifyAutoFinished) {
            session.onAutoFinished?.invoke()
        }
    }

    private fun releaseAudioOnly(session: PlaybackSession) {
        session.track?.let {
            session.track = null
            releaseTrackSafely(it)
        }
        session.player?.let {
            session.player = null
            releasePlayerSafely(it)
        }
        if (session.focusOwned) {
            session.focusOwned = false
            focusHandle.abandon()
        }
    }

    private fun releaseTrackSafely(track: AudioTrackHandle) {
        runCatching {
            if (track.state == AudioTrack.STATE_INITIALIZED &&
                track.playState == AudioTrack.PLAYSTATE_PLAYING
            ) {
                track.stop()
            }
        }
        runCatching {
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track.flush()
            }
        }
        runCatching { track.release() }
    }

    private fun releasePlayerSafely(player: MediaPlayerHandle) {
        runCatching { player.setOnPreparedListener(null) }
        runCatching { player.setOnCompletionListener(null) }
        runCatching { player.setOnErrorListener(null) }
        runCatching { player.stop() }
        runCatching { player.reset() }
        runCatching { player.release() }
    }

    private fun computeRoute(isPreview: Boolean): PlaybackRoute {
        val am = audioManager
        val alarmVol = am?.getStreamVolume(AudioManager.STREAM_ALARM) ?: 1
        val mediaVol = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 1
        return resolvePlaybackRoute(isPreview = isPreview, alarmStreamVolume = alarmVol, mediaStreamVolume = mediaVol)
    }

    private fun mutedRouteErrorMessage(route: PlaybackRoute): String? {
        val am = audioManager ?: return null
        val alarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
        val mediaVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return when {
            route.streamType == AudioManager.STREAM_MUSIC && mediaVol == 0 ->
                "Media volume is 0%"
            route.streamType == AudioManager.STREAM_ALARM && alarmVol == 0 && mediaVol == 0 ->
                "Device alarm & media volume are both 0%"
            else -> null
        }
    }

    private fun createSession(
        config: AlarmConfig,
        isPreview: Boolean,
        respectDnd: Boolean,
        route: PlaybackRoute,
        shouldLoop: Boolean,
        eventLabel: String,
        onAutoFinished: (() -> Unit)?
    ): PlaybackSession {
        val hasCustom = !config.customAudioUri.isNullOrBlank()
        val targetVolume = config.volume.coerceIn(0.05f, 1f)
        val initialVolume = if (config.gradualVolumeIncrease) {
            (targetVolume * 0.25f).coerceAtLeast(0.05f)
        } else {
            targetVolume
        }
        return PlaybackSession(
            id = sessionIdGen.incrementAndGet(),
            level = config.level,
            priority = priorityFor(config.level),
            isPreview = isPreview,
            config = config,
            respectDnd = respectDnd,
            route = route,
            shouldLoop = shouldLoop,
            eventLabel = eventLabel,
            selectedSource = if (hasCustom) AudioSourceKind.CUSTOM_URI else AudioSourceKind.BUILT_IN,
            selectedSoundLabel = config.activeSoundLabel,
            initialVolume = initialVolume,
            targetVolume = targetVolume,
            onAutoFinished = onAutoFinished
        )
    }

    private fun isCurrent(session: PlaybackSession): Boolean =
        activeSession === session && !session.finished

    private fun updateStatusForSession(
        session: PlaybackSession,
        state: PlaybackState,
        error: String? = null
    ) {
        if (activeSession !== session) return
        updateStatus {
            copy(
                playbackState = state,
                activeStreamType = session.route.streamType,
                audioFocusStatus = session.focusStatus,
                selectedSource = session.selectedSource,
                actualSource = session.actualSource,
                selectedSoundLabel = session.selectedSoundLabel,
                actualSoundLabel = session.actualSoundLabel,
                selectedEngine = session.selectedEngine,
                actualEngine = session.actualEngine,
                lastStream = session.route.streamLabel,
                usedFallback = session.usedFallback,
                fallbackReason = session.fallbackReason,
                lastEventLabel = session.eventLabel,
                lastError = error
            )
        }
    }

    private fun notifyPlaybackActiveIfChanged() {
        val active = isPlaybackActiveOrPending()
        if (active != lastPlaybackActiveReported) {
            lastPlaybackActiveReported = active
            activePlaybackCallback?.invoke(active)
        }
    }

    private fun priorityFor(level: AlarmLevel): Int = when (level) {
        AlarmLevel.REST_COMPLETE -> 1
        AlarmLevel.CYCLE_COMPLETE -> 2
        AlarmLevel.SESSION_COMPLETE -> 3
    }

    private fun streamPercent(am: AudioManager?, streamType: Int): Int {
        if (am == null) return 0
        val max = am.getStreamMaxVolume(streamType)
        if (max <= 0) return 0
        val cur = am.getStreamVolume(streamType).coerceIn(0, max)
        return ((cur.toFloat() / max.toFloat()) * 100f).roundToInt()
    }

    private fun updateStatus(transform: AudioPlaybackStatus.() -> AudioPlaybackStatus) {
        _audioStatus.value = _audioStatus.value.transform()
    }

    private fun runOnOwner(block: () -> Unit) {
        scope.launch { block() }
    }

    private fun PlaybackState.isActiveOrPreparing(): Boolean =
        this == PlaybackState.PREPARING || this == PlaybackState.PLAYING

    private class PlaybackSession(
        val id: Long,
        val level: AlarmLevel,
        val priority: Int,
        val isPreview: Boolean,
        val config: AlarmConfig,
        val respectDnd: Boolean,
        val route: PlaybackRoute,
        val shouldLoop: Boolean,
        val eventLabel: String,
        val selectedSource: AudioSourceKind,
        val selectedSoundLabel: String,
        initialVolume: Float,
        val targetVolume: Float,
        val onAutoFinished: (() -> Unit)?
    ) {
        var state: PlaybackState = PlaybackState.IDLE
        var finished: Boolean = false
        var actualSource: AudioSourceKind = AudioSourceKind.NONE
        var actualSoundLabel: String = ""
        var selectedEngine: AudioEngineKind = AudioEngineKind.NONE
        var actualEngine: AudioEngineKind = AudioEngineKind.NONE
        var usedFallback: Boolean = false
        var fallbackReason: String? = null
        var focusStatus: AudioFocusStatus = AudioFocusStatus.NONE
        var focusOwned: Boolean = false
        var focusGranted: Boolean = false
        var focusDucking: Boolean = false
        var pausedByFocusLoss: Boolean = false
        var currentVolume: Float = initialVolume
        var startedAtElapsedMs: Long = 0L
        var remainingDurationMs: Long = 0L
        var vibrationActive: Boolean = false

        var track: AudioTrackHandle? = null
        var player: MediaPlayerHandle? = null
        var prepareTimeoutJob: Job? = null
        var durationTimeoutJob: Job? = null
        var fadeJob: Job? = null
        var vibrationOnlyTimeoutJob: Job? = null
    }

    companion object {
        private const val TAG = "AlarmAudioController"
        private const val PREPARE_TIMEOUT_MS = 5_000L
        private const val MAX_ZERO_WRITES = 3
        private const val DUCK_FACTOR = 0.25f

        internal fun resolvePlaybackRoute(
            isPreview: Boolean,
            alarmStreamVolume: Int,
            mediaStreamVolume: Int
        ): PlaybackRoute = when {
            isPreview -> PlaybackRoute(
                usage = AudioAttributes.USAGE_MEDIA,
                contentType = AudioAttributes.CONTENT_TYPE_MUSIC,
                streamType = AudioManager.STREAM_MUSIC,
                streamLabel = "MEDIA",
                isFallbackToMedia = false
            )
            alarmStreamVolume == 0 && mediaStreamVolume > 0 -> PlaybackRoute(
                usage = AudioAttributes.USAGE_MEDIA,
                contentType = AudioAttributes.CONTENT_TYPE_MUSIC,
                streamType = AudioManager.STREAM_MUSIC,
                streamLabel = "MEDIA (fallback)",
                isFallbackToMedia = true
            )
            else -> PlaybackRoute(
                usage = AudioAttributes.USAGE_ALARM,
                contentType = AudioAttributes.CONTENT_TYPE_SONIFICATION,
                streamType = AudioManager.STREAM_ALARM,
                streamLabel = "ALARM",
                isFallbackToMedia = false
            )
        }
    }
}
