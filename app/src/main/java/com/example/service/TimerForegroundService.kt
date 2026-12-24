package com.example.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.CadenceApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class TimerForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var hydrateJob: Job? = null
    private var progressRefreshJob: Job? = null
    private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as CadenceApp
        when (intent?.action) {
            ACTION_STOP -> {
                hydrateJob?.cancel()
                stopProgressRefresher()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                // Immediately satisfy Android's foreground service start contract before awaiting hydration.
                // Using the current state (or a neutral syncing placeholder on cold START_STICKY restart)
                // prevents stopping the service prematurely before Room finishes restoring the active timer.
                val initialState = app.timerController.state.value
                val initialNotification = TimerNotificationHelper.buildActiveNotification(this, initialState)
                enterOrUpdateForeground(initialNotification)

                hydrateJob?.cancel()
                hydrateJob = serviceScope.launch {
                    app.timerController.ensureHydrated()
                    val restored = app.timerController.state.value
                    val alarmActive = app.alarmAudio.isPlaybackActiveOrPending()
                    if (!restored.isActiveOrPaused && !alarmActive) {
                        stopProgressRefresher()
                        stopForegroundCompat()
                        stopSelf()
                        return@launch
                    }

                    val updatedNotification = TimerNotificationHelper.buildActiveNotification(
                        this@TimerForegroundService,
                        restored
                    )
                    enterOrUpdateForeground(updatedNotification)

                    if (restored.isRunning) {
                        ensureProgressRefresher(app)
                    } else {
                        stopProgressRefresher()
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun enterOrUpdateForeground(notification: android.app.Notification) {
        try {
            if (!foregroundStarted) {
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                }
                ServiceCompat.startForeground(
                    this,
                    TimerNotificationHelper.NOTIF_ID_ACTIVE,
                    notification,
                    fgsType
                )
                foregroundStarted = true
            } else {
                getSystemService(NotificationManager::class.java)
                    ?.notify(TimerNotificationHelper.NOTIF_ID_ACTIVE, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to enter or update foreground service notification", e)
        }
    }

    private fun ensureProgressRefresher(app: CadenceApp) {
        if (progressRefreshJob?.isActive == true) return
        progressRefreshJob = serviceScope.launch {
            val pm = getSystemService(PowerManager::class.java)
            val nm = getSystemService(NotificationManager::class.java)
            while (isActive) {
                delay(PROGRESS_REFRESH_INTERVAL_MS)
                val cur = app.timerController.state.value
                if (!cur.isRunning) break
                // Only refresh the subtle notification progress bar while the screen is awake
                if (pm?.isInteractive == true && TimerNotificationHelper.canPostNotifications(this@TimerForegroundService)) {
                    val updated = TimerNotificationHelper.buildActiveNotification(this@TimerForegroundService, cur)
                    runCatching { nm?.notify(TimerNotificationHelper.NOTIF_ID_ACTIVE, updated) }
                }
            }
        }
    }

    private fun stopProgressRefresher() {
        progressRefreshJob?.cancel()
        progressRefreshJob = null
    }

    private fun stopForegroundCompat() {
        foregroundStarted = false
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
    }

    override fun onDestroy() {
        hydrateJob?.cancel()
        stopProgressRefresher()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TimerForegroundService"
        private const val PROGRESS_REFRESH_INTERVAL_MS = 15_000L
        private const val ACTION_START_OR_UPDATE = "com.example.action.FGS_UPDATE"
        private const val ACTION_STOP = "com.example.action.FGS_STOP"

        fun startOrUpdate(context: Context) {
            val intent = Intent(context, TimerForegroundService::class.java).apply {
                action = ACTION_START_OR_UPDATE
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                Log.w(TAG, "Could not start foreground service", it)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, TimerForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching {
                context.stopService(intent)
            }
        }
    }
}
