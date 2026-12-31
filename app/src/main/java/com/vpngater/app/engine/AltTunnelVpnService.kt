package com.vpngater.app.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.ContextCompat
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

data class AltTunnelOptions(
    val label: String = "AltTunnel",
    val mtu: Int = 1400,
    val dnsServers: List<String> = emptyList(),
    val excludedApps: Set<String> = emptySet(),
    val allowedApps: Set<String> = emptySet(),
    val bypassLan: Boolean = true,
    val enableIpv6: Boolean = false
)

class AltTunnelVpnService : VpnService() {

    private var tunInterface: ParcelFileDescriptor? = null
    private var pauseStubInterface: ParcelFileDescriptor? = null
    private var activeTunnel: IpTunnel? = null
    private var lastNegotiatedInfo: NegotiatedInfo? = null
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private var txThread: Thread? = null

    private val realProtector: SocketProtector = object : SocketProtector {
        override fun protect(socket: Socket): Boolean = this@AltTunnelVpnService.protect(socket)
        override fun protect(socket: DatagramSocket): Boolean = this@AltTunnelVpnService.protect(socket)
    }

    private val reconnectReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == TunnelWatchdogService.ACTION_REQUEST_RECONNECT && !running.get() && !paused.get()) {
                val lastFactory = lastTunnelFactory ?: return
                val lastOpts = lastOptions ?: AltTunnelOptions()
                AppLogger.info("AltTunnel", "Auto-retry dari Watchdog: ${intent.getStringExtra(TunnelWatchdogService.EXTRA_REASON)}")
                startTunnelAsync(lastFactory, lastOpts)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        UnifiedVpnNotificationManager.ensureChannel(this)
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
                paused.set(false)
                stopTunnel(notifyStopped = true)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                pauseBypassTraffic()
                return START_STICKY
            }
            ACTION_RESUME -> {
                resumeBypassTraffic()
                return START_STICKY
            }
            ACTION_START -> {
                val opts = pendingOptions ?: AltTunnelOptions()
                val factory = pendingTunnelFactory
                pendingTunnelFactory = null
                pendingOptions = null

                UnifiedVpnNotificationManager.connectionType = opts.label
                UnifiedVpnNotificationManager.currentState = UnifiedVpnState.CONNECTING
                UnifiedVpnNotificationManager.isPaused = false
                UnifiedVpnNotificationManager.statusNote = "Menghubungkan ${opts.label}..."
                startForeground(
                    UnifiedVpnNotificationManager.NOTIF_ID,
                    UnifiedVpnNotificationManager.buildNotification(this)
                )

                if (factory == null) {
                    AppLogger.error("AltTunnel", "Tidak ada factory tunnel aktif")
                    notifyState(STATE_ERROR, "Factory tunnel kosong")
                    stopSelf()
                    return START_NOT_STICKY
                }
                lastTunnelFactory = factory
                lastOptions = opts
                paused.set(false)
                stopTunnel(notifyStopped = false)
                startTunnelAsync(factory, opts)
            }
        }
        return START_NOT_STICKY
    }

    private fun pauseBypassTraffic() {
        if (!running.get() || paused.get()) return
        val info = lastNegotiatedInfo ?: return
        val opts = lastOptions ?: AltTunnelOptions()
        try {
            val localV4 = info.localIPv4?.hostAddress ?: "10.212.0.2"
            // Stub TUN tanpa addRoute() agar seluruh trafik device kembali normal tanpa VPN
            val stub = Builder()
                .setSession("VPNGATEr ${opts.label} (Paused)")
                .setMtu(opts.mtu.coerceIn(1280, 1500))
                .addAddress(localV4, 32)
                .establish()
            if (stub != null) {
                val oldTun = tunInterface
                pauseStubInterface = stub
                tunInterface = null
                runCatching { oldTun?.close() }
                paused.set(true)
                UnifiedVpnNotificationManager.isPaused = true
                UnifiedVpnNotificationManager.currentState = UnifiedVpnState.PAUSED
                UnifiedVpnNotificationManager.notify(this)
                AppLogger.info("AltTunnel", "Pause aktif: trafik device bypass tanpa VPN, sesi tetap terhubung")
            }
        } catch (e: Exception) {
            AppLogger.error("AltTunnel", "Gagal pause bypass: ${e.message}")
        }
    }

    private fun resumeBypassTraffic() {
        if (!paused.get()) return
        val info = lastNegotiatedInfo ?: return
        val opts = lastOptions ?: AltTunnelOptions()
        val tunnel = activeTunnel ?: return
        val logger = object : VpnLogger {
            override fun log(level: Char, msg: String) = AppLogger.info(opts.label, msg)
        }
        try {
            val oldStub = pauseStubInterface
            val fd = buildTunInterface(info, opts, logger)
            tunInterface = fd
            pauseStubInterface = null
            runCatching { oldStub?.close() }

            val tunOut = FileOutputStream(fd.fileDescriptor)
            tunnel.packetSink = { buf, off, len ->
                try { tunOut.write(buf, off, len) } catch (_: Exception) {}
            }
            paused.set(false)
            UnifiedVpnNotificationManager.isPaused = false
            UnifiedVpnNotificationManager.currentState = UnifiedVpnState.CONNECTED
            UnifiedVpnNotificationManager.notify(this)
            startTxPumpLoop(fd, tunnel)
            AppLogger.info("AltTunnel", "Resume aktif: trafik device kembali melewati VPN")
        } catch (e: Exception) {
            AppLogger.error("AltTunnel", "Gagal resume bypass: ${e.message}")
        }
    }

    private fun startTxPumpLoop(fd: ParcelFileDescriptor, tunnel: IpTunnel) {
        Thread({
            val tunIn = FileInputStream(fd.fileDescriptor)
            val packet = ByteArray(4096)
            while (running.get() && !paused.get() && !tunnel.isClosed) {
                try {
                    val n = tunIn.read(packet)
                    if (n > 0) tunnel.sendIpPacket(packet, 0, n)
                    else if (n < 0) break
                } catch (_: Exception) {
                    break
                }
            }
        }, "alt-vpn-tx").apply {
            isDaemon = true
            txThread = this
            start()
        }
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

                lastNegotiatedInfo = info
                val fd = buildTunInterface(info, opts, logger)
                tunInterface = fd
                val tunOut = FileOutputStream(fd.fileDescriptor)
                tunnel.packetSink = { buf, off, len ->
                    try { tunOut.write(buf, off, len) } catch (_: Exception) {}
                }

                val summary = "${info.localIPv4?.hostAddress ?: "tun0"} (${info.auth})"
                currentConnected = true
                currentInfo = summary

                UnifiedVpnNotificationManager.connectionType = opts.label
                UnifiedVpnNotificationManager.currentState = UnifiedVpnState.CONNECTED
                UnifiedVpnNotificationManager.isPaused = false
                UnifiedVpnNotificationManager.resetTrafficBaseline()
                UnifiedVpnNotificationManager.notify(this)

                notifyState(STATE_CONNECTED, summary)
                runCatching { TunnelWatchdogService.start(this, opts.label) }

                val tunIn = FileInputStream(fd.fileDescriptor)
                val packet = ByteArray(4096)
                while (running.get() && !tunnel.isClosed) {
                    if (paused.get()) {
                        Thread.sleep(200L)
                        continue
                    }
                    val n = tunIn.read(packet)
                    if (n > 0) tunnel.sendIpPacket(packet, 0, n)
                    else if (n < 0) break
                }
            } catch (e: Exception) {
                logger.e("${opts.label} gagal: ${e.message}")
                stopTunnel(notifyStopped = false)
                notifyState(STATE_ERROR, e.message ?: "Error koneksi")
                stopSelf()
            } finally {
                if (running.get() && !paused.get()) {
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

        val dnsList = opts.dnsServers.filter { it.isNotBlank() }
            .ifEmpty { info.dnsServers.mapNotNull { it.hostAddress } }
            .ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
        dnsList.distinct().forEach { dns ->
            val addr = runCatching { InetAddress.getByName(dns) }.getOrNull()
            if (addr is Inet4Address || (opts.enableIpv6 && addr != null)) {
                runCatching { builder.addDnsServer(dns) }
            }
        }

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
        paused.set(false)
        currentConnected = false
        val t = activeTunnel
        activeTunnel = null
        runCatching { t?.disconnect() }
        runCatching { tunInterface?.close() }
        tunInterface = null
        runCatching { pauseStubInterface?.close() }
        pauseStubInterface = null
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

    private fun ipToLong(ip: String): Long {
        val p = ip.split('.')
        return ((p[0].toLong() shl 24) or (p[1].toLong() shl 16) or (p[2].toLong() shl 8) or p[3].toLong()) and 0xFFFFFFFFL
    }

    private fun longToIp(v: Long): String =
        "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"

    companion object {
        const val ACTION_START = "com.vpngater.app.engine.ALTTUNNEL_START"
        const val ACTION_STOP = "com.vpngater.app.engine.ALTTUNNEL_STOP"
        const val ACTION_PAUSE = "com.vpngater.app.engine.ALTTUNNEL_PAUSE"
        const val ACTION_RESUME = "com.vpngater.app.engine.ALTTUNNEL_RESUME"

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