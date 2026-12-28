package com.vpngater.app.utils

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.edit
import com.vpngater.app.App
import com.vpngater.app.models.DohProvider
import com.vpngater.app.models.FilterMode
import com.vpngater.app.models.IpRoutingMode
import com.vpngater.app.models.ResolvedTunnelRules
import de.blinkt.openvpn.VpnProfile
import kittoku.osc.preference.OscPrefKey
import vn.unlimit.softether.model.Route

/**
 * Penerjemah tunggal seluruh preferensi tunneling ke konfigurasi nyata untuk:
 * 1) OpenVPN (VpnProfile)
 * 2) SoftEther (ConnectionConfig routes & excludedApps)
 * 3) MS-SSTP (SharedPreferences OscPrefKey secara aman)
 */
object TunnelConfigApplicator {

    /**
     * Harus dipanggil di Dispatchers.IO karena berpotensi meresolusi nama host melalui DoH.
     */
    fun resolveRules(
        context: Context,
        serverIp: String,
        countryCode: String,
        dataUtil: DataUtil
    ): ResolvedTunnelRules {
        val cloudflareRouting = TunnelConfigPrefs.isCloudflareRoutingEnabled(context)
        val clientDns = TunnelConfigPrefs.isClientDnsEnabled(context)
        val dohOnly = TunnelConfigPrefs.isDohOnlyEnabled(context)
        val ipMode = TunnelConfigPrefs.getIpRoutingMode(context)
        val bypassLan = TunnelConfigPrefs.isBypassLanEnabled(context)
        val privateEnabled = TunnelConfigPrefs.isPrivateRoutingEnabled(context)
        val privateSubnets = TunnelConfigPrefs.getPrivateSubnets(context)
        val customMtuEnabled = TunnelConfigPrefs.isCustomMtuEnabled(context)
        val mtuValue = if (customMtuEnabled) TunnelConfigPrefs.getCustomMtuValue(context) else 1500

        val dohProvider = if (cloudflareRouting) {
            DohProvider.findById("cloudflare")
        } else {
            TunnelConfigPrefs.getEffectiveDohProvider(context)
        }
        val effectiveDohUrl = if (cloudflareRouting) {
            dohProvider.dohUrl
        } else {
            TunnelConfigPrefs.getEffectiveDohUrl(context)
        }

        val blockAds = dataUtil.getBooleanSetting(DataUtil.SETTING_BLOCK_ADS, false)
        val customDns = dataUtil.getBooleanSetting(DataUtil.USE_CUSTOM_DNS, false)
        val (primaryV4, secondaryV4) = when {
            cloudflareRouting || dohOnly || clientDns -> dohProvider.primaryIpv4 to dohProvider.secondaryIpv4
            blockAds -> "94.140.14.14" to "94.140.15.15"
            customDns -> (dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_1, "8.8.8.8") ?: "8.8.8.8") to
                (dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_2, "8.8.4.4")?.ifBlank { "8.8.4.4" } ?: "8.8.4.4")
            else -> "8.8.8.8" to "8.8.4.4"
        }

        val appFilterEnabled = TunnelConfigPrefs.isAppFilterEnabled(context)
        val activeAppProfile = if (appFilterEnabled) TunnelConfigPrefs.getActiveAppProfile(context) else null

        val hostFilterEnabled = TunnelConfigPrefs.isHostFilterEnabled(context)
        val activeHostProfile = if (hostFilterEnabled) TunnelConfigPrefs.getActiveHostProfile(context) else null

        val resolvedV4 = linkedSetOf<String>()
        val resolvedV6 = linkedSetOf<String>()
        if (activeHostProfile != null) {
            activeHostProfile.entries.forEach { entry ->
                val clean = entry.trim()
                when {
                    CidrAndRouteCalculator.isIpv4OrCidr(clean) -> {
                        resolvedV4.add(if (clean.contains("/")) clean else "$clean/32")
                    }
                    CidrAndRouteCalculator.isIpv6OrCidr(clean) -> {
                        resolvedV6.add(if (clean.contains("/")) clean else "$clean/128")
                    }
                    CidrAndRouteCalculator.isHostname(clean) -> {
                        val res = DohResolver.resolveHost(
                            rawHost = clean,
                            provider = dohProvider,
                            customDohUrl = TunnelConfigPrefs.getCustomDohUrl(context)
                        )
                        res.ipv4.forEach { resolvedV4.add("$it/32") }
                        res.ipv6.forEach { resolvedV6.add("$it/128") }
                    }
                }
            }
        }

        val rules = ResolvedTunnelRules(
            cloudflareRouting = cloudflareRouting,
            clientDns = clientDns,
            dohOnly = dohOnly,
            dohProvider = dohProvider,
            effectiveDohUrl = effectiveDohUrl,
            primaryDnsV4 = primaryV4,
            secondaryDnsV4 = secondaryV4,
            primaryDnsV6 = dohProvider.primaryIpv6,
            secondaryDnsV6 = dohProvider.secondaryIpv6,
            ipMode = ipMode,
            bypassLan = bypassLan,
            privateRoutingEnabled = privateEnabled,
            privateSubnets = privateSubnets,
            customMtuEnabled = customMtuEnabled,
            mtuValue = mtuValue,
            appFilterEnabled = appFilterEnabled,
            activeAppProfile = activeAppProfile,
            hostFilterEnabled = hostFilterEnabled,
            activeHostProfile = activeHostProfile,
            resolvedHostIpv4Cidrs = resolvedV4,
            resolvedHostIpv6Cidrs = resolvedV6,
            targetServerIp = serverIp,
            targetCountryCode = countryCode
        )

        logSummary(rules)
        return rules
    }

    private fun logSummary(rules: ResolvedTunnelRules) {
        val parts = mutableListOf<String>()
        parts.add("IP=${rules.ipMode.name}")
        if (rules.cloudflareRouting) parts.add("CloudflareDNS=ON(${rules.targetCountryCode})")
        if (rules.clientDns) parts.add("ClientDNS=ON")
        if (rules.dohOnly) parts.add("DoHOnly=${rules.dohProvider.name}")
        if (rules.bypassLan) parts.add("BypassLAN=ON")
        if (rules.privateRoutingEnabled) parts.add("PrivateSubnets=${rules.privateSubnets.size}")
        if (rules.customMtuEnabled) parts.add("MTU=${rules.mtuValue}")
        rules.activeAppProfile?.let {
            parts.add("AppFilter=${it.name}[${it.mode.displayLabel}:${it.packages.size}]")
        }
        rules.activeHostProfile?.let {
            parts.add("HostFilter=${it.name}[${it.mode.displayLabel}:${rules.resolvedHostIpv4Cidrs.size}v4/${rules.resolvedHostIpv6Cidrs.size}v6]")
        }
        AppLogger.info("Rules", parts.joinToString(" | "))
    }

    /**
     * Terapkan seluruh aturan ke profil OpenVPN (VpnProfile).
     */
    fun applyToOpenVpn(
        context: Context,
        profile: VpnProfile,
        rules: ResolvedTunnelRules,
        excludeAppsManager: ExcludeAppsManager
    ) {
        // 1. DNS Override (Client DNS / DoH / Cloudflare / AdBlock / Custom DNS)
        profile.mOverrideDNS = true
        profile.mDNS1 = rules.primaryDnsV4
        profile.mDNS2 = rules.secondaryDnsV4

        // 2. IPv4 Only vs IPv6 Only vs Dual Stack
        when (rules.ipMode) {
            IpRoutingMode.IPV4_ONLY -> {
                profile.mUseIPv6 = false
                profile.mUseDefaultRoutev6 = false
                profile.mUseDefaultRoute = true
            }
            IpRoutingMode.IPV6_ONLY -> {
                profile.mUseIPv6 = true
                profile.mIPv6Address = "${Ipv6Ula.getOrDerive(context)}/64"
                profile.mUseDefaultRoutev6 = true
                profile.mUseDefaultRoute = false
            }
            IpRoutingMode.DUAL_STACK -> {
                profile.mUseIPv6 = true
                profile.mIPv6Address = "${Ipv6Ula.getOrDerive(context)}/64"
                profile.mUseDefaultRoutev6 = true
                profile.mUseDefaultRoute = true
            }
        }

        // 3. Bypass LAN
        profile.mAllowLocalLAN = rules.bypassLan

        // 4. App Filtering Profile (Blacklist / Whitelist)
        val appProfile = rules.activeAppProfile
        if (rules.appFilterEnabled && appProfile != null) {
            val pkgs = LinkedHashSet(appProfile.packages)
            if (appProfile.mode == FilterMode.BLACKLIST) {
                // Pastikan aplikasi VPNGATEr sendiri tidak terkena loop VPN.
                pkgs.add(context.packageName)
                profile.mAllowedAppsVpnAreDisallowed = true
                profile.mAllowedAppsVpn = pkgs
            } else {
                // Whitelist: hanya paket yang ditandai yang lewat VPN.
                pkgs.remove(context.packageName)
                profile.mAllowedAppsVpnAreDisallowed = false
                profile.mAllowedAppsVpn = pkgs
            }
        } else {
            // Fallback ke manager exclude apps bawaan proyek.
            excludeAppsManager.configureSplitTunneling(profile)
        }

        // 5. Kumpulan custom directives OpenVPN (MTU, IP/Host Filter, Private Subnets, DoH-only).
        val customLines = mutableListOf<String>()
        if (rules.customMtuEnabled) {
            customLines.add("tun-mtu ${rules.mtuValue}")
            val mss = (rules.mtuValue - 40).coerceAtLeast(536)
            customLines.add("mssfix $mss")
        }

        if (rules.ipMode == IpRoutingMode.IPV4_ONLY) {
            customLines.add("pull-filter ignore \"ifconfig-ipv6\"")
            customLines.add("pull-filter ignore \"route-ipv6\"")
        }

        if (rules.dohOnly) {
            // Mode DoH only: hanya lalu lintas DNS/server DoH yang ditarik ke tunnel VPN.
            profile.mUseDefaultRoute = false
            profile.mUseDefaultRoutev6 = false
            customLines.add("route-nopull")
            customLines.add("route ${rules.primaryDnsV4} 255.255.255.255 vpn_gateway")
            customLines.add("route ${rules.secondaryDnsV4} 255.255.255.255 vpn_gateway")
            customLines.add("dhcp-option DNS ${rules.primaryDnsV4}")
            customLines.add("dhcp-option DNS ${rules.secondaryDnsV4}")
        } else {
            // Private network routing (hanya subnet tertentu lewat VPN).
            if (rules.privateRoutingEnabled && rules.privateSubnets.isNotEmpty()) {
                profile.mUseDefaultRoute = false
                customLines.add("route-nopull")
                rules.privateSubnets.forEach { raw ->
                    CidrAndRouteCalculator.parseIpv4Cidr(raw)?.let { cidr ->
                        customLines.add("route ${cidr.toNetworkAddress()} ${cidr.toNetmaskString()} vpn_gateway")
                    }
                }
            }

            // IP / Host Filtering (Blacklist / Whitelist)
            val hostProfile = rules.activeHostProfile
            if (rules.hostFilterEnabled && hostProfile != null && rules.resolvedHostIpv4Cidrs.isNotEmpty()) {
                if (hostProfile.mode == FilterMode.WHITELIST) {
                    profile.mUseDefaultRoute = false
                    customLines.add("route-nopull")
                    rules.resolvedHostIpv4Cidrs.forEach { raw ->
                        CidrAndRouteCalculator.parseIpv4Cidr(raw)?.let { cidr ->
                            customLines.add("route ${cidr.toNetworkAddress()} ${cidr.toNetmaskString()} vpn_gateway")
                        }
                    }
                } else {
                    // Blacklist: subnet/IP/host yang ditandai memakai net_gateway (bypass VPN).
                    rules.resolvedHostIpv4Cidrs.forEach { raw ->
                        CidrAndRouteCalculator.parseIpv4Cidr(raw)?.let { cidr ->
                            customLines.add("route ${cidr.toNetworkAddress()} ${cidr.toNetmaskString()} net_gateway")
                        }
                    }
                }
            }

            // Bypass LAN eksplisit untuk Android < 13 atau kompatibilitas tambahan.
            if (rules.bypassLan && !rules.privateRoutingEnabled &&
                (hostProfile == null || hostProfile.mode == FilterMode.BLACKLIST)
            ) {
                TunnelConfigPrefs.DEFAULT_LAN_SUBNETS.forEach { raw ->
                    CidrAndRouteCalculator.parseIpv4Cidr(raw)?.let { cidr ->
                        customLines.add("route ${cidr.toNetworkAddress()} ${cidr.toNetmaskString()} net_gateway")
                    }
                }
            }
        }

        if (customLines.isNotEmpty()) {
            profile.mUseCustomConfig = true
            val existing = profile.mCustomConfigOptions?.trim().orEmpty()
            val merged = (if (existing.isNotEmpty()) "$existing\n" else "") + customLines.joinToString("\n")
            profile.mCustomConfigOptions = merged
        }
    }

    /**
     * Menghasilkan daftar rute IPv4 SoftEther dengan dukungan penuh Bypass LAN,
     * Private Network Routing, DoH-only, dan IP/Host Filtering (Blacklist/Whitelist).
     */
    fun buildSoftEtherRoutes(rules: ResolvedTunnelRules): List<Route> {
        if (rules.ipMode == IpRoutingMode.IPV6_ONLY) {
            AppLogger.warn("SoftEther", "Mode IPv6-only dipilih; rute default IPv4 dikosongkan.")
            return emptyList()
        }

        if (rules.dohOnly) {
            return listOf(
                Route(rules.primaryDnsV4, 32),
                Route(rules.secondaryDnsV4, 32)
            )
        }

        if (rules.privateRoutingEnabled && rules.privateSubnets.isNotEmpty()) {
            return rules.privateSubnets.mapNotNull { raw ->
                CidrAndRouteCalculator.parseIpv4Cidr(raw)?.let {
                    Route(it.toNetworkAddress(), it.prefixLength)
                }
            }.ifEmpty { listOf(Route("0.0.0.0", 0)) }
        }

        val hostProfile = rules.activeHostProfile
        if (rules.hostFilterEnabled && hostProfile != null && hostProfile.mode == FilterMode.WHITELIST) {
            val allowed = rules.resolvedHostIpv4Cidrs.mapNotNull { raw ->
                CidrAndRouteCalculator.parseIpv4Cidr(raw)?.let {
                    Route(it.toNetworkAddress(), it.prefixLength)
                }
            }
            if (allowed.isNotEmpty()) return allowed
        }

        val excludedCidrs = linkedSetOf<String>()
        if (rules.bypassLan) {
            excludedCidrs.addAll(TunnelConfigPrefs.DEFAULT_LAN_SUBNETS)
        }
        if (rules.hostFilterEnabled && hostProfile != null && hostProfile.mode == FilterMode.BLACKLIST) {
            excludedCidrs.addAll(rules.resolvedHostIpv4Cidrs)
        }

        if (excludedCidrs.isEmpty()) {
            return listOf(Route("0.0.0.0", 0))
        }

        // Pastikan IP server VPN sendiri tidak ikut diputar ke dalam tunnel (cegah routing loop).
        CidrAndRouteCalculator.parseIpv4Cidr(rules.targetServerIp)?.let {
            excludedCidrs.add("${it.toNetworkAddress()}/32")
        }

        return CidrAndRouteCalculator.subtractFromDefaultIpv4Route(excludedCidrs)
            .map { Route(it.toNetworkAddress(), it.prefixLength) }
            .ifEmpty { listOf(Route("0.0.0.0", 0)) }
    }

    /**
     * Menghitung daftar excludedApps SoftEther agar mendukung mode Blacklist maupun Whitelist.
     */
    fun buildSoftEtherExcludedApps(context: Context, rules: ResolvedTunnelRules): List<String> {
        val appProfile = rules.activeAppProfile
        if (!rules.appFilterEnabled || appProfile == null) {
            return App.instance?.excludedAppDao?.getAllExcludedApps().orEmpty()
                .map { it.packageName }
        }

        return if (appProfile.mode == FilterMode.BLACKLIST) {
            val excluded = linkedSetOf(context.packageName)
            excluded.addAll(appProfile.packages)
            excluded.toList()
        } else {
            // Whitelist: SoftEther menerima excludedApps, jadi kita kecualikan semua selain whitelist.
            val allowed = appProfile.packages
            val pm = context.packageManager
            val installedPackages = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledApplications(0)
                }
            } catch (_: Exception) {
                emptyList()
            }
            val excluded = linkedSetOf(context.packageName)
            installedPackages.forEach { info ->
                if (!allowed.contains(info.packageName)) {
                    excluded.add(info.packageName)
                }
            }
            excluded.toList()
        }
    }

    /**
     * Terapkan konfigurasi ke SharedPreferences MS-SSTP (OscPrefKey) secara aman.
     */
    fun applyToSstpPrefs(
        context: Context,
        prefs: SharedPreferences,
        targetHost: String,
        countryCode: String,
        serverName: String,
        sstpPort: Int,
        rules: ResolvedTunnelRules
    ) {
        val excludedApps = buildSoftEtherExcludedApps(context, rules).toSet()
        val enableIpv6 = rules.ipMode == IpRoutingMode.IPV6_ONLY

        prefs.edit {
            putString(OscPrefKey.HOME_HOSTNAME.toString(), targetHost)
            putString(OscPrefKey.HOME_COUNTRY.toString(), countryCode.uppercase())
            putString(OscPrefKey.HOME_SERVER_NAME.toString(), serverName)
            putString(OscPrefKey.HOME_USERNAME.toString(), "vpn")
            putString(OscPrefKey.HOME_PASSWORD.toString(), "vpn")
            putString(OscPrefKey.SSL_PORT.toString(), sstpPort.toString())
            putStringSet(OscPrefKey.ROUTE_EXCLUDED_APPS.toString(), excludedApps)
            putBoolean(OscPrefKey.PPP_IPv6_ENABLED.toString(), enableIpv6)
            putString(OscPrefKey.HOME_ULA_V6.toString(), Ipv6Ula.getOrDerive(context))

            // Key opsional (tidak gagal kompilasi bila versi submodul Open-SSTP-Client berbeda).
            findOscKey("DNS_DO_SPECIFY_CUSTOM")?.let { putBoolean(it, true) }
            findOscKey("DNS_CUSTOM_ADDRESS")?.let { putString(it, rules.primaryDnsV4) }
            findOscKey("PPP_IPv4_ENABLED")?.let {
                putBoolean(it, rules.ipMode != IpRoutingMode.IPV6_ONLY)
            }
            findOscKey("ROUTE_DO_ADD_DEFAULT_ROUTE")?.let {
                putBoolean(it, !rules.dohOnly && !rules.privateRoutingEnabled)
            }
            findOscKey("HOME_MTU")?.let {
                if (rules.customMtuEnabled) putString(it, rules.mtuValue.toString())
            }
            findOscKey("SSL_DO_VERIFY")?.let {
                val trustAll = App.instance?.dataUtil?.isTrustAllCerts ?: true
                putBoolean(it, !trustAll)
            }
        }
    }

    private fun findOscKey(enumName: String): String? {
        return try {
            OscPrefKey.values().firstOrNull { it.name == enumName }?.toString()
        } catch (_: Exception) {
            null
        }
    }
}