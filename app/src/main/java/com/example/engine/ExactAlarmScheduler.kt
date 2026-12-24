package com.example.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.example.service.TimerAlarmReceiver

class ExactAlarmScheduler(context: Context) {

    private val appContext = context.applicationContext
    private val alarmManager = appContext.getSystemService(AlarmManager::class.java)

    fun canScheduleExactAlarms(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager?.canScheduleExactAlarms() ?: false
        } else {
            true
        }
    }

    fun schedulePhaseTimeout(triggerAtElapsedRealtimeMs: Long, phaseSequence: Long = 0L) {
        val am = alarmManager ?: return
        val pi = phaseTimeoutPendingIntent(phaseSequence)
        val safeTrigger = triggerAtElapsedRealtimeMs.coerceAtLeast(SystemClock.elapsedRealtime() + 200L)
        scheduleInternal(am, safeTrigger, pi)
    }

    fun scheduleSnoozeTimeout(delayMs: Long) {
        val safeTrigger = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1000L)
        scheduleSnoozeAt(safeTrigger)
    }

    fun scheduleSnoozeAt(triggerAtElapsedRealtimeMs: Long) {
        val am = alarmManager ?: return
        val pi = snoozeTimeoutPendingIntent()
        val safeTrigger = triggerAtElapsedRealtimeMs.coerceAtLeast(SystemClock.elapsedRealtime() + 200L)
        scheduleInternal(am, safeTrigger, pi)
    }

    private fun scheduleInternal(am: AlarmManager, triggerAtElapsedMs: Long, pi: PendingIntent) {
        try {
            if (canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Exact alarm permission denied, falling back to inexact alarm", e)
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi)
            }.onFailure {
                Log.e(TAG, "Failed to schedule fallback alarm", it)
            }
        }
    }

    fun cancelPhaseTimeout() {
        alarmManager?.cancel(phaseTimeoutPendingIntent(0L))
    }

    fun cancelSnoozeTimeout() {
        alarmManager?.cancel(snoozeTimeoutPendingIntent())
    }

    fun cancelAll() {
        cancelPhaseTimeout()
        cancelSnoozeTimeout()
    }

    private fun phaseTimeoutPendingIntent(phaseSequence: Long): PendingIntent {
        val intent = Intent(appContext, TimerAlarmReceiver::class.java).apply {
            action = TimerAlarmReceiver.ACTION_PHASE_TIMEOUT
            putExtra(EXTRA_PHASE_SEQUENCE, phaseSequence)
        }
        return PendingIntent.getBroadcast(
            appContext,
            REQ_PHASE_TIMEOUT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun snoozeTimeoutPendingIntent(): PendingIntent {
        val intent = Intent(appContext, TimerAlarmReceiver::class.java).apply {
            action = TimerAlarmReceiver.ACTION_SNOOZE_TIMEOUT
        }
        return PendingIntent.getBroadcast(
            appContext,
            REQ_SNOOZE_TIMEOUT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        private const val TAG = "ExactAlarmScheduler"
        const val EXTRA_PHASE_SEQUENCE = "com.example.extra.PHASE_SEQUENCE"
        private const val REQ_PHASE_TIMEOUT = 2001
        private const val REQ_SNOOZE_TIMEOUT = 2002
    }
}
