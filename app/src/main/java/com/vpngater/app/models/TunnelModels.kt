package com.vpngater.app.models

/**
 * Mode routing protokol IP untuk koneksi VPN.
 * DUAL_STACK : IPv4 & IPv6 aktif (default).
 * IPV4_ONLY  : Seluruh rute IPv6 dihapus agar stabil di server dual-stack bermasalah.
 * IPV6_ONLY  : Memprioritaskan rute IPv6 saja (memerlukan dukungan IPv6 di server VPN).
 */
enum class IpRoutingMode {
    DUAL_STACK,
    IPV4_ONLY,
    IPV6_ONLY
}

/**
 * Mode aturan penyaringan (berlaku untuk App Filtering maupun IP/Host Filtering).
 * BLACKLIST : Item yang ditandai TIDAK memakai VPN (bypass langsung ke jaringan lokal).
 * WHITELIST : HANYA item yang ditandai yang memakai VPN (sisanya bypass langsung).
 */
enum class FilterMode(val displayLabel: String) {
    BLACKLIST("Blacklist"),
    WHITELIST("Whitelist");

    companion object {
        fun fromName(raw: String?): FilterMode {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: BLACKLIST
        }
    }
}

/**
 * Daftar penyedia DNS over HTTPS (DoH) yang dapat dipilih pengguna.
 */
data class DohProvider(
    val id: String,
    val name: String,
    val dohUrl: String,
    val primaryIpv4: String,
    val secondaryIpv4: String,
    val primaryIpv6: String = "",
    val secondaryIpv6: String = "",
    val supportsJsonApi: Boolean = true
) {
    companion object {
        const val CUSTOM_ID = "custom"

        val BUILT_IN: List<DohProvider> = listOf(
            DohProvider(
                id = "cloudflare",
                name = "Cloudflare (1.1.1.1)",
                dohUrl = "https://cloudflare-dns.com/dns-query",
                primaryIpv4 = "1.1.1.1",
                secondaryIpv4 = "1.0.0.1",
                primaryIpv6 = "2606:4700:4700::1111",
                secondaryIpv6 = "2606:4700:4700::1001"
            ),
            DohProvider(
                id = "cloudflare_family",
                name = "Cloudflare Anti-Malware & Family",
                dohUrl = "https://family.cloudflare-dns.com/dns-query",
                primaryIpv4 = "1.1.1.3",
                secondaryIpv4 = "1.0.0.3",
                primaryIpv6 = "2606:4700:4700::1113",
                secondaryIpv6 = "2606:4700:4700::1003"
            ),
            DohProvider(
                id = "google",
                name = "Google Public DNS (8.8.8.8)",
                dohUrl = "https://dns.google/dns-query",
                primaryIpv4 = "8.8.8.8",
                secondaryIpv4 = "8.8.4.4",
                primaryIpv6 = "2001:4860:4860::8888",
                secondaryIpv6 = "2001:4860:4860::8844"
            ),
            DohProvider(
                id = "quad9",
                name = "Quad9 Secured (9.9.9.9)",
                dohUrl = "https://dns.quad9.net/dns-query",
                primaryIpv4 = "9.9.9.9",
                secondaryIpv4 = "149.112.112.112",
                primaryIpv6 = "2620:fe::fe",
                secondaryIpv6 = "2620:fe::9",
                supportsJsonApi = false
            ),
            DohProvider(
                id = "adguard",
                name = "AdGuard DNS (Ad-Block)",
                dohUrl = "https://dns.adguard-dns.com/dns-query",
                primaryIpv4 = "94.140.14.14",
                secondaryIpv4 = "94.140.15.15",
                primaryIpv6 = "2a10:50c0::ad1:ff",
                secondaryIpv6 = "2a10:50c0::ad2:ff",
                supportsJsonApi = false
            ),
            DohProvider(
                id = "controld",
                name = "Control D Unfiltered",
                dohUrl = "https://freedns.controld.com/p0",
                primaryIpv4 = "76.76.2.0",
                secondaryIpv4 = "76.76.10.0",
                primaryIpv6 = "2606:1a40::",
                secondaryIpv6 = "2606:1a40:1::",
                supportsJsonApi = false
            ),
            DohProvider(
                id = CUSTOM_ID,
                name = "Custom DoH URL",
                dohUrl = "",
                primaryIpv4 = "1.1.1.1",
                secondaryIpv4 = "1.0.0.1",
                primaryIpv6 = "2606:4700:4700::1111",
                secondaryIpv6 = "2606:4700:4700::1001"
            )
        )

        fun findById(id: String?): DohProvider {
            return BUILT_IN.firstOrNull { it.id == id } ?: BUILT_IN.first()
        }
    }
}

/**
 * Profil penyaringan aplikasi per-paket (App Filtering).
 */
data class AppFilterProfile(
    val id: String,
    val name: String,
    val mode: FilterMode,
    val packages: Set<String>
)

/**
 * Profil penyaringan alamat IP / CIDR / hostname (IP & Host Filtering).
 */
data class HostFilterProfile(
    val id: String,
    val name: String,
    val mode: FilterMode,
    val entries: Set<String>
)

/**
 * Snapshot teresolusi dari seluruh aturan tunneling saat tombol Connect ditekan.
 */
data class ResolvedTunnelRules(
    val cloudflareRouting: Boolean,
    val clientDns: Boolean,
    val dohOnly: Boolean,
    val dohProvider: DohProvider,
    val effectiveDohUrl: String,
    val primaryDnsV4: String,
    val secondaryDnsV4: String,
    val primaryDnsV6: String,
    val secondaryDnsV6: String,
    val ipMode: IpRoutingMode,
    val bypassLan: Boolean,
    val privateRoutingEnabled: Boolean,
    val privateSubnets: Set<String>,
    val customMtuEnabled: Boolean,
    val mtuValue: Int,
    val appFilterEnabled: Boolean,
    val activeAppProfile: AppFilterProfile?,
    val hostFilterEnabled: Boolean,
    val activeHostProfile: HostFilterProfile?,
    val resolvedHostIpv4Cidrs: Set<String>,
    val resolvedHostIpv6Cidrs: Set<String>,
    val targetServerIp: String,
    val targetCountryCode: String
)