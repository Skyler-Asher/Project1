package com.example.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.example.domain.AlarmLevel
import com.example.domain.VibrationIntensity

/**
 * Thin testable wrappers over Android platform audio, focus, and vibration APIs.
 * Allows deterministic JVM/Robolectric testing of partial PCM writes, loop failures,
 * async MediaPlayer preparation/errors, and audio focus changes without sleeps.
 */
interface AudioTrackHandle {
    val state: Int
    val playState: Int
    fun write(data: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int
    fun setLoopPoints(startInFrames: Int, endInFrames: Int, loopCount: Int): Int
    fun setVolume(gain: Float): Int
    fun play()
    fun pause()
    fun stop()
    fun flush()
    fun release()
}

interface AudioTrackFactory {
    fun create(pcmData: WavPcmData, attrs: AudioAttributes): AudioTrackHandle
}

interface MediaPlayerHandle {
    var isLooping: Boolean
    fun setAudioAttributes(attrs: AudioAttributes)
    fun setDataSourceUri(context: Context, uri: Uri)
    fun setDataSourceRaw(context: Context, rawResId: Int): Boolean
    fun setOnPreparedListener(listener: (() -> Unit)?)
    fun setOnCompletionListener(listener: (() -> Unit)?)
    fun setOnErrorListener(listener: ((what: Int, extra: Int) -> Boolean)?)
    fun prepareAsync()
    fun setVolume(left: Float, right: Float)
    fun start()
    fun pause()
    fun stop()
    fun reset()
    fun release()
}

interface MediaPlayerFactory {
    fun create(): MediaPlayerHandle
}

interface AudioFocusHandle {
    fun request(
        attrs: AudioAttributes,
        streamType: Int,
        focusGain: Int,
        onChange: (Int) -> Unit
    ): Int

    fun abandon()
}

interface VibrationHandle {
    fun start(level: AlarmLevel, intensity: VibrationIntensity, loop: Boolean)
    fun cancel()
}

class AndroidAudioTrackHandle(private val track: AudioTrack) : AudioTrackHandle {
    override val state: Int get() = track.state
    override val playState: Int get() = track.playState
    override fun write(data: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int =
        track.write(data, offsetInBytes, sizeInBytes)

    override fun setLoopPoints(startInFrames: Int, endInFrames: Int, loopCount: Int): Int =
        track.setLoopPoints(startInFrames, endInFrames, loopCount)

    override fun setVolume(gain: Float): Int = track.setVolume(gain)
    override fun play() = track.play()
    override fun pause() = track.pause()
    override fun stop() = track.stop()
    override fun flush() = track.flush()
    override fun release() {
        runCatching { track.setPlaybackPositionUpdateListener(null) }
        track.release()
    }
}

class AndroidAudioTrackFactory : AudioTrackFactory {
    override fun create(pcmData: WavPcmData, attrs: AudioAttributes): AudioTrackHandle {
        val channelMask = if (pcmData.channelCount == 2) {
            AudioFormat.CHANNEL_OUT_STEREO
        } else {
            AudioFormat.CHANNEL_OUT_MONO
        }
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(pcmData.sampleRate)
            .setChannelMask(channelMask)
            .build()

        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(pcmData.pcmBytes.size)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        return AndroidAudioTrackHandle(track)
    }
}

class AndroidMediaPlayerHandle(private val player: MediaPlayer) : MediaPlayerHandle {
    override var isLooping: Boolean
        get() = player.isLooping
        set(value) {
            player.isLooping = value
        }

    override fun setAudioAttributes(attrs: AudioAttributes) {
        player.setAudioAttributes(attrs)
    }

    override fun setDataSourceUri(context: Context, uri: Uri) {
        player.setDataSource(context, uri)
    }

    override fun setDataSourceRaw(context: Context, rawResId: Int): Boolean {
        val afd = context.resources.openRawResourceFd(rawResId) ?: return false
        return afd.use {
            player.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            true
        }
    }

    override fun setOnPreparedListener(listener: (() -> Unit)?) {
        if (listener == null) {
            player.setOnPreparedListener(null)
        } else {
            player.setOnPreparedListener { listener() }
        }
    }

    override fun setOnCompletionListener(listener: (() -> Unit)?) {
        if (listener == null) {
            player.setOnCompletionListener(null)
        } else {
            player.setOnCompletionListener { listener() }
        }
    }

    override fun setOnErrorListener(listener: ((what: Int, extra: Int) -> Boolean)?) {
        if (listener == null) {
            player.setOnErrorListener(null)
        } else {
            player.setOnErrorListener { _, what, extra -> listener(what, extra) }
        }
    }

    override fun prepareAsync() = player.prepareAsync()
    override fun setVolume(left: Float, right: Float) = player.setVolume(left, right)
    override fun start() = player.start()
    override fun pause() = player.pause()
    override fun stop() = player.stop()
    override fun reset() = player.reset()
    override fun release() = player.release()
}

class AndroidMediaPlayerFactory : MediaPlayerFactory {
    override fun create(): MediaPlayerHandle = AndroidMediaPlayerHandle(MediaPlayer())
}

class AndroidAudioFocusHandle(
    private val context: Context
) : AudioFocusHandle {
    private val audioManager: AudioManager?
        get() = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var activeRequest: AudioFocusRequest? = null
    private var legacyListener: AudioManager.OnAudioFocusChangeListener? = null

    override fun request(
        attrs: AudioAttributes,
        streamType: Int,
        focusGain: Int,
        onChange: (Int) -> Unit
    ): Int {
        val am = audioManager ?: return AudioManager.AUDIOFOCUS_REQUEST_FAILED
        abandon()
        val listener = AudioManager.OnAudioFocusChangeListener { focusChange ->
            onChange(focusChange)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(focusGain)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(listener, mainHandler)
                .build()
            val result = am.requestAudioFocus(req)
            if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ||
                result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
            ) {
                activeRequest = req
            }
            result
        } else {
            @Suppress("DEPRECATION")
            val result = am.requestAudioFocus(listener, streamType, focusGain)
            if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                legacyListener = listener
            }
            result
        }
    }

    override fun abandon() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                activeRequest?.let { am.abandonAudioFocusRequest(it) }
                activeRequest = null
            } else {
                legacyListener?.let {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(it)
                }
                legacyListener = null
            }
        }
    }
}

class AndroidVibrationHandle(context: Context) : VibrationHandle {
    private val appContext = context.applicationContext
    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    override fun start(level: AlarmLevel, intensity: VibrationIntensity, loop: Boolean) {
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
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val vibAttrs = VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_ALARM)
                        .build()
                    v.vibrate(effect, vibAttrs)
                } else {
                    val audioAttrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    @Suppress("DEPRECATION")
                    v.vibrate(effect, audioAttrs)
                }
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(timings, repeatIndex)
            }
        }
    }

    override fun cancel() {
        runCatching { vibrator?.cancel() }
    }
}
