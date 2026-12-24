package com.example

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.domain.AlarmConfig
import com.example.domain.AlarmLevel
import com.example.domain.BuiltInSound
import com.example.domain.VibrationIntensity
import com.example.engine.AlarmAudioController
import com.example.engine.AudioEngineKind
import com.example.engine.AudioFocusHandle
import com.example.engine.AudioFocusStatus
import com.example.engine.AudioSourceKind
import com.example.engine.AudioTrackFactory
import com.example.engine.AudioTrackHandle
import com.example.engine.MediaPlayerFactory
import com.example.engine.MediaPlayerHandle
import com.example.engine.PlaybackState
import com.example.engine.TimeProvider
import com.example.engine.VibrationHandle
import com.example.engine.WavPcmData
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioSubsystemRobolectricTest {

    private class FakeClock(var elapsed: Long = 1_000L, var epoch: Long = 100_000L) : TimeProvider {
        override fun elapsedRealtimeMs(): Long = elapsed
        override fun currentTimeEpochMs(): Long = epoch
    }

    private class FakeAudioTrack(
        override var state: Int = AudioTrack.STATE_INITIALIZED,
        private val writeBehavior: (offset: Int, size: Int) -> Int = { _, size -> size },
        private val loopResult: Int = AudioTrack.SUCCESS,
        private val playSucceeds: Boolean = true
    ) : AudioTrackHandle {
        override var playState: Int = AudioTrack.PLAYSTATE_STOPPED
        var bytesWritten: Int = 0
        var writeCalls: Int = 0
        var loopStart: Int? = null
        var loopEnd: Int? = null
        var loopCount: Int? = null
        var lastVolume: Float = -1f
        var paused: Boolean = false
        var released: Boolean = false
        var stopped: Boolean = false
        var playCalls: Int = 0

        override fun write(data: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
            writeCalls++
            val result = writeBehavior(offsetInBytes, sizeInBytes)
            if (result > 0) bytesWritten += result
            return result
        }

        override fun setLoopPoints(startInFrames: Int, endInFrames: Int, loopCount: Int): Int {
            loopStart = startInFrames
            loopEnd = endInFrames
            this.loopCount = loopCount
            return loopResult
        }

        override fun setVolume(gain: Float): Int {
            lastVolume = gain
            return AudioTrack.SUCCESS
        }

        override fun play() {
            playCalls++
            paused = false
            if (playSucceeds) {
                playState = AudioTrack.PLAYSTATE_PLAYING
            }
        }

        override fun pause() {
            paused = true
            playState = AudioTrack.PLAYSTATE_PAUSED
        }

        override fun stop() {
            stopped = true
            playState = AudioTrack.PLAYSTATE_STOPPED
        }

        override fun flush() = Unit

        override fun release() {
            released = true
        }
    }

    private class FakeMediaPlayer(
        private val failSetDataSourceUri: Boolean = false,
        private val failSetDataSourceRaw: Boolean = false,
        private val failStart: Boolean = false
    ) : MediaPlayerHandle {
        override var isLooping: Boolean = false
        var onPrepared: (() -> Unit)? = null
        var onCompletion: (() -> Unit)? = null
        var onError: ((Int, Int) -> Boolean)? = null
        var preparedAsyncCalled: Boolean = false
        var started: Boolean = false
        var paused: Boolean = false
        var stopped: Boolean = false
        var released: Boolean = false
        var lastVolume: Float = -1f
        var dataSourceUri: Uri? = null
        var dataSourceRawRes: Int? = null

        override fun setAudioAttributes(attrs: AudioAttributes) = Unit

        override fun setDataSourceUri(context: Context, uri: Uri) {
            if (failSetDataSourceUri) throw SecurityException("Permission revoked")
            dataSourceUri = uri
        }

        override fun setDataSourceRaw(context: Context, rawResId: Int): Boolean {
            if (failSetDataSourceRaw) return false
            dataSourceRawRes = rawResId
            return true
        }

        override fun setOnPreparedListener(listener: (() -> Unit)?) {
            onPrepared = listener
        }

        override fun setOnCompletionListener(listener: (() -> Unit)?) {
            onCompletion = listener
        }

        override fun setOnErrorListener(listener: ((Int, Int) -> Boolean)?) {
            onError = listener
        }

        override fun prepareAsync() {
            preparedAsyncCalled = true
        }

        override fun setVolume(left: Float, right: Float) {
            lastVolume = left
        }

        override fun start() {
            if (failStart) throw IllegalStateException("start failed")
            paused = false
            started = true
        }

        override fun pause() {
            paused = true
        }

        override fun stop() {
            stopped = true
        }

        override fun reset() = Unit

        override fun release() {
            released = true
        }
    }

    private class FakeAudioFocus : AudioFocusHandle {
        var nextResult: Int = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        var requestCount: Int = 0
        var abandonCount: Int = 0
        var activeListener: ((Int) -> Unit)? = null
        var lastFocusGain: Int? = null

        override fun request(
            attrs: AudioAttributes,
            streamType: Int,
            focusGain: Int,
            onChange: (Int) -> Unit
        ): Int {
            requestCount++
            lastFocusGain = focusGain
            activeListener = onChange
            return nextResult
        }

        override fun abandon() {
            abandonCount++
            activeListener = null
        }

        fun dispatch(change: Int) {
            activeListener?.invoke(change)
        }
    }

    private class FakeVibration : VibrationHandle {
        var startCount: Int = 0
        var cancelCount: Int = 0
        var active: Boolean = false
        var lastLoop: Boolean = false

        override fun start(level: AlarmLevel, intensity: VibrationIntensity, loop: Boolean) {
            startCount++
            active = true
            lastLoop = loop
        }

        override fun cancel() {
            cancelCount++
            active = false
        }
    }

    private lateinit var context: Context
    private lateinit var testScope: TestScope
    private lateinit var clock: FakeClock
    private lateinit var createdTracks: MutableList<FakeAudioTrack>
    private lateinit var createdPlayers: MutableList<FakeMediaPlayer>
    private lateinit var trackBuilder: (WavPcmData, AudioAttributes) -> FakeAudioTrack
    private lateinit var playerBuilder: () -> FakeMediaPlayer
    private lateinit var fakeFocus: FakeAudioFocus
    private lateinit var fakeVibration: FakeVibration
    private lateinit var controller: AlarmAudioController
    private var activeEvents: MutableList<Boolean> = mutableListOf()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val dispatcher = StandardTestDispatcher()
        testScope = TestScope(dispatcher)
        clock = FakeClock()
        createdTracks = mutableListOf()
        createdPlayers = mutableListOf()
        trackBuilder = { _, _ -> FakeAudioTrack() }
        playerBuilder = { FakeMediaPlayer() }
        fakeFocus = FakeAudioFocus()
        fakeVibration = FakeVibration()
        activeEvents = mutableListOf()

        val am = context.getSystemService(AudioManager::class.java)
        val shadowAm = Shadows.shadowOf(am)
        shadowAm.setStreamMaxVolume(10)
        am.setStreamVolume(AudioManager.STREAM_ALARM, 8, 0)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, 8, 0)

        controller = AlarmAudioController(
            context = context,
            trackFactory = object : AudioTrackFactory {
                override fun create(pcmData: WavPcmData, attrs: AudioAttributes): AudioTrackHandle {
                    val t = trackBuilder(pcmData, attrs)
                    createdTracks.add(t)
                    return t
                }
            },
            mediaPlayerFactory = object : MediaPlayerFactory {
                override fun create(): MediaPlayerHandle {
                    val p = playerBuilder()
                    createdPlayers.add(p)
                    return p
                }
            },
            focusHandle = fakeFocus,
            vibrationHandle = fakeVibration,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            timeProvider = clock,
            onPlaybackActiveChanged = { activeEvents.add(it) }
        )
    }

    private fun cycleCfg(
        repeat: Boolean = false,
        customUri: String? = null,
        gradual: Boolean = false,
        durationSec: Int = 3,
        vibration: Boolean = true
    ) = AlarmConfig.defaultFor(AlarmLevel.CYCLE_COMPLETE).copy(
        soundEnabled = true,
        soundId = BuiltInSound.SOFT_BELL.id,
        customAudioUri = customUri,
        customAudioName = if (customUri != null) "My Chime" else null,
        volume = 0.8f,
        gradualVolumeIncrease = gradual,
        durationSeconds = durationSec,
        repeatUntilDismissed = repeat,
        vibrationEnabled = vibration
    )

    // --- AudioTrack tests ---

    @Test
    fun audioTrack_partialWrites_writesCompletePcmBufferBeforePlay() {
        trackBuilder = { _, _ ->
            FakeAudioTrack(writeBehavior = { _, remaining -> minOf(remaining, 10_000) })
        }
        controller.triggerAlarm(cycleCfg(), false, "Done", "Sub", false)
        testScope.testScheduler.runCurrent()

        val track = createdTracks.single()
        assertTrue(track.writeCalls > 1)
        assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.playState)
        assertEquals(PlaybackState.PLAYING, controller.audioStatus.value.playbackState)
        assertEquals(AudioEngineKind.AUDIO_TRACK, controller.audioStatus.value.actualEngine)
        assertFalse(controller.audioStatus.value.usedFallback)
    }

    @Test
    fun audioTrack_writeErrorOrZeroStall_releasesTrackAndFallsBackToMediaPlayer() {
        var attempt = 0
        trackBuilder = { _, _ ->
            attempt++
            if (attempt == 1) FakeAudioTrack(writeBehavior = { _, _ -> 0 })
            else FakeAudioTrack(writeBehavior = { _, _ -> AudioTrack.ERROR_BAD_VALUE })
        }

        controller.triggerAlarm(cycleCfg(), false, "Done", "Sub", false)
        testScope.testScheduler.runCurrent()

        val failedTrack = createdTracks.single()
        assertTrue("Failed AudioTrack must be released", failedTrack.released)

        val mp = createdPlayers.single()
        assertTrue(mp.preparedAsyncCalled)
        assertEquals(PlaybackState.PREPARING, controller.audioStatus.value.playbackState)
        assertTrue(controller.audioStatus.value.usedFallback)

        mp.onPrepared?.invoke()
        testScope.testScheduler.runCurrent()
        assertTrue(mp.started)
        assertEquals(PlaybackState.PLAYING, controller.audioStatus.value.playbackState)
        assertEquals(AudioEngineKind.MEDIA_PLAYER, controller.audioStatus.value.actualEngine)
    }

    @Test
    fun audioTrack_uninitializedState_releasesTrackAndFallsBack() {
        trackBuilder = { _, _ -> FakeAudioTrack(state = AudioTrack.STATE_UNINITIALIZED) }
        controller.triggerAlarm(cycleCfg(), false, "Done", "Sub", false)
        testScope.testScheduler.runCurrent()

        assertTrue(createdTracks.single().released)
        assertTrue(createdPlayers.single().preparedAsyncCalled)
        assertTrue(controller.audioStatus.value.usedFallback)
    }

    @Test
    fun audioTrack_infiniteLoopFailure_fallsBackToLoopingMediaPlayerInsteadOfOneShot() {
        trackBuilder = { _, _ -> FakeAudioTrack(loopResult = AudioTrack.ERROR_INVALID_OPERATION) }
        controller.triggerAlarm(
            AlarmConfig.defaultFor(AlarmLevel.SESSION_COMPLETE).copy(repeatUntilDismissed = true),
            false,
            "Session Done",
            "Sub",
            true
        )
        testScope.testScheduler.runCurrent()

        val failedTrack = createdTracks.single()
        assertTrue(failedTrack.released)
        assertEquals(AudioTrack.PLAYSTATE_STOPPED, failedTrack.playState)

        val mp = createdPlayers.single()
        assertTrue(mp.isLooping)
        assertTrue(mp.preparedAsyncCalled)
        assertTrue(controller.audioStatus.value.usedFallback)
        mp.onPrepared?.invoke()
        testScope.testScheduler.runCurrent()
        assertEquals(PlaybackState.PLAYING, controller.audioStatus.value.playbackState)
    }

    @Test
    fun audioTrack_infiniteLoopSuccess_configuresExclusiveFrameCountEndpoint() {
        controller.triggerAlarm(
            AlarmConfig.defaultFor(AlarmLevel.SESSION_COMPLETE).copy(repeatUntilDismissed = true),
            false,
            "Session Done",
            "Sub",
            true
        )
        testScope.testScheduler.runCurrent()

        val track = createdTracks.single()
        assertEquals(0, track.loopStart)
        assertNotNull(track.loopEnd)
        assertTrue(track.loopEnd!! > 0)
        assertEquals(-1, track.loopCount)
        assertFalse(controller.audioStatus.value.usedFallback)
    }

    // --- MediaPlayer & custom audio tests ---

    @Test
    fun customAudioFailure_releasesPlayerAndReportsBuiltInFallbackHonestly() {
        val failingCustomPlayer = FakeMediaPlayer(failSetDataSourceUri = true)
        playerBuilder = { failingCustomPlayer }

        controller.triggerAlarm(
            cycleCfg(customUri = "content://com.example.revoked/tone.mp3"),
            false,
            "Cycle Done",
            "Sub",
            false
        )
        testScope.testScheduler.runCurrent()

        assertTrue("Failed custom MediaPlayer must be released", failingCustomPlayer.released)
        val status = controller.audioStatus.value
        assertEquals(AudioSourceKind.CUSTOM_URI, status.selectedSource)
        assertEquals(AudioSourceKind.BUILT_IN, status.actualSource)
        assertEquals("My Chime", status.selectedSoundLabel)
        assertEquals(BuiltInSound.SOFT_BELL.label, status.actualSoundLabel)
        assertTrue(status.usedFallback)
        assertNotNull(status.fallbackReason)
        assertEquals(AudioEngineKind.AUDIO_TRACK, status.actualEngine)
        assertEquals(PlaybackState.PLAYING, status.playbackState)
    }

    @Test
    fun mediaPlayer_simultaneousCompletionAndErrorAndTimeout_completeOnlyOnce() {
        trackBuilder = { _, _ -> FakeAudioTrack(state = AudioTrack.STATE_UNINITIALIZED) }
        var finishedCount = 0
        controller.triggerAlarm(cycleCfg(durationSec = 2), false, "Cycle", "Sub", false) {
            finishedCount++
        }
        testScope.testScheduler.runCurrent()
        val mp = createdPlayers.single()
        mp.onPrepared?.invoke()
        testScope.testScheduler.runCurrent()

        // Fire natural completion, error, AND advance past timeout
        mp.onCompletion?.invoke()
        mp.onError?.invoke(1, -100)
        testScope.testScheduler.advanceTimeBy(5_000L)
        testScope.testScheduler.runCurrent()

        assertEquals(1, finishedCount)
        assertTrue(mp.released)
        assertEquals(1, fakeFocus.abandonCount)
    }

    @Test
    fun loopingMediaPlayer_errorAfterStart_releasesPlayerAndFocusWhileKeepingBanner() {
        trackBuilder = { _, _ -> FakeAudioTrack(loopResult = AudioTrack.ERROR_BAD_VALUE) }
        controller.triggerAlarm(
            AlarmConfig.defaultFor(AlarmLevel.SESSION_COMPLETE).copy(repeatUntilDismissed = true, vibrationEnabled = true),
            false,
            "Session Completed!",
            "Sub",
            true
        )
        testScope.testScheduler.runCurrent()
        val mp = createdPlayers.single()
        mp.onPrepared?.invoke()
        testScope.testScheduler.runCurrent()

        mp.onError?.invoke(100, 0)
        testScope.testScheduler.runCurrent()

        assertTrue("Broken looping player must be released", mp.released)
        assertEquals(1, fakeFocus.abandonCount)
        assertNotNull("Session completion banner must stay visible", controller.activeBanner.value)
        assertEquals(PlaybackState.FAILED, controller.audioStatus.value.playbackState)
        assertTrue("Independent vibration stays active until dismissed", fakeVibration.active)
    }

    @Test
    fun staleCallbacksAfterReplacementOrDismiss_neverAffectNewSession() {
        trackBuilder = { _, _ -> FakeAudioTrack(state = AudioTrack.STATE_UNINITIALIZED) }
        val firstPlayer = FakeMediaPlayer()
        val secondPlayer = FakeMediaPlayer()
        var idx = 0
        playerBuilder = { if (idx++ == 0) firstPlayer else secondPlayer }

        controller.triggerAlarm(cycleCfg(), false, "First", "Sub", false)
        testScope.testScheduler.runCurrent()
        val stalePrepared = firstPlayer.onPrepared
        val staleCompletion = firstPlayer.onCompletion
        val staleError = firstPlayer.onError

        // Replace with second alarm
        controller.triggerAlarm(
            AlarmConfig.defaultFor(AlarmLevel.SESSION_COMPLETE).copy(repeatUntilDismissed = true),
            false,
            "Second",
            "Sub",
            true
        )
        testScope.testScheduler.runCurrent()
        assertTrue(firstPlayer.released)

        secondPlayer.onPrepared?.invoke()
        testScope.testScheduler.runCurrent()
        assertEquals(PlaybackState.PLAYING, controller.audioStatus.value.playbackState)

        // Fire stale callbacks from first session
        stalePrepared?.invoke()
        staleCompletion?.invoke()
        staleError?.invoke(1, 2)
        testScope.testScheduler.runCurrent()

        assertFalse("New session must remain unaffected", secondPlayer.released)
        assertEquals(PlaybackState.PLAYING, controller.audioStatus.value.playbackState)
        assertEquals("Second", controller.activeBanner.value?.title)
    }

    @Test
    fun dismissDuringPendingAsyncPrepare_releasesPlayerAndRejectsLateOnPrepared() {
        trackBuilder = { _, _ -> FakeAudioTrack(state = AudioTrack.STATE_UNINITIALIZED) }
        val mp = FakeMediaPlayer()
        playerBuilder = { mp }

        controller.triggerAlarm(cycleCfg(), false, "Cycle", "Sub", false)
        testScope.testScheduler.runCurrent()
        assertEquals(PlaybackState.PREPARING, controller.audioStatus.value.playbackState)
        val latePrepared = mp.onPrepared

        controller.dismissAlarm()
        controller.dismissAlarm() // idempotent repeated dismissal
        testScope.testScheduler.runCurrent()

        assertTrue(mp.released)
        assertEquals(PlaybackState.STOPPED, controller.audioStatus.value.playbackState)

        latePrepared?.invoke()
        testScope.testScheduler.runCurrent()
        assertFalse("Dismissed player must never start on late callback", mp.started)
        assertNull(controller.activeBanner.value)
    }

    // --- Audio Focus tests ---

    @Test
    fun audioFocus_deniedOnPreview_stopsCleanlyWithDiagnostic() {
        fakeFocus.nextResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED
        controller.previewSound(cycleCfg())
        testScope.testScheduler.runCurrent()

        assertTrue("No track should start when preview focus denied", createdTracks.isEmpty())
        assertEquals(AudioFocusStatus.DENIED, controller.audioStatus.value.audioFocusStatus)
        assertEquals(PlaybackState.FAILED, controller.audioStatus.value.playbackState)
        assertEquals(0, fakeFocus.abandonCount)
    }

    @Test
    fun audioFocus_duckingAndTransientLossAndGain_adjustPlaybackCorrectly() {
        controller.triggerAlarm(cycleCfg(durationSec = 5), false, "Cycle", "Sub", false)
        testScope.testScheduler.runCurrent()
        val track = createdTracks.single()
        val initialGain = track.lastVolume

        fakeFocus.dispatch(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        testScope.testScheduler.runCurrent()
        assertEquals(AudioFocusStatus.DUCKED, controller.audioStatus.value.audioFocusStatus)
        assertTrue("Volume should duck", track.lastVolume < initialGain)

        fakeFocus.dispatch(AudioManager.AUDIOFOCUS_GAIN)
        testScope.testScheduler.runCurrent()
        assertEquals(AudioFocusStatus.GRANTED, controller.audioStatus.value.audioFocusStatus)
        assertEquals(initialGain, track.lastVolume, 0.01f)

        fakeFocus.dispatch(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        testScope.testScheduler.runCurrent()
        assertTrue(track.paused)
        assertEquals(AudioFocusStatus.LOST_TRANSIENT, controller.audioStatus.value.audioFocusStatus)

        fakeFocus.dispatch(AudioManager.AUDIOFOCUS_GAIN)
        testScope.testScheduler.runCurrent()
        assertFalse(track.paused)
        assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.playState)

        fakeFocus.dispatch(AudioManager.AUDIOFOCUS_LOSS)
        testScope.testScheduler.runCurrent()
        assertTrue(track.released)
        assertEquals(PlaybackState.STOPPED, controller.audioStatus.value.playbackState)
        assertEquals(AudioFocusStatus.LOST, controller.audioStatus.value.audioFocusStatus)
    }

    @Test
    fun audioFocus_transientLossDuringAsyncPrepare_waitsForGainBeforeStarting() {
        trackBuilder = { _, _ -> FakeAudioTrack(state = AudioTrack.STATE_UNINITIALIZED) }
        val mp = FakeMediaPlayer()
        playerBuilder = { mp }

        controller.triggerAlarm(cycleCfg(durationSec = 5), false, "Cycle", "Sub", false)
        testScope.testScheduler.runCurrent()

        fakeFocus.dispatch(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        testScope.testScheduler.runCurrent()

        mp.onPrepared?.invoke()
        testScope.testScheduler.runCurrent()
        assertFalse("Must not start while focus is transiently lost", mp.started)
        assertEquals(PlaybackState.PREPARING, controller.audioStatus.value.playbackState)

        fakeFocus.dispatch(AudioManager.AUDIOFOCUS_GAIN)
        testScope.testScheduler.runCurrent()
        assertTrue("Must start once focus is regained", mp.started)
        assertEquals(PlaybackState.PLAYING, controller.audioStatus.value.playbackState)
    }

    @Test
    fun audioFocus_delayedOnAudioTrack_waitsForGainBeforePlaying() {
        fakeFocus.nextResult = AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        val track = FakeAudioTrack()
        trackBuilder = { _, _ -> track }

        controller.triggerAlarm(cycleCfg(durationSec = 5), false, "Cycle", "Sub", false)
        testScope.testScheduler.runCurrent()

        assertEquals(0, track.playCalls)
        assertEquals(PlaybackState.PREPARING, controller.audioStatus.value.playbackState)
        assertEquals(AudioFocusStatus.DELAYED, controller.audioStatus.value.audioFocusStatus)

        fakeFocus.dispatch(AudioManager.AUDIOFOCUS_GAIN)
        testScope.testScheduler.runCurrent()

        assertEquals(1, track.playCalls)
        assertEquals(PlaybackState.PLAYING, controller.audioStatus.value.playbackState)
        assertEquals(AudioFocusStatus.GRANTED, controller.audioStatus.value.audioFocusStatus)
    }

    @Test
    fun previewSound_interruptsActiveAlarmAndUsesMediaStream() {
        controller.triggerAlarm(
            AlarmConfig.defaultFor(AlarmLevel.SESSION_COMPLETE).copy(repeatUntilDismissed = true),
            false,
            "Session Done",
            "Sub",
            true
        )
        testScope.testScheduler.runCurrent()
        val alarmTrack = createdTracks.first()
        assertEquals(AudioManager.STREAM_ALARM, controller.audioStatus.value.activeStreamType)

        controller.previewSound(cycleCfg())
        testScope.testScheduler.runCurrent()

        assertTrue(alarmTrack.released)
        assertEquals(AudioManager.STREAM_MUSIC, controller.audioStatus.value.activeStreamType)
        assertEquals("MEDIA", controller.audioStatus.value.lastStream)
        assertEquals(AlarmLevel.CYCLE_COMPLETE, controller.previewingLevel.value)
        assertFalse(controller.isAlarmRinging.value)
    }

    // --- DND policy matrix tests ---

    @Test
    fun dndPolicyMatrix_soundAndVibrationAreConsistentAcrossFilters() {
        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = Shadows.shadowOf(nm)
        shadowNm.setNotificationPolicyAccessGranted(true)

        // PRIORITY: session allowed, transitions suppressed (both sound & vibration!)
        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        assertFalse(controller.isSoundAllowedByDnd(AlarmLevel.CYCLE_COMPLETE, true))
        assertFalse(controller.isVibrationAllowedByDnd(AlarmLevel.CYCLE_COMPLETE, true))
        assertTrue(controller.isSoundAllowedByDnd(AlarmLevel.SESSION_COMPLETE, true))
        assertTrue(controller.isVibrationAllowedByDnd(AlarmLevel.SESSION_COMPLETE, true))
        controller.refreshAudioStatus(respectDnd = true)
        assertFalse(controller.audioStatus.value.dndBlocking)
        assertTrue(controller.audioStatus.value.dndBlocksTransitionAlarms)

        // ALARMS: session allowed, transitions suppressed
        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
        assertFalse(controller.isSoundAllowedByDnd(AlarmLevel.REST_COMPLETE, true))
        assertFalse(controller.isVibrationAllowedByDnd(AlarmLevel.REST_COMPLETE, true))
        assertTrue(controller.isSoundAllowedByDnd(AlarmLevel.SESSION_COMPLETE, true))
        assertTrue(controller.isVibrationAllowedByDnd(AlarmLevel.SESSION_COMPLETE, true))

        // NONE: all suppressed
        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
        assertFalse(controller.isSoundAllowedByDnd(AlarmLevel.SESSION_COMPLETE, true))
        assertFalse(controller.isVibrationAllowedByDnd(AlarmLevel.SESSION_COMPLETE, true))
        controller.refreshAudioStatus(respectDnd = true)
        assertTrue(controller.audioStatus.value.dndBlocking)

        // respectDnd = false overrides all filters
        assertTrue(controller.isSoundAllowedByDnd(AlarmLevel.CYCLE_COMPLETE, false))
        assertTrue(controller.isVibrationAllowedByDnd(AlarmLevel.CYCLE_COMPLETE, false))
    }

    @Test
    fun allAudioBackendsFail_releasesFocusAndKeepsVibrationAliveUntilTimeout() {
        trackBuilder = { _, _ -> FakeAudioTrack(state = AudioTrack.STATE_UNINITIALIZED) }
        playerBuilder = { FakeMediaPlayer(failSetDataSourceRaw = true) }

        controller.triggerAlarm(cycleCfg(durationSec = 2, vibration = true), false, "Cycle", "Sub", false)
        testScope.testScheduler.runCurrent()

        assertEquals(PlaybackState.FAILED, controller.audioStatus.value.playbackState)
        assertEquals(1, fakeFocus.abandonCount)
        assertTrue("Vibration must remain active despite audio backend failure", fakeVibration.active)

        testScope.testScheduler.advanceTimeBy(3_000L)
        testScope.testScheduler.runCurrent()
        assertFalse("Vibration stops cleanly after alert timeout", fakeVibration.active)
    }

    @Test
    fun prepareTimeout_releasesHungMediaPlayerAndFallsBackForCustomAudio() {
        val hungCustom = FakeMediaPlayer()
        playerBuilder = { hungCustom }

        controller.triggerAlarm(
            cycleCfg(customUri = "content://com.example.slow/audio.mp3"),
            false,
            "Cycle",
            "Sub",
            false
        )
        testScope.testScheduler.runCurrent()
        assertEquals(PlaybackState.PREPARING, controller.audioStatus.value.playbackState)

        // Never fire onPrepared -> timeout fires after 5s
        testScope.testScheduler.advanceTimeBy(5_100L)
        testScope.testScheduler.runCurrent()

        assertTrue("Hung MediaPlayer must be released on timeout", hungCustom.released)
        assertTrue("Should fall back to built-in AudioTrack", controller.audioStatus.value.usedFallback)
        assertEquals(AudioEngineKind.AUDIO_TRACK, controller.audioStatus.value.actualEngine)
        assertEquals(PlaybackState.PLAYING, controller.audioStatus.value.playbackState)
    }
}
