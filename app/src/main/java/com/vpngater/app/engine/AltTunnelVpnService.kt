package com.vpngater.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.vpngater.app.R
import com.vpngater.app.models.FilterMode
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.TunnelConfigPrefs
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Opsi interface tun0 yang aman diterapkan oleh AltTunnelVpnService (Bypass LAN, App Filter, DNS, MTU).
 */
data class AltTunnelOptions(
    val label: String = "AltTunnel",
    val mtu: Int = 1400,
    val dnsServers: List<String> = emptyList(),
    val excludedApps: Set<String> = emptySet(),
    val allowedApps: Set<String> = emptySet(),
    val bypassLan: Boolean = true,
    val enableIpv6: Boolean = false
)

/**
 * Host VpnService nyata untuk menjalankan seluruh engine Pure Kotlin
 * (AltOpenVpnEngine, AltSstpEngine, L2tpIpsecEngine, WireGuardBackend):
 * - Memakai VpnService.protect(socket) asli agar bebas routing loop
 * - Membentuk interface tun0 dengan aturan Bypass LAN / App Filter / DNS / MTU
 * - Memompa paket IPv4/IPv6 dua arah (TX & RX)
 */
class AltTunnelVpnService : VpnService() {

    private var tunInterface: ParcelFileDescriptor? = null
    private var activeTunnel: IpTunnel? = null
    private val running = AtomicBoolean(false)
    private var txThread: Thread? = null

    private val realProtector: SocketProtector = object : SocketProtector {
        override fun protect(socket: Socket): Boolean = this@AltTunnelVpnService.protect(socket)
        override fun protect(socket: DatagramSocket): Boolean = this@AltTunnelVpnService.protect(socket)
    }

    private val reconnectReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == TunnelWatchdogService.ACTION_REQUEST_RECONNECT && !running.get()) {
                val lastFactory = lastTunnelFactory ?: return
                val lastOpts = lastOptions ?: AltTunnelOptions()
                AppLogger.info("AltTunnel", "Auto-retry dari Watchdog: ${intent.getStringExtra(TunnelWatchdogService.EXTRA_REASON)}")
                startTunnelAsync(lastFactory, lastOpts)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        instance = this
        ContextCompat.registerReceiver(
            this,
            reconnectReceiver,
            IntentFilter(TunnelWatchdogService.ACTION_REQUEST_RECONNECT),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                lastTunnelFactory = null
                stopTunnel(notifyStopped = true)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val opts = pendingOptions ?: AltTunnelOptions()
                val factory = pendingTunnelFactory
                pendingTunnelFactory = null
                pendingOptions = null
                startForeground(NOTIF_ID, buildNotification("Menghubungkan ${opts.label}..."))
                if (factory == null) {
                    AppLogger.error("AltTunnel", "Tidak ada factory tunnel aktif")
                    notifyState(STATE_ERROR, "Factory tunnel kosong")
                    stopSelf()
                    return START_NOT_STICKY
                }
                lastTunnelFactory = factory
                lastOptions = opts
                stopTunnel(notifyStopped = false)
                startTunnelAsync(factory, opts)
            }
        }
        return START_NOT_STICKY
    }

    private fun startTunnelAsync(
        factory: (SocketProtector, VpnLogger) -> IpTunnel,
        opts: AltTunnelOptions
    ) {
        if (!running.compareAndSet(false, true)) return
        notifyState(STATE_CONNECTING, "Menghubungkan ${opts.label}...")

        Thread({
            val logger = object : VpnLogger {
                override fun log(level: Char, msg: String) {
                    when (level) {
                        'E' -> AppLogger.error(opts.label, msg)
                        'W' -> AppLogger.warn(opts.label, msg)
                        else -> AppLogger.info(opts.label, msg)
                    }
                }
            }
            try {
                val tunnel = factory(realProtector, logger)
                activeTunnel = tunnel
                tunnel.onClosed = { reason, isErr ->
                    logger.i("Tunnel ditutup: $reason")
                    if (running.get()) {
                        stopTunnel(notifyStopped = false)
                        notifyState(if (isErr) STATE_ERROR else STATE_DISCONNECTED, reason)
                        stopSelf()
                    }
                }

                val info = tunnel.connect()
                if (!running.get()) {
                    runCatching { tunnel.disconnect() }
                    return@Thread
                }

                val fd = buildTunInterface(info, opts, logger)
                tunInterface = fd
                val tunOut = FileOutputStream(fd.fileDescriptor)
                tunnel.packetSink = { buf, off, len ->
                    try {
                        tunOut.write(buf, off, len)
                    } catch (_: Exception) {
                    }
                }

                val summary = "${info.localIPv4?.hostAddress ?: "tun0"} (${info.auth})"
                currentConnected = true
                currentInfo = summary
                updateNotification("Terhubung • ${opts.label} • $summary")
                notifyState(STATE_CONNECTED, summary)
                if (EnginePrefs.isRunOnBackground(this)) {
                    runCatching { TunnelWatchdogService.start(this) }
                }

                val tunIn = FileInputStream(fd.fileDescriptor)
                val packet = ByteArray(4096)
                while (running.get() && !tunnel.isClosed) {
                    val n = tunIn.read(packet)
                    if (n > 0) {
                        tunnel.sendIpPacket(packet, 0, n)
                    } else if (n < 0) {
                        break
                    }
                }
            } catch (e: Exception) {
                logger.e("${opts.label} gagal: ${e.message}")
                stopTunnel(notifyStopped = false)
                notifyState(STATE_ERROR, e.message ?: "Error koneksi")
                stopSelf()
            } finally {
                if (running.get()) {
                    stopTunnel(notifyStopped = true)
                    stopSelf()
                }
            }
        }, "alt-vpn-runner").apply {
            isDaemon = true
            txThread = this
            start()
        }
    }

    private fun buildTunInterface(info: NegotiatedInfo, opts: AltTunnelOptions, log: VpnLogger): ParcelFileDescriptor {
        val effMtu = minOf(opts.mtu.coerceIn(1280, 1500), info.mtu.coerceIn(1280, 1500))
        val builder = Builder()
            .setSession("VPNGATEr ${opts.label}")
            .setMtu(effMtu)

        val localV4 = info.localIPv4?.hostAddress ?: "10.212.0.2"
        builder.addAddress(localV4, 32)
        if (opts.enableIpv6 && info.localIPv6 != null) {
            runCatching { builder.addAddress(info.localIPv6.hostAddress!!, 128) }
        }

        // Bypass LAN dengan complement CIDRs (aman terhadap batas Binder VpnService.Builder)
        if (opts.bypassLan) {
            val lanRanges = listOf(
                ipToLong("10.0.0.0") to ipToLong("10.255.255.255"),
                ipToLong("172.16.0.0") to ipToLong("172.31.255.255"),
                ipToLong("192.168.0.0") to ipToLong("192.168.255.255")
            )
            val (allowedCidrs, _) = NetGuards.complementCidrsLimited(lanRanges)
            allowedCidrs.forEach { (start, prefix) ->
                runCatching { builder.addRoute(longToIp(start), prefix) }
            }
        } else {
            builder.addRoute("0.0.0.0", 0)
        }

        if (opts.enableIpv6 && info.localIPv6 != null) {
            runCatching { builder.addRoute("::", 0) }
        }

        // DNS servers: utamakan override rules, lalu DNS hasil IPCP / PUSH_REPLY
        val dnsList = opts.dnsServers.filter { it.isNotBlank() }
            .ifEmpty { info.dnsServers.mapNotNull { it.hostAddress } }
            .ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
        dnsList.distinct().forEach { dns ->
            val addr = runCatching { InetAddress.getByName(dns) }.getOrNull()
            if (addr is Inet4Address || (opts.enableIpv6 && addr != null)) {
                runCatching { builder.addDnsServer(dns) }
            }
        }

        // Split Tunneling / App Filter
        val appFilterOn = TunnelConfigPrefs.isAppFilterEnabled(this)
        val activeProfile = if (appFilterOn) TunnelConfigPrefs.getActiveAppProfile(this) else null
        when {
            opts.allowedApps.isNotEmpty() -> {
                opts.allowedApps.forEach { pkg ->
                    if (pkg != packageName) runCatching { builder.addAllowedApplication(pkg) }
                }
            }
            activeProfile?.mode == FilterMode.WHITELIST && activeProfile.packages.isNotEmpty() -> {
                activeProfile.packages.forEach { pkg ->
                    if (pkg != packageName) runCatching { builder.addAllowedApplication(pkg) }
                }
            }
            else -> {
                // Pastikan aplikasi sendiri selalu dikecualikan agar socket kontrol bebas loop
                runCatching { builder.addDisallowedApplication(packageName) }
                opts.excludedApps.forEach { pkg ->
                    if (pkg != packageName) runCatching { builder.addDisallowedApplication(pkg) }
                }
            }
        }

        log.i("tun0 dibentuk: IP=$localV4, MTU=$effMtu, DNS=${dnsList.joinToString()}")
        return builder.establish() ?: throw IllegalStateException("Gagal membuat interface tun0")
    }

    private fun stopTunnel(notifyStopped: Boolean) {
        running.set(false)
        currentConnected = false
        val t = activeTunnel
        activeTunnel = null
        runCatching { t?.disconnect() }
        runCatching { tunInterface?.close() }
        tunInterface = null
        if (notifyStopped) {
            notifyState(STATE_DISCONNECTED, "Disconnected")
            runCatching { TunnelWatchdogService.stop(this) }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(reconnectReceiver) }
        stopTunnel(notifyStopped = false)
        instance = null
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val ch = NotificationChannel(CHANNEL_ID, "VPNGATEr AltTunnel", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_rocket_glow)
            .setContentTitle("VPNGATEr Tunnel")
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun ipToLong(ip: String): Long {
        val p = ip.split('.')
        return ((p[0].toLong() shl 24) or (p[1].toLong() shl 16) or (p[2].toLong() shl 8) or p[3].toLong()) and 0xFFFFFFFFL
    }

    private fun longToIp(v: Long): String =
        "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"

    companion object {
        const val CHANNEL_ID = "vpngater_alttunnel_channel"
        const val NOTIF_ID = 9403
        const val ACTION_START = "com.vpngater.app.engine.ALTTUNNEL_START"
        const val ACTION_STOP = "com.vpngater.app.engine.ALTTUNNEL_STOP"

        const val STATE_CONNECTING = "CONNECTING"
        const val STATE_CONNECTED = "CONNECTED"
        const val STATE_DISCONNECTED = "DISCONNECTED"
        const val STATE_ERROR = "ERROR"

        interface StateListener {
            fun onAltTunnelStateChanged(state: String, info: String)
        }

        private val listeners = CopyOnWriteArraySet<StateListener>()
        @Volatile var instance: AltTunnelVpnService? = null
        @Volatile var pendingTunnelFactory: ((SocketProtector, VpnLogger) -> IpTunnel)? = null
        @Volatile var pendingOptions: AltTunnelOptions? = null
        @Volatile var lastTunnelFactory: ((SocketProtector, VpnLogger) -> IpTunnel)? = null
        @Volatile var lastOptions: AltTunnelOptions? = null
        @Volatile var currentConnected: Boolean = false; private set
        @Volatile var currentInfo: String = ""; private set

        val isRunning: Boolean get() = instance != null && currentConnected

        fun addStateListener(l: StateListener) { listeners.add(l) }
        fun removeStateListener(l: StateListener) { listeners.remove(l) }

        private fun notifyState(state: String, info: String) {
            currentInfo = info
            if (state != STATE_CONNECTED) currentConnected = false
            listeners.forEach { runCatching { it.onAltTunnelStateChanged(state, info) } }
        }

        fun start(
            ctx: Context,
            options: AltTunnelOptions,
            factory: (SocketProtector, VpnLogger) -> IpTunnel
        ) {
            pendingOptions = options
            pendingTunnelFactory = factory
            val i = Intent(ctx.applicationContext, AltTunnelVpnService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.applicationContext.startForegroundService(i)
            } else {
                ctx.applicationContext.startService(i)
            }
        }

        fun stop(ctx: Context) {
            ctx.applicationContext.startService(
                Intent(ctx.applicationContext, AltTunnelVpnService::class.java).apply { action = ACTION_STOP }
            )
        }
    }
}