package com.vpngater.app.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Representasi satu sumber list server dari JSON terpusat.
 * [category] bernilai "vpngate", "proxy", atau "wg".
 */
data class ServerSourceItem(
    val id: String,
    val name: String,
    val type: String,
    val url: String,
    val category: String
)

/**
 * Hasil parsing JSON terpusat yang memisahkan sumber VPNGate, Proxy, dan WireGuard.
 */
data class UnifiedServerSources(
    val vpngate: List<ServerSourceItem>,
    val proxy: List<ServerSourceItem>,
    val wg: List<ServerSourceItem>
)

/**
 * Hub sinkronisasi real-time untuk mode koneksi (VPN <-> Proxy <-> VPN + WG)
 * agar HomeFragment dan SettingFragment selalu konsisten tanpa harus restart fragment.
 */
object ConnectionModeSync {
    interface Listener {
        fun onConnectionModeChanged()
    }

    private val listeners = LinkedHashSet<Listener>()

    fun addListener(listener: Listener) {
        synchronized(listeners) { listeners.add(listener) }
    }

    fun removeListener(listener: Listener) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    fun notifyChanged() {
        val snapshot = synchronized(listeners) { listeners.toList() }
        snapshot.forEach { it.onConnectionModeChanged() }
    }
}

/**
 * Repositori terpusat untuk mengunduh, mem-parsing, menyimpan cache, dan memilih
 * sumber daftar server VPNGate, Proxy, dan WireGuard dari 1 file JSON.
 */
object ServerSourcesRepository {
    private const val PREF_NAME = "vpngater_unified_sources"
    private const val KEY_JSON_CACHE = "unified_sources_json"
    private const val KEY_SELECTED_VPNGATE_URL = "selected_vpngate_url"
    private const val KEY_SELECTED_PROXY_URL = "selected_proxy_url"
    private const val KEY_SELECTED_WG_URL = "selected_wg_url"

    const val DEFAULT_PROXY_URL =
        "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/all/data.json"

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    suspend fun syncFromUrl(ctx: Context, indexUrl: String): UnifiedServerSources {
        val raw = withContext(Dispatchers.IO) { fetchText(indexUrl) }
        val parsed = parseUnifiedJson(raw)
        saveRawCache(ctx, raw)
        ensureValidSelections(ctx, parsed)
        return parsed
    }

    fun saveRawCache(ctx: Context, rawJson: String) {
        prefs(ctx).edit().putString(KEY_JSON_CACHE, rawJson).apply()
    }

    fun getCached(ctx: Context): UnifiedServerSources {
        val raw = prefs(ctx).getString(KEY_JSON_CACHE, "").orEmpty()
        return if (raw.isNotBlank()) {
            try {
                parseUnifiedJson(raw)
            } catch (_: Exception) {
                fallbackDefaults()
            }
        } else {
            fallbackDefaults()
        }
    }

    private fun fallbackDefaults(): UnifiedServerSources {
        return UnifiedServerSources(
            vpngate = emptyList(),
            proxy = listOf(
                ServerSourceItem(
                    id = "proxifly_default",
                    name = "Proxifly Free Proxy",
                    type = "json",
                    url = DEFAULT_PROXY_URL,
                    category = "proxy"
                )
            ),
            wg = emptyList()
        )
    }

    fun getProxySources(ctx: Context): List<ServerSourceItem> {
        val list = getCached(ctx).proxy
        return if (list.isNotEmpty()) list else fallbackDefaults().proxy
    }

    fun getWgSources(ctx: Context): List<ServerSourceItem> = getCached(ctx).wg

    fun getVpnGateSources(ctx: Context): List<ServerSourceItem> = getCached(ctx).vpngate

    fun getSelectedProxySource(ctx: Context): ServerSourceItem {
        val list = getProxySources(ctx)
        val savedUrl = prefs(ctx).getString(KEY_SELECTED_PROXY_URL, "").orEmpty()
        return list.firstOrNull { it.url == savedUrl } ?: list.first()
    }

    fun setSelectedProxySource(ctx: Context, item: ServerSourceItem) {
        prefs(ctx).edit().putString(KEY_SELECTED_PROXY_URL, item.url).apply()
    }

    fun getSelectedWgSource(ctx: Context): ServerSourceItem? {
        val list = getWgSources(ctx)
        if (list.isEmpty()) return null
        val savedUrl = prefs(ctx).getString(KEY_SELECTED_WG_URL, "").orEmpty()
        return list.firstOrNull { it.url == savedUrl } ?: list.first()
    }

    fun setSelectedWgSource(ctx: Context, item: ServerSourceItem) {
        prefs(ctx).edit().putString(KEY_SELECTED_WG_URL, item.url).apply()
    }

    fun setSelectedVpnGateSource(ctx: Context, item: ServerSourceItem) {
        prefs(ctx).edit().putString(KEY_SELECTED_VPNGATE_URL, item.url).apply()
    }

    private fun ensureValidSelections(ctx: Context, parsed: UnifiedServerSources) {
        val sp = prefs(ctx)
        val edit = sp.edit()
        if (parsed.proxy.isNotEmpty()) {
            val cur = sp.getString(KEY_SELECTED_PROXY_URL, "").orEmpty()
            if (parsed.proxy.none { it.url == cur }) {
                edit.putString(KEY_SELECTED_PROXY_URL, parsed.proxy.first().url)
            }
        }
        if (parsed.wg.isNotEmpty()) {
            val cur = sp.getString(KEY_SELECTED_WG_URL, "").orEmpty()
            if (parsed.wg.none { it.url == cur }) {
                edit.putString(KEY_SELECTED_WG_URL, parsed.wg.first().url)
            }
        }
        if (parsed.vpngate.isNotEmpty()) {
            val cur = sp.getString(KEY_SELECTED_VPNGATE_URL, "").orEmpty()
            if (parsed.vpngate.none { it.url == cur }) {
                edit.putString(KEY_SELECTED_VPNGATE_URL, parsed.vpngate.first().url)
            }
        }
        edit.apply()
    }

    /**
     * Mendukung 2 format:
     * 1) Format baru terpisah: { "vpngate": [...], "proxy": [...], "wg": [...] }
     * 2) Format lama (backwards-compatible): { "mirrors": [...] } atau array langsung [...]
     */
    fun parseUnifiedJson(raw: String): UnifiedServerSources {
        val trimmed = raw.trim()
        if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            return UnifiedServerSources(
                vpngate = parseArray(arr, "vpngate", "csv"),
                proxy = fallbackDefaults().proxy,
                wg = emptyList()
            )
        }

        val root = JSONObject(trimmed)
        val vpngateArr = root.optJSONArray("vpngate") ?: root.optJSONArray("mirrors")
        val proxyArr = root.optJSONArray("proxy")
        val wgArr = root.optJSONArray("wg") ?: root.optJSONArray("wireguard")

        val vpngateList = if (vpngateArr != null) parseArray(vpngateArr, "vpngate", "csv") else emptyList()
        val proxyList = if (proxyArr != null) parseArray(proxyArr, "proxy", "json") else emptyList()
        val wgList = if (wgArr != null) parseArray(wgArr, "wg", "json") else emptyList()

        return UnifiedServerSources(
            vpngate = vpngateList,
            proxy = if (proxyList.isNotEmpty()) proxyList else fallbackDefaults().proxy,
            wg = wgList
        )
    }

    private fun parseArray(arr: JSONArray, category: String, defaultType: String): List<ServerSourceItem> {
        val result = ArrayList<ServerSourceItem>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = obj.optString("url").trim()
            if (url.isBlank()) continue
            val id = obj.optString("id").trim().ifBlank { "${category}_$i" }
            val name = obj.optString("name").trim().ifBlank { id }
            val type = obj.optString("type").trim().lowercase().ifBlank { defaultType }
            result.add(
                ServerSourceItem(
                    id = id,
                    name = name,
                    type = type,
                    url = url,
                    category = category
                )
            )
        }
        return result
    }

    private fun fetchText(targetUrl: String): String {
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 20000
            setRequestProperty("User-Agent", "VPNGATEr-Android/1.0")
        }
        return try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP ${conn.responseCode}")
            }
            BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}