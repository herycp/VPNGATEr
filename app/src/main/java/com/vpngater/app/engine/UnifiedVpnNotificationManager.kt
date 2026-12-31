package com.vpngater.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.TrafficStats
import android.os.Build
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.vpngater.app.R
import com.vpngater.app.activities.MainActivity
import java.util.Locale
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow

enum class UnifiedVpnState {
    DISCONNECTED,
    RECONNECTING,
    CONNECTING,
    CONNECTED,
    PAUSED
}

object UnifiedVpnNotificationManager {

    const val CHANNEL_ID = "vpngater_unified_vpn_channel"
    const val NOTIF_ID = 9402

    const val ACTION_DISCONNECT = "com.vpngater.app.notif.ACTION_DISCONNECT"
    const val ACTION_PAUSE_RESUME = "com.vpngater.app.notif.ACTION_PAUSE_RESUME"
    const val ACTION_EXIT = "com.vpngater.app.notif.ACTION_EXIT"

    @Volatile var currentState: UnifiedVpnState = UnifiedVpnState.DISCONNECTED
    @Volatile var connectionType: String = "VPN"
    @Volatile var isPaused: Boolean = false
    @Volatile var reconnectAttempt: Int = 0
    @Volatile var statusNote: String = ""

    @Volatile var rxSpeedBps: Long = 0L
    @Volatile var txSpeedBps: Long = 0L
    @Volatile var sessionRxBytes: Long = 0L
    @Volatile var sessionTxBytes: Long = 0L

    private var baseRxBytes: Long = -1L
    private var baseTxBytes: Long = -1L
    private var lastRxBytes: Long = -1L
    private var lastTxBytes: Long = -1L
    private var lastSampleAtMs: Long = 0L

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "VPNGATEr Connection & Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Status koneksi VPN, kecepatan, dan layanan latar belakang"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    fun resetTrafficBaseline() {
        val rx = TrafficStats.getTotalRxBytes()
        val tx = TrafficStats.getTotalTxBytes()
        baseRxBytes = if (rx >= 0L) rx else 0L
        baseTxBytes = if (tx >= 0L) tx else 0L
        lastRxBytes = baseRxBytes
        lastTxBytes = baseTxBytes
        lastSampleAtMs = System.currentTimeMillis()
        sessionRxBytes = 0L
        sessionTxBytes = 0L
        rxSpeedBps = 0L
        txSpeedBps = 0L
    }

    fun sampleTrafficNow() {
        val now = System.currentTimeMillis()
        val rx = TrafficStats.getTotalRxBytes()
        val tx = TrafficStats.getTotalTxBytes()
        if (rx < 0L || tx < 0L) return

        if (baseRxBytes < 0L || baseTxBytes < 0L || lastSampleAtMs == 0L) {
            resetTrafficBaseline()
            return
        }

        val dtSec = ((now - lastSampleAtMs).coerceAtLeast(1L)) / 1000.0
        rxSpeedBps = (((rx - lastRxBytes).coerceAtLeast(0L)) / dtSec).toLong()
        txSpeedBps = (((tx - lastTxBytes).coerceAtLeast(0L)) / dtSec).toLong()
        sessionRxBytes = (rx - baseRxBytes).coerceAtLeast(0L)
        sessionTxBytes = (tx - baseTxBytes).coerceAtLeast(0L)

        lastRxBytes = rx
        lastTxBytes = tx
        lastSampleAtMs = now
    }

    fun updateTraffic(rxBps: Long, txBps: Long, totalRx: Long, totalTx: Long) {
        rxSpeedBps = rxBps.coerceAtLeast(0L)
        txSpeedBps = txBps.coerceAtLeast(0L)
        sessionRxBytes = totalRx.coerceAtLeast(0L)
        sessionTxBytes = totalTx.coerceAtLeast(0L)
    }

    fun notify(context: Context) {
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(context))
    }

    fun cancel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(NOTIF_ID)
    }

    fun buildNotification(context: Context): Notification {
        ensureChannel(context)

        val contentIntent = PendingIntent.getActivity(
            context,
            100,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectIntent = PendingIntent.getBroadcast(
            context,
            101,
            Intent(context, VpnActionReceiver::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = PendingIntent.getBroadcast(
            context,
            102,
            Intent(context, VpnActionReceiver::class.java).apply { action = ACTION_PAUSE_RESUME },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val exitIntent = PendingIntent.getBroadcast(
            context,
            103,
            Intent(context, VpnActionReceiver::class.java).apply { action = ACTION_EXIT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val speedLine = "↓ ${formatBytes(rxSpeedBps)}/s   ↑ ${formatBytes(txSpeedBps)}/s"
        val dataLine = "Data: ↓ ${formatBytes(sessionRxBytes)}   ↑ ${formatBytes(sessionTxBytes)}"

        val (titleText, minSubText, dotColor) = when (currentState) {
            UnifiedVpnState.CONNECTED -> Triple(
                "VPNGATEr • Terhubung",
                speedLine,
                Color.parseColor("#34D399")
            )
            UnifiedVpnState.PAUSED -> Triple(
                "VPNGATEr • Dijeda (Tanpa VPN)",
                "Sesi tetap aktif • ketuk Play untuk lanjut",
                Color.parseColor("#F59E0B")
            )
            UnifiedVpnState.RECONNECTING -> Triple(
                "VPNGATEr • Terputus",
                "Mencoba koneksi ulang... (#$reconnectAttempt)",
                Color.parseColor("#EF4444")
            )
            UnifiedVpnState.CONNECTING -> Triple(
                "VPNGATEr • Menghubungkan...",
                statusNote.ifBlank { "Menyiapkan tunnel $connectionType..." },
                Color.parseColor("#FBBF24")
            )
            UnifiedVpnState.DISCONNECTED -> Triple(
                "VPNGATEr • Siap",
                statusNote.ifBlank { "Tidak terhubung" },
                Color.parseColor("#94A3B8")
            )
        }

        val minView = RemoteViews(context.packageName, R.layout.layout_notif_vpn_min).apply {
            setTextViewText(R.id.txtNotifMinTitle, titleText)
            setTextViewText(R.id.txtNotifMinSub, minSubText)
            setTextColor(R.id.txtNotifMinBadge, dotColor)
        }

        val maxView = RemoteViews(context.packageName, R.layout.layout_notif_vpn_max).apply {
            setTextViewText(R.id.txtNotifMaxTitle, titleText)
            setTextViewText(R.id.txtNotifMaxType, connectionType.ifBlank { "VPN" })
            setTextViewText(
                R.id.txtNotifMaxSpeed,
                if (currentState == UnifiedVpnState.RECONNECTING) {
                    "Status: Mencoba koneksi ulang... (#$reconnectAttempt)"
                } else {
                    "Kecepatan: $speedLine"
                }
            )
            setTextViewText(R.id.txtNotifMaxData, dataLine)
            setImageViewResource(
                R.id.btnNotifPause,
                if (isPaused) R.drawable.ic_notif_play else R.drawable.ic_notif_pause
            )
            setOnClickPendingIntent(R.id.btnNotifDisconnect, disconnectIntent)
            setOnClickPendingIntent(R.id.btnNotifPause, pauseIntent)
            setOnClickPendingIntent(R.id.btnNotifExit, exitIntent)
        }

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_rocket_glow)
            .setCustomContentView(minView)
            .setCustomBigContentView(maxView)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val unit = 1024.0
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val exp = min((ln(bytes.toDouble()) / ln(unit)).toInt(), units.lastIndex)
        val value = bytes / unit.pow(exp.toDouble())
        return String.format(Locale.US, "%.1f %s", value, units[exp])
    }
}
