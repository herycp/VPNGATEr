package com.vpngater.app.engine

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class OpenVpnEngineType(val label: String) {
    ICS_NATIVE("Native (ics-openvpn)"),
    ALT_PURE_KOTLIN("Alternative (Pure Kotlin / Proxy Ready)")
}

enum class SstpEngineType(val label: String) {
    KITTOKU_OSC("Default (kittoku.osc)"),
    ALT_PURE_KOTLIN("Alternative (Pure Kotlin + Anti-Fake DNS + Frag)")
}

enum class L2tpEngineType(val label: String) {
    BUILTIN_IPSEC("Built-in L2TP/IPsec Engine (Pure Kotlin)")
}

enum class CloudflareMode(val label: String) {
    DNS_ONLY("DNS 1.1.1.1 Only"),
    WARP_TUNNEL("Cloudflare WARP (WireGuard)"),
    WARP_ANTI_FILTER("WARP + Noise / AmneziaWG")
}

object EnginePrefs {
    private const val PREFS_NAME = "vpngater_engine_prefs"

    private const val KEY_OVPN_ENGINE = "ovpn_engine"
    private const val KEY_SSTP_ENGINE = "sstp_engine"
    private const val KEY_L2TP_ENGINE = "l2tp_engine"
    private const val KEY_CF_MODE = "cloudflare_mode"
    private const val KEY_WG_CONFIG_RAW = "wg_config_raw"
    private const val KEY_WARP_ENDPOINT = "warp_endpoint_override"

    private const val KEY_PROXY_ENABLED = "proxy_mode_enabled"
    private const val KEY_PROXY_PORT = "proxy_port"
    private const val KEY_PROXY_LAN_SHARE = "proxy_lan_share"
    private const val KEY_PROXY_AUTH_ENABLED = "proxy_auth_enabled"
    private const val KEY_PROXY_USER = "proxy_user"
    private const val KEY_PROXY_PASS = "proxy_pass"

    private const val KEY_UPSTREAM_PROXY_ENABLED = "upstream_proxy_enabled"
    private const val KEY_UPSTREAM_PROXY_PROTOCOL = "upstream_proxy_protocol"
    private const val KEY_UPSTREAM_PROXY_HOST = "upstream_proxy_host"
    private const val KEY_UPSTREAM_PROXY_PORT = "upstream_proxy_port"
    private const val KEY_UPSTREAM_PROXY_USER = "upstream_proxy_user"
    private const val KEY_UPSTREAM_PROXY_PASS = "upstream_proxy_pass"
    private const val KEY_UPSTREAM_PROXY_DISCOVER = "upstream_proxy_for_discover"

    private const val KEY_RUN_BACKGROUND = "run_on_background"
    private const val KEY_AUTO_RETRY = "auto_retry_enabled"
    private const val KEY_AUTO_RETRY_MAX = "auto_retry_max"
    private const val KEY_AUTO_RETRY_BASE_MS = "auto_retry_base_ms"

    private val _proxyModeFlow = MutableStateFlow(false)
    val proxyModeFlow: StateFlow<Boolean> = _proxyModeFlow.asStateFlow()

    private var flowInitialized = false

    private fun p(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).also {
            if (!flowInitialized) {
                flowInitialized = true
                _proxyModeFlow.value = it.getBoolean(KEY_PROXY_ENABLED, false)
            }
        }

    fun getOpenVpnEngine(ctx: Context): OpenVpnEngineType =
        OpenVpnEngineType.entries.firstOrNull { it.name == p(ctx).getString(KEY_OVPN_ENGINE, null) }
            ?: OpenVpnEngineType.ICS_NATIVE

    fun setOpenVpnEngine(ctx: Context, type: OpenVpnEngineType) {
        p(ctx).edit().putString(KEY_OVPN_ENGINE, type.name).apply()
    }

    fun getSstpEngine(ctx: Context): SstpEngineType =
        SstpEngineType.entries.firstOrNull { it.name == p(ctx).getString(KEY_SSTP_ENGINE, null) }
            ?: SstpEngineType.KITTOKU_OSC

    fun setSstpEngine(ctx: Context, type: SstpEngineType) {
        p(ctx).edit().putString(KEY_SSTP_ENGINE, type.name).apply()
    }

    fun getL2tpEngine(ctx: Context): L2tpEngineType = L2tpEngineType.BUILTIN_IPSEC

    fun setL2tpEngine(ctx: Context, type: L2tpEngineType) {
        p(ctx).edit().putString(KEY_L2TP_ENGINE, L2tpEngineType.BUILTIN_IPSEC.name).apply()
    }

    fun getCloudflareMode(ctx: Context): CloudflareMode =
        CloudflareMode.entries.firstOrNull { it.name == p(ctx).getString(KEY_CF_MODE, null) }
            ?: CloudflareMode.DNS_ONLY

    fun setCloudflareMode(ctx: Context, mode: CloudflareMode) {
        p(ctx).edit().putString(KEY_CF_MODE, mode.name).apply()
    }

    fun getWireGuardConfigRaw(ctx: Context): String =
        p(ctx).getString(KEY_WG_CONFIG_RAW, "").orEmpty()

    fun setWireGuardConfigRaw(ctx: Context, raw: String) {
        p(ctx).edit().putString(KEY_WG_CONFIG_RAW, raw).apply()
    }

    fun getWarpEndpointOverride(ctx: Context): String =
        p(ctx).getString(KEY_WARP_ENDPOINT, "").orEmpty()

    fun setWarpEndpointOverride(ctx: Context, endpoint: String) {
        p(ctx).edit().putString(KEY_WARP_ENDPOINT, endpoint.trim()).apply()
    }

    fun isProxyModeEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_PROXY_ENABLED, false)

    fun setProxyModeEnabled(ctx: Context, enabled: Boolean) {
        p(ctx).edit().putBoolean(KEY_PROXY_ENABLED, enabled).apply()
        _proxyModeFlow.value = enabled
    }

    fun getProxyPort(ctx: Context): Int = p(ctx).getInt(KEY_PROXY_PORT, 10808).coerceIn(1024, 65535)
    fun setProxyPort(ctx: Context, port: Int) =
        p(ctx).edit().putInt(KEY_PROXY_PORT, port.coerceIn(1024, 65535)).apply()

    fun isProxyLanShare(ctx: Context): Boolean = p(ctx).getBoolean(KEY_PROXY_LAN_SHARE, false)
    fun setProxyLanShare(ctx: Context, enabled: Boolean) =
        p(ctx).edit().putBoolean(KEY_PROXY_LAN_SHARE, enabled).apply()

    fun getProxyAuth(ctx: Context): ProxyAuth? {
        if (!p(ctx).getBoolean(KEY_PROXY_AUTH_ENABLED, false)) return null
        val u = p(ctx).getString(KEY_PROXY_USER, "").orEmpty()
        val pw = p(ctx).getString(KEY_PROXY_PASS, "").orEmpty()
        return if (u.isNotBlank()) ProxyAuth(u, pw) else null
    }

    fun setProxyAuth(ctx: Context, enabled: Boolean, user: String, pass: String) {
        p(ctx).edit()
            .putBoolean(KEY_PROXY_AUTH_ENABLED, enabled)
            .putString(KEY_PROXY_USER, user)
            .putString(KEY_PROXY_PASS, pass)
            .apply()
    }

    fun isUpstreamProxyEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_UPSTREAM_PROXY_ENABLED, false)
    fun getUpstreamProxyProtocol(ctx: Context): String =
        p(ctx).getString(KEY_UPSTREAM_PROXY_PROTOCOL, "http").orEmpty().ifBlank { "http" }
    fun getUpstreamProxyHost(ctx: Context): String = p(ctx).getString(KEY_UPSTREAM_PROXY_HOST, "").orEmpty()
    fun getUpstreamProxyPort(ctx: Context): Int = p(ctx).getInt(KEY_UPSTREAM_PROXY_PORT, 8080)
    fun getUpstreamProxyUser(ctx: Context): String = p(ctx).getString(KEY_UPSTREAM_PROXY_USER, "").orEmpty()
    fun getUpstreamProxyPass(ctx: Context): String = p(ctx).getString(KEY_UPSTREAM_PROXY_PASS, "").orEmpty()

    fun setUpstreamProxy(
        ctx: Context,
        enabled: Boolean,
        host: String,
        port: Int,
        user: String,
        pass: String,
        protocol: String = getUpstreamProxyProtocol(ctx)
    ) {
        p(ctx).edit()
            .putBoolean(KEY_UPSTREAM_PROXY_ENABLED, enabled)
            .putString(KEY_UPSTREAM_PROXY_PROTOCOL, protocol.lowercase().ifBlank { "http" })
            .putString(KEY_UPSTREAM_PROXY_HOST, host.trim())
            .putInt(KEY_UPSTREAM_PROXY_PORT, port.coerceIn(1, 65535))
            .putString(KEY_UPSTREAM_PROXY_USER, user)
            .putString(KEY_UPSTREAM_PROXY_PASS, pass)
            .apply()
    }

    fun isUpstreamProxyForDiscover(ctx: Context): Boolean =
        p(ctx).getBoolean(KEY_UPSTREAM_PROXY_DISCOVER, false)

    fun setUpstreamProxyForDiscover(ctx: Context, enabled: Boolean) =
        p(ctx).edit().putBoolean(KEY_UPSTREAM_PROXY_DISCOVER, enabled).apply()

    fun isRunOnBackground(ctx: Context): Boolean = p(ctx).getBoolean(KEY_RUN_BACKGROUND, true)
    fun setRunOnBackground(ctx: Context, enabled: Boolean) =
        p(ctx).edit().putBoolean(KEY_RUN_BACKGROUND, enabled).apply()

    fun isAutoRetryEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_AUTO_RETRY, true)
    fun setAutoRetryEnabled(ctx: Context, enabled: Boolean) =
        p(ctx).edit().putBoolean(KEY_AUTO_RETRY, enabled).apply()

    fun getAutoRetryMax(ctx: Context): Int = p(ctx).getInt(KEY_AUTO_RETRY_MAX, 5).coerceIn(1, 20)
    fun setAutoRetryMax(ctx: Context, max: Int) =
        p(ctx).edit().putInt(KEY_AUTO_RETRY_MAX, max.coerceIn(1, 20)).apply()

    fun getAutoRetryBaseMs(ctx: Context): Long = p(ctx).getLong(KEY_AUTO_RETRY_BASE_MS, 2500L).coerceIn(1000L, 15000L)
    fun setAutoRetryBaseMs(ctx: Context, ms: Long) =
        p(ctx).edit().putLong(KEY_AUTO_RETRY_BASE_MS, ms.coerceIn(1000L, 15000L)).apply()
}