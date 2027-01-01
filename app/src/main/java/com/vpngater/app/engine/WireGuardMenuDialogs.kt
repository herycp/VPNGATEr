package com.vpngater.app.engine

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.vpngater.app.utils.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Antarmuka dialog terpadu (programatis, tanpa perubahan XML) untuk:
 * 1. Daftar koneksi WireGuard + switch WireGuard Chaining (opsi tambahan untuk VPN lain)
 * 2. Fetch multi-source dengan checkbox melalui [WgMultiSourceFetchDialog] (dari JSON terpusat)
 * 3. Generator akun & config Cloudflare WARP lengkap sesuai skrip warp-register.sh
 * 4. Import manual / paste (.conf, wireguard://, base64 subscription)
 * 5. Edit konfigurasi tersimpan langsung & Reset (hapus semua) daftar
 */
object WireGuardMenuDialogs {

    // Palet warna diselaraskan penuh dengan frame & box dialog (#131C31 / #0F172A / #1E293B)
    private val BG_FRAME = Color.parseColor("#131C31")
    private val BG_CARD = Color.parseColor("#0F172A")
    private val BG_INPUT = Color.parseColor("#0F172A")
    private val BG_SELECTED = Color.parseColor("#16283D")
    private val BORDER_SUBTLE = Color.parseColor("#1E293B")
    private val ACCENT_CYAN = Color.parseColor("#38BDF8")
    private val ACCENT_GREEN = Color.parseColor("#34D399")
    private val ACCENT_ORANGE = Color.parseColor("#F97316")
    private val ACCENT_RED = Color.parseColor("#F87171")
    private val TEXT_PRIMARY = Color.parseColor("#F8FAFC")
    private val TEXT_MUTED = Color.parseColor("#94A3B8")

    private val CHECKBOX_TINT = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(Color.parseColor("#38BDF8"), Color.parseColor("#64748B"))
    )

    fun showWireGuardHubDialog(
        ctx: Context,
        scope: CoroutineScope,
        onSelectionChanged: (WireGuardServerEntry?) -> Unit
    ) {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 18), dp(ctx, 14), dp(ctx, 18), dp(ctx, 10))
            setBackgroundColor(BG_FRAME)
        }

        // Card Opsi Tambahan: WireGuard Chaining untuk VPN Lain
        val chainBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(BG_CARD, 12f, BORDER_SUBTLE)
            setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
        }
        val chainCb = CheckBox(ctx).apply {
            text = "Wrap VPN Lain lewat WireGuard (Chaining)"
            isChecked = WgChainPrefs.isEnabled(ctx)
            setTextColor(TEXT_PRIMARY)
            buttonTintList = CHECKBOX_TINT
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setOnCheckedChangeListener { _, checked ->
                WgChainPrefs.setEnabled(ctx, checked)
                val target = WgChainPrefs.getSelectedChainEntry(ctx)
                val msg = if (checked) {
                    "Chaining AKTIF (${target?.name ?: "pilih config WG"}) — berlaku untuk OpenVPN, MS-SSTP, & L2TP"
                } else {
                    "Chaining NONAKTIF"
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                onSelectionChanged(WireGuardStore.getSelected(ctx))
            }
        }
        val chainHint = TextView(ctx).apply {
            text = "Menyalurkan trafik OpenVPN (TCP/UDP), MS-SSTP (Alt), dan L2TP/IPsec ke dalam tunnel WireGuard/WARP terenkripsi. SoftEther tetap direct."
            setTextColor(TEXT_MUTED)
            textSize = 11f
            setPadding(dp(ctx, 8), dp(ctx, 2), 0, 0)
        }
        chainBox.addView(chainCb)
        chainBox.addView(chainHint)
        root.addView(chainBox)

        // Baris Aksi Utama (seluruh fitur tetap dipertahankan)
        val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(ctx, 10), 0, dp(ctx, 6))
        }

        val btnFetch = makeActionBtn(ctx, "Fetch Source", ACCENT_CYAN)
        val btnWarp = makeActionBtn(ctx, "Generate WARP", ACCENT_GREEN)
        val btnPaste = makeActionBtn(ctx, "Import Paste", ACCENT_ORANGE)
        actionRow.addView(btnFetch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(ctx, 6) })
        actionRow.addView(btnWarp, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(ctx, 6) })
        actionRow.addView(btnPaste, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(actionRow)

        // Tombol Reset / Hapus Semua List
        val btnResetAll = Button(ctx).apply {
            text = "Reset / Hapus Semua List"
            isAllCaps = false
            textSize = 11.5f
            setTextColor(ACCENT_RED)
            setTypeface(typeface, Typeface.BOLD)
            background = roundBg(BG_CARD, 8f, Color.parseColor("#7F1D1D"))
            setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 4) }
        }
        root.addView(btnResetAll)

        val statusTxt = TextView(ctx).apply {
            setTextColor(ACCENT_CYAN)
            textSize = 11f
            visibility = View.GONE
            setPadding(0, dp(ctx, 4), 0, dp(ctx, 4))
        }
        root.addView(statusTxt)

        val listTitle = TextView(ctx).apply {
            setTextColor(TEXT_MUTED)
            textSize = 12f
            setPadding(0, dp(ctx, 6), 0, dp(ctx, 6))
        }
        root.addView(listTitle)

        val scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(ctx, 280)
            )
        }
        val listContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listContainer)
        root.addView(scroll)

        val dialog = AlertDialog.Builder(ctx)
            .setTitle("WireGuard & WARP Hub")
            .setView(root)
            .setNegativeButton("Tutup", null)
            .create()
        applyDarkDialogStyle(ctx, dialog)

        fun renderList() {
            listContainer.removeAllViews()
            val items = WireGuardStore.list(ctx)
            val selectedId = WireGuardStore.getSelected(ctx)?.id
            val chainId = WgChainPrefs.getSelectedChainEntry(ctx)?.id
            listTitle.text = "Daftar Config Tersimpan (${items.size}) — ketuk untuk pilih"
            btnResetAll.visibility = if (items.isNotEmpty()) View.VISIBLE else View.GONE
            btnResetAll.text = "Reset / Hapus Semua List (${items.size})"

            if (items.isEmpty()) {
                listContainer.addView(TextView(ctx).apply {
                    text = "Belum ada config WireGuard.\nKetuk 'Fetch Source' untuk memuat daftar dari sumber JSON/GitHub, 'Generate WARP' untuk membuat akun baru, atau 'Import Paste'."
                    setTextColor(TEXT_MUTED)
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setPadding(dp(ctx, 12), dp(ctx, 24), dp(ctx, 12), dp(ctx, 24))
                })
                return
            }

            for (entry in items) {
                val prof = WgPublicListFetcher.loadFullProfile(ctx, entry)
                val isSelected = entry.id == selectedId
                val isChain = WgChainPrefs.isEnabled(ctx) && entry.id == chainId

                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundBg(
                        if (isSelected) BG_SELECTED else BG_CARD,
                        10f,
                        if (isSelected) ACCENT_CYAN else BORDER_SUBTLE
                    )
                    setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 8))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(ctx, 8) }
                    setOnClickListener {
                        WireGuardStore.setSelected(ctx, entry.id)
                        if (WgChainPrefs.getChainServerId(ctx).isBlank()) {
                            WgChainPrefs.setChainServerId(ctx, entry.id)
                        }
                        onSelectionChanged(entry)
                        renderList()
                        Toast.makeText(ctx, "Dipilih: ${entry.name}", Toast.LENGTH_SHORT).show()
                    }
                }

                val badges = buildList {
                    if (isSelected) add("AKTIF")
                    if (isChain) add("CHAIN")
                    if (prof?.reserved != null) add("RESERVED")
                    if (prof?.hasNoise == true) add("NOISE")
                    if (prof?.isAmnezia == true) add("AWG")
                }.joinToString(" • ")

                card.addView(TextView(ctx).apply {
                    text = if (badges.isNotEmpty()) "${entry.name}   [$badges]" else entry.name
                    setTextColor(if (isSelected) ACCENT_CYAN else TEXT_PRIMARY)
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                })
                card.addView(TextView(ctx).apply {
                    text = "${entry.endpoint} • ${entry.source}"
                    setTextColor(TEXT_MUTED)
                    textSize = 11f
                    setPadding(0, dp(ctx, 2), 0, dp(ctx, 4))
                })

                val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                btnRow.addView(makeTinyLink(ctx, "Pakai Chain", ACCENT_GREEN) {
                    WgChainPrefs.setChainServerId(ctx, entry.id)
                    WgChainPrefs.setEnabled(ctx, true)
                    chainCb.isChecked = true
                    renderList()
                    Toast.makeText(ctx, "Chain WG diset ke: ${entry.name}", Toast.LENGTH_SHORT).show()
                })
                btnRow.addView(makeTinyLink(ctx, "Lihat/Edit", ACCENT_CYAN) {
                    showConfigDetailDialog(ctx, entry, prof) {
                        onSelectionChanged(WireGuardStore.getSelected(ctx))
                        renderList()
                    }
                })
                btnRow.addView(makeTinyLink(ctx, "Hapus", ACCENT_RED) {
                    WireGuardStore.remove(ctx, entry.id)
                    onSelectionChanged(WireGuardStore.getSelected(ctx))
                    renderList()
                })
                card.addView(btnRow)
                listContainer.addView(card)
            }
        }

        btnResetAll.setOnClickListener {
            val count = WireGuardStore.list(ctx).size
            if (count == 0) return@setOnClickListener
            val confirmDlg = AlertDialog.Builder(ctx)
                .setTitle("Reset Daftar WireGuard")
                .setMessage("Hapus semua ($count) konfigurasi WireGuard & WARP yang tersimpan? Tindakan ini tidak dapat dibatalkan.")
                .setNegativeButton("Batal", null)
                .setPositiveButton("Hapus Semua") { _, _ ->
                    WireGuardStore.clearAll(ctx)
                    statusTxt.visibility = View.VISIBLE
                    statusTxt.setTextColor(ACCENT_ORANGE)
                    statusTxt.text = "Semua daftar konfigurasi telah dihapus."
                    onSelectionChanged(null)
                    renderList()
                    Toast.makeText(ctx, "Semua konfigurasi dihapus", Toast.LENGTH_SHORT).show()
                }
                .create()
            applyDarkDialogStyle(ctx, confirmDlg, positiveColor = ACCENT_RED)
            confirmDlg.show()
        }

        btnFetch.setOnClickListener {
            val sources = ServerSourcesRepository.getWgSources(ctx)
            if (sources.isNotEmpty()) {
                // Multi-source checkbox menggunakan WgMultiSourceFetchDialog
                WgMultiSourceFetchDialog.show(
                    context = ctx,
                    scope = scope,
                    onFetchSource = { src ->
                        val raw = downloadText(src.url)
                        val sum = WgPublicListFetcher.importProfilesToStore(ctx, raw, src.name)
                        ServerSourcesRepository.setSelectedWgSource(ctx, src)
                        AppLogger.success(
                            "WireGuard",
                            "Fetch ${src.name}: +${sum.added} baru, ${sum.duplicates} duplikat, ${sum.errors.size} dilewati."
                        )
                        sum.added
                    },
                    onFinished = { totalAdded ->
                        statusTxt.visibility = View.VISIBLE
                        statusTxt.setTextColor(ACCENT_GREEN)
                        statusTxt.text = "Fetch multi-source selesai: +$totalAdded config baru ditambahkan."
                        renderList()
                        onSelectionChanged(WireGuardStore.getSelected(ctx))
                    }
                )
            } else {
                // Fallback ke sumber default NVrabiei/wg-config-fetcher jika indeks JSON WG kosong
                btnFetch.isEnabled = false
                statusTxt.visibility = View.VISIBLE
                statusTxt.setTextColor(ACCENT_CYAN)
                statusTxt.text = "Mengunduh daftar config dari GitHub NVrabiei/wg-config-fetcher..."
                scope.launch {
                    val res = withContext(Dispatchers.IO) {
                        runCatching {
                            val raw = WgPublicListFetcher.fetchText()
                            WgPublicListFetcher.importProfilesToStore(ctx, raw, "NVrabiei GitHub")
                        }
                    }
                    btnFetch.isEnabled = true
                    res.onSuccess { sum ->
                        statusTxt.setTextColor(ACCENT_GREEN)
                        statusTxt.text = "Selesai: +${sum.added} baru, ${sum.duplicates} duplikat, ${sum.errors.size} dilewati (total ${sum.totalFound})."
                        AppLogger.success("WireGuard", statusTxt.text.toString())
                        renderList()
                        onSelectionChanged(WireGuardStore.getSelected(ctx))
                    }.onFailure { err ->
                        statusTxt.setTextColor(ACCENT_RED)
                        statusTxt.text = "Gagal fetch: ${err.message}"
                        AppLogger.error("WireGuard", "Gagal fetch GitHub: ${err.message}")
                    }
                }
            }
        }

        btnWarp.setOnClickListener {
            showWarpGeneratorDialog(ctx, scope) { saved ->
                if (saved != null) {
                    WireGuardStore.setSelected(ctx, saved.id)
                    onSelectionChanged(saved)
                    renderList()
                }
            }
        }

        btnPaste.setOnClickListener {
            showManualImportDialog(ctx) { sum ->
                statusTxt.visibility = View.VISIBLE
                statusTxt.setTextColor(ACCENT_GREEN)
                statusTxt.text = "Import: +${sum.added} baru, ${sum.duplicates} duplikat, ${sum.errors.size} error."
                renderList()
                onSelectionChanged(WireGuardStore.getSelected(ctx))
            }
        }

        renderList()
        dialog.show()
    }

    fun showWarpGeneratorDialog(
        ctx: Context,
        scope: CoroutineScope,
        onGenerated: (WireGuardServerEntry?) -> Unit
    ) {
        val scroll = ScrollView(ctx).apply { setBackgroundColor(BG_FRAME) }
        val form = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 18), dp(ctx, 12), dp(ctx, 18), dp(ctx, 12))
            setBackgroundColor(BG_FRAME)
        }
        scroll.addView(form)

        fun addField(label: String, hint: String, initial: String = "", numeric: Boolean = false): EditText {
            form.addView(TextView(ctx).apply {
                text = label
                setTextColor(TEXT_MUTED)
                textSize = 11f
                setPadding(0, dp(ctx, 8), 0, dp(ctx, 2))
            })
            return EditText(ctx).apply {
                this.hint = hint
                setText(initial)
                setTextColor(TEXT_PRIMARY)
                setHintTextColor(Color.parseColor("#64748B"))
                textSize = 13f
                background = roundBg(BG_INPUT, 8f, BORDER_SUBTLE)
                setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
                if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
                form.addView(this)
            }
        }

        val etProfileName = addField("Nama Profil (opsional)", "Contoh: WARP-Utama")
        val etDeviceName = addField("Device Name (-n / --name)", "Contoh: Android-HP")
        val etDeviceModel = addField("Device Model (-m / --model)", "Contoh: Pixel / ThinkPad")
        val etLicense = addField("WARP+ License Key (-l / --license, opsional)", "xxxxxxxx-xxxxxxxx-xxxxxxxx")

        form.addView(TextView(ctx).apply {
            text = "Device Type & Locale"
            setTextColor(TEXT_MUTED)
            textSize = 11f
            setPadding(0, dp(ctx, 8), 0, dp(ctx, 2))
        })
        val spType = Spinner(ctx).apply {
            adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, listOf("Linux", "Android"))
            background = roundBg(BG_INPUT, 8f, BORDER_SUBTLE)
        }
        form.addView(spType)
        val etLocale = addField("WARP_LOCALE", "en_US", "en_US")
        val etDns = addField("WARP_DNS", "1.1.1.1, 1.0.0.1", "1.1.1.1, 1.0.0.1, 2606:4700:4700::1111, 2606:4700:4700::1001")
        val etMtu = addField("WARP_MTU", "1280", "1280", numeric = true)
        val etAllowed = addField("WARP_ALLOWED_IPS", "0.0.0.0/0, ::/0", "0.0.0.0/0, ::/0")
        val etListenPort = addField("WARP_LISTEN_PORT (0 = otomatis/dihilangkan)", "0", "0", numeric = true)
        val etKeepalive = addField("WARP_PERSISTENT_KEEPALIVE (detik, 0 = nonaktif)", "5", "5", numeric = true)
        val etEndpoint = addField("Endpoint Override (opsional)", "Kosong = dari API (mis. 162.159.192.1:2408)")

        val cbNoise = CheckBox(ctx).apply {
            text = "Aktifkan anti-DPI noise (wnoise=random, count=5, delay=2-5, size=5-10)"
            isChecked = true
            setTextColor(TEXT_PRIMARY)
            buttonTintList = CHECKBOX_TINT
            textSize = 12f
        }
        val cbVerbose = CheckBox(ctx).apply {
            text = "Tampilkan info akun & log verbose (-i / -v)"
            isChecked = true
            setTextColor(TEXT_PRIMARY)
            buttonTintList = CHECKBOX_TINT
            textSize = 12f
        }
        form.addView(cbNoise)
        form.addView(cbVerbose)

        val progress = ProgressBar(ctx).apply { visibility = View.GONE }
        val resultTxt = TextView(ctx).apply {
            setTextColor(ACCENT_GREEN)
            textSize = 11f
            setTypeface(Typeface.MONOSPACE)
            setTextIsSelectable(true)
            background = roundBg(BG_CARD, 8f, BORDER_SUBTLE)
            setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
            visibility = View.GONE
        }
        form.addView(progress)
        form.addView(resultTxt)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(ctx, 12), 0, 4)
        }
        val btnGen = makeActionBtn(ctx, "Generate Sekarang", ACCENT_GREEN)
        val btnCopyConf = makeActionBtn(ctx, "Salin .conf", ACCENT_CYAN).apply { isEnabled = false }
        val btnCopyUri = makeActionBtn(ctx, "Salin URI", ACCENT_ORANGE).apply { isEnabled = false }
        btnRow.addView(btnGen, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply { marginEnd = dp(ctx, 6) })
        btnRow.addView(btnCopyConf, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(ctx, 6) })
        btnRow.addView(btnCopyUri, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        form.addView(btnRow)

        var lastResult: WarpRegisterResult? = null

        btnGen.setOnClickListener {
            val opts = WarpRegisterOptions(
                profileName = etProfileName.text.toString(),
                deviceName = etDeviceName.text.toString(),
                deviceModel = etDeviceModel.text.toString(),
                deviceType = spType.selectedItem?.toString() ?: "Linux",
                locale = etLocale.text.toString(),
                licenseKey = etLicense.text.toString(),
                dns = etDns.text.toString(),
                mtu = etMtu.text.toString().toIntOrNull() ?: 1280,
                allowedIps = etAllowed.text.toString(),
                listenPort = etListenPort.text.toString().toIntOrNull() ?: 0,
                persistentKeepalive = etKeepalive.text.toString().toIntOrNull() ?: 0,
                includeNoisePreset = cbNoise.isChecked,
                endpointOverride = etEndpoint.text.toString()
            )
            btnGen.isEnabled = false
            progress.visibility = View.VISIBLE
            resultTxt.visibility = View.GONE

            scope.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching { WarpApiClient.register(opts) }
                }
                progress.visibility = View.GONE
                btnGen.isEnabled = true

                res.onSuccess { r ->
                    lastResult = r
                    val saved = WgPublicListFetcher.saveProfileToStore(ctx, r.profile, "WARP Generated")
                    btnCopyConf.isEnabled = true
                    btnCopyUri.isEnabled = true

                    val infoBlock = buildString {
                        if (cbVerbose.isChecked) {
                            append("=== Account Info ===\n")
                            append("Account ID:   ${r.accountId}\n")
                            append("Device ID:    ${r.deviceId}\n")
                            append("Account Type: ${r.accountType}\n")
                            append("License:      ${r.license}\n")
                            append("Created:      ${r.created}\n")
                            append("Expires:      ${r.expires}\n")
                            if (r.licenseApplied) append("Status:       WARP+ License Applied\n")
                            append('\n')
                            append(r.verboseLog).append('\n')
                        }
                        append(r.confText)
                    }
                    resultTxt.setTextColor(ACCENT_GREEN)
                    resultTxt.text = infoBlock
                    resultTxt.visibility = View.VISIBLE
                    AppLogger.success("WARP", "Berhasil generate config: ${r.profile.name} (${r.profile.endpoint})")
                    onGenerated(saved)
                    Toast.makeText(ctx, "WARP berhasil dibuat & disimpan: ${r.profile.name}", Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    resultTxt.setTextColor(ACCENT_RED)
                    resultTxt.text = "Gagal generate WARP:\n${err.message}"
                    resultTxt.visibility = View.VISIBLE
                    AppLogger.error("WARP", "Gagal registrasi WARP: ${err.message}")
                }
            }
        }

        btnCopyConf.setOnClickListener {
            lastResult?.let { copyText(ctx, "WARP .conf", it.confText) }
        }
        btnCopyUri.setOnClickListener {
            lastResult?.let { copyText(ctx, "WARP wireguard:// URI", it.shareUri) }
        }

        val dlg = AlertDialog.Builder(ctx)
            .setTitle("Generate Cloudflare WARP")
            .setView(scroll)
            .setNegativeButton("Tutup", null)
            .create()
        applyDarkDialogStyle(ctx, dlg)
        dlg.show()
    }

    fun showManualImportDialog(ctx: Context, onImported: (WgImportSummary) -> Unit) {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 8))
            setBackgroundColor(BG_FRAME)
        }
        val et = EditText(ctx).apply {
            hint = "Tempel satu/banyak link wireguard://, file .conf, atau base64 subscription..."
            setTextColor(TEXT_PRIMARY)
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 12f
            minLines = 6
            gravity = Gravity.TOP or Gravity.START
            background = roundBg(BG_INPUT, 8f, BORDER_SUBTLE)
            setPadding(dp(ctx, 10), dp(ctx, 10), dp(ctx, 10), dp(ctx, 10))
        }
        box.addView(et)

        val dlg = AlertDialog.Builder(ctx)
            .setTitle("Import Config WireGuard")
            .setView(box)
            .setPositiveButton("Import") { _, _ ->
                val raw = et.text.toString()
                val sum = WgPublicListFetcher.importProfilesToStore(ctx, raw, "Manual Import")
                onImported(sum)
                Toast.makeText(ctx, "Ditambahkan: ${sum.added}, duplikat: ${sum.duplicates}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .create()
        applyDarkDialogStyle(ctx, dlg)
        dlg.show()
    }

    private fun showConfigDetailDialog(
        ctx: Context,
        entry: WireGuardServerEntry,
        prof: WgProfile?,
        onUpdated: () -> Unit
    ) {
        val conf = prof?.toWgQuickConf(true) ?: entry.rawConfig
        val uri = prof?.toShareUri().orEmpty()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 8))
            setBackgroundColor(BG_FRAME)
        }

        val etConf = EditText(ctx).apply {
            setText(conf)
            setTextColor(TEXT_PRIMARY)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            minLines = 10
            background = roundBg(BG_INPUT, 8f, BORDER_SUBTLE)
            setPadding(dp(ctx, 10), dp(ctx, 10), dp(ctx, 10), dp(ctx, 10))
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        root.addView(etConf)

        val copyRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(ctx, 8), 0, dp(ctx, 4))
        }
        copyRow.addView(makeActionBtn(ctx, "Salin .conf", ACCENT_CYAN).apply {
            setOnClickListener { copyText(ctx, entry.name, etConf.text.toString()) }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(ctx, 6) })

        if (uri.isNotBlank()) {
            copyRow.addView(makeActionBtn(ctx, "Salin URI", ACCENT_ORANGE).apply {
                setOnClickListener { copyText(ctx, entry.name, uri) }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(copyRow)

        val dlg = AlertDialog.Builder(ctx)
            .setTitle(entry.name)
            .setView(ScrollView(ctx).apply {
                setBackgroundColor(BG_FRAME)
                addView(root)
            })
            .setPositiveButton("Simpan Edit") { _, _ ->
                val newText = etConf.text.toString()
                val (updated, err) = WireGuardStore.updateConfig(ctx, entry.id, newText)
                if (updated != null) {
                    Toast.makeText(ctx, "Konfigurasi diperbarui", Toast.LENGTH_SHORT).show()
                    onUpdated()
                } else {
                    Toast.makeText(ctx, "Gagal menyimpan: $err", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Tutup", null)
            .create()
        applyDarkDialogStyle(ctx, dlg)
        dlg.show()
    }

    private fun downloadText(targetUrl: String): String {
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 25000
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

    private fun applyDarkDialogStyle(
        ctx: Context,
        dialog: AlertDialog,
        positiveColor: Int = ACCENT_CYAN
    ) {
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(roundBg(BG_FRAME, 16f, BORDER_SUBTLE))
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(positiveColor)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(TEXT_MUTED)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(ACCENT_ORANGE)
        }
    }

    private fun copyText(ctx: Context, label: String, text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(ctx, "$label disalin ke clipboard", Toast.LENGTH_SHORT).show()
    }

    private fun makeActionBtn(ctx: Context, label: String, accent: Int): Button = Button(ctx).apply {
        text = label
        isAllCaps = false
        textSize = 11.5f
        setTextColor(Color.parseColor("#081018"))
        setTypeface(typeface, Typeface.BOLD)
        background = roundBg(accent, 10f, accent)
        setPadding(dp(ctx, 6), dp(ctx, 8), dp(ctx, 6), dp(ctx, 8))
    }

    private fun makeTinyLink(ctx: Context, label: String, color: Int, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        setTextColor(color)
        textSize = 11f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(ctx, 4), dp(ctx, 16), dp(ctx, 2))
        setOnClickListener { onClick() }
    }

    private fun roundBg(fill: Int, radiusDp: Float, stroke: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusDp * 2.5f
        setColor(fill)
        setStroke(2, stroke)
    }

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
}