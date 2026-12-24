package com.example

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.repository.CadenceRepository
import com.example.domain.AlarmConfig
import com.example.domain.AlarmLevel
import com.example.domain.BuiltInSound
import com.example.domain.TimerConfig
import com.example.domain.TimerMode
import com.example.domain.TimerPhase
import com.example.engine.AlarmAudioController
import com.example.engine.AlertCoordinator
import com.example.engine.ExactAlarmScheduler
import com.example.engine.TimeProvider
import com.example.engine.TimerController
import com.example.engine.WavPcmParser
import com.example.service.BootRecoveryReceiver
import com.example.service.TimerAlarmReceiver
import com.example.service.TimerForegroundService
import com.example.service.TimerNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CadenceFoundationRobolectricTest {

    private class FakeTimeProvider(
        var elapsed: Long = 10_000L,
        var epoch: Long = 1_700_000_000_000L
    ) : TimeProvider {
        override fun elapsedRealtimeMs(): Long = elapsed
        override fun currentTimeEpochMs(): Long = epoch
    }

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var repo: CadenceRepository
    private lateinit var clock: FakeTimeProvider
    private lateinit var alarmAudio: AlarmAudioController
    private lateinit var alertCoordinator: AlertCoordinator
    private lateinit var alarmScheduler: ExactAlarmScheduler
    private lateinit var controllerScope: CoroutineScope

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TimerNotificationHelper.ensureChannels(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = CadenceRepository(
            context = context,
            presetDao = db.timerPresetDao(),
            historyDao = db.sessionHistoryDao(),
            activeStateDao = db.activeTimerStateDao()
        )
        clock = FakeTimeProvider()
        alarmAudio = AlarmAudioController(context)
        alertCoordinator = AlertCoordinator(context, alarmAudio)
        alarmScheduler = ExactAlarmScheduler(context)
        controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        alarmAudio.dismissAlarm()
        db.close()
    }

    private fun newController(scope: CoroutineScope = controllerScope): TimerController =
        TimerController(
            context = context,
            repository = repo,
            alarmAudio = alarmAudio,
            alarmScheduler = alarmScheduler,
            alertCoordinator = alertCoordinator,
            timeProvider = clock,
            scope = scope
        )

    @Test
    fun persistenceAndProcessTermination_restoresActiveRepeatingSessionAccurately() = runBlocking {
        val c1 = newController()
        val cfg = TimerConfig(
            label = "Deep Work",
            mode = TimerMode.REPEATING,
            workDurationMs = 60_000L,
            restDurationMs = 30_000L,
            repetitions = 3,
            isUnlimited = false
        )
        c1.startTimerNow(cfg)
        assertEquals(TimerPhase.WORK, c1.state.value.phase)

        // Simulate app process killed and 75 seconds passing (cycle 1 WORK done, 15s into REST)
        clock.elapsed += 75_000L
        clock.epoch += 75_000L
        val c2 = newController()
        c2.ensureHydrated()

        assertEquals(TimerPhase.REST, c2.state.value.phase)
        assertEquals(1, c2.state.value.completedCycles)
        assertEquals(15_000L, c2.state.value.remainingMs(clock.elapsed))
        assertEquals("Deep Work", c2.state.value.label)
    }

    @Test
    fun deviceRestart_reanchorsClockAndRecoversActiveTimer() = runBlocking {
        val c1 = newController()
        c1.startTimerNow(
            TimerConfig(
                label = "Reboot Test",
                mode = TimerMode.STANDARD,
                workDurationMs = 120_000L
            )
        )

        // Simulate device reboot: monotonic clock resets to 2_000L while wall clock advances 45s
        clock.elapsed = 2_000L
        clock.epoch += 45_000L

        val c2 = newController()
        c2.recoverAfterBoot()
        assertEquals(TimerPhase.WORK, c2.state.value.phase)
        assertEquals(75_000L, c2.state.value.remainingMs(clock.elapsed))

        val shadowAm = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java))
        assertTrue("Expected rescheduled alarm after reboot", shadowAm.scheduledAlarms.isNotEmpty())
    }

    @Test
    fun dismissAlarm_neverModifiesActiveTimerState() = runBlocking {
        val controller = newController()
        controller.startTimerNow(
            TimerConfig(
                label = "Stay Running",
                mode = TimerMode.REPEATING,
                workDurationMs = 60_000L,
                restDurationMs = 30_000L,
                repetitions = 2
            )
        )
        val before = controller.state.value
        controller.dismissAlarmOnlyNow()
        val after = controller.state.value
        assertEquals(before.phase, after.phase)
        assertEquals(before.phaseEndElapsedRealtimeMs, after.phaseEndElapsedRealtimeMs)
        assertEquals(before.currentCycle, after.currentCycle)
        assertEquals(before.phaseSequence, after.phaseSequence)
    }

    @Test
    fun stalePhaseTimeoutBroadcast_doesNotAdvanceTimer() = runBlocking {
        val controller = newController()
        controller.startTimerNow(
            TimerConfig(mode = TimerMode.STANDARD, workDurationMs = 60_000L)
        )
        val oldSeq = controller.state.value.phaseSequence
        controller.adjustTimeNow(30_000L) // increments sequence
        val currentSeq = controller.state.value.phaseSequence
        assertTrue(currentSeq > oldSeq)

        clock.elapsed += 120_000L
        clock.epoch += 120_000L
        controller.handlePhaseTimeout(expectedSequence = oldSeq)
        assertEquals("Stale alarm must be ignored", TimerPhase.WORK, controller.state.value.phase)

        controller.handlePhaseTimeout(expectedSequence = currentSeq)
        assertEquals(TimerPhase.COMPLETED, controller.state.value.phase)
    }

    @Test
    fun snoozeState_persistsAndRecoversAfterProcessDeath() = runBlocking {
        val c1 = newController()
        c1.startTimerNow(TimerConfig(mode = TimerMode.STANDARD, workDurationMs = 10_000L))
        clock.elapsed += 10_000L
        clock.epoch += 10_000L
        c1.handlePhaseTimeout(expectedSequence = c1.state.value.phaseSequence)
        assertEquals(TimerPhase.COMPLETED, c1.state.value.phase)

        c1.snoozeSessionAlarmNow()
        assertTrue(c1.state.value.isSnoozeActive)
        assertTrue(c1.state.value.snoozeEndEpochMs > clock.epoch)

        // Process dies and restarts 2 minutes later -> snooze alarm rescheduled
        val c2 = newController()
        clock.elapsed = 1_000L
        clock.epoch += 120_000L
        c2.recoverAfterBoot()
        assertTrue(c2.state.value.isSnoozeActive)
        val shadowAm = Shadows.shadowOf(context.getSystemService(AlarmManager::class.java))
        assertTrue("Expected snooze alarm to be rescheduled after reboot", shadowAm.scheduledAlarms.isNotEmpty())
    }

    @Test
    fun migration1To2_preservesExistingDataAndPopulatesSegmentDuration() {
        val dbName = "migration_test.db"
        context.deleteDatabase(dbName)
        val helperFactory = FrameworkSQLiteOpenHelperFactory()
        val v1Config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS timer_presets (
                            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            name TEXT NOT NULL,
                            mode TEXT NOT NULL,
                            workDurationMs INTEGER NOT NULL,
                            restDurationMs INTEGER NOT NULL,
                            repetitions INTEGER NOT NULL,
                            isUnlimited INTEGER NOT NULL,
                            lastUsedEpochMs INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS session_history (
                            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            label TEXT NOT NULL,
                            mode TEXT NOT NULL,
                            workDurationMs INTEGER NOT NULL,
                            restDurationMs INTEGER NOT NULL,
                            targetRepetitions INTEGER,
                            completedCycles INTEGER NOT NULL,
                            totalWorkElapsedMs INTEGER NOT NULL,
                            totalRestElapsedMs INTEGER NOT NULL,
                            totalElapsedMs INTEGER NOT NULL,
                            completedFully INTEGER NOT NULL,
                            finishedAtEpochMs INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS active_timer_state (
                            id INTEGER NOT NULL PRIMARY KEY,
                            mode TEXT NOT NULL,
                            phase TEXT NOT NULL,
                            pausedFromPhase TEXT NOT NULL,
                            label TEXT NOT NULL,
                            workDurationMs INTEGER NOT NULL,
                            restDurationMs INTEGER NOT NULL,
                            targetRepetitions INTEGER,
                            currentCycle INTEGER NOT NULL,
                            completedCycles INTEGER NOT NULL,
                            phaseTotalDurationMs INTEGER NOT NULL,
                            phaseEndElapsedRealtimeMs INTEGER NOT NULL,
                            phaseEndEpochMs INTEGER NOT NULL,
                            remainingMsWhenPaused INTEGER NOT NULL,
                            accumulatedWorkMs INTEGER NOT NULL,
                            accumulatedRestMs INTEGER NOT NULL,
                            sessionStartedEpochMs INTEGER NOT NULL,
                            sessionFinishedEpochMs INTEGER NOT NULL,
                            isSnoozeActive INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        INSERT INTO active_timer_state VALUES (
                            1, 'REPEATING', 'PAUSED', 'WORK', 'Migrated', 300000, 60000, 3,
                            2, 1, 300000, 0, 0, 120000, 180000, 60000, 1000, 0, 0
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        INSERT INTO timer_presets (name, mode, workDurationMs, restDurationMs, repetitions, isUnlimited, lastUsedEpochMs)
                        VALUES ('Saved Preset', 'STANDARD', 600000, 0, 1, 0, 5000)
                        """.trimIndent()
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val v1Helper = helperFactory.create(v1Config)
        v1Helper.writableDatabase.close()

        val migratedDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        try {
            runBlocking {
                val active = migratedDb.activeTimerStateDao().getState()?.toDomain()
                assertNotNull(active)
                assertEquals("Migrated", active!!.label)
                assertEquals(TimerPhase.PAUSED, active.phase)
                assertEquals(300_000L, active.phaseSegmentDurationMs)
                assertEquals(0L, active.phaseSequence)
                assertFalse(active.isSnoozeActive)

                val presets = migratedDb.timerPresetDao().observeAll().first()
                assertEquals(1, presets.size)
                assertEquals("Saved Preset", presets.first().name)
            }
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun notificationBuilder_handlesSyncingAndActiveStatesWithoutCrashing() {
        val syncing = TimerNotificationHelper.buildActiveNotification(
            context,
            com.example.domain.ActiveTimerState(phase = TimerPhase.IDLE)
        )
        assertNotNull(syncing)

        val work = TimerNotificationHelper.buildActiveNotification(
            context,
            com.example.domain.ActiveTimerState(
                mode = TimerMode.REPEATING,
                phase = TimerPhase.WORK,
                label = "Sprint",
                workDurationMs = 60_000L,
                restDurationMs = 15_000L,
                targetRepetitions = 4,
                currentCycle = 2,
                phaseTotalDurationMs = 60_000L,
                phaseEndElapsedRealtimeMs = clock.elapsed + 40_000L
            )
        )
        assertNotNull(work)

        val rest = TimerNotificationHelper.buildActiveNotification(
            context,
            com.example.domain.ActiveTimerState(
                mode = TimerMode.REPEATING,
                phase = TimerPhase.REST,
                workDurationMs = 60_000L,
                restDurationMs = 15_000L,
                targetRepetitions = 4,
                currentCycle = 2,
                phaseTotalDurationMs = 15_000L,
                phaseEndElapsedRealtimeMs = clock.elapsed + 10_000L
            )
        )
        assertNotNull(rest)
    }

    @Test
    fun foregroundService_andReceivers_handleColdStartGracefully() = runBlocking {
        val app = context as CadenceApp
        app.timerController.startTimerNow(
            TimerConfig(mode = TimerMode.STANDARD, workDurationMs = 60_000L)
        )

        val service = Robolectric.buildService(TimerForegroundService::class.java).create().get()
        val result = service.onStartCommand(null, 0, 1)
        assertEquals(android.app.Service.START_STICKY, result)

        // Ensure BootRecoveryReceiver handles exact alarm permission change broadcast without crashing
        BootRecoveryReceiver().onReceive(
            context,
            Intent(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)
        )
        // Ensure TimerAlarmReceiver handles dismiss without stopping active timer
        TimerAlarmReceiver().onReceive(
            context,
            Intent(TimerAlarmReceiver.ACTION_DISMISS_ALARM)
        )
        assertEquals(TimerPhase.WORK, app.timerController.state.value.phase)
    }

    @Test
    fun onPhaseBoundaryReached_persistsCompletedStateAndHistoryWithoutCancellation() = runBlocking {
        val controller = newController()
        controller.startTimerNow(
            TimerConfig(label = "Boundary Test", mode = TimerMode.STANDARD, workDurationMs = 5_000L)
        )
        clock.elapsed += 5_000L
        clock.epoch += 5_000L

        // Mirrors CadenceViewModel's collectLatest trigger
        controller.onPhaseBoundaryReached(expectedSequence = controller.state.value.phaseSequence)

        assertEquals(TimerPhase.COMPLETED, controller.state.value.phase)
        val persisted = repo.getActiveStateOnce()
        assertNotNull(persisted)
        assertEquals(TimerPhase.COMPLETED, persisted!!.phase)

        val history = repo.history.first()
        assertEquals(1, history.size)
        assertEquals("Boundary Test", history.first().label)
        assertTrue(history.first().completedFully)
    }

    @Test
    fun audioRouting_selectsMediaForPreviewsAndFallbackWhenAlarmStreamMuted() {
        val previewRoute = AlarmAudioController.resolvePlaybackRoute(
            isPreview = true,
            alarmStreamVolume = 5,
            mediaStreamVolume = 5
        )
        assertEquals(AudioAttributes.USAGE_MEDIA, previewRoute.usage)
        assertEquals(AudioManager.STREAM_MUSIC, previewRoute.streamType)
        assertFalse(previewRoute.isFallbackToMedia)

        val normalAlarmRoute = AlarmAudioController.resolvePlaybackRoute(
            isPreview = false,
            alarmStreamVolume = 5,
            mediaStreamVolume = 5
        )
        assertEquals(AudioAttributes.USAGE_ALARM, normalAlarmRoute.usage)
        assertEquals(AudioManager.STREAM_ALARM, normalAlarmRoute.streamType)
        assertFalse(normalAlarmRoute.isFallbackToMedia)

        val fallbackAlarmRoute = AlarmAudioController.resolvePlaybackRoute(
            isPreview = false,
            alarmStreamVolume = 0,
            mediaStreamVolume = 5
        )
        assertEquals(AudioAttributes.USAGE_MEDIA, fallbackAlarmRoute.usage)
        assertEquals(AudioManager.STREAM_MUSIC, fallbackAlarmRoute.streamType)
        assertTrue(fallbackAlarmRoute.isFallbackToMedia)

        val bothMutedRoute = AlarmAudioController.resolvePlaybackRoute(
            isPreview = false,
            alarmStreamVolume = 0,
            mediaStreamVolume = 0
        )
        assertEquals(AudioAttributes.USAGE_ALARM, bothMutedRoute.usage)
        assertFalse(bothMutedRoute.isFallbackToMedia)
    }

    @Test
    fun bundledChimeResources_allParseAsValidPcmWav() {
        BuiltInSound.entries.forEach { sound ->
            val pcm = context.resources.openRawResource(sound.rawResId).use { stream ->
                WavPcmParser.parse(stream)
            }
            assertNotNull("Expected ${sound.id} to parse cleanly as 16-bit PCM WAV", pcm)
            assertEquals(16, pcm!!.bitsPerSample)
            assertTrue("Expected positive duration for ${sound.id}", pcm.durationMs >= 500L)
        }
    }

    @Test
    fun audioStatus_tracksVolumesDndAndRaiseMutedStreams() {
        val am = context.getSystemService(AudioManager::class.java)
        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowAm = Shadows.shadowOf(am)
        val shadowNm = Shadows.shadowOf(nm)

        shadowAm.setStreamMaxVolume(10)
        am.setStreamVolume(AudioManager.STREAM_ALARM, 0, 0)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        shadowNm.setNotificationPolicyAccessGranted(true)
        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)

        alarmAudio.refreshAudioStatus(respectDnd = true)
        val mutedStatus = alarmAudio.audioStatus.value
        assertEquals(0, mutedStatus.alarmVolumePercent)
        assertEquals(0, mutedStatus.mediaVolumePercent)
        assertTrue(mutedStatus.isAlarmMuted)
        assertTrue(mutedStatus.isMediaMuted)
        assertTrue(mutedStatus.dndBlocking)
        assertFalse(mutedStatus.isHealthy)

        alarmAudio.raiseMutedStreamsToAudible(respectDnd = false)
        val raisedStatus = alarmAudio.audioStatus.value
        assertTrue("Expected alarm volume raised above 0", raisedStatus.alarmVolumePercent > 0)
        assertTrue("Expected media volume raised above 0", raisedStatus.mediaVolumePercent > 0)
        assertFalse(raisedStatus.dndBlocking)
    }

    @Test
    fun previewSound_isNotBlockedWhenCompletedAlarmIsActive() {
        alarmAudio.triggerAlarm(
            config = AlarmConfig.defaultFor(AlarmLevel.SESSION_COMPLETE),
            respectDnd = false,
            title = "Done",
            subtitle = "Completed",
            canSnooze = true
        )
        assertTrue(alarmAudio.isAlarmRinging.value)

        val previewConfig = AlarmConfig.defaultFor(AlarmLevel.CYCLE_COMPLETE)
        alarmAudio.previewSound(previewConfig)
        // Wait for any queued Main.immediate completion callback
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        val status = alarmAudio.audioStatus.value
        assertEquals("Preview: ${previewConfig.activeSoundLabel}", status.lastEventLabel)
        assertEquals("MEDIA", status.lastStream)
        assertFalse("Expected completed alarm audio to be replaced by preview", alarmAudio.isAlarmRinging.value)
    }
}
