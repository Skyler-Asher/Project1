package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.CadenceApp
import com.example.engine.ExactAlarmScheduler
import kotlinx.coroutines.launch

class TimerAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? CadenceApp ?: return
        val controller = app.timerController
        val action = intent.action ?: return

        val pendingResult = goAsync()
        app.applicationScope.launch {
            try {
                when (action) {
                    ACTION_PHASE_TIMEOUT -> {
                        val expectedSeq = intent
                            .takeIf { it.hasExtra(ExactAlarmScheduler.EXTRA_PHASE_SEQUENCE) }
                            ?.getLongExtra(ExactAlarmScheduler.EXTRA_PHASE_SEQUENCE, -1L)
                            ?.takeIf { it >= 0L }
                        controller.handlePhaseTimeout(expectedSequence = expectedSeq)
                    }
                    ACTION_SNOOZE_TIMEOUT -> controller.handleSnoozeTimeout()
                    ACTION_PAUSE -> controller.pauseNow()
                    ACTION_RESUME -> controller.resumeNow()
                    ACTION_SKIP -> controller.skipCurrentPhaseNow()
                    ACTION_ADD_ONE_MIN -> controller.adjustTimeNow(60_000L)
                    ACTION_TOGGLE_START_PAUSE -> controller.toggleOrStartLast()
                    ACTION_STOP -> controller.stopAndResetNow(recordPartialHistory = true)
                    ACTION_DISMISS_ALARM -> controller.dismissAlarmOnlyNow()
                    ACTION_SNOOZE_ALARM -> controller.snoozeSessionAlarmNow()
                }
            } finally {
                runCatching { pendingResult?.finish() }
            }
        }
    }

    companion object {
        const val ACTION_PHASE_TIMEOUT = "com.example.action.PHASE_TIMEOUT"
        const val ACTION_SNOOZE_TIMEOUT = "com.example.action.SNOOZE_TIMEOUT"
        const val ACTION_PAUSE = "com.example.action.PAUSE"
        const val ACTION_RESUME = "com.example.action.RESUME"
        const val ACTION_SKIP = "com.example.action.SKIP"
        const val ACTION_ADD_ONE_MIN = "com.example.action.ADD_ONE_MIN"
        const val ACTION_TOGGLE_START_PAUSE = "com.example.action.TOGGLE_START_PAUSE"
        const val ACTION_STOP = "com.example.action.STOP"
        const val ACTION_DISMISS_ALARM = "com.example.action.DISMISS_ALARM"
        const val ACTION_SNOOZE_ALARM = "com.example.action.SNOOZE_ALARM"
    }
}
