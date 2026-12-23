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
    private var progressRefreshJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as CadenceApp
        when (intent?.action) {
            ACTION_STOP -> {
                stopProgressRefresher()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val state = app.timerController.state.value
                val notification = TimerNotificationHelper.buildActiveNotification(this, state)
                try {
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
                    getSystemService(NotificationManager::class.java)
                        ?.notify(TimerNotificationHelper.NOTIF_ID_ACTIVE, notification)
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to enter foreground service state", e)
                }

                if (!state.isActiveOrPaused) {
                    stopProgressRefresher()
                    stopForegroundCompat()
                    stopSelf()
                    return START_NOT_STICKY
                } else if (state.isRunning) {
                    ensureProgressRefresher(app)
                } else {
                    stopProgressRefresher()
                }
            }
        }
        return START_STICKY
    }

    private fun ensureProgressRefresher(app: CadenceApp) {
        if (progressRefreshJob?.isActive == true) return
        progressRefreshJob = serviceScope.launch {
            val pm = getSystemService(PowerManager::class.java)
            val nm = getSystemService(NotificationManager::class.java)
            while (isActive) {
                delay(15_000L)
                val cur = app.timerController.state.value
                if (!cur.isRunning) break
                // Only refresh the subtle notification progress bar while the screen is awake
                if (pm?.isInteractive == true) {
                    val updated = TimerNotificationHelper.buildActiveNotification(this@TimerForegroundService, cur)
                    nm?.notify(TimerNotificationHelper.NOTIF_ID_ACTIVE, updated)
                }
            }
        }
    }

    private fun stopProgressRefresher() {
        progressRefreshJob?.cancel()
        progressRefreshJob = null
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopProgressRefresher()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TimerForegroundService"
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
