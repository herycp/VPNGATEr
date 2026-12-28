package com.vpngater.app.utils

import com.vpngater.app.models.DohProvider
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder

/**
 * Resolver DNS over HTTPS (DoH) ringan tanpa dependensi tambahan.
 * Digunakan untuk:
 * 1) Meresolusi nama host pada profil IP/Host Filtering sebelum VPN dijalankan.
 * 2) Menguji latensi server DoH pilihan pengguna di Settings.
 */
object DohResolver {

    data class ResolvedAddresses(
        val ipv4: Set<String> = emptySet(),
        val ipv6: Set<String> = emptySet()
    )

    /**
     * Meresolusi domain menjadi alamat IPv4 & IPv6 melalui DoH (dengan fallback DNS sistem).
     */
    fun resolveHost(
        rawHost: String,
        provider: DohProvider,
        customDohUrl: String = ""
    ): ResolvedAddresses {
        val host = rawHost.trim().removePrefix("*.")
        if (host.isEmpty()) return ResolvedAddresses()

        val effectiveUrl = if (provider.id == DohProvider.CUSTOM_ID) {
            customDohUrl.trim().ifBlank { DohProvider.BUILT_IN.first().dohUrl }
        } else {
            provider.dohUrl
        }

        val ipv4 = linkedSetOf<String>()
        val ipv6 = linkedSetOf<String>()

        if (provider.supportsJsonApi && effectiveUrl.startsWith("https://")) {
            ipv4.addAll(queryDohJson(effectiveUrl, host, "A"))
            ipv6.addAll(queryDohJson(effectiveUrl, host, "AAAA"))
        }

        // Fallback otomatis ke resolver sistem jika penyedia hanya mendukung wireformat RFC8484.
        if (ipv4.isEmpty() && ipv6.isEmpty()) {
            try {
                InetAddress.getAllByName(host).forEach { addr ->
                    when (addr) {
                        is Inet4Address -> addr.hostAddress?.let { ipv4.add(it) }
                        is Inet6Address -> addr.hostAddress?.substringBefore("%")?.let { ipv6.add(it) }
                    }
                }
            } catch (e: Exception) {
                AppLogger.warn("DoH", "Gagal resolusi fallback untuk $host: ${e.message}")
            }
        }

        return ResolvedAddresses(ipv4 = ipv4, ipv6 = ipv6)
    }

    /**
     * Mengukur waktu respons server DoH (dalam milidetik) untuk pengujian di Settings.
     */
    fun measureLatencyMs(dohUrl: String): Long? {
        if (!dohUrl.startsWith("https://")) return null
        var conn: HttpURLConnection? = null
        return try {
            val started = System.currentTimeMillis()
            val probeUrl = "$dohUrl?name=example.com&type=A"
            conn = (URL(probeUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("Accept", "application/dns-json")
                setRequestProperty("User-Agent", "VPNGATEr-Android/1.0")
            }
            val code = conn.responseCode
            if (code in 200..499) {
                System.currentTimeMillis() - started
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun queryDohJson(dohUrl: String, host: String, recordType: String): Set<String> {
        var conn: HttpURLConnection? = null
        return try {
            val encodedHost = URLEncoder.encode(host, "UTF-8")
            val sep = if (dohUrl.contains("?")) "&" else "?"
            val requestUrl = "${dohUrl}${sep}name=$encodedHost&type=$recordType"
            conn = (URL(requestUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3500
                readTimeout = 3500
                setRequestProperty("Accept", "application/dns-json")
                setRequestProperty("User-Agent", "VPNGATEr-Android/1.0")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return emptySet()

            val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            val json = JSONObject(body)
            val answers = json.optJSONArray("Answer") ?: return emptySet()
            val expectedType = if (recordType == "A") 1 else 28
            val out = linkedSetOf<String>()
            for (i in 0 until answers.length()) {
                val obj = answers.optJSONObject(i) ?: continue
                if (obj.optInt("type") == expectedType) {
                    val data = obj.optString("data").trim()
                    if (data.isNotEmpty()) out.add(data)
                }
            }
            out
        } catch (_: Exception) {
            emptySet()
        } finally {
            conn?.disconnect()
        }
    }
}