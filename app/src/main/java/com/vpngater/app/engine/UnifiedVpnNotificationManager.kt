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
import android.net.TrafficStats
import android.os.Build
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.vpngater.app.R
import com.vpngater.app.activities.MainActivity
import com.vpngater.app.utils.DataUtil
import com.vpngater.app.utils.TunnelConfigPrefs
import java.util.Locale
import kotlin.math.ln
import kotlin.math.max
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

    private const val MAX_GRAPH_POINTS = 30
    private val rxHistory = ArrayDeque<Float>(MAX_GRAPH_POINTS)
    private val txHistory = ArrayDeque<Float>(MAX_GRAPH_POINTS)

    @Volatile var currentState: UnifiedVpnState = UnifiedVpnState.DISCONNECTED
    @Volatile var connectionType: String = ""
    @Volatile var isPaused: Boolean = false
    @Volatile var userStopped: Boolean = false
    @Volatile var hasEverConnected: Boolean = false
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

    init {
        resetHistory()
    }

    private fun resetHistory() {
        rxHistory.clear()
        txHistory.clear()
        repeat(MAX_GRAPH_POINTS) {
            rxHistory.addLast(0f)
            txHistory.addLast(0f)
        }
    }

    private fun pushGraphSample(rxBps: Long, txBps: Long) {
        synchronized(rxHistory) {
            if (rxHistory.size >= MAX_GRAPH_POINTS) rxHistory.removeFirst()
            if (txHistory.size >= MAX_GRAPH_POINTS) txHistory.removeFirst()
            rxHistory.addLast(max(0f, rxBps.toFloat()))
            txHistory.addLast(max(0f, txBps.toFloat()))
        }
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "VPNGATEr Connection & Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Status koneksi VPN, kecepatan, grafik trafik, dan layanan latar belakang"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    fun resetSessionFlags() {
        userStopped = false
        hasEverConnected = false
        isPaused = false
        reconnectAttempt = 0
        statusNote = ""
        currentState = UnifiedVpnState.CONNECTING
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
        synchronized(rxHistory) { resetHistory() }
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

        pushGraphSample(rxSpeedBps, txSpeedBps)

        lastRxBytes = rx
        lastTxBytes = tx
        lastSampleAtMs = now
    }

    fun updateTraffic(rxBps: Long, txBps: Long, totalRx: Long, totalTx: Long) {
        rxSpeedBps = rxBps.coerceAtLeast(0L)
        txSpeedBps = txBps.coerceAtLeast(0L)
        sessionRxBytes = totalRx.coerceAtLeast(0L)
        sessionTxBytes = totalTx.coerceAtLeast(0L)
        pushGraphSample(rxSpeedBps, txSpeedBps)
    }

    /**
     * Resolves exact VPN protocol + engine name so the notification never falls back to generic "VPN".
     */
    private fun resolveDisplayConnectionType(context: Context): String {
        val explicit = connectionType.trim()
        if (explicit.isNotEmpty() && !explicit.equals("VPN", ignoreCase = true)) {
            return explicit
        }

        val appCtx = context.applicationContext
        val dataUtil = runCatching { DataUtil(appCtx) }.getOrNull()
        val lastMethod = dataUtil?.getStringSetting(DataUtil.LAST_CONNECT_METHOD, "").orEmpty().lowercase(Locale.ROOT)
        val useUdp = dataUtil?.getBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, false) ?: false
        val seUseUdp = dataUtil?.getBooleanSetting(DataUtil.LAST_CONNECT_SOFTETHER_USE_UDP, false) ?: false
        val selectedProto = runCatching { TunnelConfigPrefs.getSelectedProtocol(appCtx) }.getOrDefault("")

        val ovpnEngine = runCatching { EnginePrefs.getOpenVpnEngine(appCtx) }.getOrNull()
        val sstpEngine = runCatching { EnginePrefs.getSstpEngine(appCtx) }.getOrNull()
        val l2tpEngine = runCatching { EnginePrefs.getL2tpEngine(appCtx) }.getOrNull()

        return when {
            lastMethod.contains("openvpn") -> {
                val proto = if (useUdp) "OpenVPN UDP" else "OpenVPN TCP"
                val eng = if (ovpnEngine == OpenVpnEngineType.ALT_PURE_KOTLIN) "Alt" else "Native"
                "$proto • $eng"
            }
            lastMethod.contains("softether") -> {
                val proto = if (seUseUdp) "SoftEther UDP" else "SoftEther TCP"
                "$proto • Native"
            }
            lastMethod.contains("sstp") -> {
                val eng = if (sstpEngine == SstpEngineType.ALT_PURE_KOTLIN) "Alt" else "kittoku"
                "MS-SSTP • $eng"
            }
            lastMethod.contains("l2tp") -> {
                val eng = if (l2tpEngine == L2tpEngineType.BUILTIN_IPSEC) "Built-in" else "System"
                "L2TP/IPsec • $eng"
            }
            lastMethod.contains("wireguard") || lastMethod.contains("warp") -> "WireGuard"
            selectedProto.equals("OPENVPN_TCP", ignoreCase = true) -> {
                "OpenVPN TCP • ${if (ovpnEngine == OpenVpnEngineType.ALT_PURE_KOTLIN) "Alt" else "Native"}"
            }
            selectedProto.equals("OPENVPN_UDP", ignoreCase = true) -> {
                "OpenVPN UDP • ${if (ovpnEngine == OpenVpnEngineType.ALT_PURE_KOTLIN) "Alt" else "Native"}"
            }
            selectedProto.equals("SOFTETHER_TCP", ignoreCase = true) -> "SoftEther TCP • Native"
            selectedProto.equals("SOFTETHER_UDP", ignoreCase = true) -> "SoftEther UDP • Native"
            selectedProto.equals("MS_SSTP", ignoreCase = true) -> {
                "MS-SSTP • ${if (sstpEngine == SstpEngineType.ALT_PURE_KOTLIN) "Alt" else "kittoku"}"
            }
            selectedProto.equals("L2TP", ignoreCase = true) -> {
                "L2TP/IPsec • ${if (l2tpEngine == L2tpEngineType.BUILTIN_IPSEC) "Built-in" else "System"}"
            }
            else -> "OpenVPN"
        }
    }

    /**
     * Resolves flag emoji + server IP from the last selected VPN server.
     */
    private fun resolveServerInfoLine(context: Context): String {
        val dataUtil = runCatching { DataUtil(context.applicationContext) }.getOrNull()
        val conn = runCatching { dataUtil?.lastVPNConnection }.getOrNull()
        val cc = conn?.countryShort.orEmpty().trim().uppercase(Locale.ROOT)
        val ip = conn?.ip.orEmpty().trim()
        val flag = countryCodeToFlagEmoji(cc)
        return when {
            ip.isNotEmpty() && cc.isNotEmpty() -> "$flag  $ip"
            ip.isNotEmpty() -> "🌐  $ip"
            cc.isNotEmpty() -> "$flag  $cc"
            else -> "🌐  -"
        }
    }

    private fun countryCodeToFlagEmoji(code: String): String {
        if (code.length != 2 || !code[0].isLetter() || !code[1].isLetter()) {
            return "🌐"
        }
        val first = Character.codePointAt(code, 0) - 0x41 + 0x1F1E6
        val second = Character.codePointAt(code, 1) - 0x41 + 0x1F1E6
        return String(Character.toChars(first)) + String(Character.toChars(second))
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

    @JvmStatic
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
        val serverInfoLine = resolveServerInfoLine(context)
        val displayType = resolveDisplayConnectionType(context)

        val (titleText, minSubText, dotColor) = when (currentState) {
            UnifiedVpnState.CONNECTED -> Triple(
                "VPNGATEr • Terhubung",
                speedLine,
                Color.parseColor("#34D399")
            )
            UnifiedVpnState.PAUSED -> Triple(
                "VPNGATEr • Dijeda",
                "Tanpa VPN • ketuk Play untuk lanjut",
                Color.parseColor("#F59E0B")
            )
            UnifiedVpnState.RECONNECTING -> Triple(
                "VPNGATEr • Terputus",
                "Mencoba koneksi ulang... (#$reconnectAttempt)",
                Color.parseColor("#EF4444")
            )
            UnifiedVpnState.CONNECTING -> Triple(
                "VPNGATEr • Menghubungkan",
                statusNote.ifBlank { "Menyiapkan tunnel $displayType..." },
                Color.parseColor("#FBBF24")
            )
            UnifiedVpnState.DISCONNECTED -> Triple(
                "VPNGATEr • Siap",
                statusNote.ifBlank { "Tidak terhubung" },
                Color.parseColor("#94A3B8")
            )
        }

        val minGraph = renderTrafficBitmap(width = 480, height = 84)
        val maxGraph = renderTrafficBitmap(width = 480, height = 160)

        val minView = RemoteViews(context.packageName, R.layout.layout_notif_vpn_min).apply {
            setImageViewBitmap(R.id.imgNotifMinGraph, minGraph)
            setTextViewText(R.id.txtNotifMinTitle, titleText)
            setTextViewText(R.id.txtNotifMinType, displayType)
            setTextViewText(R.id.txtNotifMinSub, minSubText)
            setTextColor(R.id.txtNotifMinBadge, dotColor)
        }

        val maxView = RemoteViews(context.packageName, R.layout.layout_notif_vpn_max).apply {
            setImageViewBitmap(R.id.imgNotifMaxGraph, maxGraph)
            setTextViewText(R.id.txtNotifMaxTitle, titleText)
            setTextViewText(R.id.txtNotifMaxType, displayType)
            setTextViewText(
                R.id.txtNotifMaxSpeed,
                if (currentState == UnifiedVpnState.RECONNECTING) {
                    "Status: Mencoba koneksi ulang... (#$reconnectAttempt)"
                } else {
                    "Kecepatan: $speedLine"
                }
            )
            setTextViewText(R.id.txtNotifMaxData, dataLine)
            setTextViewText(R.id.txtNotifMaxServerInfo, serverInfoLine)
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

    private fun renderTrafficBitmap(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val rxSnap: FloatArray
        val txSnap: FloatArray
        synchronized(rxHistory) {
            rxSnap = rxHistory.toFloatArray()
            txSnap = txHistory.toFloatArray()
        }
        if (rxSnap.size < 2) return bitmap

        val maxVal = max(
            1024f,
            max(rxSnap.maxOrNull() ?: 0f, txSnap.maxOrNull() ?: 0f) * 1.25f
        )

        val padTop = height * 0.14f
        val usableH = height - padTop

        drawCurve(
            canvas = canvas,
            data = txSnap,
            maxVal = maxVal,
            w = width.toFloat(),
            baseY = height.toFloat(),
            usableH = usableH,
            lineColor = Color.parseColor("#8834D399"),
            fillTopColor = Color.parseColor("#4434D399")
        )

        drawCurve(
            canvas = canvas,
            data = rxSnap,
            maxVal = maxVal,
            w = width.toFloat(),
            baseY = height.toFloat(),
            usableH = usableH,
            lineColor = Color.parseColor("#AA22D3EE"),
            fillTopColor = Color.parseColor("#5522D3EE")
        )

        return bitmap
    }

    private fun drawCurve(
        canvas: Canvas,
        data: FloatArray,
        maxVal: Float,
        w: Float,
        baseY: Float,
        usableH: Float,
        lineColor: Int,
        fillTopColor: Int
    ) {
        val linePath = Path()
        val fillPath = Path()
        val stepX = w / (data.size - 1)

        for (i in data.indices) {
            val x = i * stepX
            val y = baseY - (data[i] / maxVal) * usableH
            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, baseY)
                fillPath.lineTo(x, y)
            } else {
                val prevX = (i - 1) * stepX
                val prevY = baseY - (data[i - 1] / maxVal) * usableH
                val midX = (prevX + x) / 2f
                linePath.cubicTo(midX, prevY, midX, y, x, y)
                fillPath.cubicTo(midX, prevY, midX, y, x, y)
            }
            if (i == data.lastIndex) {
                fillPath.lineTo(x, baseY)
                fillPath.close()
            }
        }

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = LinearGradient(
                0f, baseY - usableH, 0f, baseY,
                fillTopColor, Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
        }
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.6f
            color = lineColor
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)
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