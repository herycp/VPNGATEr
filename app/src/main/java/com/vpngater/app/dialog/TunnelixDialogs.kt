package com.vpngater.app.dialog

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleCoroutineScope
import com.vpngater.app.engine.EnginePreset
import com.vpngater.app.engine.FreeProxyItem
import com.vpngater.app.engine.FreeProxyRepository
import kotlinx.coroutines.launch

object TunnelixDialogs {

    private fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).toInt()

    private fun roundedBg(ctx: Context, colorHex: String, radiusDp: Int, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(Color.parseColor(colorHex))
            if (strokeHex != null) {
                setStroke(dp(ctx, 1), Color.parseColor(strokeHex))
            }
        }
    }

    private fun createBaseDialog(ctx: Context): Pair<Dialog, LinearLayout> {
        val dialog = Dialog(ctx)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(ctx, "#131C31", 20, "#1E293B")
            setPadding(dp(ctx, 18), dp(ctx, 18), dp(ctx, 18), dp(ctx, 16))
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (ctx.resources.displayMetrics.widthPixels * 0.92f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        return dialog to root
    }

    private fun makeHeader(ctx: Context, title: String, subtitle: String? = null): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(ctx, 12))
            addView(TextView(ctx).apply {
                text = title
                setTextColor(Color.parseColor("#F8FAFC"))
                textSize = 18f
                paint.isFakeBoldText = true
            })
            if (!subtitle.isNullOrBlank()) {
                addView(TextView(ctx).apply {
                    text = subtitle
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 12f
                    setPadding(0, dp(ctx, 4), 0, 0)
                })
            }
        }
    }

    private fun makeButton(
        ctx: Context,
        text: String,
        bgHex: String,
        textHex: String = "#FFFFFF",
        onClick: () -> Unit
    ): TextView {
        return TextView(ctx).apply {
            this.text = text
            gravity = Gravity.CENTER
            textSize = 12f
            paint.isFakeBoldText = true
            setTextColor(Color.parseColor(textHex))
            background = roundedBg(ctx, bgHex, 10)
            setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10))
            setOnClickListener { onClick() }
        }
    }

    /**
     * 1) Redesign Dialog "Pilih Preset Dual Engine" (menggantikan AlertDialog.setItems lama)
     */
    fun showDualEnginePresetDialog(
        ctx: Context,
        onPicked: (EnginePreset) -> Unit
    ) {
        val (dialog, root) = createBaseDialog(ctx)
        root.addView(
            makeHeader(
                ctx,
                title = "Pilih Preset Dual Engine",
                subtitle = "Konfigurasi cepat kombinasi engine, watchdog, dan mode proxy."
            )
        )

        val accentColors = listOf("#38BDF8", "#A78BFA", "#22D3EE")
        EnginePreset.entries.forEachIndexed { index, preset ->
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(ctx, "#0F172A", 14, "#1E293B")
                setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(ctx, 10) }
                setOnClickListener {
                    onPicked(preset)
                    dialog.dismiss()
                }
            }
            card.addView(TextView(ctx).apply {
                text = preset.title
                setTextColor(Color.parseColor(accentColors[index % accentColors.size]))
                textSize = 13.5f
                paint.isFakeBoldText = true
            })
            card.addView(TextView(ctx).apply {
                text = preset.description
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 11.5f
                setPadding(0, dp(ctx, 4), 0, 0)
            })
            root.addView(card)
        }

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(ctx, 4), 0, 0)
        }
        btnRow.addView(makeButton(ctx, "Tutup", "#1E293B", "#E2E8F0") { dialog.dismiss() })
        root.addView(btnRow)
        dialog.show()
    }

    /**
     * 2) Redesign Dialog Editor Profil Host/IP & App Filtering
     * (Menggunakan segmented toggle Blacklist | Whitelist yang rapi tanpa RadioButton terpotong)
     */
    fun showHostIpFilterDialog(
        ctx: Context,
        title: String,
        initialName: String,
        initialIsBlacklist: Boolean,
        initialEntries: List<String>,
        onSave: (name: String, isBlacklist: Boolean, entries: List<String>) -> Unit,
        onDelete: (() -> Unit)? = null
    ) {
        val (dialog, root) = createBaseDialog(ctx)
        root.addView(
            makeHeader(
                ctx,
                title = title,
                subtitle = "Mendukung IPv4, CIDR (10.0.0.0/8), IPv6, dan domain hostname."
            )
        )

        var isBlacklist = initialIsBlacklist

        val edtName = EditText(ctx).apply {
            hint = "Nama profil (mis. Intranet & Lokal)"
            setText(initialName)
            setTextColor(Color.parseColor("#F8FAFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 13f
            background = roundedBg(ctx, "#0F172A", 12, "#1E293B")
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 12) }
        }
        root.addView(edtName)

        // Segmented Toggle: Blacklist | Whitelist
        val segContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg(ctx, "#0F172A", 12)
            setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(ctx, 42)
            ).apply { bottomMargin = dp(ctx, 12) }
        }
        val segBlack = TextView(ctx).apply {
            text = "Blacklist (Bypass)"
            gravity = Gravity.CENTER
            textSize = 12f
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        val segWhite = TextView(ctx).apply {
            text = "Whitelist (Via VPN)"
            gravity = Gravity.CENTER
            textSize = 12f
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        fun renderSeg() {
            segBlack.background = if (isBlacklist) roundedBg(ctx, "#EA580C", 9) else null
            segBlack.setTextColor(Color.parseColor(if (isBlacklist) "#FFFFFF" else "#94A3B8"))
            segWhite.background = if (!isBlacklist) roundedBg(ctx, "#0284C7", 9) else null
            segWhite.setTextColor(Color.parseColor(if (!isBlacklist) "#FFFFFF" else "#94A3B8"))
        }
        segBlack.setOnClickListener { isBlacklist = true; renderSeg() }
        segWhite.setOnClickListener { isBlacklist = false; renderSeg() }
        renderSeg()
        segContainer.addView(segBlack)
        segContainer.addView(segWhite)
        root.addView(segContainer)

        val lblEntries = TextView(ctx).apply {
            text = "DAFTAR IP / HOST (1 PER BARIS)"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 10.5f
            paint.isFakeBoldText = true
            setPadding(dp(ctx, 2), 0, 0, dp(ctx, 6))
        }
        root.addView(lblEntries)

        val edtEntries = EditText(ctx).apply {
            hint = "contoh.com\n192.168.0.0/16\n10.0.0.1"
            setText(initialEntries.joinToString("\n"))
            setTextColor(Color.parseColor("#F8FAFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 12.5f
            gravity = Gravity.TOP
            minLines = 5
            maxLines = 8
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            background = roundedBg(ctx, "#0F172A", 12, "#1E293B")
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 14) }
        }
        root.addView(edtEntries)

        val actions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (onDelete != null) {
            actions.addView(makeButton(ctx, "Hapus", "#7F1D1D", "#FCA5A5") {
                onDelete()
                dialog.dismiss()
            })
        }
        actions.addView(View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        actions.addView(
            makeButton(ctx, "Batal", "#1E293B", "#E2E8F0") { dialog.dismiss() }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(ctx, 8) }
            }
        )
        actions.addView(makeButton(ctx, "Simpan", "#0284C7", "#FFFFFF") {
            val name = edtName.text.toString().trim().ifBlank { "Profil Baru" }
            val list = edtEntries.text.toString()
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            onSave(name, isBlacklist, list)
            dialog.dismiss()
        })
        root.addView(actions)
        dialog.show()
    }

    /**
     * 3) Dialog Baru: Daftar Proxy Siap Pakai (Proxifly CDN) + Filter & Pencarian
     */
    fun showFreeProxyListDialog(
        ctx: Context,
        scope: LifecycleCoroutineScope,
        onSelected: (FreeProxyItem) -> Unit
    ) {
        val (dialog, root) = createBaseDialog(ctx)
        root.addView(
            makeHeader(
                ctx,
                title = "Daftar Proxy Siap Pakai",
                subtitle = "Sumber: Proxifly Free Proxy List (bisa dipakai Upstream & Proxy-to-VPN)."
            )
        )

        var allItems: List<FreeProxyItem> = emptyList()
        var selectedProto = "all"
        var selectedAnon = "all"
        var onlyHttps = false
        var query = ""

        val searchRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 10) }
        }
        val edtSearch = EditText(ctx).apply {
            hint = "Cari IP, port, negara (US, ID), kota..."
            setTextColor(Color.parseColor("#F8FAFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 12.5f
            singleLine = true
            background = roundedBg(ctx, "#0F172A", 12, "#1E293B")
            setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(ctx, 8)
            }
        }
        val btnRefresh = makeButton(ctx, "Muat Ulang", "#1E293B", "#38BDF8") {}
        searchRow.addView(edtSearch)
        searchRow.addView(btnRefresh)
        root.addView(searchRow)

        // Filter Chips: Protokol
        val protoScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 8) }
        }
        val protoRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val protoOptions = listOf("all" to "Semua", "socks5" to "SOCKS5", "socks4" to "SOCKS4", "http" to "HTTP", "https" to "HTTPS")
        val protoViews = mutableMapOf<String, TextView>()
        protoScroll.addView(protoRow)
        root.addView(protoScroll)

        // Filter Chips: Anonymity + HTTPS
        val anonScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 8) }
        }
        val anonRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val anonOptions = listOf("all" to "Semua Anonimitas", "elite" to "Elite", "anonymous" to "Anonymous", "transparent" to "Transparent")
        val anonViews = mutableMapOf<String, TextView>()
        anonScroll.addView(anonRow)
        root.addView(anonScroll)

        val txtCount = TextView(ctx).apply {
            text = "Memuat daftar proxy..."
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
            setPadding(dp(ctx, 2), 0, 0, dp(ctx, 8))
        }
        root.addView(txtCount)

        val progress = ProgressBar(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(ctx, 12)
                bottomMargin = dp(ctx, 12)
            }
        }
        root.addView(progress)

        val scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (ctx.resources.displayMetrics.heightPixels * 0.42f).toInt()
            )
        }
        val listContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listContainer)
        root.addView(scroll)

        fun styleChip(tv: TextView, active: Boolean) {
            tv.background = roundedBg(ctx, if (active) "#0284C7" else "#0F172A", 10, "#1E293B")
            tv.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#94A3B8"))
        }

        fun renderList() {
            listContainer.removeAllViews()
            val filtered = FreeProxyRepository.filter(allItems, query, selectedProto, selectedAnon, onlyHttps)
            val display = filtered.take(120) // Jaga performa UI agar tetap ringan
            txtCount.text = "Ditemukan ${filtered.size} proxy (menampilkan ${display.size} teratas)"

            if (display.isEmpty()) {
                listContainer.addView(TextView(ctx).apply {
                    text = "Tidak ada proxy yang cocok dengan filter."
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setPadding(0, dp(ctx, 24), 0, dp(ctx, 24))
                })
                return
            }

            display.forEach { item ->
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBg(ctx, "#0F172A", 12, "#1E293B")
                    setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(ctx, 8) }
                    setOnClickListener {
                        onSelected(item)
                        dialog.dismiss()
                    }
                }

                val left = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                left.addView(TextView(ctx).apply {
                    text = "${item.ip}:${item.port}"
                    setTextColor(Color.parseColor("#F8FAFC"))
                    textSize = 13f
                    paint.isFakeBoldText = true
                })
                left.addView(TextView(ctx).apply {
                    text = "${item.country} (${item.city}) • ${item.anonymity} • Score ${item.score}"
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 10.5f
                })

                val badge = TextView(ctx).apply {
                    text = item.protocol.uppercase()
                    textSize = 10f
                    paint.isFakeBoldText = true
                    val badgeColor = when (item.protocol) {
                        "socks5" -> "#22D3EE"
                        "socks4" -> "#A78BFA"
                        "https" -> "#34D399"
                        else -> "#F59E0B"
                    }
                    setTextColor(Color.parseColor(badgeColor))
                    background = roundedBg(ctx, "#1E293B", 8)
                    setPadding(dp(ctx, 8), dp(ctx, 4), dp(ctx, 8), dp(ctx, 4))
                }

                card.addView(left)
                card.addView(badge)
                listContainer.addView(card)
            }
        }

        protoOptions.forEach { (key, label) ->
            val tv = TextView(ctx).apply {
                text = label
                textSize = 11f
                paint.isFakeBoldText = true
                setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(ctx, 6) }
                setOnClickListener {
                    selectedProto = key
                    protoViews.forEach { (k, v) -> styleChip(v, k == selectedProto) }
                    renderList()
                }
            }
            protoViews[key] = tv
            styleChip(tv, key == selectedProto)
            protoRow.addView(tv)
        }

        anonOptions.forEach { (key, label) ->
            val tv = TextView(ctx).apply {
                text = label
                textSize = 11f
                setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(ctx, 6) }
                setOnClickListener {
                    selectedAnon = key
                    anonViews.forEach { (k, v) -> styleChip(v, k == selectedAnon) }
                    renderList()
                }
            }
            anonViews[key] = tv
            styleChip(tv, key == selectedAnon)
            anonRow.addView(tv)
        }

        val chipHttps = TextView(ctx).apply {
            text = "HTTPS Only"
            textSize = 11f
            setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
            setOnClickListener {
                onlyHttps = !onlyHttps
                styleChip(this, onlyHttps)
                renderList()
            }
        }
        styleChip(chipHttps, false)
        anonRow.addView(chipHttps)

        edtSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                renderList()
            }
        })

        fun loadData(force: Boolean) {
            progress.visibility = View.VISIBLE
            txtCount.text = "Mengunduh daftar proxy..."
            scope.launch {
                try {
                    allItems = FreeProxyRepository.fetchProxies(forceRefresh = force)
                    progress.visibility = View.GONE
                    renderList()
                } catch (e: Exception) {
                    progress.visibility = View.GONE
                    txtCount.text = "Gagal memuat: ${e.message}"
                    Toast.makeText(ctx, "Gagal mengambil proxy: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnRefresh.setOnClickListener { loadData(force = true) }

        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(ctx, 10), 0, 0)
        }
        footer.addView(makeButton(ctx, "Tutup", "#1E293B", "#E2E8F0") { dialog.dismiss() })
        root.addView(footer)

        dialog.show()
        loadData(force = false)
    }
}
