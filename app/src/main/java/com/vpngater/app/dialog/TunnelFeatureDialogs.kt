package com.vpngater.app.dialog

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.vpngater.app.R
import com.vpngater.app.engine.DualEnginePresetManager
import com.vpngater.app.engine.EnginePrefs
import com.vpngater.app.engine.EnginePreset
import com.vpngater.app.engine.TunnelWatchdogService
import com.vpngater.app.models.AppFilterProfile
import com.vpngater.app.models.DohProvider
import com.vpngater.app.models.FilterMode
import com.vpngater.app.models.HostFilterProfile
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.CidrAndRouteCalculator
import com.vpngater.app.utils.DohResolver
import com.vpngater.app.utils.TunnelConfigPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

/**
 * Dialog modern Tunnelix x VPNGATEr (#131C31 / #0F172A / #38BDF8).
 */
object TunnelFeatureDialogs {

    private fun Int.dp(ctx: Context): Int = (this * ctx.resources.displayMetrics.density).toInt()

    private fun cardBg(ctx: Context, color: String = "#131C31", radiusDp: Int = 16, stroke: String = "#1E293B"): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp.dp(ctx).toFloat()
            setColor(Color.parseColor(color))
            setStroke(1.dp(ctx), Color.parseColor(stroke))
        }
    }

    private fun inputStyle(ctx: Context, editText: EditText) {
        editText.setTextColor(Color.parseColor("#F8FAFC"))
        editText.setHintTextColor(Color.parseColor("#64748B"))
        editText.textSize = 13f
        editText.setPadding(12.dp(ctx), 10.dp(ctx), 12.dp(ctx), 10.dp(ctx))
        editText.background = cardBg(ctx, "#0F172A", 10, "#1E293B")
    }

    private fun applyDarkDialogWindow(ctx: Context, dialog: AlertDialog) {
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(cardBg(ctx, "#131C31", 16, "#1E293B"))
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(Color.parseColor("#38BDF8"))
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.parseColor("#94A3B8"))
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(Color.parseColor("#FB923C"))
        }
    }

    fun showFeatureInfoDialog(context: Context, title: String, message: String) {
        val dlg = AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Mengerti", null)
            .create()
        applyDarkDialogWindow(context, dlg)
        dlg.show()
    }

    /**
     * Dialog pemilih Preset Dual Engine bergaya dark card.
     * Menerapkan preset melalui [DualEnginePresetManager] dan menyinkronkan [TunnelWatchdogService].
     */
    fun showDualEnginePresetDialog(
        context: Context,
        onApplied: (EnginePreset) -> Unit
    ) {
        val presets = EnginePreset.entries
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(16.dp(context), 12.dp(context), 16.dp(context), 8.dp(context))
        }

        val subtitle = TextView(context).apply {
            text = "Pilih kombinasi engine yang paling sesuai dengan jaringan Anda:"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(2.dp(context), 0, 2.dp(context), 10.dp(context))
        }
        container.addView(subtitle)

        var dialogRef: AlertDialog? = null

        presets.forEach { preset ->
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(14.dp(context), 12.dp(context), 14.dp(context), 12.dp(context))
                background = cardBg(context, "#0F172A", 12, "#1E293B")
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = 8.dp(context)
                }
            }

            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val tvTitle = TextView(context).apply {
                text = preset.title
                textSize = 13.5f
                paint.isFakeBoldText = true
                setTextColor(Color.parseColor("#F8FAFC"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvBadge = TextView(context).apply {
                text = "Terapkan"
                textSize = 10.5f
                paint.isFakeBoldText = true
                setTextColor(Color.parseColor("#38BDF8"))
                setPadding(8.dp(context), 3.dp(context), 8.dp(context), 3.dp(context))
                background = cardBg(context, "#16283D", 8, "#38BDF8")
            }

            topRow.addView(tvTitle)
            topRow.addView(tvBadge)

            val tvDesc = TextView(context).apply {
                text = preset.description
                textSize = 11.5f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, 4.dp(context), 0, 0)
            }

            card.addView(topRow)
            card.addView(tvDesc)

            card.setOnClickListener {
                DualEnginePresetManager.applyPreset(context, preset)
                if (EnginePrefs.isRunOnBackground(context)) {
                    TunnelWatchdogService.start(context)
                } else {
                    TunnelWatchdogService.stop(context)
                }
                AppLogger.info("Engine", "Preset diterapkan: ${preset.title}")
                onApplied(preset)
                dialogRef?.dismiss()
            }

            container.addView(card)
        }

        dialogRef = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.set_dialog_preset_title))
            .setView(ScrollView(context).apply { addView(container) })
            .setNegativeButton(context.getString(R.string.set_close), null)
            .create()

        applyDarkDialogWindow(context, dialogRef)
        dialogRef.show()
    }

    fun showDohProviderDialog(
        context: Context,
        scope: LifecycleCoroutineScope,
        onSaved: (DohProvider) -> Unit
    ) {
        val providers = DohProvider.BUILT_IN
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(18.dp(context), 12.dp(context), 18.dp(context), 8.dp(context))
        }

        val radioGroup = RadioGroup(context)
        val currentId = TunnelConfigPrefs.getSelectedDohProviderId(context)
        providers.forEachIndexed { idx, provider ->
            val rb = RadioButton(context).apply {
                id = View.generateViewId()
                tag = provider.id
                text = if (provider.id == DohProvider.CUSTOM_ID) provider.name else "${provider.name}\n${provider.dohUrl}"
                textSize = 13f
                setTextColor(Color.parseColor("#F1F5F9"))
                setPadding(8.dp(context), 8.dp(context), 8.dp(context), 8.dp(context))
                isChecked = provider.id == currentId || (idx == 0 && providers.none { it.id == currentId })
            }
            radioGroup.addView(rb)
        }

        val customInput = EditText(context).apply {
            hint = "https://dns.example.com/dns-query"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setText(TunnelConfigPrefs.getCustomDohUrl(context))
            visibility = if (currentId == DohProvider.CUSTOM_ID) View.VISIBLE else View.GONE
            inputStyle(context, this)
        }

        val txtTestStatus = TextView(context).apply {
            text = "Pilih penyedia DoH untuk DNS terenkripsi."
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 10.dp(context), 0, 6.dp(context))
        }

        val btnTest = Button(context).apply {
            text = "Uji Latensi DoH"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = cardBg(context, "#0284C7", 10, "#0284C7")
        }

        radioGroup.setOnCheckedChangeListener { group, checkedId ->
            val selectedTag = group.findViewById<RadioButton>(checkedId)?.tag as? String
            customInput.visibility = if (selectedTag == DohProvider.CUSTOM_ID) View.VISIBLE else View.GONE
        }

        btnTest.setOnClickListener {
            val selectedTag = radioGroup.findViewById<RadioButton>(radioGroup.checkedRadioButtonId)?.tag as? String
                ?: providers.first().id
            val picked = DohProvider.findById(selectedTag)
            val testUrl = if (picked.id == DohProvider.CUSTOM_ID) customInput.text.toString().trim() else picked.dohUrl
            txtTestStatus.text = "Menguji $testUrl..."
            btnTest.isEnabled = false
            scope.launch(Dispatchers.IO) {
                val ms = DohResolver.measureLatencyMs(testUrl)
                withContext(Dispatchers.Main) {
                    btnTest.isEnabled = true
                    if (ms != null) {
                        txtTestStatus.text = "Respons OK: $ms ms"
                        txtTestStatus.setTextColor(Color.parseColor("#34D399"))
                    } else {
                        txtTestStatus.text = "Gagal menjangkau URL DoH tersebut"
                        txtTestStatus.setTextColor(Color.parseColor("#F87171"))
                    }
                }
            }
        }

        container.addView(radioGroup)
        container.addView(customInput)
        container.addView(txtTestStatus)
        container.addView(btnTest)

        val dlg = AlertDialog.Builder(context)
            .setTitle("Pilih Server DNS over HTTPS")
            .setView(ScrollView(context).apply { addView(container) })
            .setPositiveButton("Simpan") { _, _ ->
                val selectedTag = radioGroup.findViewById<RadioButton>(radioGroup.checkedRadioButtonId)?.tag as? String
                    ?: providers.first().id
                val customUrl = customInput.text.toString().trim()
                if (selectedTag == DohProvider.CUSTOM_ID && !customUrl.startsWith("https://")) {
                    Toast.makeText(context, "Custom DoH URL harus diawali https://", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                TunnelConfigPrefs.setSelectedDohProviderId(context, selectedTag)
                if (customUrl.isNotEmpty()) {
                    TunnelConfigPrefs.setCustomDohUrl(context, customUrl)
                }
                onSaved(DohProvider.findById(selectedTag))
            }
            .setNegativeButton("Batal", null)
            .create()
        applyDarkDialogWindow(context, dlg)
        dlg.show()
    }

    fun showPrivateSubnetsDialog(context: Context, onSaved: (Set<String>) -> Unit) {
        val current = TunnelConfigPrefs.getPrivateSubnets(context)
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(16.dp(context), 8.dp(context), 16.dp(context), 8.dp(context))
        }
        val input = EditText(context).apply {
            hint = "Satu CIDR per baris, contoh:\n10.0.0.0/8\n172.16.0.0/12\n192.168.0.0/16"
            setText(current.joinToString("\n"))
            minLines = 5
            inputStyle(context, this)
        }
        wrapper.addView(input)

        val dlg = AlertDialog.Builder(context)
            .setTitle("Atur Subnet Private Network")
            .setMessage("Hanya subnet di daftar ini yang diarahkan melalui VPN saat Private Network Routing aktif.")
            .setView(wrapper)
            .setNeutralButton("Reset Default") { _, _ ->
                TunnelConfigPrefs.setPrivateSubnets(context, TunnelConfigPrefs.DEFAULT_LAN_SUBNETS)
                onSaved(TunnelConfigPrefs.DEFAULT_LAN_SUBNETS)
            }
            .setPositiveButton("Simpan") { _, _ ->
                val lines = input.text.toString()
                    .split("\n", ",", ";")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                val invalid = lines.filterNot { CidrAndRouteCalculator.isIpv4OrCidr(it) }
                if (invalid.isNotEmpty()) {
                    Toast.makeText(context, "Format subnet tidak valid: ${invalid.first()}", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val normalized = lines.map { if (it.contains("/")) it else "$it/32" }.toSet()
                TunnelConfigPrefs.setPrivateSubnets(context, normalized)
                onSaved(TunnelConfigPrefs.getPrivateSubnets(context))
            }
            .setNegativeButton("Batal", null)
            .create()
        applyDarkDialogWindow(context, dlg)
        dlg.show()
    }

    fun showMtuDialog(context: Context, onSaved: (Int) -> Unit) {
        val presets = arrayOf(
            "1500 — Default Wi-Fi / Standar",
            "1420 — Rekomendasi 4G/5G",
            "1400 — Stabil Seluler",
            "1380 — Kompatibel Ekstra",
            "1280 — Minimum IPv6 / Aman"
        )
        val presetValues = intArrayOf(1500, 1420, 1400, 1380, 1280)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(18.dp(context), 12.dp(context), 18.dp(context), 8.dp(context))
        }

        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "576 - 1500"
            setText(TunnelConfigPrefs.getCustomMtuValue(context).toString())
            inputStyle(context, this)
        }

        val label = TextView(context).apply {
            text = "Atau ketuk preset di bawah:"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 12.dp(context), 0, 8.dp(context))
        }

        container.addView(input)
        container.addView(label)

        presets.forEachIndexed { idx, text ->
            val btn = Button(context).apply {
                this.text = text
                isAllCaps = false
                setTextColor(Color.parseColor("#E2E8F0"))
                background = cardBg(context, "#0F172A", 10, "#1E293B")
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 6.dp(context) }
                setOnClickListener { input.setText(presetValues[idx].toString()) }
            }
            container.addView(btn)
        }

        val dlg = AlertDialog.Builder(context)
            .setTitle("Atur Nilai MTU (576 – 1500)")
            .setView(ScrollView(context).apply { addView(container) })
            .setPositiveButton("Simpan") { _, _ ->
                val value = input.text.toString().trim().toIntOrNull()
                if (value == null || value !in 576..1500) {
                    Toast.makeText(context, "Nilai MTU harus antara 576 dan 1500", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                TunnelConfigPrefs.setCustomMtuValue(context, value)
                onSaved(value)
            }
            .setNegativeButton("Batal", null)
            .create()
        applyDarkDialogWindow(context, dlg)
        dlg.show()
    }

    fun showAppFilterProfileEditorDialog(
        context: Context,
        scope: LifecycleCoroutineScope,
        existing: AppFilterProfile?,
        onSaved: (AppFilterProfile) -> Unit,
        onDeleted: ((AppFilterProfile) -> Unit)? = null
    ) {
        val selectedPkgs = linkedSetOf<String>()
        existing?.packages?.let { selectedPkgs.addAll(it) }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(16.dp(context), 12.dp(context), 16.dp(context), 8.dp(context))
        }

        val edtName = EditText(context).apply {
            hint = "Nama Profil (mis. Banking, Game, Streaming)"
            setText(existing?.name.orEmpty())
            inputStyle(context, this)
        }

        val modeGroup = RadioGroup(context).apply {
            orientation = RadioGroup.HORIZONTAL
            setPadding(0, 8.dp(context), 0, 8.dp(context))
        }
        val rbBlacklist = RadioButton(context).apply {
            id = View.generateViewId()
            text = "Blacklist (Bypass)"
            setTextColor(Color.parseColor("#FB923C"))
            isChecked = (existing?.mode ?: FilterMode.BLACKLIST) == FilterMode.BLACKLIST
        }
        val rbWhitelist = RadioButton(context).apply {
            id = View.generateViewId()
            text = "Whitelist (VPN)"
            setTextColor(Color.parseColor("#22D3EE"))
            isChecked = existing?.mode == FilterMode.WHITELIST
        }
        modeGroup.addView(rbBlacklist)
        modeGroup.addView(rbWhitelist)

        val manualRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 4.dp(context), 0, 8.dp(context))
        }
        val edtManualPkg = EditText(context).apply {
            hint = "Package ID manual (com.xxx.yyy)"
            inputStyle(context, this)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 6.dp(context)
            }
        }
        val btnAddManual = Button(context).apply {
            text = "+ Tambah"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = cardBg(context, "#0284C7", 10, "#0284C7")
        }
        manualRow.addView(edtManualPkg)
        manualRow.addView(btnAddManual)

        val edtSearch = EditText(context).apply {
            hint = "Cari aplikasi terpasang..."
            inputStyle(context, this)
        }

        val txtCounter = TextView(context).apply {
            text = "Dipilih: ${selectedPkgs.size} aplikasi"
            textSize = 12f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 6.dp(context), 0, 6.dp(context))
        }

        val recycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            background = cardBg(context, "#0F172A", 12, "#1E293B")
            setPadding(6.dp(context), 6.dp(context), 6.dp(context), 6.dp(context))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.34f).toInt()
            )
        }

        var allApps: List<AppRow> = emptyList()
        val adapter = AppPickerAdapter(selectedPkgs) {
            txtCounter.text = "Dipilih: ${selectedPkgs.size} aplikasi"
        }
        recycler.adapter = adapter

        btnAddManual.setOnClickListener {
            val pkg = edtManualPkg.text.toString().trim()
            if (pkg.isEmpty() || !pkg.contains(".")) {
                Toast.makeText(context, "Masukkan package ID yang valid (contoh: com.android.chrome)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            selectedPkgs.add(pkg)
            edtManualPkg.setText("")
            txtCounter.text = "Dipilih: ${selectedPkgs.size} aplikasi"
            val currentList = allApps.toMutableList()
            if (currentList.none { it.packageName == pkg }) {
                currentList.add(0, AppRow(appName = pkg, packageName = pkg))
                allApps = currentList
            }
            adapter.submit(allApps, edtSearch.text.toString())
        }

        edtSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                adapter.submit(allApps, s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        container.addView(edtName)
        container.addView(modeGroup)
        container.addView(manualRow)
        container.addView(edtSearch)
        container.addView(txtCounter)
        container.addView(recycler)

        scope.launch(Dispatchers.IO) {
            val pm = context.packageManager
            val apps = try {
                val infos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledApplications(0)
                }
                infos.map {
                    AppRow(
                        appName = pm.getApplicationLabel(it).toString(),
                        packageName = it.packageName
                    )
                }.sortedWith(
                    compareByDescending<AppRow> { selectedPkgs.contains(it.packageName) }
                        .thenBy { it.appName.lowercase(Locale.getDefault()) }
                )
            } catch (_: Exception) {
                emptyList()
            }

            val missing = selectedPkgs.filter { pkg -> apps.none { it.packageName == pkg } }
                .map { AppRow(appName = it, packageName = it) }
            val merged = missing + apps

            withContext(Dispatchers.Main) {
                allApps = merged
                adapter.submit(allApps, edtSearch.text.toString())
            }
        }

        val builder = AlertDialog.Builder(context)
            .setTitle(if (existing == null) "Buat Profil App Filtering" else "Edit Profil App Filtering")
            .setView(container)
            .setPositiveButton("Simpan Profil") { _, _ ->
                val name = edtName.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(context, "Nama profil wajib diisi", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val mode = if (rbWhitelist.isChecked) FilterMode.WHITELIST else FilterMode.BLACKLIST
                val profile = AppFilterProfile(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = name,
                    mode = mode,
                    packages = selectedPkgs.toSet()
                )
                TunnelConfigPrefs.upsertAppFilterProfile(context, profile)
                onSaved(profile)
            }
            .setNegativeButton("Batal", null)

        if (existing != null && onDeleted != null) {
            builder.setNeutralButton("Hapus") { _, _ ->
                TunnelConfigPrefs.deleteAppFilterProfile(context, existing.id)
                onDeleted(existing)
            }
        }
        val dlg = builder.create()
        applyDarkDialogWindow(context, dlg)
        dlg.show()
    }

    fun showHostFilterProfileEditorDialog(
        context: Context,
        existing: HostFilterProfile?,
        onSaved: (HostFilterProfile) -> Unit,
        onDeleted: ((HostFilterProfile) -> Unit)? = null
    ) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(16.dp(context), 12.dp(context), 16.dp(context), 8.dp(context))
        }

        val edtName = EditText(context).apply {
            hint = "Nama Profil (mis. Situs Bank, Bypass Lokal)"
            setText(existing?.name.orEmpty())
            inputStyle(context, this)
        }

        val modeGroup = RadioGroup(context).apply {
            orientation = RadioGroup.HORIZONTAL
            setPadding(0, 8.dp(context), 0, 8.dp(context))
        }
        val rbBlacklist = RadioButton(context).apply {
            id = View.generateViewId()
            text = "Blacklist (Bypass)"
            setTextColor(Color.parseColor("#FB923C"))
            isChecked = (existing?.mode ?: FilterMode.BLACKLIST) == FilterMode.BLACKLIST
        }
        val rbWhitelist = RadioButton(context).apply {
            id = View.generateViewId()
            text = "Whitelist (VPN)"
            setTextColor(Color.parseColor("#22D3EE"))
            isChecked = existing?.mode == FilterMode.WHITELIST
        }
        modeGroup.addView(rbBlacklist)
        modeGroup.addView(rbWhitelist)

        val txtHelp = TextView(context).apply {
            text = "Masukkan 1 IP, CIDR, atau hostname per baris (contoh: 192.168.0.0/16, 1.1.1.1, example.com)."
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 2.dp(context), 0, 8.dp(context))
        }

        val edtEntries = EditText(context).apply {
            hint = "192.168.0.0/16\n10.0.0.0/8\nexample.com\n*.google.com"
            minLines = 6
            setText(existing?.entries?.joinToString("\n").orEmpty())
            inputStyle(context, this)
        }

        container.addView(edtName)
        container.addView(modeGroup)
        container.addView(txtHelp)
        container.addView(edtEntries)

        val builder = AlertDialog.Builder(context)
            .setTitle(if (existing == null) "Buat Profil IP/Host Filtering" else "Edit Profil IP/Host Filtering")
            .setView(ScrollView(context).apply { addView(container) })
            .setPositiveButton("Simpan Profil") { _, _ ->
                val name = edtName.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(context, "Nama profil wajib diisi", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val rawEntries = edtEntries.text.toString()
                    .split("\n", ",", ";")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }

                val invalid = rawEntries.filterNot { CidrAndRouteCalculator.isValidEntry(it) }
                if (invalid.isNotEmpty()) {
                    Toast.makeText(context, "Format IP/Host tidak valid: ${invalid.first()}", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }

                val mode = if (rbWhitelist.isChecked) FilterMode.WHITELIST else FilterMode.BLACKLIST
                val profile = HostFilterProfile(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = name,
                    mode = mode,
                    entries = rawEntries.toSet()
                )
                TunnelConfigPrefs.upsertHostFilterProfile(context, profile)
                onSaved(profile)
            }
            .setNegativeButton("Batal", null)

        if (existing != null && onDeleted != null) {
            builder.setNeutralButton("Hapus") { _, _ ->
                TunnelConfigPrefs.deleteHostFilterProfile(context, existing.id)
                onDeleted(existing)
            }
        }
        val dlg = builder.create()
        applyDarkDialogWindow(context, dlg)
        dlg.show()
    }

    private data class AppRow(val appName: String, val packageName: String)

    private class AppPickerAdapter(
        private val selectedPkgs: MutableSet<String>,
        private val onChanged: () -> Unit
    ) : RecyclerView.Adapter<AppPickerAdapter.VH>() {

        private val shown = mutableListOf<AppRow>()

        fun submit(all: List<AppRow>, query: String) {
            val q = query.trim().lowercase(Locale.getDefault())
            shown.clear()
            if (q.isEmpty()) {
                shown.addAll(all)
            } else {
                shown.addAll(all.filter {
                    it.appName.lowercase(Locale.getDefault()).contains(q) ||
                        it.packageName.lowercase(Locale.getDefault()).contains(q)
                })
            }
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_app_checkbox, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = shown[position]
            holder.cbApp.setOnCheckedChangeListener(null)
            holder.txtName.text = row.appName
            holder.txtName.setTextColor(Color.parseColor("#F8FAFC"))
            holder.txtPkg.text = row.packageName
            holder.txtPkg.setTextColor(Color.parseColor("#94A3B8"))
            holder.cbApp.isChecked = selectedPkgs.contains(row.packageName)

            val toggle = {
                val nowChecked = !selectedPkgs.contains(row.packageName)
                if (nowChecked) selectedPkgs.add(row.packageName) else selectedPkgs.remove(row.packageName)
                holder.cbApp.isChecked = nowChecked
                onChanged()
            }

            holder.itemView.setOnClickListener { toggle() }
            holder.cbApp.setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) selectedPkgs.add(row.packageName) else selectedPkgs.remove(row.packageName)
                onChanged()
            }
        }

        override fun getItemCount(): Int = shown.size

        class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val cbApp: CheckBox = itemView.findViewById(R.id.cbAppItem)
            val txtName: TextView = itemView.findViewById(R.id.txtAppItemName)
            val txtPkg: TextView = itemView.findViewById(R.id.txtAppItemPackage)
        }
    }
}