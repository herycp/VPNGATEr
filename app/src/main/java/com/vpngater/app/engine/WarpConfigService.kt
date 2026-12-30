package com.vpngater.app.engine

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Layanan registrasi Cloudflare WARP (diporting langsung dari warp-register.sh),
 * fetcher daftar konfigurasi WireGuard siap pakai dari GitHub NVrabiei/wg-config-fetcher,
 * serta preferensi WireGuard Chaining untuk membungkus VPN lain.
 */

data class WarpRegisterOptions(
    val profileName: String = "",
    val deviceName: String = "",
    val deviceModel: String = "",
    val deviceType: String = "Linux",
    val locale: String = "en_US",
    val licenseKey: String = "",
    val dns: String = "1.1.1.1, 1.0.0.1, 2606:4700:4700::1111, 2606:4700:4700::1001",
    val mtu: Int = 1280,
    val allowedIps: String = "0.0.0.0/0, ::/0",
    val listenPort: Int = 0,
    val persistentKeepalive: Int = 5,
    val includeNoisePreset: Boolean = true,
    val endpointOverride: String = ""
)

data class WarpRegisterResult(
    val profile: WgProfile,
    val confText: String,
    val shareUri: String,
    val accountId: String,
    val deviceId: String,
    val accountType: String,
    val license: String,
    val created: String,
    val expires: String,
    val licenseApplied: Boolean,
    val verboseLog: String
)

data class WgImportSummary(
    val totalFound: Int,
    val added: Int,
    val duplicates: Int,
    val errors: List<String>
)

object WarpApiClient {
    const val WARP_API_URL = "https://api.cloudflareclient.com/v0a737/reg"

    fun register(opts: WarpRegisterOptions): WarpRegisterResult {
        val logBuf = StringBuilder()
        fun vlog(msg: String) {
            logBuf.append("[WARP] ").append(msg).append('\n')
        }

        // 1. Generate X25519 keypair (setara wg genkey | wg pubkey)
        val privBytes = WgX25519.generatePrivateKey()
        val pubBytes = WgX25519.publicKey(privBytes)
        val privateKey = WgUriParser.encodeBase64(privBytes)
        val publicKey = WgUriParser.encodeBase64(pubBytes)
        vlog("Generated public key: $publicKey")

        // 2. Format timestamp ISO-8601 UTC sesuai warp-register.sh
        val tosDate = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'+00:00'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())

        val payload = JSONObject().apply {
            put("key", publicKey)
            put("install_id", "")
            put("warp_enabled", true)
            put("tos", tosDate)
            put("type", opts.deviceType.ifBlank { "Linux" })
            put("locale", opts.locale.ifBlank { "en_US" })
            if (opts.deviceName.isNotBlank()) put("name", opts.deviceName.trim())
            if (opts.deviceModel.isNotBlank()) put("model", opts.deviceModel.trim())
        }
        vlog("POST $WARP_API_URL")

        val regRespText = httpJsonRequest("POST", WARP_API_URL, payload.toString(), null)
        val json = JSONObject(regRespText)

        val deviceId = json.optString("id", "")
        val token = json.optString("token", "")
        val created = json.optString("created", "-")

        val configObj = json.optJSONObject("config")
            ?: throw IOException("Respons WARP tidak valid: objek 'config' tidak ditemukan.")
        val peer0 = configObj.optJSONArray("peers")?.optJSONObject(0)
            ?: throw IOException("Respons WARP tidak valid: peers[0] tidak ditemukan.")
        val peerPubKey = peer0.optString("public_key", "").ifBlank {
            throw IOException("Respons WARP tidak valid: public_key peer kosong.")
        }

        val endpointObj = peer0.optJSONObject("endpoint")
        val apiEndpointHost = endpointObj?.optString("host", "").orEmpty()
        val finalEndpoint = opts.endpointOverride.trim().ifBlank {
            apiEndpointHost.ifBlank { "162.159.192.1:2408" }
        }
        vlog("Endpoint: $finalEndpoint (API: $apiEndpointHost)")

        val addrsObj = configObj.optJSONObject("interface")?.optJSONObject("addresses")
            ?: throw IOException("Respons WARP tidak valid: addresses tidak ditemukan.")
        val ipv4 = addrsObj.optString("v4", "").ifBlank {
            throw IOException("Respons WARP tidak valid: alamat IPv4 kosong.")
        }
        val ipv6 = addrsObj.optString("v6", "").takeIf { it.isNotBlank() && it != "null" }

        // Ekstrak client_id Base64 (3 byte reserved untuk Cloudflare WARP)
        val clientIdB64 = configObj.optString("client_id", "")
        val reservedBytes = if (clientIdB64.isNotBlank()) {
            runCatching { WgUriParser.decodeBase64(clientIdB64).takeIf { it.size == 3 } }.getOrNull()
        } else {
            null
        }
        if (reservedBytes != null) {
            vlog("Reserved client_id: ${reservedBytes.joinToString(",") { (it.toInt() and 0xFF).toString() }}")
        }

        var accountObj = json.optJSONObject("account") ?: JSONObject()
        var licenseApplied = false

        // 3. Opsional: apply WARP+ license key sesuai warp-register.sh (PATCH /{device_id}/account)
        if (opts.licenseKey.isNotBlank()) {
            if (deviceId.isBlank() || token.isBlank()) {
                throw IOException("Tidak dapat mengaktifkan lisensi: deviceId/token kosong.")
            }
            val patchUrl = "$WARP_API_URL/$deviceId/account"
            val patchBody = JSONObject().put("license", opts.licenseKey.trim()).toString()
            vlog("PATCH $patchUrl (license)")
            val patchResp = httpJsonRequest("PATCH", patchUrl, patchBody, token)
            val patchJson = JSONObject(patchResp)
            accountObj = patchJson.optJSONObject("account") ?: patchJson
            licenseApplied = true
            vlog("License key applied successfully.")
        }

        val accountId = accountObj.optString("id", "-")
        val warpPlus = accountObj.optBoolean("warp_plus", false)
        val accTypeRaw = accountObj.optString("account_type", "free")
        val accountType = if (warpPlus && accTypeRaw != "free") "WARP+ $accTypeRaw" else accTypeRaw
        val license = accountObj.optString("license", "-")
        val expires = accountObj.optString("ttl", "-")

        val profileName = opts.profileName.trim().ifBlank {
            if (opts.deviceName.isNotBlank()) "WARP ${opts.deviceName.trim()}" else "WARP-${deviceId.take(6).ifBlank { "CF" }}"
        }

        val addrList = mutableListOf("$ipv4/32")
        if (ipv6 != null) addrList.add("$ipv6/128")

        val dnsList = opts.dns.split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        val allowedList = opts.allowedIps.split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()

        val profile = WgProfile(
            name = profileName,
            privateKey = privateKey,
            addresses = addrList,
            dns = dnsList,
            mtu = opts.mtu.coerceIn(576, 1500),
            listenPort = opts.listenPort.coerceAtLeast(0),
            publicKey = peerPubKey,
            endpoint = finalEndpoint,
            allowedIps = allowedList.ifEmpty { mutableListOf("0.0.0.0/0", "::/0") },
            keepalive = opts.persistentKeepalive.coerceAtLeast(0),
            reserved = reservedBytes,
            noiseMode = if (opts.includeNoisePreset) "random" else "",
            noiseCount = if (opts.includeNoisePreset) "5" else "",
            noiseDelay = if (opts.includeNoisePreset) "2-5" else "",
            noiseSize = if (opts.includeNoisePreset) "5-10" else ""
        )

        return WarpRegisterResult(
            profile = profile,
            confText = profile.toWgQuickConf(true),
            shareUri = profile.toShareUri(),
            accountId = accountId,
            deviceId = deviceId.ifBlank { "-" },
            accountType = accountType,
            license = license,
            created = created,
            expires = expires,
            licenseApplied = licenseApplied,
            verboseLog = logBuf.toString()
        )
    }

    private fun httpJsonRequest(method: String, urlStr: String, body: String, bearerToken: String?): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "okhttp/3.12.1")
            if (!bearerToken.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $bearerToken")
            }
        }
        return try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Cloudflare WARP API error ($code): ${text.take(240)}")
            }
            text
        } finally {
            conn.disconnect()
        }
    }
}

object WgPublicListFetcher {
    const val NVRABIEI_LIST_URL =
        "https://raw.githubusercontent.com/NVrabiei/wg-config-fetcher/refs/heads/main/configs/wireguard_configs.txt"

    fun fetchText(url: String = NVRABIEI_LIST_URL): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "VPNGATEr-Android")
            setRequestProperty("Cache-Control", "no-cache")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("Gagal mengambil daftar WireGuard (HTTP $code)")
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    fun importProfilesToStore(ctx: Context, rawText: String, source: String): WgImportSummary {
        val errors = mutableListOf<String>()
        val parsed = WgUriParser.parseMany(rawText, errors)
        val existingKeys = WireGuardStore.list(ctx).mapNotNull { entry ->
            runCatching { WgUriParser.parseAuto(entry.rawConfig).dedupKey }.getOrNull()
        }.toMutableSet()

        var added = 0
        var dup = 0
        for (profile in parsed) {
            val vErr = profile.validate()
            if (vErr != null) {
                errors.add("${profile.name}: $vErr")
                continue
            }
            if (!existingKeys.add(profile.dedupKey)) {
                dup++
                continue
            }
            val saved = saveProfileToStore(ctx, profile, source)
            if (saved != null) {
                added++
            } else {
                errors.add("${profile.name}: gagal disimpan")
            }
        }
        return WgImportSummary(
            totalFound = parsed.size,
            added = added,
            duplicates = dup,
            errors = errors
        )
    }

    fun saveProfileToStore(ctx: Context, profile: WgProfile, source: String): WireGuardServerEntry? {
        // Selalu simpan metadata ekstra (reserved/wnoise/AmneziaWG) berdasarkan dedupKey
        WgExtraStore.save(ctx, profile)

        // Coba simpan .conf lengkap; bila parser bawaan WireGuardStore menolak key ekstra, fallback ke .conf standar
        val attemptFull = WireGuardStore.addFromConfigText(ctx, profile.toWgQuickConf(true), source)
        if (attemptFull.first != null) return attemptFull.first

        val attemptStandard = WireGuardStore.addFromConfigText(ctx, profile.toWgQuickConf(false), source)
        if (attemptStandard.first != null) return attemptStandard.first

        val attemptUri = WireGuardStore.addFromConfigText(ctx, profile.toShareUri(), source)
        return attemptUri.first
    }

    fun loadFullProfile(ctx: Context, entry: WireGuardServerEntry): WgProfile? {
        val parsed = runCatching { WgUriParser.parseAuto(entry.rawConfig) }.getOrNull() ?: return null
        return WgExtraStore.applyIfPresent(ctx, parsed)
    }
}

/** Preferensi mode WireGuard sebagai opsi tambahan (Multi-Hop / Chaining) untuk VPN lain. */
object WgChainPrefs {
    private const val PREF_NAME = "wg_chain_prefs"
    private const val KEY_ENABLED = "chain_enabled"
    private const val KEY_SERVER_ID = "chain_server_id"

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_ENABLED, false)
    fun setEnabled(ctx: Context, enabled: Boolean) = sp(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()

    fun getChainServerId(ctx: Context): String = sp(ctx).getString(KEY_SERVER_ID, "").orEmpty()
    fun setChainServerId(ctx: Context, id: String) = sp(ctx).edit().putString(KEY_SERVER_ID, id).apply()

    fun getSelectedChainEntry(ctx: Context): WireGuardServerEntry? {
        val list = WireGuardStore.list(ctx)
        val savedId = getChainServerId(ctx)
        return list.firstOrNull { it.id == savedId } ?: WireGuardStore.getSelected(ctx) ?: list.firstOrNull()
    }

    fun getSelectedChainProfile(ctx: Context): WgProfile? {
        val entry = getSelectedChainEntry(ctx) ?: return null
        return WgPublicListFetcher.loadFullProfile(ctx, entry)
    }
}