package com.vpngater.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.Build
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.vpngater.app.App
import com.vpngater.app.R
import com.vpngater.app.activities.DetailActivity
import java.util.Locale
import kotlin.math.max

object UnifiedVpnNotificationManager {

    const val CHANNEL_ID = "vpngater_unified_vpn_channel"
    const val NOTIFICATION_ID = 9402

    const val ACTION_DISCONNECT = "com.vpngater.app.ACTION_VPN_DISCONNECT"
    const val ACTION_PAUSE_RESUME = "com.vpngater.app.ACTION_VPN_PAUSE_RESUME"

    @Volatile private var lastStatusTitle: String = "VPNGATEr • Terhubung"
    @Volatile private var lastProtocolLabel: String = "OpenVPN TCP • Native"
    @Volatile private var lastDownSpeedBps: Long = 0L
    @Volatile private var lastUpSpeedBps: Long = 0L
    @Volatile private var lastTotalDownBytes: Long = 0L
    @Volatile private var lastTotalUpBytes: Long = 0L
    @Volatile private var lastCountryShort: String = ""
    @Volatile private var lastServerIp: String = ""
    @Volatile private var isPaused: Boolean = false

    private val trafficHistory = ArrayDeque<Float>(24)

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Status Koneksi VPN",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Menampilkan status, kecepatan, total data, dan info server VPN"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    fun updateState(
        context: Context,
        statusTitle: String = lastStatusTitle,
        protocolLabel: String = lastProtocolLabel,
        downSpeedBps: Long = lastDownSpeedBps,
        upSpeedBps: Long = lastUpSpeedBps,
        totalDownBytes: Long = lastTotalDownBytes,
        totalUpBytes: Long = lastTotalUpBytes,
        countryShort: String? = null,
        serverIp: String? = null,
        paused: Boolean = isPaused,
        notifyNow: Boolean = true
    ) {
        lastStatusTitle = statusTitle
        lastProtocolLabel = protocolLabel
        lastDownSpeedBps = downSpeedBps
        lastUpSpeedBps = upSpeedBps
        lastTotalDownBytes = totalDownBytes
        lastTotalUpBytes = totalUpBytes
        isPaused = paused

        if (!countryShort.isNullOrBlank()) {
            lastCountryShort = countryShort.trim().uppercase(Locale.ROOT)
        }
        if (!serverIp.isNullOrBlank()) {
            lastServerIp = serverIp.trim()
        }

        val totalSpeed = (downSpeedBps + upSpeedBps).toFloat()
        synchronized(trafficHistory) {
            trafficHistory.addLast(totalSpeed)
            while (trafficHistory.size > 24) {
                trafficHistory.removeFirst()
            }
        }

        if (notifyNow) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(context))
        }
    }

    fun resetTraffic() {
        lastDownSpeedBps = 0L
        lastUpSpeedBps = 0L
        lastTotalDownBytes = 0L
        lastTotalUpBytes = 0L
        isPaused = false
        synchronized(trafficHistory) {
            trafficHistory.clear()
        }
    }

    @JvmStatic
    fun buildNotification(context: Context): Notification {
        ensureChannel(context)

        val remoteViews = RemoteViews(context.packageName, R.layout.notification_vpn_custom)

        // Ambil fallback info server dari DataUtil jika belum pernah diisi langsung
        val savedConn = App.instance?.dataUtil?.lastVPNConnection
        val cc = lastCountryShort.ifBlank { savedConn?.countryShort.orEmpty().trim().uppercase(Locale.ROOT) }
        val ip = lastServerIp.ifBlank { savedConn?.ip.orEmpty().trim() }

        val flag = countryCodeToFlagEmoji(cc)
        val serverInfoText = when {
            ip.isNotEmpty() && cc.isNotEmpty() -> "$flag  $ip"
            ip.isNotEmpty() -> "🌐  $ip"
            cc.isNotEmpty() -> "$flag  $cc"
            else -> "🌐  -"
        }

        val speedText = "Kecepatan: ↓ ${formatSpeed(lastDownSpeedBps)}  ↑ ${formatSpeed(lastUpSpeedBps)}"
        val dataText = "Data: ↓ ${formatBytes(lastTotalDownBytes)}  ↑ ${formatBytes(lastTotalUpBytes)}"

        remoteViews.setTextViewText(R.id.txtNotifTitle, lastStatusTitle)
        remoteViews.setTextViewText(R.id.txtNotifProtocol, lastProtocolLabel)
        remoteViews.setTextViewText(R.id.txtNotifSpeed, speedText)
        remoteViews.setTextViewText(R.id.txtNotifData, dataText)
        remoteViews.setTextViewText(R.id.txtNotifServerInfo, serverInfoText)
        remoteViews.setImageViewBitmap(R.id.imgNotifGraph, renderGraphBitmap())

        // Ikon pause / resume
        remoteViews.setImageViewResource(
            R.id.btnNotifPause,
            if (isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
        )

        val openAppIntent = Intent(context, DetailActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPendingIntent = PendingIntent.getActivity(context, 100, openAppIntent, piFlags)

        val disconnectIntent = Intent(ACTION_DISCONNECT).setPackage(context.packageName)
        val disconnectPendingIntent = PendingIntent.getBroadcast(context, 101, disconnectIntent, piFlags)

        val pauseIntent = Intent(ACTION_PAUSE_RESUME).setPackage(context.packageName)
        val pausePendingIntent = PendingIntent.getBroadcast(context, 102, pauseIntent, piFlags)

        remoteViews.setOnClickPendingIntent(R.id.btnNotifDisconnect, disconnectPendingIntent)
        remoteViews.setOnClickPendingIntent(R.id.btnNotifPause, pausePendingIntent)
        remoteViews.setOnClickPendingIntent(R.id.btnNotifOpenApp, openPendingIntent)

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpngater_logo)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setContentIntent(openPendingIntent)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(remoteViews)
            .setCustomBigContentView(remoteViews)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun countryCodeToFlagEmoji(code: String): String {
        val clean = code.trim().uppercase(Locale.ROOT)
        if (clean.length != 2 || !clean[0].isLetter() || !clean[1].isLetter()) {
            return "🌐"
        }
        val first = Character.codePointAt(clean, 0) - 0x41 + 0x1F1E6
        val second = Character.codePointAt(clean, 1) - 0x41 + 0x1F1E6
        return String(Character.toChars(first)) + String(Character.toChars(second))
    }

    private fun formatBytes(bytes: Long): String {
        val b = max(0L, bytes).toDouble()
        return when {
            b >= 1_073_741_824 -> String.format(Locale.US, "%.2f GB", b / 1_073_741_824)
            b >= 1_048_576 -> String.format(Locale.US, "%.2f MB", b / 1_048_576)
            b >= 1_024 -> String.format(Locale.US, "%.1f KB", b / 1_024)
            else -> "${bytes.coerceAtLeast(0L)} B"
        }
    }

    private fun formatSpeed(bytesPerSec: Long): String = "${formatBytes(bytesPerSec)}/s"

    private fun renderGraphBitmap(): Bitmap {
        val width = 480
        val height = 160
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val points: List<Float>
        synchronized(trafficHistory) {
            points = trafficHistory.toList()
        }
        if (points.size < 2) return bmp

        val maxVal = max(1024f, points.maxOrNull() ?: 1024f)
        val stepX = width.toFloat() / (points.size - 1)

        val linePath = Path()
        val fillPath = Path()

        points.forEachIndexed { i, v ->
            val x = i * stepX
            val normalized = (v / maxVal).coerceIn(0f, 1f)
            val y = height - 10f - (normalized * (height - 28f))
            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, height.toFloat())
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        fillPath.lineTo(width.toFloat(), height.toFloat())
        fillPath.close()

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, height.toFloat(),
                Color.argb(75, 16, 185, 129),
                Color.argb(8, 16, 185, 129),
                Shader.TileMode.CLAMP
            )
            style = Paint.Style.FILL
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(180, 16, 185, 129)
            strokeWidth = 3f
            style = Paint.Style.STROKE
        }

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, strokePaint)
        return bmp
    }
}