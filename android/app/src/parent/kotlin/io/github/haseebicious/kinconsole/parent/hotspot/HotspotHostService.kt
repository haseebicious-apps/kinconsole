package io.github.haseebicious.kinconsole.parent.hotspot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Keeps the Parent phone's Offline Hotspot Direct TLS WebSocket server alive in the background
 * during road trips when Android's Wi-Fi hotspot is active.
 */
class HotspotHostService : Service() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "KinConsole Road-Trip Hotspot Host", NotificationManager.IMPORTANCE_LOW),
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle("KinConsole Road-Trip Hotspot Host")
            .setContentText("Listening on local TLS port 8443 for kids' tablets")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            }.onFailure {
                startForeground(NOTIF_ID, notif)
            }
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "kinconsole_hotspot_host"
        private const val NOTIF_ID = 201

        fun start(context: Context) {
            context.startForegroundService(Intent(context, HotspotHostService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, HotspotHostService::class.java))
        }
    }
}
