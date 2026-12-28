package com.vpngater.app.dialog

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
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
import com.vpngater.app.models.AppFilterProfile
import com.vpngater.app.models.DohProvider
import com.vpngater.app.models.FilterMode
import com.vpngater.app.models.HostFilterProfile
import com.vpngater.app.utils.CidrAndRouteCalculator
import com.vpngater.app.utils.DohResolver
import com.vpngater.app.utils.TunnelConfigPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

/**
 * Kumpulan dialog modern untuk seluruh fitur tunneling:
 * Info fitur, pemilih DoH + uji latensi, Private Subnets, MTU,
 * editor profil App Filtering (Blacklist/Whitelist), dan
 * editor profil IP/Host Filtering (Blacklist/Whitelist).
 */
object TunnelFeatureDialogs {

    fun showFeatureInfoDialog(context: Context, title: String, message: String) {
        AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Mengerti", null)
            .show()
    }

    /**
     * Dialog pemilihan server DNS over HTTPS (DoH) + input Custom URL + tes latensi.
     */
    fun showDohProviderDialog(
        context: Context,
        scope: LifecycleCoroutineScope,
        onSaved: (DohProvider) -> Unit
    ) {
        val providers = DohProvider.BUILT_IN
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }

        val radioGroup = RadioGroup(context)
        val currentId = TunnelConfigPrefs.getSelectedDohProviderId(context)
        providers.forEachIndexed { idx, provider ->
            val rb = RadioButton(context).apply {
                id = View.generateViewId()
                tag = provider.id
                text = if (provider.id == DohProvider.CUSTOM_ID) {
                    "${provider.name}"
                } else {
                    "${provider.name}\n${provider.dohUrl}"
                }
                textSize = 13f
                setPadding(12, 16, 12, 16)
                isChecked = provider.id == currentId || (idx == 0 && providers.none { it.id == currentId })
            }
            radioGroup.addView(rb)
        }

        val customInput = EditText(context).apply {
            hint = "https://dns.example.com/dns-query"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setText(TunnelConfigPrefs.getCustomDohUrl(context))
            visibility = if (currentId == DohProvider.CUSTOM_ID) View.VISIBLE else View.GONE
        }

        val txtTestStatus = TextView(context).apply {
            text = "Pilih penyedia DoH untuk DNS terenkripsi."
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 12, 0, 8)
        }

        val btnTest = Button(context).apply {
            text = "Uji Latensi DoH"
            isAllCaps = false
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

        val scroll = ScrollView(context).apply { addView(container) }

        AlertDialog.Builder(context)
            .setTitle("Pilih Server DNS over HTTPS")
            .setView(scroll)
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
            .show()
    }

    /**
     * Dialog pengelolaan daftar subnet untuk Private Network Routing.
     */
    fun showPrivateSubnetsDialog(context: Context, onSaved: (Set<String>) -> Unit) {
        val current = TunnelConfigPrefs.getPrivateSubnets(context)
        val input = EditText(context).apply {
            hint = "Satu CIDR per baris, contoh:\n10.0.0.0/8\n172.16.0.0/12\n192.168.0.0/16"
            setText(current.joinToString("\n"))
            minLines = 5
            setPadding(40, 28, 40, 28)
        }
        AlertDialog.Builder(context)
            .setTitle("Atur Subnet Private Network")
            .setMessage("Hanya subnet di daftar ini yang diarahkan melalui VPN saat Private Network Routing aktif.")
            .setView(input)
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
            .show()
    }

    /**
     * Dialog pengaturan Custom MTU (dengan preset aman untuk jaringan 4G/5G).
     */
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
            setPadding(48, 24, 48, 12)
        }

        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "576 - 1500"
            setText(TunnelConfigPrefs.getCustomMtuValue(context).toString())
        }

        val label = TextView(context).apply {
            text = "Atau ketuk preset di bawah:"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 16, 0, 8)
        }

        container.addView(input)
        container.addView(label)

        presets.forEachIndexed { idx, text ->
            val btn = Button(context).apply {
                this.text = text
                isAllCaps = false
                setOnClickListener {
                    input.setText(presetValues[idx].toString())
                }
            }
            container.addView(btn)
        }

        AlertDialog.Builder(context)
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
            .show()
    }

    /**
     * Editor profil App Filtering dengan dukungan Blacklist/Whitelist,
     * daftar aplikasi terpasang yang dapat dicari, dan input manual package name ID.
     */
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
            setPadding(36, 20, 36, 12)
        }

        val edtName = EditText(context).apply {
            hint = "Nama Profil (mis. Banking, Game, Streaming)"
            setText(existing?.name.orEmpty())
        }

        val modeGroup = RadioGroup(context).apply {
            orientation = RadioGroup.HORIZONTAL
            setPadding(0, 8, 0, 8)
        }
        val rbBlacklist = RadioButton(context).apply {
            id = View.generateViewId()
            text = "Blacklist (Bypass VPN)"
            isChecked = (existing?.mode ?: FilterMode.BLACKLIST) == FilterMode.BLACKLIST
        }
        val rbWhitelist = RadioButton(context).apply {
            id = View.generateViewId()
            text = "Whitelist (Hanya Lewat VPN)"
            isChecked = existing?.mode == FilterMode.WHITELIST
        }
        modeGroup.addView(rbBlacklist)
        modeGroup.addView(rbWhitelist)

        val manualRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 4, 0, 8)
        }
        val edtManualPkg = EditText(context).apply {
            hint = "Tambah package ID manual (com.xxx.yyy)"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnAddManual = Button(context).apply {
            text = "+ Tambah"
            isAllCaps = false
        }
        manualRow.addView(edtManualPkg)
        manualRow.addView(btnAddManual)

        val edtSearch = EditText(context).apply {
            hint = "Cari aplikasi terpasang..."
        }

        val txtCounter = TextView(context).apply {
            text = "Dipilih: ${selectedPkgs.size} aplikasi"
            textSize = 12f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 4, 0, 8)
        }

        val recycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.36f).toInt()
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

            // Pastikan paket manual yang tidak terdeteksi tetap terlihat di bagian atas.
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
        builder.show()
    }

    /**
     * Editor profil IP / Host Filtering dengan dukungan Blacklist/Whitelist,
     * validasi IPv4, CIDR, IPv6, dan domain hostname (bisa paste banyak baris sekaligus).
     */
    fun showHostFilterProfileEditorDialog(
        context: Context,
        existing: HostFilterProfile?,
        onSaved: (HostFilterProfile) -> Unit,
        onDeleted: ((HostFilterProfile) -> Unit)? = null
    ) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 12)
        }

        val edtName = EditText(context).apply {
            hint = "Nama Profil (mis. Situs Bank, Bypass Lokal)"
            setText(existing?.name.orEmpty())
        }

        val modeGroup = RadioGroup(context).apply {
            orientation = RadioGroup.HORIZONTAL
            setPadding(0, 8, 0, 8)
        }
        val rbBlacklist = RadioButton(context).apply {
            id = View.generateViewId()
            text = "Blacklist (Bypass VPN)"
            isChecked = (existing?.mode ?: FilterMode.BLACKLIST) == FilterMode.BLACKLIST
        }
        val rbWhitelist = RadioButton(context).apply {
            id = View.generateViewId()
            text = "Whitelist (Hanya Lewat VPN)"
            isChecked = existing?.mode == FilterMode.WHITELIST
        }
        modeGroup.addView(rbBlacklist)
        modeGroup.addView(rbWhitelist)

        val txtHelp = TextView(context).apply {
            text = "Masukkan 1 IP, CIDR, atau hostname per baris (contoh: 192.168.0.0/16, 1.1.1.1, example.com)."
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 4, 0, 8)
        }

        val edtEntries = EditText(context).apply {
            hint = "192.168.0.0/16\n10.0.0.0/8\nexample.com\n*.google.com"
            minLines = 6
            setText(existing?.entries?.joinToString("\n").orEmpty())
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
        builder.show()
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
            holder.txtPkg.text = row.packageName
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