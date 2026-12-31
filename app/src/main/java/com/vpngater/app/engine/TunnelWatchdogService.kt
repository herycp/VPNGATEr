package com.vpngater.app.engine

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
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
    @Volatile private var isPaused = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!UnifiedVpnNotificationManager.userStopped &&
                UnifiedVpnNotificationManager.hasEverConnected &&
                !isPaused &&
                !isAnyVpnNetworkPresent()
            ) {
                triggerReconnect("Jaringan berubah")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        UnifiedVpnNotificationManager.ensureChannel(this)
        UnifiedVpnNotificationManager.resetTrafficBaseline()
        startForeground(
            UnifiedVpnNotificationManager.NOTIF_ID,
            UnifiedVpnNotificationManager.buildNotification(this)
        )
        registerNetworkWatcher()
        startWatchdogLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                UnifiedVpnNotificationManager.userStopped = true
                UnifiedVpnNotificationManager.hasEverConnected = false
                UnifiedVpnNotificationManager.isPaused = false
                UnifiedVpnNotificationManager.reconnectAttempt = 0
                UnifiedVpnNotificationManager.currentState = UnifiedVpnState.DISCONNECTED
                isPaused = false
                retryAttempt = 0
                monitorJob?.cancel()
                unregisterNetworkWatcher()
                stopForeground(STOP_FOREGROUND_REMOVE)
                UnifiedVpnNotificationManager.cancel(this)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESET_RETRY -> {
                UnifiedVpnNotificationManager.resetSessionFlags()
                isPaused = false
                retryAttempt = 0
                UnifiedVpnNotificationManager.resetTrafficBaseline()
                UnifiedVpnNotificationManager.notify(this)
                if (monitorJob?.isActive != true) startWatchdogLoop()
            }
            ACTION_PAUSE -> {
                isPaused = true
                UnifiedVpnNotificationManager.isPaused = true
                UnifiedVpnNotificationManager.currentState = UnifiedVpnState.PAUSED
                UnifiedVpnNotificationManager.notify(this)
            }
            ACTION_RESUME -> {
                isPaused = false
                UnifiedVpnNotificationManager.isPaused = false
                UnifiedVpnNotificationManager.currentState = UnifiedVpnState.CONNECTED
                UnifiedVpnNotificationManager.notify(this)
            }
            ACTION_SET_TYPE -> {
                val type = intent.getStringExtra(EXTRA_CONN_TYPE).orEmpty()
                if (type.isNotBlank()) {
                    UnifiedVpnNotificationManager.connectionType = type
                    UnifiedVpnNotificationManager.notify(this)
                }
            }
            else -> {
                if (UnifiedVpnNotificationManager.userStopped) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (monitorJob?.isActive != true) startWatchdogLoop()
            }
        }
        return START_NOT_STICKY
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
            while (isActive && !UnifiedVpnNotificationManager.userStopped) {
                if (isPaused) {
                    delay(800L)
                    continue
                }

                if (isAnyVpnNetworkPresent()) {
                    if (!UnifiedVpnNotificationManager.hasEverConnected) {
                        UnifiedVpnNotificationManager.hasEverConnected = true
                        UnifiedVpnNotificationManager.resetTrafficBaseline()
                    }
                    if (retryAttempt > 0) {
                        retryAttempt = 0
                        UnifiedVpnNotificationManager.reconnectAttempt = 0
                    }
                    UnifiedVpnNotificationManager.currentState = UnifiedVpnState.CONNECTED
                    UnifiedVpnNotificationManager.sampleTrafficNow()
                    UnifiedVpnNotificationManager.notify(this@TunnelWatchdogService)
                    delay(1000L)
                    continue
                }

                // Belum pernah terkoneksi (percobaan connect pertama kali) -> JANGAN auto-reconnect
                if (!UnifiedVpnNotificationManager.hasEverConnected) {
                    if (UnifiedVpnNotificationManager.currentState != UnifiedVpnState.CONNECTING) {
                        UnifiedVpnNotificationManager.currentState = UnifiedVpnState.CONNECTING
                        UnifiedVpnNotificationManager.notify(this@TunnelWatchdogService)
                    }
                    delay(1000L)
                    continue
                }

                // Cek ulang sekali lagi sebelum memicu reconnect agar tidak terlalu agresif
                delay(2000L)
                if (!isActive || UnifiedVpnNotificationManager.userStopped || isPaused || isAnyVpnNetworkPresent()) {
                    continue
                }

                retryAttempt++
                UnifiedVpnNotificationManager.reconnectAttempt = retryAttempt
                UnifiedVpnNotificationManager.currentState = UnifiedVpnState.RECONNECTING
                UnifiedVpnNotificationManager.notify(this@TunnelWatchdogService)
                AppLogger.warn("Watchdog", "VPN terputus — mencoba koneksi ulang #$retryAttempt")
                triggerReconnect("Auto-retry #$retryAttempt")

                // Jeda aman 3.5 detik supaya server & CPU tidak dibanjiri request reconnect
                delay(3500L)
            }
        }
    }

    private fun triggerReconnect(reason: String) {
        if (UnifiedVpnNotificationManager.userStopped || !UnifiedVpnNotificationManager.hasEverConnected || isPaused) {
            return
        }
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

    companion object {
        const val ACTION_START = "com.vpngater.app.engine.WATCHDOG_START"
        const val ACTION_STOP = "com.vpngater.app.engine.WATCHDOG_STOP"
        const val ACTION_RESET_RETRY = "com.vpngater.app.engine.WATCHDOG_RESET"
        const val ACTION_PAUSE = "com.vpngater.app.engine.WATCHDOG_PAUSE"
        const val ACTION_RESUME = "com.vpngater.app.engine.WATCHDOG_RESUME"
        const val ACTION_SET_TYPE = "com.vpngater.app.engine.WATCHDOG_SET_TYPE"
        const val ACTION_REQUEST_RECONNECT = "com.vpngater.app.engine.REQUEST_RECONNECT"
        const val ACTION_USER_DISCONNECT = "com.vpngater.app.engine.USER_DISCONNECT"
        const val ACTION_APP_EXIT = "com.vpngater.app.engine.APP_EXIT"
        const val EXTRA_REASON = "reason"
        const val EXTRA_CONN_TYPE = "conn_type"

        fun start(ctx: Context, connectionType: String = "") {
            UnifiedVpnNotificationManager.userStopped = false
            if (connectionType.isNotBlank()) {
                UnifiedVpnNotificationManager.connectionType = connectionType
            }
            val i = Intent(ctx, TunnelWatchdogService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            UnifiedVpnNotificationManager.userStopped = true
            UnifiedVpnNotificationManager.hasEverConnected = false
            runCatching {
                ctx.startService(Intent(ctx, TunnelWatchdogService::class.java).apply { action = ACTION_STOP })
            }
            runCatching {
                ctx.stopService(Intent(ctx, TunnelWatchdogService::class.java))
            }
        }
    }
}