package vn.unlimit.vpngate.utils

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Logger ringan in-memory untuk memantau event penting aplikasi:
 * - Pengambilan data server (API / Cache / DB)
 * - Status koneksi VPN (OpenVPN, SoftEther, MS-SSTP)
 * Tidak mencatat arus trafik/byte count agar log tetap bersih dan hemat memori.
 */
object AppLogger {

    enum class Level(val tag: String) {
        INFO("INFO"),
        SUCCESS("OK"),
        WARN("WARN"),
        ERROR("ERR")
    }

    data class LogEntry(
        val timestamp: Long,
        val level: Level,
        val source: String,
        val message: String
    ) {
        fun formattedTime(): String {
            return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestamp))
        }

        fun toPlainText(): String {
            return "[${formattedTime()}] [${level.tag}] [$source] $message"
        }
    }

    private const val MAX_LOGS = 300
    private val logs = CopyOnWriteArrayList<LogEntry>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun info(source: String, message: String) = add(Level.INFO, source, message)
    fun success(source: String, message: String) = add(Level.SUCCESS, source, message)
    fun warn(source: String, message: String) = add(Level.WARN, source, message)
    fun error(source: String, message: String) = add(Level.ERROR, source, message)

    private fun add(level: Level, source: String, message: String) {
        logs.add(0, LogEntry(System.currentTimeMillis(), level, source, message))
        while (logs.size > MAX_LOGS) {
            logs.removeAt(logs.lastIndex)
        }
        notifyListeners()
    }

    fun getAll(): List<LogEntry> = logs.toList()

    fun getAllAsText(): String {
        return logs.joinToString("\n") { it.toPlainText() }
    }

    fun clear() {
        logs.clear()
        notifyListeners()
    }

    fun addListener(listener: () -> Unit) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        listeners.forEach { listener ->
            try {
                listener.invoke()
            } catch (_: Exception) {
            }
        }
    }
}