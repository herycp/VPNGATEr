package com.vpngater.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.vpngater.app.R
import com.vpngater.app.utils.AppLogger
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Host VpnService nyata untuk menjalankan implementasi IpTunnel Pure Kotlin
 * (seperti WireGuardBackend atau L2tpIpsecEngine) dengan:
 * - VpnService.protect(socket) asli agar tidak terjadi routing loop
 * - Pembuatan interface tun0 melalui Builder.establish()
 * - Pompa paket IPv4/IPv6 dua arah (TX & RX)
 */
class AltTunnelVpnService : VpnService() {

    private var tunInterface: ParcelFileDescriptor? = null
    private var activeTunnel: IpTunnel? = null
    private val running = AtomicBoolean(false)
    private var txThread: Thread? = null

    val realProtector: SocketProtector = object : SocketProtector {
        override fun protect(socket: Socket): Boolean = this@AltTunnelVpnService.protect(socket)
        override fun protect(socket: DatagramSocket): Boolean = this@AltTunnelVpnService.protect(socket)
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTunnel()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                startForeground(NOTIF_ID, buildNotification("Menyiapkan tunnel..."))
                val factory = pendingTunnelFactory
                pendingTunnelFactory = null
                if (factory == null) {
                    AppLogger.error("AltTunnel", "Tidak ada factory tunnel aktif")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startTunnelAsync(factory)
            }
        }
        return START_NOT_STICKY
    }

    private fun startTunnelAsync(factory: (SocketProtector, VpnLogger) -> IpTunnel) {
        if (!running.compareAndSet(false, true)) return
        Thread({
            val logger = object : VpnLogger {
                override fun log(level: Char, msg: String) {
                    when (level) {
                        'E' -> AppLogger.error("AltTunnel", msg)
                        'W' -> AppLogger.warn("AltTunnel", msg)
                        else -> AppLogger.info("AltTunnel", msg)
                    }
                }
            }
            try {
                val tunnel = factory(realProtector, logger)
                activeTunnel = tunnel
                tunnel.onClosed = { reason, _ ->
                    logger.i("Tunnel ditutup: $reason")
                    stopTunnel()
                    stopSelf()
                }

                val info = tunnel.connect()
                val fd = buildTunInterface(info)
                tunInterface = fd
                val tunOut = FileOutputStream(fd.fileDescriptor)
                tunnel.packetSink = { buf, off, len ->
                    try {
                        tunOut.write(buf, off, len)
                    } catch (_: Exception) {
                    }
                }

                updateNotification("Terhubung • ${info.localIPv4?.hostAddress ?: "tun0"}")
                onStateChanged?.invoke(true, info.localIPv4?.hostAddress ?: "tun0")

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
                logger.e("AltTunnel gagal: ${e.message}")
                onStateChanged?.invoke(false, e.message ?: "Error")
            } finally {
                stopTunnel()
                stopSelf()
            }
        }, "alt-vpn-runner").apply {
            isDaemon = true
            txThread = this
            start()
        }
    }

    private fun buildTunInterface(info: NegotiatedInfo): ParcelFileDescriptor {
        val builder = Builder()
            .setSession("VPNGATEr AltTunnel")
            .setMtu(info.mtu.coerceIn(1280, 1500))
            .addRoute("0.0.0.0", 0)

        val localV4 = info.localIPv4?.hostAddress ?: "10.212.0.2"
        builder.addAddress(localV4, 32)
        info.dnsServers.forEach { dns ->
            dns.hostAddress?.let { runCatching { builder.addDnsServer(it) } }
        }
        return builder.establish() ?: throw IllegalStateException("Gagal membuat interface tun0")
    }

    private fun stopTunnel() {
        running.set(false)
        runCatching { activeTunnel?.disconnect() }
        activeTunnel = null
        runCatching { tunInterface?.close() }
        tunInterface = null
        onStateChanged?.invoke(false, "Disconnected")
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopTunnel()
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

    companion object {
        const val CHANNEL_ID = "vpngater_alttunnel_channel"
        const val NOTIF_ID = 9403
        const val ACTION_START = "com.vpngater.app.engine.ALTTUNNEL_START"
        const val ACTION_STOP = "com.vpngater.app.engine.ALTTUNNEL_STOP"

        @Volatile var instance: AltTunnelVpnService? = null
        @Volatile var pendingTunnelFactory: ((SocketProtector, VpnLogger) -> IpTunnel)? = null
        @Volatile var onStateChanged: ((connected: Boolean, info: String) -> Unit)? = null

        fun start(ctx: Context, factory: (SocketProtector, VpnLogger) -> IpTunnel) {
            pendingTunnelFactory = factory
            val i = Intent(ctx, AltTunnelVpnService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, AltTunnelVpnService::class.java).apply { action = ACTION_STOP })
        }
    }
}