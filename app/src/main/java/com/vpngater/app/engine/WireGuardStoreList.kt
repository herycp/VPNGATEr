package com.vpngater.app.engine

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class WireGuardServerEntry(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val endpoint: String,
    val rawConfig: String,
    val source: String = "Manual",
    val createdAt: Long = System.currentTimeMillis()
)

object WireGuardStore {
    private const val PREFS_NAME = "vpngater_wg_store"
    private const val EXTRA_PREFS_NAME = "wg_extra_metadata"
    private const val KEY_LIST = "wg_server_list"
    private const val KEY_SELECTED_ID = "wg_selected_id"

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun list(ctx: Context): List<WireGuardServerEntry> {
        val raw = prefs(ctx).getString(KEY_LIST, "[]").orEmpty()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { idx ->
                val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                WireGuardServerEntry(
                    id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                    name = obj.optString("name", "WireGuard"),
                    endpoint = obj.optString("endpoint"),
                    rawConfig = obj.optString("rawConfig"),
                    source = obj.optString("source", "Manual"),
                    createdAt = obj.optLong("createdAt", 0L)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun get(ctx: Context, id: String?): WireGuardServerEntry? {
        if (id.isNullOrBlank()) return null
        return list(ctx).firstOrNull { it.id == id }
    }

    fun getSelected(ctx: Context): WireGuardServerEntry? {
        val all = list(ctx)
        val selId = prefs(ctx).getString(KEY_SELECTED_ID, "").orEmpty()
        return all.firstOrNull { it.id == selId } ?: all.firstOrNull()
    }

    fun setSelected(ctx: Context, id: String) {
        prefs(ctx).edit().putString(KEY_SELECTED_ID, id).apply()
    }

    fun addOrUpdate(ctx: Context, entry: WireGuardServerEntry): Boolean {
        val current = list(ctx).toMutableList()
        val parsed = runCatching { WgConfig.parseAuto(entry.rawConfig) }.getOrNull()
        val err = parsed?.validate()
        if (parsed == null || err != null) return false

        val normalizedName = entry.name.ifBlank { parsed.name.ifBlank { "WG ${parsed.endpoint}" } }
        val normalized = entry.copy(
            name = normalizedName,
            endpoint = parsed.endpoint,
            rawConfig = parsed.toWgQuickString()
        )
        val existingIdx = current.indexOfFirst { it.id == normalized.id }
        if (existingIdx >= 0) {
            current[existingIdx] = normalized
        } else {
            current.add(normalized)
        }
        saveList(ctx, current)
        if (getSelected(ctx) == null) setSelected(ctx, normalized.id)
        return true
    }

    fun addFromConfigText(
        ctx: Context,
        rawText: String,
        source: String = "Import"
    ): Pair<WireGuardServerEntry?, String?> {
        val parsed = runCatching { WgConfig.parseAuto(rawText.trim()) }.getOrNull()
            ?: return null to "Format konfigurasi WireGuard tidak dikenali."
        val err = parsed.validate()
        if (err != null) return null to err

        val entry = WireGuardServerEntry(
            name = parsed.name.ifBlank { "WG ${parsed.endpoint}" },
            endpoint = parsed.endpoint,
            rawConfig = parsed.toWgQuickString(),
            source = source
        )
        val current = list(ctx).toMutableList()
        val dup = current.firstOrNull {
            it.endpoint.equals(entry.endpoint, true) && it.rawConfig == entry.rawConfig
        }
        if (dup != null) {
            setSelected(ctx, dup.id)
            return dup to null
        }
        current.add(entry)
        saveList(ctx, current)
        setSelected(ctx, entry.id)
        return entry to null
    }

    /**
     * Memperbarui konfigurasi WireGuard yang sudah tersimpan berdasarkan [id].
     * Otomatis memvalidasi dan menormalkan .conf sambil tetap mempertahankan metadata ekstra
     * (reserved/noise/AmneziaWG) via WgExtraStore bila parser profil utama tersedia.
     */
    fun updateConfig(
        ctx: Context,
        id: String,
        newRawText: String,
        customName: String? = null
    ): Pair<WireGuardServerEntry?, String?> {
        val raw = newRawText.trim()
        if (raw.isEmpty()) return null to "Konfigurasi tidak boleh kosong."

        val parsed = runCatching { WgConfig.parseAuto(raw) }.getOrNull()
            ?: return null to "Format konfigurasi WireGuard tidak dikenali."
        val err = parsed.validate()
        if (err != null) return null to err

        runCatching {
            val profile = WgUriParser.parseAuto(raw)
            if (profile.validate() == null) {
                WgExtraStore.save(ctx, profile)
            }
        }

        val current = list(ctx).toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        val existing = current.getOrNull(idx)

        val resolvedName = customName?.trim()?.takeIf { it.isNotBlank() }
            ?: parsed.name.ifBlank { existing?.name?.ifBlank { "WG ${parsed.endpoint}" } ?: "WG ${parsed.endpoint}" }

        val updated = WireGuardServerEntry(
            id = existing?.id ?: id,
            name = resolvedName,
            endpoint = parsed.endpoint,
            rawConfig = parsed.toWgQuickString(),
            source = existing?.source ?: "Edited",
            createdAt = existing?.createdAt ?: System.currentTimeMillis()
        )

        if (idx >= 0) {
            current[idx] = updated
        } else {
            current.add(0, updated)
        }
        saveList(ctx, current)
        setSelected(ctx, updated.id)
        return updated to null
    }

    fun remove(ctx: Context, id: String) {
        val current = list(ctx).filterNot { it.id == id }
        saveList(ctx, current)
        if (prefs(ctx).getString(KEY_SELECTED_ID, "") == id) {
            setSelected(ctx, current.firstOrNull()?.id.orEmpty())
        }
    }

    /**
     * Menghapus SELURUH daftar konfigurasi WireGuard & WARP beserta cache metadata ekstranya.
     */
    fun clearAll(ctx: Context) {
        prefs(ctx).edit()
            .remove(KEY_LIST)
            .remove(KEY_SELECTED_ID)
            .apply()
        ctx.applicationContext.getSharedPreferences(EXTRA_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }

    private fun saveList(ctx: Context, items: List<WireGuardServerEntry>) {
        val arr = JSONArray()
        items.forEach { e ->
            arr.put(JSONObject().apply {
                put("id", e.id)
                put("name", e.name)
                put("endpoint", e.endpoint)
                put("rawConfig", e.rawConfig)
                put("source", e.source)
                put("createdAt", e.createdAt)
            })
        }
        prefs(ctx).edit().putString(KEY_LIST, arr.toString()).apply()
    }
}