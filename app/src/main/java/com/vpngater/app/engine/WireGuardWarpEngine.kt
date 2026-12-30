package com.vpngater.app.engine

import android.content.Context
import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// ============================================================================
// Pure Kotlin WireGuard Engine (Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s)
// Mendukung:
// - Standard WireGuard (minSdk 24+)
// - Cloudflare WARP 3-byte reserved (client_id) + auto-fallback polos (0,0,0)
// - Hiddify/Anon anti-DPI noise + auto-fallback tanpa noise
// - AmneziaWG (Jc/Jmin/Jmax, S1/S2, H1-H4)
// - CookieReply (Type 3) & XChaCha20-Poly1305
// - PersistentKeepalive, rekey otomatis, replay window, dan pemotongan padding IP
// ============================================================================

data class WgProfile(
    var name: String = "",
    var privateKey: String = "",
    var addresses: MutableList<String> = mutableListOf(),
    var dns: MutableList<String> = mutableListOf(),
    var mtu: Int = DEFAULT_MTU,
    var listenPort: Int = 0,
    var publicKey: String = "",
    var presharedKey: String = "",
    var endpoint: String = "",
    var allowedIps: MutableList<String> = mutableListOf("0.0.0.0/0", "::/0"),
    var keepalive: Int = 0,
    var reserved: ByteArray? = null,
    // AmneziaWG
    var jc: Int = 0,
    var jmin: Int = 0,
    var jmax: Int = 0,
    var s1: Int = 0,
    var s2: Int = 0,
    var h1: Long = 0L,
    var h2: Long = 0L,
    var h3: Long = 0L,
    var h4: Long = 0L,
    var junkI: Array<String?> = arrayOfNulls(5),
    // Hiddify / Anon noise
    var noiseMode: String = "",
    var noiseCount: String = "",
    var noiseDelay: String = "",
    var noiseSize: String = ""
) {
    val effectiveMtu: Int get() = if (mtu in 576..9000) mtu else DEFAULT_MTU
    val host: String get() = WgUriParser.splitEndpoint(endpoint).first
    val port: Int get() = WgUriParser.splitEndpoint(endpoint).second
    val isAmnezia: Boolean get() = s1 > 0 || s2 > 0 || (h1 or h2 or h3 or h4) != 0L
    val hasNoise: Boolean get() = noiseMode.isNotBlank() && noiseMode.lowercase() != "none"
    val hasIpv6Address: Boolean get() = addresses.any { it.contains(':') }
    val dedupKey: String get() = "${publicKey.trim()}|${endpoint.trim().lowercase()}|${privateKey.trim()}"

    val reservedLabel: String
        get() = reserved?.joinToString(",") { (it.toInt() and 0xFF).toString() }.orEmpty()

    fun primaryIpv4(): Inet4Address? {
        for (cidr in addresses) {
            val ipText = cidr.substringBefore('/').trim()
            val addr = WgUriParser.parseIpLiteral(ipText)
            if (addr is Inet4Address) return addr
        }
        return null
    }

    fun primaryIpv6(): Inet6Address? {
        for (cidr in addresses) {
            val ipText = cidr.substringBefore('/').trim()
            val addr = WgUriParser.parseIpLiteral(ipText)
            if (addr is Inet6Address) return addr
        }
        return null
    }

    fun validate(): String? {
        if (!WgUriParser.isValidKey(privateKey)) return "PrivateKey tidak valid (harus 32 byte Base64)."
        if (!WgUriParser.isValidKey(publicKey)) return "PublicKey peer tidak valid (harus 32 byte Base64)."
        if (presharedKey.isNotEmpty() && !WgUriParser.isValidKey(presharedKey)) return "PresharedKey tidak valid."
        val (h, p) = WgUriParser.splitEndpoint(endpoint)
        if (h.isBlank() || p !in 1..65535) return "Endpoint harus format host:port."
        if (addresses.isEmpty()) return "Minimal satu alamat Address diperlukan (contoh 172.16.0.2/32)."
        if (reserved != null && reserved!!.size != 3) return "Reserved harus berisi tepat 3 byte (0..255)."
        return null
    }

    fun toWgQuickConf(includeExtras: Boolean = true): String {
        val sb = StringBuilder()
        if (name.isNotBlank()) sb.append("# Name = ").append(name.trim()).append('\n')
        sb.append("[Interface]\n")
        sb.append("PrivateKey = ").append(privateKey.trim()).append('\n')
        if (addresses.isNotEmpty()) sb.append("Address = ").append(addresses.joinToString(", ")).append('\n')
        if (dns.isNotEmpty()) sb.append("DNS = ").append(dns.joinToString(", ")).append('\n')
        if (mtu > 0) sb.append("MTU = ").append(mtu).append('\n')
        if (listenPort > 0) sb.append("ListenPort = ").append(listenPort).append('\n')
        if (includeExtras) {
            if (jc > 0) sb.append("Jc = $jc\nJmin = $jmin\nJmax = $jmax\n")
            if (s1 > 0) sb.append("S1 = $s1\n")
            if (s2 > 0) sb.append("S2 = $s2\n")
            if ((h1 or h2 or h3 or h4) != 0L) {
                sb.append("H1 = $h1\nH2 = $h2\nH3 = $h3\nH4 = $h4\n")
            }
            for (idx in 0 until 5) {
                val item = junkI[idx]
                if (!item.isNullOrBlank()) sb.append("I${idx + 1} = $item\n")
            }
            if (noiseMode.isNotBlank()) sb.append("Noise = ").append(noiseMode).append('\n')
            if (noiseCount.isNotBlank()) sb.append("NoiseCount = ").append(noiseCount).append('\n')
            if (noiseSize.isNotBlank()) sb.append("NoiseSize = ").append(noiseSize).append('\n')
            if (noiseDelay.isNotBlank()) sb.append("NoiseDelay = ").append(noiseDelay).append('\n')
        }
        sb.append("\n[Peer]\n")
        sb.append("PublicKey = ").append(publicKey.trim()).append('\n')
        if (presharedKey.isNotBlank()) sb.append("PresharedKey = ").append(presharedKey.trim()).append('\n')
        val allowed = if (allowedIps.isNotEmpty()) allowedIps else listOf("0.0.0.0/0", "::/0")
        sb.append("AllowedIPs = ").append(allowed.joinToString(", ")).append('\n')
        sb.append("Endpoint = ").append(endpoint.trim()).append('\n')
        if (keepalive > 0) sb.append("PersistentKeepalive = ").append(keepalive).append('\n')
        if (includeExtras && reserved != null) {
            sb.append("Reserved = ").append(reservedLabel).append('\n')
        }
        return sb.toString()
    }

    fun toShareUri(): String {
        val params = mutableListOf<String>()
        if (addresses.isNotEmpty()) params += "address=${enc(addresses.joinToString(","))}"
        if (reserved != null) params += "reserved=${enc(reservedLabel)}"
        params += "publickey=${enc(publicKey.trim())}"
        if (presharedKey.isNotBlank()) params += "presharedkey=${enc(presharedKey.trim())}"
        if (dns.isNotEmpty()) params += "dns=${enc(dns.joinToString(","))}"
        if (mtu > 0) params += "mtu=$mtu"
        if (keepalive > 0) params += "keepalive=$keepalive"
        if (listenPort > 0) params += "listenport=$listenPort"
        val allowedSorted = allowedIps.sorted()
        if (allowedSorted.isNotEmpty() && allowedSorted != listOf("0.0.0.0/0", "::/0")) {
            params += "allowedips=${enc(allowedIps.joinToString(","))}"
        }
        if (noiseMode.isNotBlank()) params += "wnoise=${enc(noiseMode)}"
        if (noiseCount.isNotBlank()) params += "wnoisecount=${enc(noiseCount)}"
        if (noiseDelay.isNotBlank()) params += "wnoisedelay=${enc(noiseDelay)}"
        if (noiseSize.isNotBlank()) params += "wpayloadsize=${enc(noiseSize)}"
        if (jc > 0) {
            params += "jc=$jc"
            params += "jmin=$jmin"
            params += "jmax=$jmax"
        }
        if (s1 > 0) params += "s1=$s1"
        if (s2 > 0) params += "s2=$s2"
        if ((h1 or h2 or h3 or h4) != 0L) {
            params += "h1=$h1"; params += "h2=$h2"; params += "h3=$h3"; params += "h4=$h4"
        }
        for (idx in 0 until 5) {
            val item = junkI[idx]
            if (!item.isNullOrBlank()) params += "i${idx + 1}=${enc(item)}"
        }
        val frag = if (name.isNotBlank()) "#${enc(name.trim())}" else ""
        return "wireguard://${enc(privateKey.trim())}@${endpoint.trim()}?${params.joinToString("&")}$frag"
    }

    fun extrasToJson(): String = JSONObject().apply {
        put("reserved", reservedLabel)
        put("noiseMode", noiseMode)
        put("noiseCount", noiseCount)
        put("noiseDelay", noiseDelay)
        put("noiseSize", noiseSize)
        put("keepalive", keepalive)
        put("mtu", mtu)
        put("listenPort", listenPort)
        put("jc", jc)
        put("jmin", jmin)
        put("jmax", jmax)
        put("s1", s1)
        put("s2", s2)
        put("h1", h1)
        put("h2", h2)
        put("h3", h3)
        put("h4", h4)
    }.toString()

    fun mergeExtrasFromJson(jsonText: String?) {
        if (jsonText.isNullOrBlank()) return
        runCatching {
            val o = JSONObject(jsonText)
            if (reserved == null) {
                val r = o.optString("reserved", "")
                if (r.isNotBlank()) reserved = WgUriParser.parseReserved(r)
            }
            if (noiseMode.isBlank()) noiseMode = o.optString("noiseMode", "")
            if (noiseCount.isBlank()) noiseCount = o.optString("noiseCount", "")
            if (noiseDelay.isBlank()) noiseDelay = o.optString("noiseDelay", "")
            if (noiseSize.isBlank()) noiseSize = o.optString("noiseSize", "")
            if (keepalive <= 0) keepalive = o.optInt("keepalive", 0)
            if (mtu <= 0) mtu = o.optInt("mtu", DEFAULT_MTU)
            if (listenPort <= 0) listenPort = o.optInt("listenPort", 0)
            if (jc <= 0) jc = o.optInt("jc", 0)
            if (jmin <= 0) jmin = o.optInt("jmin", 0)
            if (jmax <= 0) jmax = o.optInt("jmax", 0)
            if (s1 <= 0) s1 = o.optInt("s1", 0)
            if (s2 <= 0) s2 = o.optInt("s2", 0)
            if ((h1 or h2 or h3 or h4) == 0L) {
                h1 = o.optLong("h1", 0L)
                h2 = o.optLong("h2", 0L)
                h3 = o.optLong("h3", 0L)
                h4 = o.optLong("h4", 0L)
            }
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    companion object {
        const val DEFAULT_MTU = 1280
        const val WARP_PUBLIC_KEY = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="
    }
}

/** Penyimpan metadata ekstra (reserved/wnoise/AmneziaWG) agar tetap utuh walau WireGuardStore hanya simpan .conf polos. */
object WgExtraStore {
    private const val PREF_NAME = "wg_extra_metadata"

    fun save(ctx: Context, profile: WgProfile) {
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(profile.dedupKey, profile.extrasToJson())
            .apply()
    }

    fun applyIfPresent(ctx: Context, profile: WgProfile): WgProfile {
        val raw = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(profile.dedupKey, null)
        profile.mergeExtrasFromJson(raw)
        return profile
    }
}

object WgUriParser {
    private val LINK_RX = Regex("""(?:wireguard|wg)://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
    private val GLUED_RX = Regex("(?<=\\S)(?=(?:wireguard|wg)://)", RegexOption.IGNORE_CASE)
    private val IFACE_RX = Regex("""(?=^\s*\[Interface])""", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))
    private val NAME_RX = Regex("""^\s*#\s*Name\s*=""", RegexOption.IGNORE_CASE)

    fun isValidKey(key: String?): Boolean = try {
        decodeBase64(key.orEmpty().trim()).size == 32
    } catch (_: Exception) {
        false
    }

    fun decodeKey(key: String): ByteArray {
        val bytes = decodeBase64(key.trim())
        if (bytes.size != 32) throw IllegalArgumentException("Kunci WireGuard harus 32 byte.")
        return bytes
    }

    fun decodeBase64(s: String): ByteArray {
        val cleaned = s.trim().replace("\n", "").replace("\r", "")
        val padded = when (cleaned.length % 4) {
            2 -> "$cleaned=="
            3 -> "$cleaned="
            else -> cleaned
        }
        return Base64.decode(padded, Base64.DEFAULT)
    }

    fun encodeBase64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)

    fun splitEndpoint(epRaw: String?): Pair<String, Int> {
        val ep = epRaw.orEmpty().trim()
        if (ep.startsWith("[")) {
            val end = ep.indexOf(']')
            if (end > 0) {
                val host = ep.substring(1, end)
                val port = ep.substring(end + 1).trimStart(':').toIntOrNull() ?: 51820
                return host to port
            }
        }
        val colon = ep.lastIndexOf(':')
        if (colon > 0 && ep.indexOf(':') == colon) {
            ep.substring(colon + 1).toIntOrNull()?.let { return ep.substring(0, colon) to it }
        }
        return ep to 51820
    }

    fun parseIpLiteral(raw: String): InetAddress? {
        val s = raw.trim().removePrefix("[").removeSuffix("]")
        val isV4 = Regex("""^(\d{1,3}\.){3}\d{1,3}$""").matches(s) &&
            s.split('.').all { (it.toIntOrNull() ?: -1) in 0..255 }
        val isV6 = s.contains(':') && s.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        return if (isV4 || isV6) runCatching { InetAddress.getByName(s) }.getOrNull() else null
    }

    fun parseReserved(raw: String): ByteArray? {
        val v = urlDecode(raw.trim())
        if (v.isEmpty()) return null
        val parts = v.split(',', ' ', '-', ';').filter { it.isNotEmpty() }
        if (parts.size == 3 && parts.all { (it.toIntOrNull() ?: -1) in 0..255 }) {
            val b = ByteArray(3) { parts[it].toInt().toByte() }
            return if (b.all { it == 0.toByte() }) null else b
        }
        runCatching {
            val b = decodeBase64(v)
            if (b.size == 3) return if (b.all { it == 0.toByte() }) null else b
        }
        return null
    }

    fun parseMany(textRaw: String?, errors: MutableList<String>? = null): List<WgProfile> {
        val result = mutableListOf<WgProfile>()
        val text = textRaw.orEmpty().trim()
        if (text.isEmpty()) return result

        if (text.contains("[Interface]", ignoreCase = true)) {
            var carry = ""
            for (block in IFACE_RX.split(text)) {
                if (!block.contains("[Interface]", ignoreCase = true)) {
                    carry = block
                    continue
                }
                val nameLine = carry.lineSequence().lastOrNull { NAME_RX.containsMatchIn(it) }.orEmpty()
                carry = ""
                try {
                    result += parseConf("$nameLine\n$block")
                } catch (e: Exception) {
                    errors?.add(e.message ?: "Error parse .conf")
                }
            }
            return result
        }

        var body = text
        if (!LINK_RX.containsMatchIn(body)) {
            runCatching {
                val decoded = String(decodeBase64(body), Charsets.UTF_8)
                if (LINK_RX.containsMatchIn(decoded) || decoded.contains("[Interface]", ignoreCase = true)) {
                    return parseMany(decoded, errors)
                }
            }
        }
        body = GLUED_RX.replace(body, "\n")
        for (m in LINK_RX.findAll(body)) {
            try {
                result += parseLink(m.value)
            } catch (e: Exception) {
                errors?.add(e.message ?: "Error parse link")
            }
        }
        return result
    }

    fun parseAuto(text: String): WgProfile {
        val t = text.trim()
        return if (t.startsWith("wireguard://", true) || t.startsWith("wg://", true)) {
            parseLink(t)
        } else {
            parseConf(t)
        }
    }

    fun parseConf(text: String): WgProfile {
        val p = WgProfile(allowedIps = mutableListOf())
        var section = ""
        var peerSeen = false
        for (rawLine in text.lineSequence()) {
            var line = rawLine.trim()
            if (line.startsWith("#") && line.contains('=') &&
                line.trimStart('#', ' ').startsWith("Name", ignoreCase = true)
            ) {
                p.name = line.substringAfter('=').trim()
                continue
            }
            val hash = line.indexOf('#')
            if (hash >= 0) line = line.substring(0, hash).trim()
            if (line.isEmpty()) continue
            if (line.startsWith("[")) {
                section = line.trim('[', ']').trim().lowercase()
                if (section == "peer") {
                    if (peerSeen) section = "skip"
                    peerSeen = true
                }
                continue
            }
            val eq = line.indexOf('=')
            if (eq < 0) continue
            val k = line.substring(0, eq).trim().lowercase()
            val v = line.substring(eq + 1).trim()
            if (section == "interface") {
                when (k) {
                    "privatekey" -> p.privateKey = v
                    "address" -> p.addresses.addAll(splitList(v).map(::withPrefix))
                    "dns" -> p.dns.addAll(splitList(v))
                    "mtu" -> p.mtu = v.toIntOrNull() ?: WgProfile.DEFAULT_MTU
                    "listenport" -> p.listenPort = v.toIntOrNull() ?: 0
                    else -> applyCommon(p, k, v)
                }
            } else if (section == "peer") {
                when (k) {
                    "publickey" -> p.publicKey = v
                    "presharedkey" -> p.presharedKey = v
                    "endpoint" -> p.endpoint = v
                    "allowedips" -> p.allowedIps.addAll(splitList(v).map(::withPrefix))
                    "persistentkeepalive" -> p.keepalive = v.toIntOrNull() ?: 0
                    "reserved" -> p.reserved = parseReserved(v)
                }
            }
        }
        if (p.allowedIps.isEmpty()) p.allowedIps = mutableListOf("0.0.0.0/0", "::/0")
        if (p.addresses.isEmpty()) p.addresses.add("172.16.0.2/32")
        if (p.privateKey.isBlank() || p.publicKey.isBlank()) {
            throw IllegalArgumentException("File .conf tidak memiliki PrivateKey/PublicKey.")
        }
        if (p.name.isBlank()) p.name = defaultName(p)
        return p
    }

    fun parseLink(link: String): WgProfile {
        var s = link.trim()
        val schemeEnd = s.indexOf("://")
        if (schemeEnd < 0) throw IllegalArgumentException("Bukan link wireguard:// valid")
        s = s.substring(schemeEnd + 3)
        var name = ""
        val frag = s.indexOf('#')
        if (frag >= 0) {
            name = urlDecode(s.substring(frag + 1)).trim()
            s = s.substring(0, frag)
        }
        var query = ""
        val q = s.indexOf('?')
        if (q >= 0) {
            query = s.substring(q + 1)
            s = s.substring(0, q)
        }
        s = s.trimEnd('/')
        val p = WgProfile(allowedIps = mutableListOf())
        val at = s.lastIndexOf('@')
        if (at >= 0) {
            p.privateKey = urlDecode(s.substring(0, at))
            s = s.substring(at + 1)
        }
        p.endpoint = urlDecode(s)
        for (kv in query.split('&').filter { it.isNotEmpty() }) {
            val eq = kv.indexOf('=')
            val k = (if (eq < 0) kv else kv.substring(0, eq)).lowercase().replace('-', '_')
            val v = if (eq < 0) "" else urlDecode(kv.substring(eq + 1))
            when (k) {
                "publickey", "public_key", "peer_public_key", "pubkey", "peerpublickey" -> p.publicKey = v
                "privatekey", "private_key", "secretkey", "secret_key" -> p.privateKey = v
                "presharedkey", "pre_shared_key", "preshared_key", "psk" -> p.presharedKey = v
                "address", "addresses", "ip", "local_address", "localaddress" -> p.addresses.addAll(splitList(v).map(::withPrefix))
                "dns" -> p.dns.addAll(splitList(v))
                "mtu" -> p.mtu = v.toIntOrNull() ?: WgProfile.DEFAULT_MTU
                "listenport", "listen_port" -> p.listenPort = v.toIntOrNull() ?: 0
                "allowedips", "allowed_ips" -> p.allowedIps.addAll(splitList(v).map(::withPrefix))
                "keepalive", "persistentkeepalive", "persistent_keepalive" -> p.keepalive = v.toIntOrNull() ?: 0
                else -> applyCommon(p, k, v)
            }
        }
        if (p.allowedIps.isEmpty()) p.allowedIps = mutableListOf("0.0.0.0/0", "::/0")
        if (p.addresses.isEmpty()) p.addresses.add("172.16.0.2/32")
        if (!isValidKey(p.privateKey)) throw IllegalArgumentException("PrivateKey tidak valid di link")
        if (!isValidKey(p.publicKey)) throw IllegalArgumentException("PublicKey tidak valid di link")
        p.name = name.ifBlank { defaultName(p) }
        return p
    }

    private fun applyCommon(p: WgProfile, k: String, v: String) {
        when (k) {
            "jc" -> p.jc = v.toIntOrNull() ?: 0
            "jmin" -> p.jmin = v.toIntOrNull() ?: 0
            "jmax" -> p.jmax = v.toIntOrNull() ?: 0
            "s1" -> p.s1 = v.toIntOrNull() ?: 0
            "s2" -> p.s2 = v.toIntOrNull() ?: 0
            "h1" -> p.h1 = parseH(v)
            "h2" -> p.h2 = parseH(v)
            "h3" -> p.h3 = parseH(v)
            "h4" -> p.h4 = parseH(v)
            "i1", "i2", "i3", "i4", "i5" -> p.junkI[k[1] - '1'] = v
            "reserved" -> p.reserved = parseReserved(v)
            "noise", "wnoise" -> p.noiseMode = v
            "noisecount", "wnoisecount" -> p.noiseCount = v
            "noisesize", "wpayloadsize" -> p.noiseSize = v
            "noisedelay", "wnoisedelay" -> p.noiseDelay = v
        }
    }

    private fun parseH(v: String): Long = v.trim().substringBefore('-').toLongOrNull()?.takeIf { it in 0L..0xFFFFFFFFL } ?: 0L
    private fun splitList(v: String): List<String> = v.split(',', ' ', ';', '\t').map { it.trim() }.filter { it.isNotEmpty() }
    private fun withPrefix(raw: String): String {
        val s = raw.trim()
        if (s.contains('/')) return s
        return when (parseIpLiteral(s)) {
            is Inet6Address -> "$s/128"
            else -> "$s/32"
        }
    }
    private fun urlDecode(s: String): String = try {
        URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (_: Exception) {
        s
    }
    private fun defaultName(p: WgProfile): String =
        (if (p.publicKey.trim() == WgProfile.WARP_PUBLIC_KEY) "WARP " else "WG ") + p.endpoint
}

// ============================================================================
// Kriptografi WireGuard (X25519, BLAKE2s, ChaCha20-Poly1305 / XChaCha20-Poly1305)
// ============================================================================

object WgX25519 {
    private val P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val P_MINUS_2 = P.subtract(BigInteger.valueOf(2))
    private val A24 = BigInteger.valueOf(121665)
    private val BASE_POINT = ByteArray(32).apply { this[0] = 9 }
    private val rng = SecureRandom()

    fun generatePrivateKey(): ByteArray {
        val k = ByteArray(32).also { rng.nextBytes(it) }
        clamp(k)
        return k
    }

    fun publicKey(privateKey: ByteArray): ByteArray = scalarMult(privateKey, BASE_POINT)

    fun scalarMult(scalarRaw: ByteArray, uRaw: ByteArray): ByteArray {
        val kBytes = scalarRaw.copyOf(32)
        clamp(kBytes)
        val uBytes = uRaw.copyOf(32)
        uBytes[31] = (uBytes[31].toInt() and 0x7F).toByte()

        val k = decodeLe(kBytes)
        val x1 = decodeLe(uBytes).mod(P)
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val kt = if (k.testBit(t)) 1 else 0
            swap = swap xor kt
            if (swap != 0) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
            }
            swap = kt

            val a = x2.add(z2).mod(P)
            val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2).mod(P)
            val bb = b.multiply(b).mod(P)
            val e = aa.subtract(bb).mod(P)
            val c = x3.add(z3).mod(P)
            val d = x3.subtract(z3).mod(P)
            val da = d.multiply(a).mod(P)
            val cb = c.multiply(b).mod(P)

            x3 = da.add(cb).modPow(BigInteger.valueOf(2), P)
            val diff = da.subtract(cb).mod(P)
            z3 = x1.multiply(diff.multiply(diff).mod(P)).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa.add(A24.multiply(e).mod(P)).mod(P)).mod(P)
        }
        if (swap != 0) {
            val tx = x2; x2 = x3; x3 = tx
            val tz = z2; z2 = z3; z3 = tz
        }
        val res = x2.multiply(z2.modPow(P_MINUS_2, P)).mod(P)
        return encodeLe32(res)
    }

    private fun clamp(k: ByteArray) {
        k[0] = (k[0].toInt() and 248).toByte()
        k[31] = (k[31].toInt() and 127).toByte()
        k[31] = (k[31].toInt() or 64).toByte()
    }

    private fun decodeLe(bytes: ByteArray): BigInteger {
        val be = ByteArray(bytes.size) { bytes[bytes.size - 1 - it] }
        return BigInteger(1, be)
    }

    private fun encodeLe32(bi: BigInteger): ByteArray {
        val rawBe = bi.toByteArray()
        val out = ByteArray(32)
        val start = if (rawBe.size > 32 && rawBe[0] == 0.toByte()) rawBe.size - 32 else 0
        val len = minOf(32, rawBe.size - start)
        for (i in 0 until len) {
            out[i] = rawBe[rawBe.size - 1 - i]
        }
        return out
    }
}

object WgBlake2s {
    private val IV = intArrayOf(
        0x6A09E667, 0xBB67AE85.toInt(), 0x3C6EF372, 0xA54FF53A.toInt(),
        0x510E527F, 0x9B05688C.toInt(), 0x1F83D9AB, 0x5BE0CD19
    )

    private val SIGMA = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
        intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
        intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
        intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
        intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
        intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
        intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
        intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
        intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0)
    )

    fun hash(data: ByteArray, key: ByteArray = ByteArray(0), outLen: Int = 32): ByteArray {
        val h = IV.clone()
        h[0] = h[0] xor (0x01010000 or (key.size shl 8) or outLen)
        val block = ByteArray(64)
        var t0 = 0
        var t1 = 0

        fun addT(n: Int) {
            val prev = t0
            t0 += n
            if ((t0.toLong() and 0xFFFFFFFFL) < (prev.toLong() and 0xFFFFFFFFL)) t1++
        }

        if (key.isNotEmpty()) {
            System.arraycopy(key, 0, block, 0, minOf(64, key.size))
            addT(64)
            if (data.isEmpty()) {
                compress(h, block, t0, t1, true)
                return outBytes(h, outLen)
            }
            compress(h, block, t0, t1, false)
        }

        var off = 0
        while (data.size - off > 64) {
            System.arraycopy(data, off, block, 0, 64)
            addT(64)
            compress(h, block, t0, t1, false)
            off += 64
        }
        val rem = data.size - off
        block.fill(0)
        if (rem > 0) System.arraycopy(data, off, block, 0, rem)
        addT(rem)
        compress(h, block, t0, t1, true)
        return outBytes(h, outLen)
    }

    fun hmac(keyRaw: ByteArray, data: ByteArray): ByteArray {
        val key = if (keyRaw.size > 64) hash(keyRaw) else keyRaw
        val ipad = ByteArray(64) { 0x36 }
        val opad = ByteArray(64) { 0x5C }
        for (i in key.indices) {
            ipad[i] = (ipad[i].toInt() xor key[i].toInt()).toByte()
            opad[i] = (opad[i].toInt() xor key[i].toInt()).toByte()
        }
        val inner = hash(ipad + data)
        return hash(opad + inner)
    }

    fun kdf1(ck: ByteArray, input: ByteArray): ByteArray {
        val temp = hmac(ck, input)
        return hmac(temp, byteArrayOf(0x01))
    }

    fun kdf2(ck: ByteArray, input: ByteArray): Pair<ByteArray, ByteArray> {
        val temp = hmac(ck, input)
        val t1 = hmac(temp, byteArrayOf(0x01))
        val t2 = hmac(temp, t1 + byteArrayOf(0x02))
        return t1 to t2
    }

    fun kdf3(ck: ByteArray, input: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
        val temp = hmac(ck, input)
        val t1 = hmac(temp, byteArrayOf(0x01))
        val t2 = hmac(temp, t1 + byteArrayOf(0x02))
        val t3 = hmac(temp, t2 + byteArrayOf(0x03))
        return Triple(t1, t2, t3)
    }

    private fun compress(h: IntArray, b: ByteArray, t0: Int, t1: Int, last: Boolean) {
        val m = IntArray(16) { i ->
            val o = i * 4
            (b[o].toInt() and 0xFF) or
                ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or
                ((b[o + 3].toInt() and 0xFF) shl 24)
        }
        val v = IntArray(16)
        System.arraycopy(h, 0, v, 0, 8)
        System.arraycopy(IV, 0, v, 8, 8)
        v[12] = v[12] xor t0
        v[13] = v[13] xor t1
        if (last) v[14] = v[14].inv()

        for (r in 0 until 10) {
            val s = SIGMA[r]
            g(v, 0, 4, 8, 12, m[s[0]], m[s[1]])
            g(v, 1, 5, 9, 13, m[s[2]], m[s[3]])
            g(v, 2, 6, 10, 14, m[s[4]], m[s[5]])
            g(v, 3, 7, 11, 15, m[s[6]], m[s[7]])
            g(v, 0, 5, 10, 15, m[s[8]], m[s[9]])
            g(v, 1, 6, 11, 12, m[s[10]], m[s[11]])
            g(v, 2, 7, 8, 13, m[s[12]], m[s[13]])
            g(v, 3, 4, 9, 14, m[s[14]], m[s[15]])
        }
        for (i in 0 until 8) {
            h[i] = h[i] xor v[i] xor v[i + 8]
        }
    }

    private fun g(v: IntArray, a: Int, b: Int, c: Int, d: Int, x: Int, y: Int) {
        v[a] = v[a] + v[b] + x
        v[d] = rotr(v[d] xor v[a], 16)
        v[c] = v[c] + v[d]
        v[b] = rotr(v[b] xor v[c], 12)
        v[a] = v[a] + v[b] + y
        v[d] = rotr(v[d] xor v[a], 8)
        v[c] = v[c] + v[d]
        v[b] = rotr(v[b] xor v[c], 7)
    }

    private fun rotr(x: Int, n: Int): Int = (x ushr n) or (x shl (32 - n))

    private fun outBytes(h: IntArray, outLen: Int): ByteArray {
        val out = ByteArray(outLen)
        for (i in 0 until outLen) {
            out[i] = (h[i ushr 2] ushr ((i and 3) * 8)).toByte()
        }
        return out
    }
}

object WgChaCha20Poly1305 {
    private val POLY_P = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5))
    private val POLY_MASK_128 = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)

    private val usePlatformCipher: Boolean by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return@lazy false
        runCatching {
            val key = ByteArray(32) { it.toByte() }
            val nonce = ByteArray(12) { (it + 1).toByte() }
            val pt = "wg-test".toByteArray()
            val c = Cipher.getInstance("ChaCha20/Poly1305/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
            val ct = c.doFinal(pt)
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
            c.doFinal(ct).contentEquals(pt)
        }.getOrDefault(false)
    }

    fun nonceFromCounter(counter: Long): ByteArray {
        val n = ByteArray(12)
        for (i in 0 until 8) {
            n[4 + i] = (counter ushr (i * 8)).toByte()
        }
        return n
    }

    fun encrypt(key: ByteArray, nonce12: ByteArray, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        if (usePlatformCipher) {
            runCatching {
                val c = Cipher.getInstance("ChaCha20/Poly1305/NoPadding")
                c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce12))
                if (aad.isNotEmpty()) c.updateAAD(aad)
                return c.doFinal(plaintext)
            }
        }
        val polyKey = chacha20Block(key, 0, nonce12).copyOf(32)
        val ct = chacha20Xor(key, 1, nonce12, plaintext)
        val tag = poly1305Mac(polyKey, aad, ct)
        return ct + tag
    }

    fun decrypt(
        key: ByteArray,
        nonce12: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray? {
        if (ciphertextAndTag.size < 16) return null
        if (usePlatformCipher) {
            return runCatching {
                val c = Cipher.getInstance("ChaCha20/Poly1305/NoPadding")
                c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce12))
                if (aad.isNotEmpty()) c.updateAAD(aad)
                c.doFinal(ciphertextAndTag)
            }.getOrNull()
        }
        val ctLen = ciphertextAndTag.size - 16
        val ct = ciphertextAndTag.copyOfRange(0, ctLen)
        val tag = ciphertextAndTag.copyOfRange(ctLen, ciphertextAndTag.size)
        val polyKey = chacha20Block(key, 0, nonce12).copyOf(32)
        val expected = poly1305Mac(polyKey, aad, ct)
        var diff = 0
        for (i in 0 until 16) diff = diff or (expected[i].toInt() xor tag[i].toInt())
        if (diff != 0) return null
        return chacha20Xor(key, 1, nonce12, ct)
    }

    fun xDecrypt(
        key: ByteArray,
        nonce24: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray? {
        val subKey = hChaCha20(key, nonce24.copyOfRange(0, 16))
        val subNonce = ByteArray(12)
        System.arraycopy(nonce24, 16, subNonce, 4, 8)
        return decrypt(subKey, subNonce, ciphertextAndTag, aad)
    }

    private fun hChaCha20(key: ByteArray, nonce16: ByteArray): ByteArray {
        val s = IntArray(16)
        s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574
        for (i in 0 until 8) s[4 + i] = le32(key, i * 4)
        for (i in 0 until 4) s[12 + i] = le32(nonce16, i * 4)
        repeat(10) {
            qr(s, 0, 4, 8, 12); qr(s, 1, 5, 9, 13); qr(s, 2, 6, 10, 14); qr(s, 3, 7, 11, 15)
            qr(s, 0, 5, 10, 15); qr(s, 1, 6, 11, 12); qr(s, 2, 7, 8, 13); qr(s, 3, 4, 9, 14)
        }
        val out = ByteArray(32)
        for (i in 0 until 4) putLe32(out, i * 4, s[i])
        for (i in 0 until 4) putLe32(out, 16 + i * 4, s[12 + i])
        return out
    }

    private fun chacha20Xor(key: ByteArray, initialCounter: Int, nonce12: ByteArray, input: ByteArray): ByteArray {
        val out = ByteArray(input.size)
        var counter = initialCounter
        var off = 0
        while (off < input.size) {
            val block = chacha20Block(key, counter++, nonce12)
            val n = minOf(64, input.size - off)
            for (i in 0 until n) out[off + i] = (input[off + i].toInt() xor block[i].toInt()).toByte()
            off += n
        }
        return out
    }

    private fun chacha20Block(key: ByteArray, counter: Int, nonce12: ByteArray): ByteArray {
        val init = IntArray(16)
        init[0] = 0x61707865; init[1] = 0x3320646e; init[2] = 0x79622d32; init[3] = 0x6b206574
        for (i in 0 until 8) init[4 + i] = le32(key, i * 4)
        init[12] = counter
        init[13] = le32(nonce12, 0)
        init[14] = le32(nonce12, 4)
        init[15] = le32(nonce12, 8)
        val w = init.clone()
        repeat(10) {
            qr(w, 0, 4, 8, 12); qr(w, 1, 5, 9, 13); qr(w, 2, 6, 10, 14); qr(w, 3, 7, 11, 15)
            qr(w, 0, 5, 10, 15); qr(w, 1, 6, 11, 12); qr(w, 2, 7, 8, 13); qr(w, 3, 4, 9, 14)
        }
        val out = ByteArray(64)
        for (i in 0 until 16) putLe32(out, i * 4, w[i] + init[i])
        return out
    }

    private fun qr(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = rotl(s[d] xor s[a], 16)
        s[c] += s[d]; s[b] = rotl(s[b] xor s[c], 12)
        s[a] += s[b]; s[d] = rotl(s[d] xor s[a], 8)
        s[c] += s[d]; s[b] = rotl(s[b] xor s[c], 7)
    }

    private fun poly1305Mac(polyKey32: ByteArray, aad: ByteArray, ct: ByteArray): ByteArray {
        val rBytes = polyKey32.copyOfRange(0, 16)
        rBytes[3] = (rBytes[3].toInt() and 15).toByte()
        rBytes[7] = (rBytes[7].toInt() and 15).toByte()
        rBytes[11] = (rBytes[11].toInt() and 15).toByte()
        rBytes[15] = (rBytes[15].toInt() and 15).toByte()
        rBytes[4] = (rBytes[4].toInt() and 252).toByte()
        rBytes[8] = (rBytes[8].toInt() and 252).toByte()
        rBytes[12] = (rBytes[12].toInt() and 252).toByte()

        val r = leToBigInt(rBytes)
        val s = leToBigInt(polyKey32.copyOfRange(16, 32))
        var acc = BigInteger.ZERO

        fun feed(data: ByteArray) {
            var off = 0
            while (off < data.size) {
                val n = minOf(16, data.size - off)
                val block = ByteArray(n + 1)
                System.arraycopy(data, off, block, 0, n)
                block[n] = 1
                acc = acc.add(leToBigInt(block)).multiply(r).mod(POLY_P)
                off += n
            }
        }

        feed(aad)
        val padAad = (16 - (aad.size % 16)) % 16
        if (padAad > 0) feed(ByteArray(padAad))
        feed(ct)
        val padCt = (16 - (ct.size % 16)) % 16
        if (padCt > 0) feed(ByteArray(padCt))

        val lens = ByteArray(16)
        putLe64(lens, 0, aad.size.toLong())
        putLe64(lens, 8, ct.size.toLong())
        feed(lens)

        val tagInt = acc.add(s).and(POLY_MASK_128)
        val rawBe = tagInt.toByteArray()
        val out = ByteArray(16)
        for (i in 0 until minOf(16, rawBe.size)) {
            out[i] = rawBe[rawBe.size - 1 - i]
        }
        return out
    }

    private fun leToBigInt(b: ByteArray): BigInteger = BigInteger(1, ByteArray(b.size) { b[b.size - 1 - it] })
    private fun rotl(x: Int, n: Int): Int = (x shl n) or (x ushr (32 - n))
    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)
    private fun putLe32(b: ByteArray, o: Int, v: Int) {
        b[o] = v.toByte(); b[o + 1] = (v ushr 8).toByte()
        b[o + 2] = (v ushr 16).toByte(); b[o + 3] = (v ushr 24).toByte()
    }
    private fun putLe64(b: ByteArray, o: Int, v: Long) {
        for (i in 0 until 8) b[o + i] = (v ushr (i * 8)).toByte()
    }
}

// ============================================================================
// PureKotlinWireGuardEngine : IpTunnel
// ============================================================================

class PureKotlinWireGuardEngine(
    private val profile: WgProfile,
    private val log: VpnLogger,
    private val protector: SocketProtector = SocketProtector.NONE,
    private val endpointOverride: InetSocketAddress? = null
) : IpTunnel {

    override var packetSink: ((ByteArray, Int, Int) -> Unit)? = null
    override var onClosed: ((String, Boolean) -> Unit)? = null
    @Volatile override var socketProtected: Boolean = true; private set
    override val rxBytes = AtomicLong(0L)
    override val txBytes = AtomicLong(0L)

    private val closed = AtomicBoolean(false)
    override val isClosed: Boolean get() = closed.get()

    private val rng = SecureRandom()
    private val sendLock = Any()
    private val handshakeLock = Any()

    private val clientPriv = WgUriParser.decodeKey(profile.privateKey)
    private val clientPub = WgX25519.publicKey(clientPriv)
    private val serverPub = WgUriParser.decodeKey(profile.publicKey)
    private val psk: ByteArray = if (profile.presharedKey.isNotBlank()) {
        WgUriParser.decodeKey(profile.presharedKey)
    } else {
        ByteArray(32)
    }
    private val originalReserved3: ByteArray = profile.reserved?.copyOf(3) ?: ByteArray(3)
    @Volatile private var activeReserved3: ByteArray = originalReserved3.copyOf(3)
    private val mac1Key = WgBlake2s.hash(LABEL_MAC1 + serverPub)
    private val cookieKey = WgBlake2s.hash(LABEL_COOKIE + serverPub)

    private val msgTypeInit = if (profile.isAmnezia && profile.h1 != 0L) profile.h1.toInt() else 1
    private val msgTypeResp = if (profile.isAmnezia && profile.h2 != 0L) profile.h2.toInt() else 2
    private val msgTypeCookie = if (profile.isAmnezia && profile.h3 != 0L) profile.h3.toInt() else 3
    private val msgTypeData = if (profile.isAmnezia && profile.h4 != 0L) profile.h4.toInt() else 4

    @Volatile private var sock: DatagramSocket? = null
    @Volatile private var peerAddr: InetSocketAddress? = null
    @Volatile private var activeSession: WgSession? = null
    @Volatile private var pendingHandshake: PendingHandshake? = null
    @Volatile private var cookie16: ByteArray? = null
    @Volatile private var cookieAtMs: Long = 0L
    @Volatile private var lastMac1Sent: ByteArray? = null
    @Volatile private var lastRxAtMs: Long = 0L
    @Volatile private var lastTxAtMs: Long = 0L
    @Volatile private var established = false

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "wg-timer").apply { isDaemon = true }
    }

    private class PendingHandshake(
        val senderIndex: Int,
        val ePriv: ByteArray,
        val ck: ByteArray,
        val h: ByteArray
    )

    private class WgSession(
        val ourIndex: Int,
        val peerIndex: Int,
        val sendKey: ByteArray,
        val recvKey: ByteArray,
        val createdAtMs: Long
    ) {
        val txCounter = AtomicLong(0L)
        private val replayLock = Any()
        private var maxCounter = -1L
        private val bitmap = BooleanArray(2048)

        fun acceptCounter(c: Long): Boolean = synchronized(replayLock) {
            if (c < 0L) return false
            if (c > maxCounter) {
                val shift = c - maxCounter
                if (shift >= bitmap.size) {
                    bitmap.fill(false)
                } else {
                    for (i in 1..shift.toInt()) {
                        bitmap[((maxCounter + i) % bitmap.size).toInt()] = false
                    }
                }
                maxCounter = c
                bitmap[(c % bitmap.size).toInt()] = true
                true
            } else {
                val diff = maxCounter - c
                if (diff >= bitmap.size) return false
                val idx = (c % bitmap.size).toInt()
                if (bitmap[idx]) return false
                bitmap[idx] = true
                true
            }
        }
    }

    override fun connect(): NegotiatedInfo {
        val err = profile.validate()
        if (err != null) throw IOException("Konfigurasi WireGuard tidak valid: $err")

        val ep = endpointOverride ?: run {
            val (host, port) = WgUriParser.splitEndpoint(profile.endpoint)
            val resolved = HostResolver.resolve(host, "wg", host)
            val addr = resolved.firstOrNull { it is Inet4Address } ?: resolved.first()
            InetSocketAddress(addr, port)
        }
        peerAddr = ep

        val ds = if (profile.listenPort in 1..65535) {
            runCatching { DatagramSocket(profile.listenPort) }.getOrElse { DatagramSocket() }
        } else {
            DatagramSocket()
        }
        sock = ds
        socketProtected = try {
            protector.protect(ds)
        } catch (_: Exception) {
            false
        }
        runCatching {
            ds.receiveBufferSize = 2 shl 20
            ds.sendBufferSize = 2 shl 20
        }

        val hasNonZeroReserved = originalReserved3.any { it != 0.toByte() }
        log.i("WG: memulai handshake Noise_IKpsk2 ke ${ep.address.hostAddress}:${ep.port} (${profile.name})")
        if (hasNonZeroReserved) {
            log.d("WG: memakai reserved bytes [${profile.reservedLabel}]")
        }

        Thread(::rxLoop, "wg-rx").apply { isDaemon = true; start() }

        var ok = false
        for (attempt in 1..4) {
            if (closed.get()) throw IOException("Dibatalkan")

            // Urutan fallback baru:
            // 1: Asli (Reserved + Noise)
            // 2: Hilangkan Reserved (0,0,0), tetap pakai Noise
            // 3: Hilangkan Noise (tetap Reserved = 0,0,0)
            // 4: Ulangi polos (Reserved = 0,0,0, tanpa Noise)
            val useNoise = attempt <= 2 && profile.hasNoise
            activeReserved3 = if (attempt >= 2 && hasNonZeroReserved) {
                ByteArray(3)
            } else {
                originalReserved3.copyOf(3)
            }

            if (attempt == 2 && hasNonZeroReserved) {
                log.w("WG: fallback percobaan 2 tanpa reserved (0,0,0), tetap pakai Noise...")
            } else if (attempt == 3 && profile.hasNoise) {
                log.w("WG: fallback percobaan 3 polos (tanpa reserved & tanpa Noise)...")
            }

            if (useNoise || (attempt == 1 && profile.jc > 0)) {
                sendNoiseAndJunk(includeNoise = useNoise)
            }
            sendHandshakeInitiation()

            val deadline = System.currentTimeMillis() + 3800L
            while (!closed.get() && System.currentTimeMillis() < deadline) {
                if (activeSession != null) {
                    ok = true
                    break
                }
                try {
                    Thread.sleep(25L)
                } catch (_: InterruptedException) {
                    break
                }
            }
            if (ok) break
            log.w("WG: belum ada respon handshake (percobaan $attempt/4), mengirim ulang...")
        }

        if (!ok) {
            disconnectInternal("WireGuard handshake timeout ke ${ep.address.hostAddress}:${ep.port}", true)
            throw IOException("WireGuard handshake timeout ke ${ep.address.hostAddress}:${ep.port}")
        }

        established = true
        lastRxAtMs = System.currentTimeMillis()
        lastTxAtMs = lastRxAtMs
        sendKeepalive()

        val kaSec = (if (profile.keepalive > 0) profile.keepalive else 20).coerceIn(5, 120)
        scheduler.scheduleWithFixedDelay({ timerTick(kaSec) }, 2L, 2L, TimeUnit.SECONDS)

        val localV4 = profile.primaryIpv4() ?: (InetAddress.getByName("172.16.0.2") as Inet4Address)
        val localV6 = profile.primaryIpv6()
        val dnsAddrs = profile.dns.mapNotNull { WgUriParser.parseIpLiteral(it) }.ifEmpty {
            listOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("1.0.0.1"))
        }

        val usingReserved = activeReserved3.any { it != 0.toByte() }
        log.i("WG: TUNNEL UP! IP=${localV4.hostAddress}, MTU=${profile.effectiveMtu}, reserved=${if (usingReserved) profile.reservedLabel else "0,0,0"}")
        return NegotiatedInfo(
            localIPv4 = localV4,
            remoteIPv4 = null,
            localIPv6 = localV6,
            dnsServers = dnsAddrs,
            mtu = profile.effectiveMtu,
            serverAddress = ep.address,
            sni = null,
            tlsProtocol = "ChaCha20-Poly1305/BLAKE2s",
            cipherSuite = "ChaCha20-Poly1305",
            auth = if (usingReserved) "WARP/Noise_IKpsk2" else "Noise_IKpsk2"
        )
    }

    override fun disconnect() {
        disconnectInternal("WireGuard disconnected by user", false)
    }

    override fun sendIpPacket(buf: ByteArray, off: Int, len: Int) {
        if (closed.get() || len <= 0) return
        val s = activeSession ?: return
        val ds = sock ?: return
        val target = peerAddr ?: return

        val paddedLen = (len + 15) and 15.inv()
        val padded = ByteArray(paddedLen)
        System.arraycopy(buf, off, padded, 0, len)

        val counter = s.txCounter.getAndIncrement()
        val ct = WgChaCha20Poly1305.encrypt(s.sendKey, WgChaCha20Poly1305.nonceFromCounter(counter), padded)
        val r3 = activeReserved3
        val frame = ByteArray(16 + ct.size)
        putLe32(frame, 0, msgTypeData)
        frame[1] = r3[0]
        frame[2] = r3[1]
        frame[3] = r3[2]
        putLe32(frame, 4, s.peerIndex)
        putLe64(frame, 8, counter)
        System.arraycopy(ct, 0, frame, 16, ct.size)

        synchronized(sendLock) {
            runCatching {
                ds.send(DatagramPacket(frame, frame.size, target))
                txBytes.addAndGet(len.toLong())
                lastTxAtMs = System.currentTimeMillis()
            }
        }
    }

    private fun sendKeepalive() {
        val s = activeSession ?: return
        val ds = sock ?: return
        val target = peerAddr ?: return
        val counter = s.txCounter.getAndIncrement()
        val tag = WgChaCha20Poly1305.encrypt(s.sendKey, WgChaCha20Poly1305.nonceFromCounter(counter), ByteArray(0))
        val r3 = activeReserved3
        val frame = ByteArray(16 + tag.size)
        putLe32(frame, 0, msgTypeData)
        frame[1] = r3[0]; frame[2] = r3[1]; frame[3] = r3[2]
        putLe32(frame, 4, s.peerIndex)
        putLe64(frame, 8, counter)
        System.arraycopy(tag, 0, frame, 16, tag.size)
        synchronized(sendLock) {
            runCatching {
                ds.send(DatagramPacket(frame, frame.size, target))
                lastTxAtMs = System.currentTimeMillis()
            }
        }
    }

    private fun sendNoiseAndJunk(includeNoise: Boolean) {
        val ds = sock ?: return
        val target = peerAddr ?: return

        if (includeNoise && profile.hasNoise) {
            val count = parseRangeRandom(profile.noiseCount, 3, 1, 20)
            for (i in 0 until count) {
                val sz = parseRangeRandom(profile.noiseSize, 8, 1, 512)
                val noise = ByteArray(sz).also { rng.nextBytes(it) }
                synchronized(sendLock) {
                    runCatching { ds.send(DatagramPacket(noise, noise.size, target)) }
                }
                val delayMs = parseRangeRandom(profile.noiseDelay, 3, 0, 100)
                if (delayMs > 0) runCatching { Thread.sleep(delayMs.toLong()) }
            }
        }

        if (profile.jc > 0 && profile.jmax >= profile.jmin && profile.jmax > 0) {
            val span = (profile.jmax - profile.jmin + 1).coerceAtLeast(1)
            repeat(profile.jc.coerceAtMost(32)) {
                val sz = (profile.jmin + rng.nextInt(span)).coerceIn(1, 1280)
                val junk = ByteArray(sz).also { rng.nextBytes(it) }
                synchronized(sendLock) {
                    runCatching { ds.send(DatagramPacket(junk, junk.size, target)) }
                }
            }
        }
    }

    private fun sendHandshakeInitiation() {
        val ds = sock ?: return
        val target = peerAddr ?: return

        val msg = synchronized(handshakeLock) {
            var ck = WgBlake2s.hash(CONSTRUCTION)
            var h = WgBlake2s.hash(ck + IDENTIFIER)
            h = WgBlake2s.hash(h + serverPub)

            val ePriv = WgX25519.generatePrivateKey()
            val ePub = WgX25519.publicKey(ePriv)
            val senderIdx = generateNonZeroIndex()

            ck = WgBlake2s.kdf1(ck, ePub)
            h = WgBlake2s.hash(h + ePub)

            val ss1 = WgX25519.scalarMult(ePriv, serverPub)
            val (ck1, k1) = WgBlake2s.kdf2(ck, ss1)
            ck = ck1
            val encStatic = WgChaCha20Poly1305.encrypt(k1, ZERO_NONCE_12, clientPub, h)
            h = WgBlake2s.hash(h + encStatic)

            val ss2 = WgX25519.scalarMult(clientPriv, serverPub)
            val (ck2, k2) = WgBlake2s.kdf2(ck, ss2)
            ck = ck2
            val encTs = WgChaCha20Poly1305.encrypt(k2, ZERO_NONCE_12, tai64nNow(), h)
            h = WgBlake2s.hash(h + encTs)

            val r3 = activeReserved3
            val packet = ByteArray(148)
            putLe32(packet, 0, msgTypeInit)
            packet[1] = r3[0]
            packet[2] = r3[1]
            packet[3] = r3[2]
            putLe32(packet, 4, senderIdx)
            System.arraycopy(ePub, 0, packet, 8, 32)
            System.arraycopy(encStatic, 0, packet, 40, 48)
            System.arraycopy(encTs, 0, packet, 88, 28)

            val mac1 = WgBlake2s.hash(packet.copyOfRange(0, 116), mac1Key, 16)
            System.arraycopy(mac1, 0, packet, 116, 16)
            lastMac1Sent = mac1

            val c = cookie16
            if (c != null && System.currentTimeMillis() - cookieAtMs < 110_000L) {
                val mac2 = WgBlake2s.hash(packet.copyOfRange(0, 132), c, 16)
                System.arraycopy(mac2, 0, packet, 132, 16)
            }

            pendingHandshake = PendingHandshake(senderIdx, ePriv, ck, h)
            if (profile.isAmnezia && profile.s1 > 0) {
                ByteArray(profile.s1).also { rng.nextBytes(it) } + packet
            } else {
                packet
            }
        }

        synchronized(sendLock) {
            runCatching { ds.send(DatagramPacket(msg, msg.size, target)) }
        }
    }

    private fun rxLoop() {
        val ds = sock ?: return
        val buf = ByteArray(4096)
        val pkt = DatagramPacket(buf, buf.size)

        while (!closed.get()) {
            try {
                pkt.setData(buf, 0, buf.size)
                ds.receive(pkt)
                val n = pkt.length
                if (n < 16) continue

                val s2Pad = if (profile.isAmnezia) profile.s2 else 0
                val rawType = le32(buf, 0)
                when {
                    n == s2Pad + 92 && le32(buf, s2Pad) == msgTypeResp -> handleHandshakeResponse(buf, s2Pad)
                    n == 64 && rawType == msgTypeCookie -> handleCookieReply(buf)
                    n >= 32 && rawType == msgTypeData -> handleTransportData(buf, n)
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    log.w("WG RX loop berhenti: ${e.message}")
                    if (established) disconnectInternal("WG RX terputus: ${e.message}", true)
                }
                return
            }
        }
    }

    private fun handleHandshakeResponse(buf: ByteArray, off: Int) {
        val ph = pendingHandshake ?: return
        val serverIdx = le32(buf, off + 4)
        val receiverIdx = le32(buf, off + 8)
        if (receiverIdx != ph.senderIndex) return

        val erPub = buf.copyOfRange(off + 12, off + 44)
        val encNothing = buf.copyOfRange(off + 44, off + 60)

        var ck = WgBlake2s.kdf1(ph.ck, erPub)
        var h = WgBlake2s.hash(ph.h + erPub)
        ck = WgBlake2s.kdf1(ck, WgX25519.scalarMult(ph.ePriv, erPub))
        ck = WgBlake2s.kdf1(ck, WgX25519.scalarMult(clientPriv, erPub))

        val (ckPsk, tau, k) = WgBlake2s.kdf3(ck, psk)
        ck = ckPsk
        h = WgBlake2s.hash(h + tau)

        val emptyCheck = WgChaCha20Poly1305.decrypt(k, ZERO_NONCE_12, encNothing, h) ?: run {
            log.w("WG: verifikasi Handshake Response gagal")
            return
        }
        if (emptyCheck.isNotEmpty()) return

        val (sendKey, recvKey) = WgBlake2s.kdf2(ck, ByteArray(0))
        val newSess = WgSession(ph.senderIndex, serverIdx, sendKey, recvKey, System.currentTimeMillis())
        synchronized(handshakeLock) {
            activeSession = newSess
            pendingHandshake = null
        }
        lastRxAtMs = System.currentTimeMillis()
        log.d("WG: handshake OK (peerIdx=0x${serverIdx.toString(16)})")
    }

    private fun handleCookieReply(buf: ByteArray) {
        val m1 = lastMac1Sent ?: return
        val nonce24 = buf.copyOfRange(8, 32)
        val encCookie = buf.copyOfRange(32, 64)
        val cookie = WgChaCha20Poly1305.xDecrypt(cookieKey, nonce24, encCookie, m1) ?: return
        if (cookie.size == 16) {
            cookie16 = cookie
            cookieAtMs = System.currentTimeMillis()
            log.d("WG: CookieReply diterima, mengulang handshake dengan mac2...")
            sendHandshakeInitiation()
        }
    }

    private fun handleTransportData(buf: ByteArray, n: Int) {
        val s = activeSession ?: return
        val receiverIdx = le32(buf, 4)
        if (receiverIdx != s.ourIndex) return
        val counter = le64(buf, 8)
        val ctLen = n - 16
        if (ctLen < 16) return
        val ct = buf.copyOfRange(16, n)
        val plain = WgChaCha20Poly1305.decrypt(s.recvKey, WgChaCha20Poly1305.nonceFromCounter(counter), ct)
            ?: return
        if (!s.acceptCounter(counter)) return

        lastRxAtMs = System.currentTimeMillis()
        if (plain.isEmpty()) return // keepalive

        val ipLen = trimIpPacketLength(plain)
        if (ipLen <= 0) return
        rxBytes.addAndGet(ipLen.toLong())
        packetSink?.invoke(plain, 0, ipLen)
    }

    private fun timerTick(keepaliveSec: Int) {
        if (closed.get()) return
        val now = System.currentTimeMillis()
        val s = activeSession ?: return
        if (now - s.createdAtMs >= 120_000L) {
            log.d("WG: rekey sesi otomatis...")
            sendHandshakeInitiation()
        } else if (now - lastTxAtMs >= keepaliveSec * 1000L) {
            sendKeepalive()
        }
    }

    private fun trimIpPacketLength(p: ByteArray): Int {
        if (p.isEmpty()) return 0
        return when ((p[0].toInt() and 0xF0) ushr 4) {
            4 -> {
                if (p.size < 20) return 0
                val tot = ((p[2].toInt() and 0xFF) shl 8) or (p[3].toInt() and 0xFF)
                if (tot in 20..p.size) tot else 0
            }
            6 -> {
                if (p.size < 40) return 0
                val payload = ((p[4].toInt() and 0xFF) shl 8) or (p[5].toInt() and 0xFF)
                val tot = 40 + payload
                if (tot in 40..p.size) tot else 0
            }
            else -> 0
        }
    }

    private fun disconnectInternal(reason: String, isError: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        scheduler.shutdownNow()
        runCatching { sock?.close() }
        sock = null
        activeSession = null
        if (established || isError) {
            onClosed?.invoke(reason, isError)
        }
    }

    private fun generateNonZeroIndex(): Int {
        var idx = rng.nextInt()
        while (idx == 0) idx = rng.nextInt()
        return idx
    }

    private fun tai64nNow(): ByteArray {
        val nowMs = System.currentTimeMillis()
        val sec = (nowMs / 1000L) + 0x400000000000000aL
        val nanos = ((nowMs % 1000L) * 1_000_000L).toInt()
        val out = ByteArray(12)
        for (i in 0 until 8) out[i] = (sec ushr ((7 - i) * 8)).toByte()
        out[8] = (nanos ushr 24).toByte()
        out[9] = (nanos ushr 16).toByte()
        out[10] = (nanos ushr 8).toByte()
        out[11] = nanos.toByte()
        return out
    }

    private fun parseRangeRandom(spec: String, fallback: Int, minVal: Int, maxVal: Int): Int {
        val s = spec.trim()
        if (s.isEmpty()) return fallback
        return if (s.contains('-')) {
            val a = s.substringBefore('-').trim().toIntOrNull() ?: fallback
            val b = s.substringAfter('-').trim().toIntOrNull() ?: a
            val lo = minOf(a, b).coerceIn(minVal, maxVal)
            val hi = maxOf(a, b).coerceIn(lo, maxVal)
            if (hi == lo) lo else lo + rng.nextInt(hi - lo + 1)
        } else {
            (s.toIntOrNull() ?: fallback).coerceIn(minVal, maxVal)
        }
    }

    companion object {
        private val CONSTRUCTION = "Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s".toByteArray(Charsets.UTF_8)
        private val IDENTIFIER = "WireGuard v1 zx2c4 Jason@zx2c4.com".toByteArray(Charsets.UTF_8)
        private val LABEL_MAC1 = "mac1----".toByteArray(Charsets.UTF_8)
        private val LABEL_COOKIE = "cookie--".toByteArray(Charsets.UTF_8)
        private val ZERO_NONCE_12 = ByteArray(12)

        private fun le32(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or
                ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or
                ((b[o + 3].toInt() and 0xFF) shl 24)

        private fun le64(b: ByteArray, o: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = v or ((b[o + i].toLong() and 0xFF) shl (i * 8))
            return v
        }

        private fun putLe32(b: ByteArray, o: Int, v: Int) {
            b[o] = v.toByte(); b[o + 1] = (v ushr 8).toByte()
            b[o + 2] = (v ushr 16).toByte(); b[o + 3] = (v ushr 24).toByte()
        }

        private fun putLe64(b: ByteArray, o: Int, v: Long) {
            for (i in 0 until 8) b[o + i] = (v ushr (i * 8)).toByte()
        }
    }
}