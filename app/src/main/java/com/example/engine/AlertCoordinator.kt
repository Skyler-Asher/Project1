package com.example.engine

import android.content.Context
import com.example.domain.AlarmLevel
import com.example.domain.AppSettings
import com.example.service.TimerNotificationHelper

/**
 * Single centralized coordinator for sound, vibration, in-app banners, and system notifications.
 * Guarantees notifications and audio/vibration alerts never overlap or diverge, and keeps
 * alarm dismissal strictly decoupled from timer lifecycle state.
 */
class AlertCoordinator(
    context: Context,
    val alarmAudio: AlarmAudioController
) {
    private val appContext = context.applicationContext

    fun dispatchTimerAlert(
        alertType: TimerAlertType,
        settings: AppSettings,
        title: String,
        subtitle: String
    ) {
        when (alertType) {
            TimerAlertType.CYCLE_COMPLETE -> {
                TimerNotificationHelper.showPhaseTransitionNotification(
                    appContext,
                    TimerNotificationHelper.CHANNEL_CYCLE_ALERT,
                    TimerNotificationHelper.NOTIF_ID_EVENT,
                    title,
                    subtitle
                )
                alarmAudio.triggerAlarm(
                    config = settings.alarms.cycleComplete,
                    respectDnd = settings.alarms.respectDoNotDisturb,
                    title = title,
                    subtitle = subtitle,
                    canSnooze = false
                )
            }
            TimerAlertType.REST_COMPLETE -> {
                TimerNotificationHelper.showPhaseTransitionNotification(
                    appContext,
                    TimerNotificationHelper.CHANNEL_REST_ALERT,
                    TimerNotificationHelper.NOTIF_ID_EVENT,
                    title,
                    subtitle
                )
                alarmAudio.triggerAlarm(
                    config = settings.alarms.restComplete,
                    respectDnd = settings.alarms.respectDoNotDisturb,
                    title = title,
                    subtitle = subtitle,
                    canSnooze = false
                )
            }
            TimerAlertType.SESSION_COMPLETE -> {
                val sessionCfg = settings.alarms.sessionComplete
                TimerNotificationHelper.cancelAllEventNotifications(appContext)
                TimerNotificationHelper.showSessionCompletedNotification(
                    appContext,
                    title,
                    subtitle,
                    sessionCfg.snoozeMinutes
                )
                alarmAudio.triggerAlarm(
                    config = sessionCfg,
                    respectDnd = settings.alarms.respectDoNotDisturb,
                    title = title,
                    subtitle = subtitle,
                    canSnooze = true
                )
            }
        }
    }

    fun showSnoozeScheduled(snoozeMinutes: Int) {
        alarmAudio.dismissAlarm()
        TimerNotificationHelper.cancelAllEventNotifications(appContext)
        TimerNotificationHelper.showSnoozeScheduledNotification(appContext, snoozeMinutes)
    }

    fun clearAllAlerts() {
        alarmAudio.dismissAlarm()
        TimerNotificationHelper.cancelAllEventNotifications(appContext)
    }

    suspend fun clearAllAlertsNow() {
        alarmAudio.dismissAlarmNow()
        TimerNotificationHelper.cancelAllEventNotifications(appContext)
    }

    fun clearTransientEventNotification() {
        TimerNotificationHelper.cancelEventNotification(appContext)
    }

    fun dismissActiveAlarmOnly() {
        alarmAudio.dismissAlarm()
        TimerNotificationHelper.cancelCompletionNotification(appContext)
    }

    fun hasNotificationPermission(): Boolean =
        TimerNotificationHelper.canPostNotifications(appContext)

    fun isRinging(): Boolean = alarmAudio.isAlarmRinging.value

    fun activeLevel(): AlarmLevel? = alarmAudio.activeBanner.value?.level
}
