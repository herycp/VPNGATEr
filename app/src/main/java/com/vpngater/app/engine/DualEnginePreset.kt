package com.vpngater.app.engine

import android.content.Context

enum class EnginePreset(
    val title: String,
    val description: String
) {
    LEGACY_DEFAULT(
        title = "Preset Bawaan (VPNGATEr)",
        description = "Memakai engine lama, DNS-only, tanpa proxy lokal."
    ),
    DUAL_ENGINE_BALANCED(
        title = "Preset Dual Engine + Watchdog",
        description = "Aktifkan alternatif SSTP/L2TP, background watchdog, dan auto-retry."
    ),
    CLOUDFLARE_PROXY_PRO(
        title = "Preset WARP + Proxy Mode",
        description = "Dual engine + Cloudflare WARP/Noise + SOCKS5/HTTP proxy lokal."
    )
}

object DualEnginePresetManager {

    fun applyPreset(context: Context, preset: EnginePreset) {
        when (preset) {
            EnginePreset.LEGACY_DEFAULT -> {
                EnginePrefs.setOpenVpnEngine(context, OpenVpnEngineType.ICS_NATIVE)
                EnginePrefs.setSstpEngine(context, SstpEngineType.KITTOKU_OSC)
                EnginePrefs.setL2tpEngine(context, L2tpEngineType.SYSTEM_GUIDE)
                EnginePrefs.setCloudflareMode(context, CloudflareMode.DNS_ONLY)
                EnginePrefs.setProxyModeEnabled(context, false)
                EnginePrefs.setRunOnBackground(context, false)
                EnginePrefs.setAutoRetryEnabled(context, false)
            }

            EnginePreset.DUAL_ENGINE_BALANCED -> {
                EnginePrefs.setOpenVpnEngine(context, OpenVpnEngineType.ICS_NATIVE)
                EnginePrefs.setSstpEngine(context, SstpEngineType.ALT_PURE_KOTLIN)
                EnginePrefs.setL2tpEngine(context, L2tpEngineType.BUILTIN_IPSEC)
                EnginePrefs.setCloudflareMode(context, CloudflareMode.WARP_TUNNEL)
                EnginePrefs.setProxyModeEnabled(context, false)
                EnginePrefs.setRunOnBackground(context, true)
                EnginePrefs.setAutoRetryEnabled(context, true)
            }

            EnginePreset.CLOUDFLARE_PROXY_PRO -> {
                EnginePrefs.setOpenVpnEngine(context, OpenVpnEngineType.ALT_PURE_KOTLIN)
                EnginePrefs.setSstpEngine(context, SstpEngineType.ALT_PURE_KOTLIN)
                EnginePrefs.setL2tpEngine(context, L2tpEngineType.BUILTIN_IPSEC)
                EnginePrefs.setCloudflareMode(context, CloudflareMode.WARP_ANTI_FILTER)
                EnginePrefs.setProxyModeEnabled(context, true)
                EnginePrefs.setRunOnBackground(context, true)
                EnginePrefs.setAutoRetryEnabled(context, true)
            }
        }
    }

    fun summary(context: Context): String {
        val ovpn = EnginePrefs.getOpenVpnEngine(context).label
        val sstp = EnginePrefs.getSstpEngine(context).label
        val l2tp = EnginePrefs.getL2tpEngine(context).label
        val cf = EnginePrefs.getCloudflareMode(context).label
        val proxy = if (EnginePrefs.isProxyModeEnabled(context)) {
            "ON (:${EnginePrefs.getProxyPort(context)})"
        } else {
            "OFF"
        }
        return "OVPN: $ovpn | SSTP: $sstp | L2TP: $l2tp | CF: $cf | Proxy: $proxy"
    }
}