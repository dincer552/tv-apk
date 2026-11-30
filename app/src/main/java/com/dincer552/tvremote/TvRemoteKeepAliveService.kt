package com.dincer552.tvremote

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
import androidx.core.content.ContextCompat

/**
 * Keeps the local Samsung TV session alive after the Activity is no longer visible.
 * No permanent CPU/Wi-Fi wake locks are held. Android manages background scheduling,
 * while the foreground service keeps the session process eligible to run.
 */
class TvRemoteKeepAliveService : Service() {
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startAsForeground()
        diagnostics("keepalive_service_created", "Arka plan TV bağlantı servisi başlatıldı.")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            (application as? TvRemoteApplication)?.wifiClient?.disconnect()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (!foregroundStarted) startAsForeground()
        diagnostics(
            if (intent?.action == ACTION_BOOT_RESTORE) "keepalive_boot_restore" else "keepalive_service_active",
            "Samsung TV bağlantısı Activity kapansa da uygulama servisi üzerinden korunuyor."
        )
        return START_STICKY
    }

    private fun startAsForeground() {
        val openApp = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            4101,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Samsung TV Kumanda")
            .setContentText("Arka plan bağlantısı korunuyor. Sürekli açık tutmak pil tüketimini artırabilir.")
            .setContentIntent(contentIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "TV bağlantısı",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Samsung TV ile arka plan Wi-Fi bağlantısını gösterir."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun diagnostics(event: String, message: String) {
        (application as? TvRemoteApplication)?.wifiDiagnostics?.record(
            event = event,
            level = if (event.endsWith("_failed")) "WARN" else "INFO",
            message = message
        )
    }

    override fun onDestroy() {
        diagnostics("keepalive_service_destroyed", "Arka plan TV bağlantı servisi kapatıldı; kalıcı CPU/Wi-Fi kilidi kullanılmadı.")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "tv_remote_connection"
        private const val NOTIFICATION_ID = 4101
        const val ACTION_BOOT_RESTORE = "com.dincer552.tvremote.action.BOOT_RESTORE"
        const val ACTION_STOP = "com.dincer552.tvremote.action.STOP_KEEPALIVE"

        fun start(context: Context, bootRestore: Boolean = false) {
            val intent = Intent(context, TvRemoteKeepAliveService::class.java).apply {
                if (bootRestore) action = ACTION_BOOT_RESTORE
            }
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TvRemoteKeepAliveService::class.java))
        }
    }
}
