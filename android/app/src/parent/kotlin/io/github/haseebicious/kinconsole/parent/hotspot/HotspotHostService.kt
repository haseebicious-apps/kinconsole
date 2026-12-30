package io.github.haseebicious.kinconsole.parent.hotspot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Keeps the Parent phone's Local Wi-Fi & Offline Hotspot Direct TLS WebSocket server alive
 * in the background and advertises it over local LAN mDNS/NSD (_kinconsole._tcp.) so paired
 * tablets automatically find the Parent phone even when its home Wi-Fi DHCP IP changes.
 *
 * Security: mDNS only advertises reachability; Agents still enforce exact QR-pinned TLS
 * certificate SHA-256 verification and Ed25519 challenge-response authentication.
 */
class HotspotHostService : Service() {
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var registeredKey: String? = null

    override fun onCreate() {
        super.onCreate()
        nsdManager = getSystemService(Context.NSD_SERVICE) as? NsdManager
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "KinConsole Direct Host", NotificationManager.IMPORTANCE_LOW),
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle("KinConsole Direct Host")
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val householdId = intent?.getStringExtra(EXTRA_HOUSEHOLD_ID)?.takeIf { it.isNotBlank() } ?: "home-default"
        val fpPrefix = intent?.getStringExtra(EXTRA_CERT_FP_PREFIX).orEmpty()
        val port = intent?.getIntExtra(EXTRA_PORT, 8443) ?: 8443
        registerMdnsService(householdId, fpPrefix, port)
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterMdnsService()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerMdnsService(householdId: String, fpPrefix: String, port: Int) {
        val key = "$householdId:$fpPrefix:$port"
        if (registeredKey == key && registrationListener != null) return
        unregisterMdnsService()

        val mgr = nsdManager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = "KinConsole-${householdId.take(12)}"
            serviceType = NSD_SERVICE_TYPE
            setPort(port)
            setAttribute("hh", householdId)
            if (fpPrefix.isNotBlank()) setAttribute("fp", fpPrefix)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "Registered mDNS Direct Host: ${serviceInfo.serviceName} on port $port")
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed (code=$errorCode)")
                registrationListener = null
                registeredKey = null
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "Unregistered mDNS Direct Host: ${serviceInfo.serviceName}")
            }
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = listener
        registeredKey = key
        runCatching {
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            Log.w(TAG, "Unable to register mDNS service: ${it.message}")
            registrationListener = null
            registeredKey = null
        }
    }

    private fun unregisterMdnsService() {
        val listener = registrationListener ?: return
        registrationListener = null
        registeredKey = null
        runCatching { nsdManager?.unregisterService(listener) }
    }

    companion object {
        private const val TAG = "HotspotHostService"
        private const val CHANNEL_ID = "kinconsole_hotspot_host"
        private const val NOTIF_ID = 201
        const val NSD_SERVICE_TYPE = "_kinconsole._tcp."
        private const val EXTRA_HOUSEHOLD_ID = "household_id"
        private const val EXTRA_CERT_FP_PREFIX = "cert_fp_prefix"
        private const val EXTRA_PORT = "port"

        fun start(context: Context, householdId: String = "home-default", certSha256: String = "", port: Int = 8443) {
            val intent = Intent(context, HotspotHostService::class.java).apply {
                putExtra(EXTRA_HOUSEHOLD_ID, householdId)
                putExtra(EXTRA_CERT_FP_PREFIX, certSha256.take(16))
                putExtra(EXTRA_PORT, port)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, HotspotHostService::class.java))
        }
    }
}
