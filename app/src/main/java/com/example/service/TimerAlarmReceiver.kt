package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.CadenceApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class TimerAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? CadenceApp ?: return
        val controller = app.timerController
        val action = intent.action ?: return

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                when (action) {
                    ACTION_PHASE_TIMEOUT -> controller.handlePhaseTimeout()
                    ACTION_SNOOZE_TIMEOUT -> controller.handleSnoozeTimeout()
                    ACTION_PAUSE -> controller.pause()
                    ACTION_RESUME -> controller.resume()
                    ACTION_SKIP -> controller.skipCurrentPhase()
                    ACTION_ADD_ONE_MIN -> controller.adjustTime(60_000L)
                    ACTION_TOGGLE_START_PAUSE -> {
                        val s = controller.state.value
                        if (s.isRunning) {
                            controller.pause()
                        } else if (s.phase == com.example.domain.TimerPhase.PAUSED) {
                            controller.resume()
                        } else {
                            val last = app.repository.getLastConfigOnce()
                            controller.startTimer(last)
                        }
                    }
                    ACTION_STOP -> controller.stopAndReset(recordPartialHistory = true)
                    ACTION_DISMISS_ALARM -> controller.dismissAlarmOnly()
                    ACTION_SNOOZE_ALARM -> controller.snoozeSessionAlarm()
                }
            } finally {
                pendingResult.finish()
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
