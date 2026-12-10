package com.syncear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/** Keeps the mic + audio running while the screen is off or the app is in the background. */
class SessionService : Service() {

    companion object {
        const val ACTION_START = "com.syncear.START"
        const val ACTION_STOP = "com.syncear.STOP"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_IP = "ip"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_HOTSPOT = "hotspot"
        private const val EXTRA_BLUETOOTH = "bluetooth"
        private const val CHANNEL = "session"
        private const val NOTIF_ID = 1

        fun start(ctx: Context, host: Boolean, ip: String?, name: String, hotspot: Boolean, bluetooth: Boolean) {
            val i = Intent(ctx, SessionService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_HOST, host)
                .putExtra(EXTRA_IP, ip)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_HOTSPOT, hotspot)
                .putExtra(EXTRA_BLUETOOTH, bluetooth)
            ContextCompat.startForegroundService(ctx, i)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val host = intent.getBooleanExtra(EXTRA_HOST, false)
                val text = if (host) "Hosting group • mic is live" else "In group • mic is live"
                val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(text), type)
                Session.onStopped = {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                Session.start(
                    applicationContext,
                    host,
                    intent.getStringExtra(EXTRA_IP),
                    intent.getStringExtra(EXTRA_NAME).orEmpty(),
                    intent.getBooleanExtra(EXTRA_HOTSPOT, false),
                    intent.getBooleanExtra(EXTRA_BLUETOOTH, false),
                )
            }
            ACTION_STOP -> Session.stop() // onStopped will stop this service
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Session.onStopped = null
        Session.stop()
        super.onDestroy()
    }

    private fun buildNotification(text: String): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "SyncEar session", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, SessionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("SyncEar")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }
}
