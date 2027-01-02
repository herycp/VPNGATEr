package com.vpngater.app.utils

import android.content.Context
import android.content.SharedPreferences
import com.vpngater.app.models.AppFilterProfile
import com.vpngater.app.models.DohProvider
import com.vpngater.app.models.FilterMode
import com.vpngater.app.models.HostFilterProfile
import com.vpngater.app.models.IpRoutingMode
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Penyimpanan preferensi terpusat untuk seluruh aturan tunneling modern,
 * server DoH, MTU, serta CRUD profil App Filtering dan IP/Host Filtering.
 *
 * Catatan revisi: sisa flag `cloudflare_routing_enabled` sudah dibersihkan
 * agar tidak ada lagi `CloudflareDNS=ON` yang bocor dari preferensi lama.
 */
object TunnelConfigPrefs {

    private const val PREF_NAME = "vpngater_tunnel_rules_prefs"

    private const val KEY_LEGACY_CLOUDFLARE_ROUTING = "cloudflare_routing_enabled"
    private const val KEY_CLIENT_DNS = "client_dns_enabled"
    private const val KEY_DOH_ONLY = "doh_only_enabled"
    private const val KEY_DOH_PROVIDER_ID = "selected_doh_provider_id"
    private const val KEY_CUSTOM_DOH_URL = "custom_doh_url"
    private const val KEY_IP_ROUTING_MODE = "ip_routing_mode"
    private const val KEY_BYPASS_LAN = "bypass_lan_enabled"
    private const val KEY_PRIVATE_ROUTING = "private_routing_enabled"
    private const val KEY_PRIVATE_SUBNETS = "private_routing_subnets"
    private const val KEY_CUSTOM_MTU_ENABLED = "custom_mtu_enabled"
    private const val KEY_CUSTOM_MTU_VALUE = "custom_mtu_value"

    private const val KEY_APP_FILTER_ENABLED = "app_filter_enabled"
    private const val KEY_APP_FILTER_PROFILES_JSON = "app_filter_profiles_json"
    private const val KEY_ACTIVE_APP_PROFILE_ID = "active_app_filter_profile_id"

    private const val KEY_HOST_FILTER_ENABLED = "host_filter_enabled"
    private const val KEY_HOST_FILTER_PROFILES_JSON = "host_filter_profiles_json"
    private const val KEY_ACTIVE_HOST_PROFILE_ID = "active_host_filter_profile_id"

    private const val KEY_SELECTED_SERVER_HOST = "dashboard_selected_server_host"
    private const val KEY_SELECTED_PROTOCOL = "dashboard_selected_protocol"

    val DEFAULT_LAN_SUBNETS: Set<String> = linkedSetOf(
        "10.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16"
    )

    private fun prefs(context: Context): SharedPreferences {
        val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (sp.contains(KEY_LEGACY_CLOUDFLARE_ROUTING)) {
            sp.edit().remove(KEY_LEGACY_CLOUDFLARE_ROUTING).apply()
        }
        return sp
    }

    /**
     * Stub kompatibilitas: selalu mengembalikan `false` dan menghapus sisa key lama
     * apabila ada komponen lain yang masih memanggil fungsi ini.
     */
    @Deprecated("Flag CloudflareDNS sudah dihapus dari Rules")
    fun isCloudflareRoutingEnabled(context: Context): Boolean {
        prefs(context)
        return false
    }

    @Deprecated("Flag CloudflareDNS sudah dihapus dari Rules")
    fun setCloudflareRoutingEnabled(context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        prefs(context).edit().remove(KEY_LEGACY_CLOUDFLARE_ROUTING).apply()
    }

    // --- Client DNS ---
    fun isClientDnsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CLIENT_DNS, false)

    fun setClientDnsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLIENT_DNS, enabled).apply()
    }

    // --- DNS over HTTPS Only & Provider ---
    fun isDohOnlyEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DOH_ONLY, false)

    fun setDohOnlyEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DOH_ONLY, enabled).apply()
    }

    fun getSelectedDohProviderId(context: Context): String =
        prefs(context).getString(KEY_DOH_PROVIDER_ID, DohProvider.BUILT_IN.first().id)
            ?: DohProvider.BUILT_IN.first().id

    fun setSelectedDohProviderId(context: Context, providerId: String) {
        prefs(context).edit().putString(KEY_DOH_PROVIDER_ID, providerId).apply()
    }

    fun getCustomDohUrl(context: Context): String =
        prefs(context).getString(KEY_CUSTOM_DOH_URL, "") ?: ""

    fun setCustomDohUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_CUSTOM_DOH_URL, url.trim()).apply()
    }

    fun getEffectiveDohProvider(context: Context): DohProvider {
        return DohProvider.findById(getSelectedDohProviderId(context))
    }

    fun getEffectiveDohUrl(context: Context): String {
        val provider = getEffectiveDohProvider(context)
        return if (provider.id == DohProvider.CUSTOM_ID) {
            getCustomDohUrl(context).ifBlank { DohProvider.BUILT_IN.first().dohUrl }
        } else {
            provider.dohUrl
        }
    }

    // --- IPv4 / IPv6 Routing Mode ---
    fun getIpRoutingMode(context: Context): IpRoutingMode {
        val raw = prefs(context).getString(KEY_IP_ROUTING_MODE, IpRoutingMode.DUAL_STACK.name)
        return IpRoutingMode.entries.firstOrNull { it.name == raw } ?: IpRoutingMode.DUAL_STACK
    }

    fun setIpRoutingMode(context: Context, mode: IpRoutingMode) {
        prefs(context).edit().putString(KEY_IP_ROUTING_MODE, mode.name).apply()
    }

    // --- Bypass LAN (Local Network Routing) ---
    fun isBypassLanEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BYPASS_LAN, true)

    fun setBypassLanEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BYPASS_LAN, enabled).apply()
    }

    // --- Private Network Routing ---
    fun isPrivateRoutingEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PRIVATE_ROUTING, false)

    fun setPrivateRoutingEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PRIVATE_ROUTING, enabled).apply()
    }

    fun getPrivateSubnets(context: Context): Set<String> {
        val raw = prefs(context).getStringSet(KEY_PRIVATE_SUBNETS, null)
        return if (raw.isNullOrEmpty()) DEFAULT_LAN_SUBNETS.toSet() else raw.toSortedSet()
    }

    fun setPrivateSubnets(context: Context, subnets: Set<String>) {
        val clean = subnets.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        prefs(context).edit()
            .putStringSet(KEY_PRIVATE_SUBNETS, if (clean.isEmpty()) DEFAULT_LAN_SUBNETS else clean)
            .apply()
    }

    // --- Custom MTU ---
    fun isCustomMtuEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CUSTOM_MTU_ENABLED, false)

    fun setCustomMtuEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CUSTOM_MTU_ENABLED, enabled).apply()
    }

    fun getCustomMtuValue(context: Context): Int =
        prefs(context).getInt(KEY_CUSTOM_MTU_VALUE, 1420).coerceIn(576, 1500)

    fun setCustomMtuValue(context: Context, mtu: Int) {
        prefs(context).edit().putInt(KEY_CUSTOM_MTU_VALUE, mtu.coerceIn(576, 1500)).apply()
    }

    // --- Dashboard Selected Server & Protocol ---
    fun getSelectedServerHost(context: Context): String =
        prefs(context).getString(KEY_SELECTED_SERVER_HOST, "") ?: ""

    fun setSelectedServerHost(context: Context, host: String) {
        prefs(context).edit().putString(KEY_SELECTED_SERVER_HOST, host).apply()
    }

    fun getSelectedProtocol(context: Context): String =
        prefs(context).getString(KEY_SELECTED_PROTOCOL, "OPENVPN_TCP") ?: "OPENVPN_TCP"

    fun setSelectedProtocol(context: Context, protocolName: String) {
        prefs(context).edit().putString(KEY_SELECTED_PROTOCOL, protocolName).apply()
    }

    // =========================================================================
    // APP FILTER PROFILES (BLACKLIST / WHITELIST)
    // =========================================================================

    fun isAppFilterEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_APP_FILTER_ENABLED, false)

    fun setAppFilterEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_APP_FILTER_ENABLED, enabled).apply()
    }

    fun getAppFilterProfiles(context: Context): List<AppFilterProfile> {
        val raw = prefs(context).getString(KEY_APP_FILTER_PROFILES_JSON, null)
        if (raw.isNullOrBlank()) {
            val defaults = createDefaultAppProfiles(context)
            saveAppFilterProfiles(context, defaults)
            return defaults
        }
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<AppFilterProfile>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
                val name = obj.optString("name").ifBlank { "Profil Aplikasi ${i + 1}" }
                val mode = FilterMode.fromName(obj.optString("mode"))
                val pkgArr = obj.optJSONArray("packages") ?: JSONArray()
                val packages = linkedSetOf<String>()
                for (j in 0 until pkgArr.length()) {
                    val pkg = pkgArr.optString(j).trim()
                    if (pkg.isNotEmpty()) packages.add(pkg)
                }
                result.add(AppFilterProfile(id = id, name = name, mode = mode, packages = packages))
            }
            if (result.isEmpty()) {
                val defaults = createDefaultAppProfiles(context)
                saveAppFilterProfiles(context, defaults)
                defaults
            } else {
                result
            }
        } catch (_: Exception) {
            val defaults = createDefaultAppProfiles(context)
            saveAppFilterProfiles(context, defaults)
            defaults
        }
    }

    private fun createDefaultAppProfiles(context: Context): List<AppFilterProfile> {
        val legacyExcluded = linkedSetOf(context.packageName, "com.google.android.projection.gearhead")
        try {
            com.vpngater.app.App.instance?.excludedAppDao?.getAllExcludedApps()
                ?.forEach { legacyExcluded.add(it.packageName) }
        } catch (_: Exception) {
        }

        return listOf(
            AppFilterProfile(
                id = "default_app_blacklist",
                name = "Banking & Lokal",
                mode = FilterMode.BLACKLIST,
                packages = legacyExcluded
            ),
            AppFilterProfile(
                id = "default_app_whitelist",
                name = "Browser & Game Saja",
                mode = FilterMode.WHITELIST,
                packages = linkedSetOf("com.android.chrome")
            )
        )
    }

    fun saveAppFilterProfiles(context: Context, profiles: List<AppFilterProfile>) {
        val arr = JSONArray()
        profiles.forEach { profile ->
            val obj = JSONObject()
            obj.put("id", profile.id)
            obj.put("name", profile.name)
            obj.put("mode", profile.mode.name)
            val pkgArr = JSONArray()
            profile.packages.forEach { pkgArr.put(it) }
            obj.put("packages", pkgArr)
            arr.put(obj)
        }
        prefs(context).edit().putString(KEY_APP_FILTER_PROFILES_JSON, arr.toString()).apply()
    }

    fun upsertAppFilterProfile(context: Context, profile: AppFilterProfile) {
        val list = getAppFilterProfiles(context).toMutableList()
        val idx = list.indexOfFirst { it.id == profile.id }
        if (idx >= 0) list[idx] = profile else list.add(profile)
        saveAppFilterProfiles(context, list)
    }

    fun deleteAppFilterProfile(context: Context, profileId: String) {
        val list = getAppFilterProfiles(context).filterNot { it.id == profileId }
        saveAppFilterProfiles(context, list)
        if (getActiveAppProfileId(context) == profileId) {
            setActiveAppProfileId(context, list.firstOrNull()?.id ?: "")
        }
    }

    fun getActiveAppProfileId(context: Context): String {
        val stored = prefs(context).getString(KEY_ACTIVE_APP_PROFILE_ID, "") ?: ""
        val profiles = getAppFilterProfiles(context)
        return if (profiles.any { it.id == stored }) stored else (profiles.firstOrNull()?.id ?: "")
    }

    fun setActiveAppProfileId(context: Context, profileId: String) {
        prefs(context).edit().putString(KEY_ACTIVE_APP_PROFILE_ID, profileId).apply()
    }

    fun getActiveAppProfile(context: Context): AppFilterProfile? {
        val activeId = getActiveAppProfileId(context)
        return getAppFilterProfiles(context).firstOrNull { it.id == activeId }
    }

    // =========================================================================
    // IP / HOST FILTER PROFILES (BLACKLIST / WHITELIST)
    // =========================================================================

    fun isHostFilterEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HOST_FILTER_ENABLED, false)

    fun setHostFilterEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HOST_FILTER_ENABLED, enabled).apply()
    }

    fun getHostFilterProfiles(context: Context): List<HostFilterProfile> {
        val raw = prefs(context).getString(KEY_HOST_FILTER_PROFILES_JSON, null)
        if (raw.isNullOrBlank()) {
            val defaults = createDefaultHostProfiles()
            saveHostFilterProfiles(context, defaults)
            return defaults
        }
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<HostFilterProfile>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
                val name = obj.optString("name").ifBlank { "Profil Host ${i + 1}" }
                val mode = FilterMode.fromName(obj.optString("mode"))
                val entryArr = obj.optJSONArray("entries") ?: JSONArray()
                val entries = linkedSetOf<String>()
                for (j in 0 until entryArr.length()) {
                    val item = entryArr.optString(j).trim()
                    if (item.isNotEmpty()) entries.add(item)
                }
                result.add(HostFilterProfile(id = id, name = name, mode = mode, entries = entries))
            }
            if (result.isEmpty()) {
                val defaults = createDefaultHostProfiles()
                saveHostFilterProfiles(context, defaults)
                defaults
            } else {
                result
            }
        } catch (_: Exception) {
            val defaults = createDefaultHostProfiles()
            saveHostFilterProfiles(context, defaults)
            defaults
        }
    }

    private fun createDefaultHostProfiles(): List<HostFilterProfile> {
        return listOf(
            HostFilterProfile(
                id = "default_host_blacklist",
                name = "Intranet & Lokal",
                mode = FilterMode.BLACKLIST,
                entries = linkedSetOf("192.168.0.0/16", "10.0.0.0/8", "172.16.0.0/12")
            ),
            HostFilterProfile(
                id = "default_host_whitelist",
                name = "Situs Target Saja",
                mode = FilterMode.WHITELIST,
                entries = linkedSetOf("ipleak.net", "1.1.1.1/32")
            )
        )
    }

    fun saveHostFilterProfiles(context: Context, profiles: List<HostFilterProfile>) {
        val arr = JSONArray()
        profiles.forEach { profile ->
            val obj = JSONObject()
            obj.put("id", profile.id)
            obj.put("name", profile.name)
            obj.put("mode", profile.mode.name)
            val entryArr = JSONArray()
            profile.entries.forEach { entryArr.put(it) }
            obj.put("entries", entryArr)
            arr.put(obj)
        }
        prefs(context).edit().putString(KEY_HOST_FILTER_PROFILES_JSON, arr.toString()).apply()
    }

    fun upsertHostFilterProfile(context: Context, profile: HostFilterProfile) {
        val list = getHostFilterProfiles(context).toMutableList()
        val idx = list.indexOfFirst { it.id == profile.id }
        if (idx >= 0) list[idx] = profile else list.add(profile)
        saveHostFilterProfiles(context, list)
    }

    fun deleteHostFilterProfile(context: Context, profileId: String) {
        val list = getHostFilterProfiles(context).filterNot { it.id == profileId }
        saveHostFilterProfiles(context, list)
        if (getActiveHostProfileId(context) == profileId) {
            setActiveHostProfileId(context, list.firstOrNull()?.id ?: "")
        }
    }

    fun getActiveHostProfileId(context: Context): String {
        val stored = prefs(context).getString(KEY_ACTIVE_HOST_PROFILE_ID, "") ?: ""
        val profiles = getHostFilterProfiles(context)
        return if (profiles.any { it.id == stored }) stored else (profiles.firstOrNull()?.id ?: "")
    }

    fun setActiveHostProfileId(context: Context, profileId: String) {
        prefs(context).edit().putString(KEY_ACTIVE_HOST_PROFILE_ID, profileId).apply()
    }

    fun getActiveHostProfile(context: Context): HostFilterProfile? {
        val activeId = getActiveHostProfileId(context)
        return getHostFilterProfiles(context).firstOrNull { it.id == activeId }
    }
}