package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.CadenceApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val app = context.applicationContext as? CadenceApp ?: return
            val pendingResult = goAsync()
            CoroutineScope(Dispatchers.Default).launch {
                try {
                    app.timerController.recoverAfterBoot()
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }
}
