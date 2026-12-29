package com.vpngater.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.vpngater.app.R
import com.vpngater.app.utils.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class TunnelWatchdogService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var monitorJob: Job? = null
    private var retryAttempt = 0
    @Volatile private var userStopped = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!userStopped && EnginePrefs.isAutoRetryEnabled(this@TunnelWatchdogService)) {
                scope.launch {
                    delay(1200L)
                    if (!isAnyVpnNetworkPresent()) {
                        triggerReconnect("Jaringan berubah")
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification("Pemantau VPN aktif"))
        registerNetworkWatcher()
        startWatchdogLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                userStopped = true
                monitorJob?.cancel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESET_RETRY -> {
                userStopped = false
                retryAttempt = 0
                updateNotification("Tunnel aktif (Background ON)")
            }
        }
        return if (EnginePrefs.isRunOnBackground(this)) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        unregisterNetworkWatcher()
        monitorJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startWatchdogLoop() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            while (isActive && !userStopped) {
                delay(5000L)
                if (!EnginePrefs.isAutoRetryEnabled(this@TunnelWatchdogService)) continue
                if (isAnyVpnNetworkPresent()) {
                    if (retryAttempt > 0) {
                        retryAttempt = 0
                        updateNotification("Tunnel terhubung kembali")
                    }
                    continue
                }
                val max = EnginePrefs.getAutoRetryMax(this@TunnelWatchdogService)
                if (retryAttempt >= max) {
                    updateNotification("Auto-retry berhenti (batas $max× tercapai)")
                    continue
                }
                val base = EnginePrefs.getAutoRetryBaseMs(this@TunnelWatchdogService)
                val waitMs = (base * (1L shl retryAttempt.coerceAtMost(4))).coerceAtMost(60_000L)
                retryAttempt++
                updateNotification("Koneksi terputus — retry $retryAttempt/$max dalam ${waitMs / 1000}s")
                AppLogger.warn("Watchdog", "VPN terputus; auto-retry #$retryAttempt dalam ${waitMs}ms")
                delay(waitMs)
                if (!userStopped && !isAnyVpnNetworkPresent()) {
                    triggerReconnect("Auto-retry #$retryAttempt")
                }
            }
        }
    }

    private fun triggerReconnect(reason: String) {
        AppLogger.info("Watchdog", "Mengirim sinyal reconnect: $reason")
        sendBroadcast(Intent(ACTION_REQUEST_RECONNECT).setPackage(packageName).apply {
            putExtra(EXTRA_REASON, reason)
        })
    }

    @Suppress("DEPRECATION")
    private fun isAnyVpnNetworkPresent(): Boolean {
        return try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return false
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun registerNetworkWatcher() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, networkCallback)
        } catch (_: Exception) {}
    }

    private fun unregisterNetworkWatcher() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            cm?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {}
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val ch = NotificationChannel(CHANNEL_ID, "VPNGATEr Watchdog", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_rocket_glow)
            .setContentTitle("VPNGATEr Background Engine")
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    companion object {
        const val CHANNEL_ID = "vpngater_watchdog_channel"
        const val NOTIF_ID = 9402
        const val ACTION_START = "com.vpngater.app.engine.WATCHDOG_START"
        const val ACTION_STOP = "com.vpngater.app.engine.WATCHDOG_STOP"
        const val ACTION_RESET_RETRY = "com.vpngater.app.engine.WATCHDOG_RESET"
        const val ACTION_REQUEST_RECONNECT = "com.vpngater.app.engine.REQUEST_RECONNECT"
        const val EXTRA_REASON = "reason"

        fun start(ctx: Context) {
            val i = Intent(ctx, TunnelWatchdogService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, TunnelWatchdogService::class.java).apply { action = ACTION_STOP })
        }
    }
}