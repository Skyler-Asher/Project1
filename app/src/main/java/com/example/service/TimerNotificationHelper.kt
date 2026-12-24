package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.domain.ActiveTimerState
import com.example.domain.TimeFormatter
import com.example.domain.TimerMode
import com.example.domain.TimerPhase
import java.text.DateFormat
import java.util.Date

object TimerNotificationHelper {

    const val CHANNEL_ACTIVE_TIMER = "cadence_active_timer"
    const val CHANNEL_CYCLE_ALERT = "cadence_cycle_alert"
    const val CHANNEL_REST_ALERT = "cadence_rest_alert"
    const val CHANNEL_SESSION_COMPLETE = "cadence_session_complete"

    const val NOTIF_ID_ACTIVE = 1001
    const val NOTIF_ID_EVENT = 1002
    const val NOTIF_ID_COMPLETE = 1003
    const val NOTIF_ID_SNOOZE = 1004

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        val activeChannel = NotificationChannel(
            CHANNEL_ACTIVE_TIMER,
            "Active Timer",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent countdown notification while a timer is running"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }

        val cycleChannel = NotificationChannel(
            CHANNEL_CYCLE_ALERT,
            "Cycle Completion Alerts",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Notifies when a work cycle finishes and rest begins"
            setSound(null, null)
            enableVibration(false)
        }

        val restChannel = NotificationChannel(
            CHANNEL_REST_ALERT,
            "Rest Completion Alerts",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Notifies when a waiting period finishes and the next cycle starts"
            setSound(null, null)
            enableVibration(false)
        }

        val sessionChannel = NotificationChannel(
            CHANNEL_SESSION_COMPLETE,
            "Session Completed",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Prominent alert when a full timer session completes"
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        nm.createNotificationChannels(
            listOf(activeChannel, cycleChannel, restChannel, sessionChannel)
        )
    }

    fun buildActiveNotification(context: Context, state: ActiveTimerState): Notification {
        ensureChannels(context)
        val openAppPi = openAppPendingIntent(context)

        val isRest = state.isRestPhase
        val isPaused = state.phase == TimerPhase.PAUSED
        val isCompleted = state.phase == TimerPhase.COMPLETED
        val isSyncing = !state.isActiveOrPaused && !isCompleted
        val isRepeating = state.mode == TimerMode.REPEATING
        val nowElapsed = SystemClock.elapsedRealtime()
        val remainingMs = state.remainingMs(nowElapsed)
        val totalMs = state.phaseTotalDurationMs.coerceAtLeast(1L)
        val progress = ((remainingMs.toFloat() / totalMs.toFloat()) * 1000f).toInt().coerceIn(0, 1000)

        val phaseShort = when {
            isCompleted -> "DONE"
            isSyncing -> "CADENCE"
            isPaused && isRest -> "REST PAUSED"
            isPaused -> "PAUSED"
            isRest -> "REST"
            isRepeating -> "WORK"
            else -> "TIMER"
        }
        val phaseFull = when {
            isCompleted -> "COMPLETED"
            isSyncing -> "SYNCING"
            isPaused && isRest -> "REST • PAUSED"
            isPaused -> "PAUSED"
            isRest -> "WAITING / REST"
            isRepeating -> "WORK CYCLE"
            else -> "COUNTDOWN"
        }
        val sessionTitle = when {
            isCompleted -> "Session completed • Alarm active"
            isSyncing -> "Restoring active timer..."
            else -> state.label.ifBlank { if (isRepeating) "Repeating timer" else "Standard timer" }
        }
        val metaText = when {
            isCompleted -> "Tap dismiss to silence"
            isSyncing -> "Restoring state"
            isRepeating -> "Cycle ${state.cycleBadgeText}"
            else -> "Standard timer"
        }

        val pillBgRes = when {
            isPaused -> R.drawable.notif_pill_paused
            isRest -> R.drawable.notif_pill_rest
            else -> R.drawable.notif_pill_work
        }
        val pillTextColor = ContextCompat.getColor(
            context,
            when {
                isPaused -> R.color.notif_paused_pill_text
                isRest -> R.color.notif_rest_pill_text
                else -> R.color.notif_work_pill_text
            }
        )
        val primaryBtnBgRes = if (isRest) R.drawable.notif_btn_rest else R.drawable.notif_btn_work
        val primaryBtnFgColor = ContextCompat.getColor(
            context,
            if (isRest) R.color.notif_rest_on_accent else R.color.notif_work_on_accent
        )
        val neutralBtnFgColor = ContextCompat.getColor(context, R.color.notif_btn_neutral_text)
        val stopBtnFgColor = ContextCompat.getColor(context, R.color.notif_btn_stop_text)
        val accentColor = ContextCompat.getColor(
            context,
            if (isRest) R.color.notif_rest_accent else R.color.notif_work_accent
        )

        val toggleIconRes = if (isPaused) R.drawable.ic_notif_play else R.drawable.ic_notif_pause
        val toggleAction = if (isPaused) TimerAlarmReceiver.ACTION_RESUME else TimerAlarmReceiver.ACTION_PAUSE
        val toggleReqCode = if (isPaused) 3002 else 3001
        val togglePi = actionPendingIntent(context, toggleAction, toggleReqCode)
        val stopPi = actionPendingIntent(context, TimerAlarmReceiver.ACTION_STOP, 3003)
        val addMinPi = actionPendingIntent(context, TimerAlarmReceiver.ACTION_ADD_ONE_MIN, 3007)
        val skipPi = actionPendingIntent(context, TimerAlarmReceiver.ACTION_SKIP, 3008)

        val chronoBase = nowElapsed + remainingMs
        val formattedStatic = TimeFormatter.formatCountdown(remainingMs)
        val finishTimeLabel = if (state.isRunning) {
            val formattedEnd = DateFormat.getTimeInstance(DateFormat.SHORT)
                .format(Date(System.currentTimeMillis() + remainingMs))
            "Ends $formattedEnd"
        } else {
            "Paused"
        }

        // --- Collapsed View ---
        val collapsed = RemoteViews(context.packageName, R.layout.notification_timer_collapsed).apply {
            setTextViewText(R.id.notif_collapsed_phase_pill, phaseShort)
            setInt(R.id.notif_collapsed_phase_pill, "setBackgroundResource", pillBgRes)
            setTextColor(R.id.notif_collapsed_phase_pill, pillTextColor)
            setTextViewText(R.id.notif_collapsed_meta, metaText)

            if (state.isRunning) {
                setViewVisibility(R.id.notif_collapsed_chronometer, View.VISIBLE)
                setViewVisibility(R.id.notif_collapsed_time_static, View.GONE)
                setChronometerCountDown(R.id.notif_collapsed_chronometer, true)
                setChronometer(R.id.notif_collapsed_chronometer, chronoBase, null, true)
            } else {
                setViewVisibility(R.id.notif_collapsed_chronometer, View.GONE)
                setViewVisibility(R.id.notif_collapsed_time_static, View.VISIBLE)
                setTextViewText(R.id.notif_collapsed_time_static, formattedStatic)
                setChronometer(R.id.notif_collapsed_chronometer, nowElapsed, null, false)
            }

            setInt(R.id.notif_collapsed_btn_toggle, "setBackgroundResource", primaryBtnBgRes)
            setImageViewResource(R.id.notif_collapsed_btn_toggle, toggleIconRes)
            setInt(R.id.notif_collapsed_btn_toggle, "setColorFilter", primaryBtnFgColor)
            setOnClickPendingIntent(R.id.notif_collapsed_btn_toggle, togglePi)

            setInt(R.id.notif_collapsed_btn_stop, "setColorFilter", neutralBtnFgColor)
            setOnClickPendingIntent(R.id.notif_collapsed_btn_stop, stopPi)
        }

        // --- Expanded View ---
        val expanded = RemoteViews(context.packageName, R.layout.notification_timer_expanded).apply {
            setTextViewText(R.id.notif_exp_phase_pill, phaseFull)
            setInt(R.id.notif_exp_phase_pill, "setBackgroundResource", pillBgRes)
            setTextColor(R.id.notif_exp_phase_pill, pillTextColor)
            setTextViewText(R.id.notif_exp_title, sessionTitle)

            if (isRepeating) {
                setViewVisibility(R.id.notif_exp_cycle_badge, View.VISIBLE)
                setTextViewText(R.id.notif_exp_cycle_badge, state.cycleBadgeText)
            } else {
                setViewVisibility(R.id.notif_exp_cycle_badge, View.GONE)
            }

            if (state.isRunning) {
                setViewVisibility(R.id.notif_exp_chronometer, View.VISIBLE)
                setViewVisibility(R.id.notif_exp_time_static, View.GONE)
                setChronometerCountDown(R.id.notif_exp_chronometer, true)
                setChronometer(R.id.notif_exp_chronometer, chronoBase, null, true)
            } else {
                setViewVisibility(R.id.notif_exp_chronometer, View.GONE)
                setViewVisibility(R.id.notif_exp_time_static, View.VISIBLE)
                setTextViewText(R.id.notif_exp_time_static, formattedStatic)
                setChronometer(R.id.notif_exp_chronometer, nowElapsed, null, false)
            }
            setTextViewText(R.id.notif_exp_end_time, finishTimeLabel)

            // Phase-colored horizontal progress bar
            if (isRest) {
                setViewVisibility(R.id.notif_exp_progress_work, View.GONE)
                setViewVisibility(R.id.notif_exp_progress_rest, View.VISIBLE)
                setProgressBar(R.id.notif_exp_progress_rest, 1000, progress, false)
            } else {
                setViewVisibility(R.id.notif_exp_progress_work, View.VISIBLE)
                setViewVisibility(R.id.notif_exp_progress_rest, View.GONE)
                setProgressBar(R.id.notif_exp_progress_work, 1000, progress, false)
            }

            // Primary toggle pill
            setInt(R.id.notif_exp_btn_toggle, "setBackgroundResource", primaryBtnBgRes)
            setImageViewResource(R.id.notif_exp_btn_toggle_icon, toggleIconRes)
            setInt(R.id.notif_exp_btn_toggle_icon, "setColorFilter", primaryBtnFgColor)
            setTextViewText(R.id.notif_exp_btn_toggle_label, if (isPaused) "Resume" else "Pause")
            setTextColor(R.id.notif_exp_btn_toggle_label, primaryBtnFgColor)
            setOnClickPendingIntent(R.id.notif_exp_btn_toggle, togglePi)

            // +1m quick add
            setOnClickPendingIntent(R.id.notif_exp_btn_add_min, addMinPi)

            // Skip phase (Repeating mode only)
            if (isRepeating) {
                setViewVisibility(R.id.notif_exp_btn_skip, View.VISIBLE)
                setOnClickPendingIntent(R.id.notif_exp_btn_skip, skipPi)
            } else {
                setViewVisibility(R.id.notif_exp_btn_skip, View.GONE)
            }

            // Stop icon button
            setInt(R.id.notif_exp_btn_stop, "setColorFilter", stopBtnFgColor)
            setOnClickPendingIntent(R.id.notif_exp_btn_stop, stopPi)
        }

        return NotificationCompat.Builder(context, CHANNEL_ACTIVE_TIMER)
            .setSmallIcon(R.drawable.ic_stat_cadence)
            .setColor(accentColor)
            .setContentTitle("$phaseShort • $formattedStatic")
            .setContentText(metaText)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setContentIntent(openAppPi)
            .build()
    }

    fun showPhaseTransitionNotification(
        context: Context,
        channelId: String,
        notificationId: Int,
        title: String,
        subtitle: String
    ) {
        ensureChannels(context)
        if (!canPostNotifications(context)) return

        val isRestEvent = channelId == CHANNEL_REST_ALERT
        val accentColor = ContextCompat.getColor(
            context,
            if (isRestEvent) R.color.notif_rest_accent else R.color.notif_work_accent
        )
        val badgeBg = if (isRestEvent) R.drawable.notif_pill_rest else R.drawable.notif_pill_work
        val badgeIcon = if (isRestEvent) R.drawable.ic_notif_rest else R.drawable.ic_notif_check
        val badgeTint = ContextCompat.getColor(
            context,
            if (isRestEvent) R.color.notif_rest_pill_text else R.color.notif_work_pill_text
        )

        val customView = RemoteViews(context.packageName, R.layout.notification_event_banner).apply {
            setInt(R.id.notif_event_icon, "setBackgroundResource", badgeBg)
            setImageViewResource(R.id.notif_event_icon, badgeIcon)
            setInt(R.id.notif_event_icon, "setColorFilter", badgeTint)
            setTextViewText(R.id.notif_event_title, title)
            setTextViewText(R.id.notif_event_subtitle, subtitle)

            // When a cycle ends and rest begins, offer a quick one-tap Skip Rest pill
            if (!isRestEvent && subtitle.contains("rest", ignoreCase = true)) {
                setViewVisibility(R.id.notif_event_action, View.VISIBLE)
                setTextViewText(R.id.notif_event_action, "Skip rest")
                setOnClickPendingIntent(
                    R.id.notif_event_action,
                    actionPendingIntent(context, TimerAlarmReceiver.ACTION_SKIP, 3009)
                )
            } else {
                setViewVisibility(R.id.notif_event_action, View.GONE)
            }
        }

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_cadence)
            .setColor(accentColor)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(customView)
            .setCustomBigContentView(customView)
            .setAutoCancel(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openAppPendingIntent(context))
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        }
    }

    fun showSessionCompletedNotification(
        context: Context,
        title: String,
        subtitle: String,
        snoozeMinutes: Int
    ) {
        ensureChannels(context)
        if (!canPostNotifications(context)) return

        val dismissPi = actionPendingIntent(context, TimerAlarmReceiver.ACTION_DISMISS_ALARM, 3004)
        val snoozePi = actionPendingIntent(context, TimerAlarmReceiver.ACTION_SNOOZE_ALARM, 3005)
        val accentColor = ContextCompat.getColor(context, R.color.notif_work_accent)
        val badgeTint = ContextCompat.getColor(context, R.color.notif_work_pill_text)

        val collapsedView = RemoteViews(context.packageName, R.layout.notification_event_banner).apply {
            setInt(R.id.notif_event_icon, "setBackgroundResource", R.drawable.notif_pill_work)
            setImageViewResource(R.id.notif_event_icon, R.drawable.ic_notif_check)
            setInt(R.id.notif_event_icon, "setColorFilter", badgeTint)
            setTextViewText(R.id.notif_event_title, title)
            setTextViewText(R.id.notif_event_subtitle, subtitle)
            setViewVisibility(R.id.notif_event_action, View.VISIBLE)
            setTextViewText(R.id.notif_event_action, "Dismiss")
            setOnClickPendingIntent(R.id.notif_event_action, dismissPi)
        }

        val expandedView = RemoteViews(context.packageName, R.layout.notification_session_complete).apply {
            setInt(R.id.notif_complete_icon, "setColorFilter", badgeTint)
            setTextViewText(R.id.notif_complete_title, title)
            setTextViewText(R.id.notif_complete_subtitle, subtitle)
            setOnClickPendingIntent(R.id.notif_complete_btn_dismiss, dismissPi)
            setTextViewText(R.id.notif_complete_btn_snooze_label, "Snooze ${snoozeMinutes}m")
            setOnClickPendingIntent(R.id.notif_complete_btn_snooze, snoozePi)
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_SESSION_COMPLETE)
            .setSmallIcon(R.drawable.ic_stat_cadence)
            .setColor(accentColor)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsedView)
            .setCustomBigContentView(expandedView)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(false)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openAppPendingIntent(context))
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIF_ID_COMPLETE, notification)
        }
    }

    fun showSnoozeScheduledNotification(context: Context, snoozeMinutes: Int) {
        ensureChannels(context)
        if (!canPostNotifications(context)) return

        val dismissPi = actionPendingIntent(context, TimerAlarmReceiver.ACTION_DISMISS_ALARM, 3006)
        val accentColor = ContextCompat.getColor(context, R.color.notif_rest_accent)
        val badgeTint = ContextCompat.getColor(context, R.color.notif_rest_pill_text)

        val customView = RemoteViews(context.packageName, R.layout.notification_event_banner).apply {
            setInt(R.id.notif_event_icon, "setBackgroundResource", R.drawable.notif_pill_rest)
            setImageViewResource(R.id.notif_event_icon, R.drawable.ic_notif_snooze)
            setInt(R.id.notif_event_icon, "setColorFilter", badgeTint)
            setTextViewText(R.id.notif_event_title, "Alarm snoozed")
            setTextViewText(R.id.notif_event_subtitle, "Reminding again in $snoozeMinutes min")
            setViewVisibility(R.id.notif_event_action, View.VISIBLE)
            setTextViewText(R.id.notif_event_action, "Dismiss")
            setOnClickPendingIntent(R.id.notif_event_action, dismissPi)
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_REST_ALERT)
            .setSmallIcon(R.drawable.ic_stat_cadence)
            .setColor(accentColor)
            .setContentTitle("Alarm snoozed")
            .setContentText("Will remind again in $snoozeMinutes min")
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(customView)
            .setCustomBigContentView(customView)
            .setSilent(true)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openAppPendingIntent(context))
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIF_ID_SNOOZE, notification)
        }
    }

    fun cancelEventNotification(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(NOTIF_ID_EVENT)
    }

    fun cancelCompletionNotification(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(NOTIF_ID_COMPLETE)
        nm.cancel(NOTIF_ID_SNOOZE)
    }

    fun cancelAllEventNotifications(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(NOTIF_ID_EVENT)
        nm.cancel(NOTIF_ID_COMPLETE)
        nm.cancel(NOTIF_ID_SNOOZE)
    }

    fun canPostNotifications(context: Context): Boolean {
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    private fun openAppPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            3000,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun actionPendingIntent(context: Context, action: String, reqCode: Int): PendingIntent {
        val intent = Intent(context, TimerAlarmReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
