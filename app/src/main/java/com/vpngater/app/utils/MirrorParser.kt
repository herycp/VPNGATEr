package com.vpngater.app.utils

import com.vpngater.app.models.VPNGateConnection
import com.vpngater.app.models.VPNGateConnectionList
import org.json.JSONArray
import org.json.JSONObject

data class MirrorSource(
    val id: String,
    val name: String,
    val type: String,
    val url: String
)

object MirrorParser {

    /**
     * Parse daftar mirror dari file source-link.json di GitHub.
     * Mendukung format {"mirrors": [...]}, {"sources": [...]}, {"links": [...]}, atau array JSON langsung [...].
     */
    fun parseMirrorIndex(jsonText: String): List<MirrorSource> {
        val result = mutableListOf<MirrorSource>()
        val trimmed = jsonText.trim()
        val arr: JSONArray = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> {
                val root = JSONObject(trimmed)
                root.optJSONArray("mirrors")
                    ?: root.optJSONArray("sources")
                    ?: root.optJSONArray("links")
                    ?: root.optJSONArray("data")
                    ?: return result
            }
            else -> return result
        }

        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            when (item) {
                is JSONObject -> {
                    val url = item.optString("url", item.optString("link", "")).trim()
                    if (url.isEmpty()) continue
                    val defaultName = url.substringAfterLast('/').ifEmpty { "Mirror ${i + 1}" }
                    val name = item.optString("name", item.optString("title", item.optString("label", defaultName)))
                    val type = item.optString("type", item.optString("format", inferTypeFromUrl(url))).lowercase()
                    val id = item.optString("id", "mirror_$i")
                    result.add(MirrorSource(id = id, name = name, type = type, url = url))
                }
                is String -> {
                    val url = item.trim()
                    if (url.startsWith("http")) {
                        val name = url.substringAfterLast('/').ifEmpty { "Mirror ${i + 1}" }
                        result.add(MirrorSource(id = "mirror_$i", name = name, type = inferTypeFromUrl(url), url = url))
                    }
                }
            }
        }
        return result
    }

    private fun inferTypeFromUrl(url: String): String {
        val lower = url.lowercase()
        return when {
            lower.endsWith(".json") -> "json"
            lower.endsWith(".csv") -> "csv"
            else -> "auto"
        }
    }

    /**
     * Ubah daftar MirrorSource kembali menjadi JSON string untuk disimpan sebagai cache lokal.
     */
    fun serializeMirrors(mirrors: List<MirrorSource>): String {
        val arr = JSONArray()
        mirrors.forEach { m ->
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("name", m.name)
                    put("type", m.type)
                    put("url", m.url)
                }
            )
        }
        return JSONObject().put("mirrors", arr).toString()
    }

    /**
     * Deteksi otomatis isi respons: JSON (badlucknoman / fdciabdul) atau CSV standar VPN Gate.
     */
    fun parseServers(
        rawContent: String,
        onProgress: ((Int) -> Unit)? = null
    ): VPNGateConnectionList {
        val trimmed = rawContent.trimStart()
        return if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            parseJsonServers(trimmed, onProgress)
        } else {
            parseCsvServers(rawContent, onProgress)
        }
    }

    private fun parseCsvServers(
        csv: String,
        onProgress: ((Int) -> Unit)? = null
    ): VPNGateConnectionList {
        val list = VPNGateConnectionList()
        val lines = csv.lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("*") && !it.startsWith("#") }
            .toList()
        val total = lines.size.coerceAtLeast(1)

        lines.forEachIndexed { index, line ->
            VPNGateConnection.fromCsv(line)?.let { list.add(it) }
            if (onProgress != null && (index % 5 == 0 || index == total - 1)) {
                onProgress(60 + ((index + 1) * 25 / total))
            }
        }
        return list
    }

    private fun parseJsonServers(
        jsonText: String,
        onProgress: ((Int) -> Unit)? = null
    ): VPNGateConnectionList {
        val list = VPNGateConnectionList()
        val arr = if (jsonText.startsWith("[")) {
            JSONArray(jsonText)
        } else {
            JSONObject(jsonText).optJSONArray("servers") ?: return list
        }
        val total = arr.length().coerceAtLeast(1)

        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue

            val hostName = o.optString("hostname", o.optString("host", ""))
            val ip = o.optString("ip", "")
            val score = o.optString("score", "0")
            val ping = o.optString("ping", "0")
            val speed = o.optString("speed", "0")
            val countryLong = o.optString("countrylong", o.optString("country", ""))
            val countryShort = o.optString("countryshort", o.optString("country_code", ""))
            val numSessions = o.optString("numvpnsessions", o.optString("sessions", "0"))
            val uptime = o.optString("uptime", "0")
            val totalUsers = o.optString("totalusers", "0")
            val totalTraffic = o.optString("totaltraffic", "0")
            val logType = o.optString("logtype", "2weeks")
            val operator = o.optString("operator", "Mirror").replace(",", " ")
            val message = o.optString("message", "").replace(",", " ").replace("\n", " ")
            val ovpnBase64 = o.optString(
                "openvpn_configdata_base64",
                o.optString("ovpn_base64", "")
            )

            if (ip.isEmpty() || ovpnBase64.isEmpty()) continue

            val syntheticCsvLine = listOf(
                hostName, ip, score, ping, speed,
                countryLong, countryShort, numSessions, uptime,
                totalUsers, totalTraffic, logType, operator, message, ovpnBase64
            ).joinToString(",")

            VPNGateConnection.fromCsv(syntheticCsvLine)?.let { list.add(it) }
            if (onProgress != null && (i % 5 == 0 || i == total - 1)) {
                onProgress(60 + ((i + 1) * 25 / total))
            }
        }
        return list
    }
}
