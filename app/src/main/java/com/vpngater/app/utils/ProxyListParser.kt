package com.vpngater.app.utils

import org.json.JSONArray
import org.json.JSONObject

enum class ProxyProto(val scheme: String, val label: String) {
    HTTP("http", "HTTP"),
    HTTPS("https", "HTTPS"),
    SOCKS4("socks4", "SOCKS4"),
    SOCKS5("socks5", "SOCKS5");

    companion object {
        fun fromRaw(raw: String?, default: ProxyProto = HTTP): ProxyProto {
            return when (raw?.trim()?.lowercase()) {
                "http", "http_connect", "connect" -> HTTP
                "https", "ssl", "tls" -> HTTPS
                "socks4", "socks4a" -> SOCKS4
                "socks5", "socks5h" -> SOCKS5
                else -> default
            }
        }
    }
}

data class ParsedProxy(
    val host: String,
    val port: Int,
    val protocol: ProxyProto = ProxyProto.HTTP,
    val countryCode: String = "",
    val countryName: String = "",
    val username: String = "",
    val password: String = "",
    val anonymity: String = "",
    val latencyMs: Int = -1,
    val uptimePct: Int = -1,
    val score: Int = -1
) {
    val address: String get() = "$host:$port"
    val toUri: String
        get() {
            val auth = if (username.isNotEmpty()) "$username:$password@" else ""
            return "${protocol.scheme}://$auth$host:$port"
        }
}

object ProxyListParser {

    private val URI_REGEX = Regex(
        """(?i)\b(socks5h?|socks4a?|https?)://(?:([^:@\s]+):([^@\s]*)@)?(\[[^\]]+]|[a-zA-Z0-9.-]+):(\d{1,5})\b"""
    )

    private val HOST_PORT_REGEX = Regex(
        """\b(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})\b"""
    )

    /**
     * Deteksi otomatis format input: JSON (Proxmint / array / object), URI list, CSV, atau teks bebas.
     */
    fun parse(rawContent: String, defaultProto: ProxyProto = ProxyProto.HTTP): List<ParsedProxy> {
        val text = rawContent.trim()
        if (text.isEmpty()) return emptyList()

        val result = if (text.startsWith("{") || text.startsWith("[")) {
            parseJson(text, defaultProto).ifEmpty { parseText(text, defaultProto) }
        } else {
            parseText(text, defaultProto)
        }

        // Hapus duplikat berdasarkan protocol + host + port (pertahankan yang informasinya lebih lengkap)
        return result
            .filter { isValidPort(it.port) && it.host.isNotBlank() }
            .distinctBy { "${it.protocol.scheme}://${it.host.lowercase()}:${it.port}" }
    }

    private fun parseJson(jsonText: String, defaultProto: ProxyProto): List<ParsedProxy> {
        val out = mutableListOf<ParsedProxy>()
        runCatching {
            val arr: JSONArray? = when {
                jsonText.startsWith("[") -> JSONArray(jsonText)
                else -> {
                    val root = JSONObject(jsonText)
                    root.optJSONArray("proxies")
                        ?: root.optJSONArray("data")
                        ?: root.optJSONArray("results")
                        ?: root.optJSONArray("items")
                        ?: root.optJSONArray("list")
                        ?: run {
                            // Jika JSON ternyata hanya 1 object proxy tunggal
                            parseJsonObject(root, defaultProto)?.let { out.add(it) }
                            null
                        }
                }
            }

            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.opt(i)
                    when (item) {
                        is JSONObject -> parseJsonObject(item, defaultProto)?.let { out.add(it) }
                        is String -> parseLine(item, defaultProto)?.let { out.add(it) }
                    }
                }
            }
        }
        return out
    }

    private fun parseJsonObject(o: JSONObject, defaultProto: ProxyProto): ParsedProxy? {
        val host = firstNonBlank(
            o.optString("ip"),
            o.optString("host"),
            o.optString("hostname"),
            o.optString("address")
        )
        val port = when {
            o.has("port") -> o.optInt("port", -1).takeIf { it > 0 } ?: o.optString("port").toIntOrNull() ?: -1
            host.contains(":") && !host.startsWith("[") -> host.substringAfterLast(":").toIntOrNull() ?: -1
            else -> -1
        }
        val cleanHost = if (host.contains(":") && !host.startsWith("[") && host.count { it == ':' } == 1) {
            host.substringBefore(":")
        } else {
            host.removePrefix("[").removeSuffix("]")
        }
        if (cleanHost.isBlank() || !isValidPort(port)) return null

        val protoRaw = firstNonBlank(
            o.optString("protocol"),
            o.optString("type"),
            o.optString("scheme"),
            o.optJSONArray("protocols")?.optString(0).orEmpty()
        )
        val protocol = ProxyProto.fromRaw(protoRaw, defaultProto)

        val countryRaw = firstNonBlank(
            o.optString("countryCode"),
            o.optString("country_code"),
            o.optString("country")
        )
        val countryName = firstNonBlank(
            o.optString("countryName"),
            o.optString("country_name"),
            if (countryRaw.length > 2) countryRaw else ""
        )
        val countryCode = when {
            countryRaw.length == 2 -> countryRaw.uppercase()
            o.optString("cc").length == 2 -> o.optString("cc").uppercase()
            else -> ""
        }

        val user = firstNonBlank(o.optString("username"), o.optString("user"))
        val pass = firstNonBlank(o.optString("password"), o.optString("pass"))
        val anonymity = o.optString("anonymity", "").trim()
        val latency = o.optInt("latencyMs", o.optInt("latency", o.optInt("ping", -1)))
        val uptime = o.optInt("uptimePct", o.optInt("uptime", -1))
        val score = o.optInt("score", -1)

        return ParsedProxy(
            host = cleanHost.trim(),
            port = port,
            protocol = protocol,
            countryCode = countryCode,
            countryName = countryName,
            username = user,
            password = pass,
            anonymity = anonymity,
            latencyMs = latency,
            uptimePct = uptime,
            score = score
        )
    }

    private fun parseText(text: String, defaultProto: ProxyProto): List<ParsedProxy> {
        val out = mutableListOf<ParsedProxy>()
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) return@forEach
            parseLine(line, defaultProto)?.let { out.add(it) }
        }
        return out
    }

    private fun parseLine(line: String, defaultProto: ProxyProto): ParsedProxy? {
        // 1. Cek format URI lengkap: socks5://user:pass@1.2.3.4:1080
        URI_REGEX.find(line)?.let { m ->
            val proto = ProxyProto.fromRaw(m.groupValues[1], defaultProto)
            val user = m.groupValues[2]
            val pass = m.groupValues[3]
            val host = m.groupValues[4].removePrefix("[").removeSuffix("]")
            val port = m.groupValues[5].toIntOrNull() ?: return null
            if (!isValidPort(port)) return null
            val country = extractCountryHint(line.removeRange(m.range))
            return ParsedProxy(
                host = host,
                port = port,
                protocol = proto,
                countryCode = country,
                username = user,
                password = pass
            )
        }

        // 2. Cek format dipisah koma/tab/titik-dua: ip:port[:country] atau ip:port:user:pass
        val parts = line.split(':', ',', ';', '\t').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size >= 2) {
            val host = parts[0].removePrefix("[").removeSuffix("]")
            val port = parts[1].toIntOrNull()
            if (port != null && isValidPort(port) && looksLikeHost(host)) {
                var user = ""
                var pass = ""
                var country = ""
                var proto = defaultProto
                when (parts.size) {
                    3 -> {
                        val p2 = parts[2]
                        when {
                            p2.length == 2 && p2.all { it.isLetter() } -> country = p2.uppercase()
                            p2.lowercase() in listOf("http", "https", "socks4", "socks5") -> proto = ProxyProto.fromRaw(p2, defaultProto)
                        }
                    }
                    4 -> {
                        user = parts[2]
                        pass = parts[3]
                    }
                }
                return ParsedProxy(
                    host = host,
                    port = port,
                    protocol = proto,
                    countryCode = country,
                    username = user,
                    password = pass
                )
            }
        }

        // 3. Fallback: cari pola IPv4:port di tengah teks
        HOST_PORT_REGEX.find(line)?.let { m ->
            val host = m.groupValues[1]
            val port = m.groupValues[2].toIntOrNull() ?: return null
            if (!isValidPort(port)) return null
            val country = extractCountryHint(line.removeRange(m.range))
            return ParsedProxy(
                host = host,
                port = port,
                protocol = defaultProto,
                countryCode = country
            )
        }
        return null
    }

    private fun extractCountryHint(extra: String): String {
        val m = Regex("""\b([A-Z]{2})\b""").find(extra.uppercase())
        return m?.groupValues?.get(1).orEmpty()
    }

    private fun looksLikeHost(s: String): Boolean {
        if (s.isBlank() || s.contains(' ')) return false
        return s.contains('.') || s == "localhost"
    }

    private fun isValidPort(p: Int): Boolean = p in 1..65535

    private fun firstNonBlank(vararg values: String?): String =
        values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
}
