package com.vpngater.app.engine

import android.content.Context
import android.util.Base64
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Compatibility layer for DualEngineAdapters.kt, DualEngineDialogs.kt, and WireGuardStoreList.kt
 * after replacing the legacy WireGuardWarpEngine.kt with the pure Kotlin implementation.
 */
data class WgConfig(
    var name: String = "",
    var privateKey: String = "",
    var addresses: MutableList<String> = mutableListOf(),
    var dns: MutableList<String> = mutableListOf(),
    var mtu: Int = 0, // 0 = automatic (1280, safe for mobile & WARP)
    var publicKey: String = "",
    var presharedKey: String = "",
    var endpoint: String = "",
    var allowedIps: MutableList<String> = mutableListOf("0.0.0.0/0", "::/0"),
    var keepalive: Int = 25,
    var reserved: ByteArray? = null, // 3 bytes client_id for Cloudflare WARP
    // AmneziaWG parameters
    var jc: Int = 0,
    var jmin: Int = 0,
    var jmax: Int = 0,
    var s1: Int = 0,
    var s2: Int = 0,
    var h1: Long = 0L,
    var h2: Long = 0L,
    var h3: Long = 0L,
    var h4: Long = 0L,
    var i: Array<String?> = arrayOfNulls(5),
    // Hiddify-style noise parameters
    var noiseMode: String = "",
    var noiseCount: String = "",
    var noiseSize: String = "",
    var noiseDelay: String = ""
) {
    val effectiveMtu: Int get() = if (mtu in 576..1500) mtu else 1280
    val isAmnezia: Boolean
        get() = jc > 0 || s1 > 0 || s2 > 0 || h1 != 0L || h2 != 0L || h3 != 0L || h4 != 0L || i.any { !it.isNullOrBlank() }
    val hasNoise: Boolean get() = noiseMode.isNotBlank() || noiseCount.isNotBlank()

    fun effectiveDnsList(): List<String> {
        if (dns.isNotEmpty()) return dns.toList()
        return if (addresses.any { it.contains(":") }) {
            listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111")
        } else {
            listOf("1.1.1.1", "1.0.0.1")
        }
    }

    fun validate(): String? {
        if (privateKey.isBlank()) return "PrivateKey kosong"
        if (publicKey.isBlank()) return "PublicKey peer kosong"
        if (endpoint.isBlank() || splitEndpoint(endpoint) == null) return "Format Endpoint tidak valid"
        if (addresses.isEmpty()) return "Address antarmuka kosong"
        return null
    }

    fun toWgQuickString(): String {
        val sb = StringBuilder()
        sb.appendLine("[Interface]")
        sb.appendLine("PrivateKey = $privateKey")
        if (addresses.isNotEmpty()) sb.appendLine("Address = ${addresses.joinToString(", ")}")
        if (dns.isNotEmpty()) sb.appendLine("DNS = ${dns.joinToString(", ")}")
        if (mtu > 0) sb.appendLine("MTU = $mtu")
        if (jc > 0) sb.appendLine("Jc = $jc")
        if (jmin > 0) sb.appendLine("Jmin = $jmin")
        if (jmax > 0) sb.appendLine("Jmax = $jmax")
        if (s1 > 0) sb.appendLine("S1 = $s1")
        if (s2 > 0) sb.appendLine("S2 = $s2")
        if (h1 != 0L) sb.appendLine("H1 = $h1")
        if (h2 != 0L) sb.appendLine("H2 = $h2")
        if (h3 != 0L) sb.appendLine("H3 = $h3")
        if (h4 != 0L) sb.appendLine("H4 = $h4")
        i.forEachIndexed { idx, value -> if (!value.isNullOrBlank()) sb.appendLine("I${idx + 1} = $value") }
        sb.appendLine()
        sb.appendLine("[Peer]")
        sb.appendLine("PublicKey = $publicKey")
        if (presharedKey.isNotBlank()) sb.appendLine("PresharedKey = $presharedKey")
        sb.appendLine("Endpoint = $endpoint")
        if (allowedIps.isNotEmpty()) sb.appendLine("AllowedIPs = ${allowedIps.joinToString(", ")}")
        if (keepalive > 0) sb.appendLine("PersistentKeepalive = $keepalive")
        return sb.toString()
    }

    companion object {
        fun splitEndpoint(ep: String): Pair<String, Int>? {
            val s = ep.trim()
            if (s.startsWith("[")) {
                val close = s.indexOf(']')
                if (close < 0) return null
                val host = s.substring(1, close)
                val port = s.substring(close + 1).removePrefix(":").toIntOrNull() ?: return null
                return host to port
            }
            val idx = s.lastIndexOf(':')
            if (idx <= 0) return null
            val host = s.substring(0, idx).trim()
            val port = s.substring(idx + 1).trim().toIntOrNull() ?: return null
            return if (port in 1..65535) host to port else null
        }

        fun parseReserved(raw: String?): ByteArray? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split(',').mapNotNull { it.trim().toIntOrNull() }
            if (parts.size == 3 && parts.all { it in 0..255 }) {
                return byteArrayOf(parts[0].toByte(), parts[1].toByte(), parts[2].toByte())
            }
            return try {
                val decoded = Base64.decode(raw.trim(), Base64.DEFAULT)
                if (decoded.size == 3) decoded else null
            } catch (_: Exception) {
                null
            }
        }

        /** Supports both wg-quick .conf files and wireguard:// share links. */
        fun parseAuto(input: String): WgConfig {
            val trimmed = input.trim()
            return if (trimmed.startsWith("wireguard://", ignoreCase = true)) {
                parseUri(trimmed)
            } else {
                parseConf(trimmed)
            }
        }

        fun parseConf(confText: String): WgConfig {
            val cfg = WgConfig()
            var section = ""
            for (rawLine in confText.lines()) {
                val line = rawLine.substringBefore('#').trim()
                if (line.isEmpty()) continue
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.lowercase()
                    continue
                }
                val eq = line.indexOf('=')
                if (eq < 0) continue
                val key = line.substring(0, eq).trim().lowercase()
                val value = line.substring(eq + 1).trim()
                when (section) {
                    "[interface]" -> when (key) {
                        "privatekey" -> cfg.privateKey = value
                        "address" -> cfg.addresses = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                        "dns" -> cfg.dns = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                        "mtu" -> cfg.mtu = value.toIntOrNull() ?: 0
                        "jc" -> cfg.jc = value.toIntOrNull() ?: 0
                        "jmin" -> cfg.jmin = value.toIntOrNull() ?: 0
                        "jmax" -> cfg.jmax = value.toIntOrNull() ?: 0
                        "s1" -> cfg.s1 = value.toIntOrNull() ?: 0
                        "s2" -> cfg.s2 = value.toIntOrNull() ?: 0
                        "h1" -> cfg.h1 = value.toLongOrNull() ?: 0L
                        "h2" -> cfg.h2 = value.toLongOrNull() ?: 0L
                        "h3" -> cfg.h3 = value.toLongOrNull() ?: 0L
                        "h4" -> cfg.h4 = value.toLongOrNull() ?: 0L
                        "i1" -> cfg.i[0] = value
                        "i2" -> cfg.i[1] = value
                        "i3" -> cfg.i[2] = value
                        "i4" -> cfg.i[3] = value
                        "i5" -> cfg.i[4] = value
                    }
                    "[peer]" -> when (key) {
                        "publickey" -> cfg.publicKey = value
                        "presharedkey" -> cfg.presharedKey = value
                        "endpoint" -> cfg.endpoint = value
                        "allowedips" -> cfg.allowedIps = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                        "persistentkeepalive" -> cfg.keepalive = value.toIntOrNull() ?: 0
                        "reserved" -> cfg.reserved = parseReserved(value)
                    }
                }
            }
            return cfg
        }

        fun parseUri(uriStr: String): WgConfig {
            val cfg = WgConfig()
            val body = uriStr.substringAfter("://")
            val hashIdx = body.indexOf('#')
            val withoutFrag = if (hashIdx >= 0) {
                cfg.name = URLDecoder.decode(body.substring(hashIdx + 1), "UTF-8")
                body.substring(0, hashIdx)
            } else {
                body
            }

            val qIdx = withoutFrag.indexOf('?')
            val authAndHost = if (qIdx >= 0) withoutFrag.substring(0, qIdx) else withoutFrag
            val query = if (qIdx >= 0) withoutFrag.substring(qIdx + 1) else ""

            val atIdx = authAndHost.indexOf('@')
            if (atIdx >= 0) {
                cfg.privateKey = URLDecoder.decode(authAndHost.substring(0, atIdx), "UTF-8")
                cfg.endpoint = authAndHost.substring(atIdx + 1)
            }

            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq < 0) continue
                val k = pair.substring(0, eq).lowercase()
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                when (k) {
                    "publickey" -> cfg.publicKey = v
                    "presharedkey" -> cfg.presharedKey = v
                    "address" -> cfg.addresses = v.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                    "dns" -> cfg.dns = v.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                    "mtu" -> cfg.mtu = v.toIntOrNull() ?: 0
                    "reserved" -> cfg.reserved = parseReserved(v)
                    "keepalive" -> cfg.keepalive = v.toIntOrNull() ?: 0
                    "wnoise" -> cfg.noiseMode = v
                    "wnoisecount" -> cfg.noiseCount = v
                    "wnoisesize" -> cfg.noiseSize = v
                    "wnoisedelay" -> cfg.noiseDelay = v
                    "jc" -> cfg.jc = v.toIntOrNull() ?: 0
                    "jmin" -> cfg.jmin = v.toIntOrNull() ?: 0
                    "jmax" -> cfg.jmax = v.toIntOrNull() ?: 0
                    "s1" -> cfg.s1 = v.toIntOrNull() ?: 0
                    "s2" -> cfg.s2 = v.toIntOrNull() ?: 0
                }
            }
            return cfg
        }

        fun toUri(cfg: WgConfig): String {
            val params = mutableListOf<String>()
            params += "publickey=${URLEncoder.encode(cfg.publicKey, "UTF-8")}"
            if (cfg.presharedKey.isNotBlank()) params += "presharedkey=${URLEncoder.encode(cfg.presharedKey, "UTF-8")}"
            if (cfg.addresses.isNotEmpty()) params += "address=${URLEncoder.encode(cfg.addresses.joinToString(","), "UTF-8")}"
            if (cfg.mtu > 0) params += "mtu=${cfg.mtu}"
            cfg.reserved?.let { r -> params += "reserved=${r.joinToString(",") { (it.toInt() and 0xFF).toString() }}" }
            if (cfg.noiseMode.isNotBlank()) params += "wnoise=${URLEncoder.encode(cfg.noiseMode, "UTF-8")}"
            val frag = if (cfg.name.isNotBlank()) "#${URLEncoder.encode(cfg.name, "UTF-8")}" else ""
            return "wireguard://${URLEncoder.encode(cfg.privateKey, "UTF-8")}@${cfg.endpoint}?${params.joinToString("&")}$frag"
        }
    }
}

/** Cloudflare WARP UDP endpoint scanner. */
object WarpEndpointScanner {
    val DEFAULT_ENDPOINTS = listOf(
        "162.159.192.1:2408",
        "162.159.192.10:1701",
        "162.159.193.5:500",
        "162.159.193.10:4500",
        "162.159.195.1:2408",
        "188.114.96.1:2408",
        "188.114.97.1:1701",
        "188.114.98.1:4500",
        "188.114.99.1:500"
    )

    data class ScanResult(val endpoint: String, val rttMs: Int)

    fun scanFastest(
        candidates: List<String> = DEFAULT_ENDPOINTS,
        timeoutMs: Int = 1200,
        protector: SocketProtector = SocketProtector.NONE,
        handshakeProbe: ((InetSocketAddress) -> Int)? = null
    ): List<ScanResult> {
        val results = mutableListOf<ScanResult>()
        for (epStr in candidates) {
            val (host, port) = WgConfig.splitEndpoint(epStr) ?: continue
            val addr = try {
                InetAddress.getAllByName(host).firstOrNull { it is Inet4Address } ?: continue
            } catch (_: Exception) {
                continue
            }
            val sockAddr = InetSocketAddress(addr, port)
            val rtt = try {
                if (handshakeProbe != null) {
                    handshakeProbe(sockAddr)
                } else {
                    measureUdpReachability(sockAddr, timeoutMs, protector)
                }
            } catch (_: Exception) {
                -1
            }
            if (rtt > 0) results += ScanResult(epStr, rtt)
        }
        return results.sortedBy { it.rttMs }
    }

    private fun measureUdpReachability(ep: InetSocketAddress, timeoutMs: Int, protector: SocketProtector): Int {
        return DatagramSocket().use { s ->
            protector.protect(s)
            s.soTimeout = timeoutMs
            s.connect(ep)
            val start = System.nanoTime()
            val probe = ByteArray(32)
            s.send(DatagramPacket(probe, probe.size))
            try {
                val buf = ByteArray(128)
                s.receive(DatagramPacket(buf, buf.size))
                maxOf(1, ((System.nanoTime() - start) / 1_000_000L).toInt())
            } catch (_: SocketTimeoutException) {
                timeoutMs
            }
        }
    }
}

/** Contract used by DualEngineAdapters.kt to attach a WireGuard backend. */
interface WireGuardBackend {
    fun buildTunnel(
        cfg: WgConfig,
        endpointOverride: InetSocketAddress?,
        customDns: List<InetAddress>?,
        log: VpnLogger,
        protector: SocketProtector
    ): IpTunnel
}

object CloudflareWarpRoutingHelper {
    fun applyCloudflareDefaults(ctx: Context, cfg: WgConfig): WgConfig {
        val mode = EnginePrefs.getCloudflareMode(ctx)
        val override = EnginePrefs.getWarpEndpointOverride(ctx)
        if (override.isNotBlank()) cfg.endpoint = override
        if (cfg.dns.isEmpty()) cfg.dns = cfg.effectiveDnsList().toMutableList()
        if (cfg.mtu == 0) cfg.mtu = 1280
        if (mode == CloudflareMode.WARP_ANTI_FILTER && !cfg.hasNoise && !cfg.isAmnezia) {
            cfg.noiseMode = "m4"
            cfg.noiseCount = "4"
            cfg.noiseSize = "40-100"
            cfg.noiseDelay = "1-5"
        }
        return cfg
    }
}