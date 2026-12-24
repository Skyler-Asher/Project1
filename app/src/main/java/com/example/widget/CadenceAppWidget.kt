package com.example.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import com.example.CadenceApp
import com.example.MainActivity
import com.example.R
import com.example.domain.ActiveTimerState
import com.example.domain.TimeFormatter
import com.example.domain.TimerMode
import com.example.domain.TimerPhase
import com.example.service.TimerAlarmReceiver

import kotlinx.coroutines.launch

class CadenceAppWidget : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val app = context.applicationContext as? CadenceApp
        if (app == null) {
            for (widgetId in appWidgetIds) {
                updateWidget(context, appWidgetManager, widgetId, ActiveTimerState())
            }
            return
        }
        val pendingResult = goAsync()
        app.applicationScope.launch {
            try {
                app.timerController.ensureHydrated()
                val state = app.timerController.state.value
                for (widgetId in appWidgetIds) {
                    updateWidget(context, appWidgetManager, widgetId, state)
                }
            } finally {
                runCatching { pendingResult?.finish() }
            }
        }
    }

    companion object {
        fun refreshAll(context: Context, state: ActiveTimerState) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, CadenceAppWidget::class.java))
            if (ids.isEmpty()) return
            for (id in ids) {
                updateWidget(context, manager, id, state)
            }
        }

        private fun updateWidget(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int,
            state: ActiveTimerState
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_cadence)

            // Phase & cycle status
            val phaseText = when (state.phase) {
                TimerPhase.WORK -> if (state.mode == TimerMode.REPEATING) {
                    "WORK • ${state.cycleBadgeText}"
                } else {
                    "TIMER"
                }
                TimerPhase.REST -> "REST • ${state.cycleBadgeText}"
                TimerPhase.PAUSED -> {
                    val p = if (state.pausedFromPhase == TimerPhase.REST) "REST" else "PAUSED"
                    if (state.mode == TimerMode.REPEATING) "$p • ${state.cycleBadgeText}" else "PAUSED"
                }
                TimerPhase.COMPLETED -> "COMPLETED"
                TimerPhase.IDLE -> if (state.mode == TimerMode.REPEATING) {
                    "READY • ${state.cycleBadgeText}"
                } else {
                    "CADENCE"
                }
            }
            views.setTextViewText(R.id.widget_phase_badge, phaseText)

            // Live battery-free Chronometer while running; static formatted text otherwise
            if (state.isRunning) {
                views.setViewVisibility(R.id.widget_chronometer, View.VISIBLE)
                views.setViewVisibility(R.id.widget_time_static, View.GONE)
                val remaining = state.remainingMs(SystemClock.elapsedRealtime())
                val base = SystemClock.elapsedRealtime() + remaining
                views.setChronometerCountDown(R.id.widget_chronometer, true)
                views.setChronometer(R.id.widget_chronometer, base, null, true)
            } else {
                views.setViewVisibility(R.id.widget_chronometer, View.GONE)
                views.setViewVisibility(R.id.widget_time_static, View.VISIBLE)
                val displayMs = when (state.phase) {
                    TimerPhase.PAUSED -> state.remainingMsWhenPaused
                    TimerPhase.COMPLETED -> 0L
                    else -> state.workDurationMs
                }
                views.setTextViewText(R.id.widget_time_static, TimeFormatter.formatCountdown(displayMs))
                views.setChronometer(R.id.widget_chronometer, SystemClock.elapsedRealtime(), null, false)
            }

            // Primary action label
            val primaryLabel = when {
                state.isRunning -> "Pause"
                state.phase == TimerPhase.PAUSED -> "Resume"
                else -> "Start"
            }
            views.setTextViewText(R.id.widget_btn_toggle, primaryLabel)

            // Click intents
            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openAppPi = PendingIntent.getActivity(
                context, 4000, openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, openAppPi)

            val toggleIntent = Intent(context, TimerAlarmReceiver::class.java).apply {
                action = TimerAlarmReceiver.ACTION_TOGGLE_START_PAUSE
            }
            val togglePi = PendingIntent.getBroadcast(
                context, 4001, toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_btn_toggle, togglePi)

            val stopIntent = Intent(context, TimerAlarmReceiver::class.java).apply {
                action = TimerAlarmReceiver.ACTION_STOP
            }
            val stopPi = PendingIntent.getBroadcast(
                context, 4002, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_btn_stop, stopPi)

            manager.updateAppWidget(appWidgetId, views)
        }
    }
}
