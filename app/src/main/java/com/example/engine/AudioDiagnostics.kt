package com.example.engine

import android.media.AudioManager

/**
 * Explicit lifecycle state of an audio playback session.
 */
enum class PlaybackState {
    IDLE,
    PREPARING,
    PLAYING,
    COMPLETED,
    STOPPED,
    FAILED
}

enum class AudioFocusStatus {
    NONE,
    GRANTED,
    DELAYED,
    DENIED,
    LOST,
    LOST_TRANSIENT,
    DUCKED
}

enum class PlaybackEndReason {
    NATURAL_COMPLETION,
    COMPLETED_SILENT,
    TIMEOUT,
    ERROR,
    DISMISSED,
    REPLACED,
    FOCUS_LOST
}

enum class AudioEngineKind(val label: String) {
    NONE("None"),
    AUDIO_TRACK("AudioTrack"),
    MEDIA_PLAYER("MediaPlayer")
}

enum class AudioSourceKind(val label: String) {
    NONE("None"),
    BUILT_IN("Built-in"),
    CUSTOM_URI("Custom file")
}

data class PlaybackRoute(
    val usage: Int,
    val contentType: Int,
    val streamType: Int,
    val streamLabel: String,
    val isFallbackToMedia: Boolean
)

data class DndDecision(
    val soundAllowed: Boolean,
    val vibrationAllowed: Boolean,
    val filterLabel: String
)

data class AudioPlaybackStatus(
    val playbackState: PlaybackState = PlaybackState.IDLE,
    val activeStreamType: Int = AudioManager.STREAM_ALARM,
    val alarmVolumePercent: Int = 100,
    val mediaVolumePercent: Int = 100,
    val ringerModeLabel: String = "Normal",
    val dndFilterLabel: String = "Off",
    val dndBlocking: Boolean = false,
    val dndBlocksTransitionAlarms: Boolean = false,
    val audioFocusStatus: AudioFocusStatus = AudioFocusStatus.NONE,
    val selectedSource: AudioSourceKind = AudioSourceKind.NONE,
    val actualSource: AudioSourceKind = AudioSourceKind.NONE,
    val selectedSoundLabel: String = "",
    val actualSoundLabel: String = "",
    val selectedEngine: AudioEngineKind = AudioEngineKind.NONE,
    val actualEngine: AudioEngineKind = AudioEngineKind.NONE,
    val lastStream: String = "None",
    val usedFallback: Boolean = false,
    val fallbackReason: String? = null,
    val lastEventLabel: String = "Ready",
    val lastError: String? = null
) {
    val isPlaying: Boolean get() = playbackState == PlaybackState.PLAYING
    val isPreparing: Boolean get() = playbackState == PlaybackState.PREPARING
    val isActive: Boolean get() = isPlaying || isPreparing
    val lastEngine: String get() = actualEngine.label

    val isAlarmMuted: Boolean get() = alarmVolumePercent == 0
    val isMediaMuted: Boolean get() = mediaVolumePercent == 0
    val isActiveRouteMuted: Boolean
        get() = if (activeStreamType == AudioManager.STREAM_MUSIC) isMediaMuted else isAlarmMuted

    val hasWarning: Boolean
        get() = lastError != null ||
            dndBlocking ||
            dndBlocksTransitionAlarms ||
            isAlarmMuted ||
            isMediaMuted ||
            usedFallback ||
            audioFocusStatus == AudioFocusStatus.DENIED

    val isHealthy: Boolean
        get() = lastError == null &&
            !dndBlocking &&
            !isActiveRouteMuted &&
            audioFocusStatus != AudioFocusStatus.DENIED
}
