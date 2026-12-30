package com.vpngater.app.engine

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Kumpulan dialog UI/UX untuk mengonfigurasi:
 * 1. Cloudflare WARP / WireGuard (Paste .conf / URI + Scan Endpoint tercepat + Reset List)
 * 2. View & Edit konfigurasi WireGuard yang sudah tersimpan
 * 3. Reset (Hapus Semua) daftar konfigurasi WireGuard
 * 4. Local Proxy Server (SOCKS5/HTTP + Port + LAN Share + Auth)
 * 5. Watchdog & Auto-Retry (Maksimum percobaan & jeda dasar)
 */
object DualEngineDialogs {

    fun showWarpWireGuardDialog(
        ctx: Context,
        scope: CoroutineScope,
        onSaved: () -> Unit = {}
    ) {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 16)
        }

        val info = TextView(ctx).apply {
            text = "Mode aktif: ${EnginePrefs.getCloudflareMode(ctx).label}\nTempel konfigurasi WireGuard (.conf) atau URI wireguard:// di bawah."
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, 16)
        }

        val edtEndpoint = EditText(ctx).apply {
            hint = "Override Endpoint (opsional, cth: 162.159.192.1:2408)"
            setText(EnginePrefs.getWarpEndpointOverride(ctx))
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 13f
        }

        val txtScanStatus = TextView(ctx).apply {
            text = "Belum di-scan"
            textSize = 11f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 8, 0, 12)
        }

        val btnScan = Button(ctx).apply {
            text = "Scan Endpoint WARP Tercepat"
            isAllCaps = false
            setOnClickListener {
                isEnabled = false
                txtScanStatus.text = "Memindai endpoint Cloudflare WARP..."
                scope.launch {
                    val results = withContext(Dispatchers.IO) {
                        WarpEndpointScanner.scanFastest(timeoutMs = 1000)
                    }
                    isEnabled = true
                    if (results.isEmpty()) {
                        txtScanStatus.text = "Tidak ada endpoint merespons (coba jaringan lain)."
                    } else {
                        val best = results.first()
                        edtEndpoint.setText(best.endpoint)
                        txtScanStatus.text = "Tercepat: ${best.endpoint} (${best.rttMs} ms) • ${results.size} aktif"
                    }
                }
            }
        }

        val edtConfig = EditText(ctx).apply {
            hint = "[Interface]\nPrivateKey = ...\nAddress = ...\n\n[Peer]\nPublicKey = ...\nEndpoint = ..."
            setText(EnginePrefs.getWireGuardConfigRaw(ctx))
            minLines = 6
            maxLines = 10
            textSize = 12f
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }

        val btnResetAllList = Button(ctx).apply {
            text = "Reset / Hapus Semua List (${WireGuardStore.list(ctx).size})"
            isAllCaps = false
            setTextColor(Color.parseColor("#EF4444"))
            setOnClickListener {
                showResetWireGuardListDialog(ctx) {
                    text = "Reset / Hapus Semua List (0)"
                    onSaved()
                }
            }
        }

        root.addView(info)
        root.addView(edtEndpoint)
        root.addView(btnScan)
        root.addView(txtScanStatus)
        root.addView(edtConfig)
        root.addView(btnResetAllList)

        val scroll = ScrollView(ctx).apply { addView(root) }

        AlertDialog.Builder(ctx)
            .setTitle("Cloudflare WARP / WireGuard")
            .setView(scroll)
            .setPositiveButton("Simpan") { _, _ ->
                val raw = edtConfig.text.toString().trim()
                val ep = edtEndpoint.text.toString().trim()
                if (raw.isNotBlank()) {
                    val parsed = runCatching { WgConfig.parseAuto(raw) }.getOrNull()
                    val err = parsed?.validate()
                    if (parsed == null || err != null) {
                        Toast.makeText(ctx, "Konfigurasi belum valid: ${err ?: "format salah"}", Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                }
                EnginePrefs.setWarpEndpointOverride(ctx, ep)
                EnginePrefs.setWireGuardConfigRaw(ctx, raw)
                Toast.makeText(ctx, "Konfigurasi WARP / WireGuard disimpan", Toast.LENGTH_SHORT).show()
                onSaved()
            }
            .setNeutralButton("Reset") { _, _ ->
                EnginePrefs.setWarpEndpointOverride(ctx, "")
                EnginePrefs.setWireGuardConfigRaw(ctx, "")
                Toast.makeText(ctx, "Konfigurasi WARP dikosongkan", Toast.LENGTH_SHORT).show()
                onSaved()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    /**
     * Dialog View & Edit konfigurasi WireGuard yang sudah tersimpan.
     * Pengguna dapat melihat, menyalin .conf, mengedit langsung, atau menghapus konfigurasi.
     */
    fun showWireGuardViewConfigDialog(
        ctx: Context,
        entry: WireGuardServerEntry,
        onUpdated: () -> Unit = {}
    ) {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }

        val edtConfig = EditText(ctx).apply {
            setText(entry.rawConfig)
            setTextColor(Color.parseColor("#E2E8F0"))
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(24, 20, 24, 20)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            minLines = 10
            maxLines = 16
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }

        val hint = TextView(ctx).apply {
            text = "Anda dapat langsung mengedit isi konfigurasi di atas, lalu tekan \"Simpan Edit\"."
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 10, 0, 0)
        }

        root.addView(edtConfig)
        root.addView(hint)
        val scroll = ScrollView(ctx).apply { addView(root) }

        AlertDialog.Builder(ctx)
            .setTitle(entry.name)
            .setView(scroll)
            .setPositiveButton("Simpan Edit") { _, _ ->
                val newText = edtConfig.text?.toString().orEmpty()
                val (updated, err) = WireGuardStore.updateConfig(ctx, entry.id, newText)
                if (updated != null) {
                    Toast.makeText(ctx, "Konfigurasi berhasil diperbarui", Toast.LENGTH_SHORT).show()
                    onUpdated()
                } else {
                    Toast.makeText(ctx, "Gagal menyimpan: $err", Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton("Salin .conf") { _, _ ->
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText(entry.name, edtConfig.text?.toString().orEmpty()))
                Toast.makeText(ctx, "Konfigurasi .conf disalin", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    /**
     * Dialog konfirmasi Reset (Hapus Semua) daftar konfigurasi WireGuard & WARP.
     */
    fun showResetWireGuardListDialog(
        ctx: Context,
        onResetDone: () -> Unit = {}
    ) {
        val count = WireGuardStore.list(ctx).size
        AlertDialog.Builder(ctx)
            .setTitle("Reset Daftar WireGuard")
            .setMessage("Hapus semua ($count) konfigurasi WireGuard & WARP yang tersimpan? Tindakan ini tidak dapat dibatalkan.")
            .setNegativeButton("Batal", null)
            .setPositiveButton("Hapus Semua") { _, _ ->
                WireGuardStore.clearAll(ctx)
                Toast.makeText(ctx, "Semua daftar konfigurasi telah dihapus", Toast.LENGTH_SHORT).show()
                onResetDone()
            }
            .show()
    }

    fun showProxyModeDialog(
        ctx: Context,
        onSaved: () -> Unit = {}
    ) {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 16)
        }

        val cbEnabled = CheckBox(ctx).apply {
            text = "Aktifkan Proxy Lokal (SOCKS5 / SOCKS4 / HTTP)"
            isChecked = EnginePrefs.isProxyModeEnabled(ctx)
        }

        val edtPort = EditText(ctx).apply {
            hint = "Port Proxy (1024 - 65535)"
            setText(EnginePrefs.getProxyPort(ctx).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
        }

        val cbLanShare = CheckBox(ctx).apply {
            text = "Izinkan Berbagi ke LAN (Wi-Fi / Hotspot)"
            isChecked = EnginePrefs.isProxyLanShare(ctx)
        }

        val currentAuth = EnginePrefs.getProxyAuth(ctx)
        val cbAuth = CheckBox(ctx).apply {
            text = "Wajibkan Autentikasi (Username & Password)"
            isChecked = currentAuth != null
        }

        val edtUser = EditText(ctx).apply {
            hint = "Username Proxy"
            setText(currentAuth?.user.orEmpty())
        }

        val edtPass = EditText(ctx).apply {
            hint = "Password Proxy"
            setText(currentAuth?.pass.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        root.addView(cbEnabled)
        root.addView(edtPort)
        root.addView(cbLanShare)
        root.addView(cbAuth)
        root.addView(edtUser)
        root.addView(edtPass)

        AlertDialog.Builder(ctx)
            .setTitle("Pengaturan Proxy Mode Lokal")
            .setView(root)
            .setPositiveButton("Simpan") { _, _ ->
                val port = edtPort.text.toString().toIntOrNull() ?: 10808
                EnginePrefs.setProxyModeEnabled(ctx, cbEnabled.isChecked)
                EnginePrefs.setProxyPort(ctx, port)
                EnginePrefs.setProxyLanShare(ctx, cbLanShare.isChecked)
                EnginePrefs.setProxyAuth(
                    ctx = ctx,
                    enabled = cbAuth.isChecked,
                    user = edtUser.text.toString().trim(),
                    pass = edtPass.text.toString()
                )
                Toast.makeText(
                    ctx,
                    "Proxy ${if (cbEnabled.isChecked) "ON (:$port)" else "OFF"} disimpan",
                    Toast.LENGTH_SHORT
                ).show()
                onSaved()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    fun showWatchdogSettingsDialog(
        ctx: Context,
        onSaved: () -> Unit = {}
    ) {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 16)
        }

        val cbBg = CheckBox(ctx).apply {
            text = "Run on Background (Foreground Watchdog)"
            isChecked = EnginePrefs.isRunOnBackground(ctx)
        }

        val cbAutoRetry = CheckBox(ctx).apply {
            text = "Auto-Retry saat koneksi terputus"
            isChecked = EnginePrefs.isAutoRetryEnabled(ctx)
        }

        val edtMax = EditText(ctx).apply {
            hint = "Maksimum Retry (1 - 20)"
            setText(EnginePrefs.getAutoRetryMax(ctx).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
        }

        val edtBaseMs = EditText(ctx).apply {
            hint = "Jeda Awal Retry dalam ms (1000 - 15000)"
            setText(EnginePrefs.getAutoRetryBaseMs(ctx).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
        }

        root.addView(cbBg)
        root.addView(cbAutoRetry)
        root.addView(edtMax)
        root.addView(edtBaseMs)

        AlertDialog.Builder(ctx)
            .setTitle("Watchdog & Auto-Retry")
            .setView(root)
            .setPositiveButton("Simpan") { _, _ ->
                EnginePrefs.setRunOnBackground(ctx, cbBg.isChecked)
                EnginePrefs.setAutoRetryEnabled(ctx, cbAutoRetry.isChecked)
                EnginePrefs.setAutoRetryMax(ctx, edtMax.text.toString().toIntOrNull() ?: 5)
                EnginePrefs.setAutoRetryBaseMs(ctx, edtBaseMs.text.toString().toLongOrNull() ?: 2500L)
                if (cbBg.isChecked) TunnelWatchdogService.start(ctx) else TunnelWatchdogService.stop(ctx)
                Toast.makeText(ctx, "Pengaturan Watchdog disimpan", Toast.LENGTH_SHORT).show()
                onSaved()
            }
            .setNegativeButton("Batal", null)
            .show()
    }
}