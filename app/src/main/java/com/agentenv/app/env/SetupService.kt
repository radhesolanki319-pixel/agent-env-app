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
 * Ref-counted foreground keepalive for long work (first-time Linux setup
 * and long agent turns), so OriginOS/Android does not kill it midway.
 * Each acquire() must be paired with one release(); the service stops
 * only when the count reaches zero, so setup finishing cannot kill the
 * keepalive of an agent turn that is still running (or vice versa).
 */
class SetupService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification(intent?.getStringExtra(EXTRA_REASON))
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(reason: String?): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Environment setup", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(reason ?: "Setting up environment")
            .setContentText(if (reason == null) "Linux + Claude Code + Antigravity taiyaar ho raha hai..." else "Kaam chal raha hai, app band mat karo...")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "env_setup"
        private const val NOTIF_ID = 1001

        private const val EXTRA_REASON = "reason"
        private val holders = java.util.concurrent.atomic.AtomicInteger(0)

        fun acquire(context: Context, reason: String) {
            holders.incrementAndGet()
            try {
                val intent = Intent(context, SetupService::class.java)
                    .putExtra(EXTRA_REASON, reason)
                context.startForegroundService(intent)
            } catch (t: Throwable) {
                // Keepalive is best-effort; the work itself must never fail because of it.
            }
        }

        fun release(context: Context) {
            if (holders.decrementAndGet() <= 0) {
                holders.set(0)
                try {
                    context.stopService(Intent(context, SetupService::class.java))
                } catch (t: Throwable) {
                }
            }
        }

        fun start(context: Context) = acquire(context, "Setting up environment")
        fun stop(context: Context) = release(context)
    }
}
