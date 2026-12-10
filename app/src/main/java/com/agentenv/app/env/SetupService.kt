package com.agentenv.app.env

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Foreground keepalive while the Linux environment is being set up, so
 * OriginOS/Android does not kill the long bootstrap + tool install.
 * Started by SetupManager, stopped when setup finishes (ready or failed).
 */
class SetupService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Environment setup", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Setting up environment")
            .setContentText("Linux + Claude Code + Antigravity taiyaar ho raha hai...")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "env_setup"
        private const val NOTIF_ID = 1001

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, SetupService::class.java))
            } catch (t: Throwable) {
                // Keepalive is best-effort; setup itself must never fail because of it.
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, SetupService::class.java))
            } catch (t: Throwable) {
            }
        }
    }
}
