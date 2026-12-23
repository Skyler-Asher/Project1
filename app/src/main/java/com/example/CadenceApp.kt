package com.example

import android.app.Application
import com.example.data.local.AppDatabase
import com.example.data.repository.CadenceRepository
import com.example.engine.AlarmAudioController
import com.example.engine.ExactAlarmScheduler
import com.example.engine.TimerController
import com.example.service.TimerNotificationHelper

class CadenceApp : Application() {

    lateinit var database: AppDatabase
        private set
    lateinit var repository: CadenceRepository
        private set
    lateinit var alarmAudio: AlarmAudioController
        private set
    lateinit var alarmScheduler: ExactAlarmScheduler
        private set
    lateinit var timerController: TimerController
        private set

    override fun onCreate() {
        super.onCreate()
        TimerNotificationHelper.ensureChannels(this)

        database = AppDatabase.getInstance(this)
        repository = CadenceRepository(
            context = this,
            presetDao = database.timerPresetDao(),
            historyDao = database.sessionHistoryDao(),
            activeStateDao = database.activeTimerStateDao()
        )
        alarmAudio = AlarmAudioController(this)
        alarmScheduler = ExactAlarmScheduler(this)
        timerController = TimerController(
            context = this,
            repository = repository,
            alarmAudio = alarmAudio,
            alarmScheduler = alarmScheduler
        )
    }
}
