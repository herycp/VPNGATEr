package com.vpngater.app.fragment

import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.vpngater.app.App
import com.vpngater.app.activities.MainActivity
import com.vpngater.app.databinding.FragmentSettingBinding
import com.vpngater.app.dialog.TunnelFeatureDialogs
import com.vpngater.app.engine.CloudflareMode
import com.vpngater.app.engine.DualEnginePresetManager
import com.vpngater.app.engine.EnginePrefs
import com.vpngater.app.engine.EnginePreset
import com.vpngater.app.engine.L2tpEngineType
import com.vpngater.app.engine.OpenVpnEngineType
import com.vpngater.app.engine.SstpEngineType
import com.vpngater.app.engine.TunnelWatchdogService
import com.vpngater.app.models.FilterMode
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.DataUtil
import com.vpngater.app.utils.MirrorParser
import com.vpngater.app.utils.MirrorSource
import com.vpngater.app.utils.TunnelConfigPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Halaman Pengaturan modern lengkap:
 * - Panel Dual Engine Preset, Upstream/Local Proxy, WARP Endpoint & Watchdog
 * - CRUD Profil App Filtering (Blacklist / Whitelist Mode)
 * - CRUD Profil IP / Host Filtering (Blacklist / Whitelist Mode)
 * - Pilihan Server DoH & Nilai Custom MTU
 * - Manajemen Mirror API, Sertifikat VPNGate, Notifikasi & Cache
 */
class SettingFragment : Fragment() {
    private var _binding: FragmentSettingBinding? = null
    private val binding get() = _binding!!
    private lateinit var dataUtil: DataUtil
    private var engineStatusView: TextView? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dataUtil = App.instance!!.dataUtil!!

        injectDualEngineCardIfPossible()
        refreshUiValues()
        bindListeners()
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null) {
            refreshUiValues()
        }
    }

    private fun injectDualEngineCardIfPossible() {
        val ctx = requireContext()
        val host = (binding.containerAppProfiles.parent as? LinearLayout) ?: return
        if (host.findViewWithTag<View>("dual_engine_card") != null) return

        val card = LinearLayout(ctx).apply {
            tag = "dual_engine_card"
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1220"))
            setPadding(28, 24, 28, 24)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 24 }
        }

        val title = TextView(ctx).apply {
            text = "Dual Engine & Watchdog"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 15f
            paint.isFakeBoldText = true
        }

        val status = TextView(ctx).apply {
            text = buildEngineSummaryText()
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11f
            setPadding(0, 8, 0, 16)
        }
        engineStatusView = status

        val rowButtons = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val btnPreset = Button(ctx).apply {
            text = "Preset Engine"
            isAllCaps = false
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 8
            }
            setOnClickListener { showDualEnginePresetDialog() }
        }

        val btnDetail = Button(ctx).apply {
            text = "Atur Engine"
            isAllCaps = false
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showDualEngineManualDialog() }
        }

        rowButtons.addView(btnPreset)
        rowButtons.addView(btnDetail)
        card.addView(title)
        card.addView(status)
        card.addView(rowButtons)
        host.addView(card, 0)
    }

    private fun buildEngineSummaryText(): String {
        val ctx = requireContext()
        val upProxyOn = EnginePrefs.isUpstreamProxyEnabled(ctx)
        val upProxyLabel = if (upProxyOn) {
            val h = EnginePrefs.getUpstreamProxyHost(ctx).ifBlank { "belum diatur" }
            val p = EnginePrefs.getUpstreamProxyPort(ctx)
            "ON ($h:$p)"
        } else "OFF"
        return buildString {
            append(DualEnginePresetManager.summary(ctx))
            append("\nUpstream Proxy: ").append(upProxyLabel)
            val ep = EnginePrefs.getWarpEndpointOverride(ctx)
            if (ep.isNotBlank()) append(" • WARP EP: ").append(ep)
        }
    }

    private fun showDualEnginePresetDialog() {
        val ctx = requireContext()
        val presets = EnginePreset.entries
        val labels = presets.map { "${it.title}\n${it.description}" }.toTypedArray()

        AlertDialog.Builder(ctx)
            .setTitle("Pilih Preset Dual Engine")
            .setItems(labels) { _, which ->
                val picked = presets[which]
                DualEnginePresetManager.applyPreset(ctx, picked)
                if (EnginePrefs.isRunOnBackground(ctx)) {
                    TunnelWatchdogService.start(ctx)
                } else {
                    TunnelWatchdogService.stop(ctx)
                }
                AppLogger.info("Engine", "Preset diterapkan: ${picked.title}")
                engineStatusView?.text = buildEngineSummaryText()
                Toast.makeText(ctx, "Preset aktif: ${picked.title}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun showDualEngineManualDialog() {
        val ctx = requireContext()
        val upOn = EnginePrefs.isUpstreamProxyEnabled(ctx)
        val upHost = EnginePrefs.getUpstreamProxyHost(ctx)
        val upPort = EnginePrefs.getUpstreamProxyPort(ctx)
        val warpEp = EnginePrefs.getWarpEndpointOverride(ctx)

        val items = arrayOf(
            "OpenVPN: ${EnginePrefs.getOpenVpnEngine(ctx).label}",
            "MS-SSTP: ${EnginePrefs.getSstpEngine(ctx).label}",
            "L2TP/IPsec: ${EnginePrefs.getL2tpEngine(ctx).label}",
            "Cloudflare Mode: ${EnginePrefs.getCloudflareMode(ctx).label}",
            "WARP Endpoint Override: ${warpEp.ifBlank { "Otomatis (dari config)" }}",
            "Upstream Proxy (HTTP): ${if (upOn) "ON ($upHost:$upPort)" else "OFF"}",
            "Atur Host/Port Upstream Proxy...",
            "Proxy Lokal: ${if (EnginePrefs.isProxyModeEnabled(ctx)) "ON (:${EnginePrefs.getProxyPort(ctx)})" else "OFF"}",
            "Run on Background: ${if (EnginePrefs.isRunOnBackground(ctx)) "ON" else "OFF"}",
            "Auto-Retry (Saat Putus): ${if (EnginePrefs.isAutoRetryEnabled(ctx)) "ON" else "OFF"}"
        )

        AlertDialog.Builder(ctx)
            .setTitle("Konfigurasi Dual Engine")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val next = if (EnginePrefs.getOpenVpnEngine(ctx) == OpenVpnEngineType.ICS_NATIVE)
                            OpenVpnEngineType.ALT_PURE_KOTLIN else OpenVpnEngineType.ICS_NATIVE
                        EnginePrefs.setOpenVpnEngine(ctx, next)
                    }
                    1 -> {
                        val next = if (EnginePrefs.getSstpEngine(ctx) == SstpEngineType.KITTOKU_OSC)
                            SstpEngineType.ALT_PURE_KOTLIN else SstpEngineType.KITTOKU_OSC
                        EnginePrefs.setSstpEngine(ctx, next)
                    }
                    2 -> {
                        EnginePrefs.setL2tpEngine(ctx, L2tpEngineType.BUILTIN_IPSEC)
                        Toast.makeText(ctx, "L2TP selalu memakai Built-in Engine (Pure Kotlin)", Toast.LENGTH_SHORT).show()
                    }
                    3 -> {
                        val modes = CloudflareMode.entries
                        val cur = modes.indexOf(EnginePrefs.getCloudflareMode(ctx))
                        val nextMode = modes[(cur + 1) % modes.size]
                        EnginePrefs.setCloudflareMode(ctx, nextMode)
                        Toast.makeText(ctx, "Mode WG: ${nextMode.label}", Toast.LENGTH_SHORT).show()
                    }
                    4 -> {
                        showWarpEndpointDialog()
                        return@setItems
                    }
                    5 -> {
                        val next = !EnginePrefs.isUpstreamProxyEnabled(ctx)
                        if (next && EnginePrefs.getUpstreamProxyHost(ctx).isBlank()) {
                            showUpstreamProxyDialog(enableAfterSave = true)
                            return@setItems
                        }
                        EnginePrefs.setUpstreamProxy(
                            ctx = ctx,
                            enabled = next,
                            host = EnginePrefs.getUpstreamProxyHost(ctx),
                            port = EnginePrefs.getUpstreamProxyPort(ctx),
                            user = EnginePrefs.getUpstreamProxyUser(ctx),
                            pass = EnginePrefs.getUpstreamProxyPass(ctx)
                        )
                    }
                    6 -> {
                        showUpstreamProxyDialog(enableAfterSave = false)
                        return@setItems
                    }
                    7 -> EnginePrefs.setProxyModeEnabled(ctx, !EnginePrefs.isProxyModeEnabled(ctx))
                    8 -> {
                        val next = !EnginePrefs.isRunOnBackground(ctx)
                        EnginePrefs.setRunOnBackground(ctx, next)
                        if (next) TunnelWatchdogService.start(ctx) else TunnelWatchdogService.stop(ctx)
                    }
                    9 -> EnginePrefs.setAutoRetryEnabled(ctx, !EnginePrefs.isAutoRetryEnabled(ctx))
                }
                engineStatusView?.text = buildEngineSummaryText()
                showDualEngineManualDialog()
            }
            .setPositiveButton("Selesai", null)
            .show()
    }

    private fun showUpstreamProxyDialog(enableAfterSave: Boolean) {
        val ctx = requireContext()
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val edtHost = EditText(ctx).apply {
            hint = "Host / IP Proxy (mis. 127.0.0.1 atau proxy.contoh.com)"
            setText(EnginePrefs.getUpstreamProxyHost(ctx))
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val edtPort = EditText(ctx).apply {
            hint = "Port (mis. 8080)"
            setText(EnginePrefs.getUpstreamProxyPort(ctx).takeIf { it > 0 }?.toString() ?: "8080")
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val edtUser = EditText(ctx).apply {
            hint = "Username (opsional)"
            setText(EnginePrefs.getUpstreamProxyUser(ctx))
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val edtPass = EditText(ctx).apply {
            hint = "Password (opsional)"
            setText(EnginePrefs.getUpstreamProxyPass(ctx))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(edtHost)
        container.addView(edtPort)
        container.addView(edtUser)
        container.addView(edtPass)

        AlertDialog.Builder(ctx)
            .setTitle("Konfigurasi Upstream Proxy (HTTP)")
            .setView(container)
            .setPositiveButton("Simpan") { _, _ ->
                val host = edtHost.text.toString().trim()
                val port = (edtPort.text.toString().trim().toIntOrNull() ?: 8080).coerceIn(1, 65535)
                val user = edtUser.text.toString().trim()
                val pass = edtPass.text.toString()
                val enabled = if (enableAfterSave && host.isNotBlank()) true else EnginePrefs.isUpstreamProxyEnabled(ctx)
                EnginePrefs.setUpstreamProxy(
                    ctx = ctx,
                    enabled = enabled,
                    host = host,
                    port = port,
                    user = user,
                    pass = pass
                )
                engineStatusView?.text = buildEngineSummaryText()
                showDualEngineManualDialog()
            }
            .setNegativeButton("Batal") { _, _ -> showDualEngineManualDialog() }
            .show()
    }

    private fun showWarpEndpointDialog() {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            hint = "Contoh: 162.159.192.1:2408 (kosongkan = otomatis)"
            setText(EnginePrefs.getWarpEndpointOverride(ctx))
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(ctx)
            .setTitle("WARP / WireGuard Endpoint Override")
            .setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                EnginePrefs.setWarpEndpointOverride(ctx, input.text.toString().trim())
                engineStatusView?.text = buildEngineSummaryText()
                showDualEngineManualDialog()
            }
            .setNegativeButton("Batal") { _, _ -> showDualEngineManualDialog() }
            .show()
    }

    private fun refreshUiValues() {
        val ctx = requireContext()
        engineStatusView?.text = buildEngineSummaryText()
        val usingCustom = dataUtil.useCustomMirror && dataUtil.customMirrorUrl.isNotBlank()
        binding.btnSelectMirror.text = if (usingCustom) "API Kustom" else dataUtil.selectedMirrorName
        binding.txtActiveSourceUrl.text = dataUtil.effectiveApiUrl
        binding.txtMirrorIndexUrl.text = dataUtil.mirrorIndexUrl

        binding.swUseCustomMirror.isChecked = dataUtil.useCustomMirror
        binding.rowCustomMirrorUrl.alpha = if (dataUtil.useCustomMirror) 1.0f else 0.5f
        binding.txtCustomMirrorUrl.text = dataUtil.customMirrorUrl.ifBlank { "Belum diatur (ketuk untuk memasukkan URL)" }

        binding.swIncludeUdp.isChecked = dataUtil.getBooleanSetting(DataUtil.INCLUDE_UDP_SERVER, true)
        binding.swTrustAllCerts.isChecked = dataUtil.isTrustAllCerts
        binding.swUseDomain.isChecked = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
        binding.swNotifySpeed.isChecked = dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, true)

        val doh = TunnelConfigPrefs.getEffectiveDohProvider(ctx)
        binding.txtDohSettingValue.text = "${doh.name} (${TunnelConfigPrefs.getEffectiveDohUrl(ctx)})"
        val mtu = TunnelConfigPrefs.getCustomMtuValue(ctx)
        binding.txtMtuSettingValue.text = "$mtu bytes"

        val cachedCount = getAvailableMirrors().size
        binding.txtMirrorIndexStatus.text = "Tersimpan $cachedCount pilihan sumber di lokal"

        renderAppFilterProfiles()
        renderHostFilterProfiles()
        updateCacheInfo()
    }

    private fun renderAppFilterProfiles() {
        val container = binding.containerAppProfiles
        container.removeAllViews()
        val ctx = requireContext()
        val profiles = TunnelConfigPrefs.getAppFilterProfiles(ctx)
        val activeId = TunnelConfigPrefs.getActiveAppProfileId(ctx)

        profiles.forEach { profile ->
            val row = buildProfileRowView(
                title = profile.name,
                subtitle = "${profile.packages.size} aplikasi${if (profile.id == activeId) " • Aktif di Dashboard" else ""}",
                mode = profile.mode,
                onEdit = {
                    TunnelFeatureDialogs.showAppFilterProfileEditorDialog(
                        context = ctx,
                        scope = viewLifecycleOwner.lifecycleScope,
                        existing = profile,
                        onSaved = { renderAppFilterProfiles() },
                        onDeleted = { renderAppFilterProfiles() }
                    )
                },
                onUse = {
                    TunnelConfigPrefs.setActiveAppProfileId(ctx, profile.id)
                    TunnelConfigPrefs.setAppFilterEnabled(ctx, true)
                    Toast.makeText(ctx, "Profil aktif: ${profile.name}", Toast.LENGTH_SHORT).show()
                    renderAppFilterProfiles()
                }
            )
            container.addView(row)
        }
    }

    private fun renderHostFilterProfiles() {
        val container = binding.containerHostProfiles
        container.removeAllViews()
        val ctx = requireContext()
        val profiles = TunnelConfigPrefs.getHostFilterProfiles(ctx)
        val activeId = TunnelConfigPrefs.getActiveHostProfileId(ctx)

        profiles.forEach { profile ->
            val row = buildProfileRowView(
                title = profile.name,
                subtitle = "${profile.entries.size} IP/Host${if (profile.id == activeId) " • Aktif di Dashboard" else ""}",
                mode = profile.mode,
                onEdit = {
                    TunnelFeatureDialogs.showHostFilterProfileEditorDialog(
                        context = ctx,
                        existing = profile,
                        onSaved = { renderHostFilterProfiles() },
                        onDeleted = { renderHostFilterProfiles() }
                    )
                },
                onUse = {
                    TunnelConfigPrefs.setActiveHostProfileId(ctx, profile.id)
                    TunnelConfigPrefs.setHostFilterEnabled(ctx, true)
                    Toast.makeText(ctx, "Profil aktif: ${profile.name}", Toast.LENGTH_SHORT).show()
                    renderHostFilterProfiles()
                }
            )
            container.addView(row)
        }
    }

    private fun buildProfileRowView(
        title: String,
        subtitle: String,
        mode: FilterMode,
        onEdit: () -> Unit,
        onUse: () -> Unit
    ): View {
        val ctx = requireContext()
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(24, 20, 20, 20)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 12
            }
            setOnClickListener { onUse() }
        }

        val left = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val txtTitle = TextView(ctx).apply {
            text = title
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            paint.isFakeBoldText = true
        }

        val txtMeta = TextView(ctx).apply {
            text = "${mode.displayLabel.uppercase()} • $subtitle"
            setTextColor(
                if (mode == FilterMode.BLACKLIST) Color.parseColor("#FB923C") else Color.parseColor("#22D3EE")
            )
            textSize = 11f
        }

        left.addView(txtTitle)
        left.addView(txtMeta)

        val btnEdit = Button(ctx).apply {
            text = "Edit"
            isAllCaps = false
            textSize = 11f
            setOnClickListener { onEdit() }
        }

        row.addView(left)
        row.addView(btnEdit)
        return row
    }

    private fun updateCacheInfo() {
        lifecycleScope.launch(Dispatchers.IO) {
            val count = App.instance?.vpnGateItemDao?.count() ?: 0
            withContext(Dispatchers.Main) {
                if (_binding != null) {
                    binding.txtCacheInfo.text = "Tersimpan $count server di database lokal"
                }
            }
        }
    }

    private fun getAvailableMirrors(): List<MirrorSource> {
        val list = mutableListOf(
            MirrorSource(
                id = "official",
                name = DataUtil.DEFAULT_MIRROR_NAME,
                type = "csv",
                url = DataUtil.OFFICIAL_API_URL
            )
        )
        val cached = dataUtil.cachedMirrorsJson
        if (cached.isNotBlank()) {
            try {
                MirrorParser.parseMirrorIndex(cached).forEach { m ->
                    if (list.none { it.url == m.url }) list.add(m)
                }
            } catch (_: Exception) {
            }
        }
        return list
    }

    private fun bindListeners() {
        binding.btnAddAppProfile.setOnClickListener {
            TunnelFeatureDialogs.showAppFilterProfileEditorDialog(
                context = requireContext(),
                scope = viewLifecycleOwner.lifecycleScope,
                existing = null,
                onSaved = { created ->
                    TunnelConfigPrefs.setActiveAppProfileId(requireContext(), created.id)
                    renderAppFilterProfiles()
                    Toast.makeText(requireContext(), "Profil '${created.name}' dibuat", Toast.LENGTH_SHORT).show()
                }
            )
        }

        binding.btnAddHostProfile.setOnClickListener {
            TunnelFeatureDialogs.showHostFilterProfileEditorDialog(
                context = requireContext(),
                existing = null,
                onSaved = { created ->
                    TunnelConfigPrefs.setActiveHostProfileId(requireContext(), created.id)
                    renderHostFilterProfiles()
                    Toast.makeText(requireContext(), "Profil '${created.name}' dibuat", Toast.LENGTH_SHORT).show()
                }
            )
        }

        binding.rowDohServerSetting.setOnClickListener {
            TunnelFeatureDialogs.showDohProviderDialog(requireContext(), viewLifecycleOwner.lifecycleScope) {
                refreshUiValues()
            }
        }
        binding.rowMtuSetting.setOnClickListener {
            TunnelFeatureDialogs.showMtuDialog(requireContext()) {
                refreshUiValues()
            }
        }

        binding.rowSelectMirror.setOnClickListener { showMirrorPickerDialog() }
        binding.btnSyncMirrors.setOnClickListener { syncMirrorIndexFromGithub() }

        binding.rowMirrorIndexUrl.setOnClickListener {
            showUrlInputDialog(
                title = "URL Indeks Mirror (GitHub JSON)",
                currentValue = dataUtil.mirrorIndexUrl,
                hint = DataUtil.DEFAULT_MIRROR_INDEX_URL
            ) { newUrl ->
                dataUtil.mirrorIndexUrl = newUrl.ifBlank { DataUtil.DEFAULT_MIRROR_INDEX_URL }
                AppLogger.info("Setting", "URL indeks mirror diubah ke ${dataUtil.mirrorIndexUrl}")
                refreshUiValues()
            }
        }

        binding.swUseCustomMirror.setOnCheckedChangeListener { _, isChecked ->
            dataUtil.useCustomMirror = isChecked
            AppLogger.info("Setting", "Gunakan Link API Kustom: $isChecked")
            refreshUiValues()
        }

        binding.rowCustomMirrorUrl.setOnClickListener {
            showUrlInputDialog(
                title = "Link API Kustom (CSV / JSON)",
                currentValue = dataUtil.customMirrorUrl,
                hint = "https://raw.githubusercontent.com/.../servers.csv"
            ) { newUrl ->
                dataUtil.customMirrorUrl = newUrl
                if (newUrl.isNotBlank()) dataUtil.useCustomMirror = true
                AppLogger.info("Setting", "Link API kustom disimpan: $newUrl")
                refreshUiValues()
            }
        }

        binding.swIncludeUdp.setOnCheckedChangeListener { _, isChecked ->
            dataUtil.setBooleanSetting(DataUtil.INCLUDE_UDP_SERVER, isChecked)
        }
        binding.swTrustAllCerts.setOnCheckedChangeListener { _, isChecked ->
            dataUtil.isTrustAllCerts = isChecked
            AppLogger.info("Setting", "Percayai semua sertifikat VPNGate: $isChecked")
        }
        binding.swUseDomain.setOnCheckedChangeListener { _, isChecked ->
            dataUtil.setBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, isChecked)
        }
        binding.swNotifySpeed.setOnCheckedChangeListener { _, isChecked ->
            dataUtil.setBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, isChecked)
        }

        binding.btnClearCache.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                App.instance?.vpnGateItemDao?.deleteAll()
                dataUtil.clearConnectionCache()
                withContext(Dispatchers.Main) {
                    if (!isAdded) return@withContext
                    Toast.makeText(requireContext(), "Cache dibersihkan, memuat ulang server...", Toast.LENGTH_SHORT).show()
                    updateCacheInfo()
                    (activity as? MainActivity)?.connectionListViewModel?.getAPIData()
                }
            }
        }
    }

    private fun showMirrorPickerDialog() {
        val mirrors = getAvailableMirrors()
        val labels = mirrors.map { "${it.name} [${it.type.uppercase()}]" }.toTypedArray()
        val activeUrl = dataUtil.selectedMirrorUrl
        val checked = mirrors.indexOfFirst { it.url == activeUrl }.coerceAtLeast(0)

        AlertDialog.Builder(requireContext())
            .setTitle("Pilih Sumber Daftar Server")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val picked = mirrors[which]
                dataUtil.useCustomMirror = false
                dataUtil.selectedMirrorUrl = picked.url
                dataUtil.selectedMirrorName = picked.name
                AppLogger.info("Setting", "Sumber mirror dipilih: ${picked.name} (${picked.url})")
                refreshUiValues()
                dialog.dismiss()
                (activity as? MainActivity)?.connectionListViewModel?.getAPIData()
            }
            .setNeutralButton("Segarkan Indeks") { _, _ -> syncMirrorIndexFromGithub() }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun showUrlInputDialog(
        title: String,
        currentValue: String,
        hint: String,
        onSave: (String) -> Unit
    ) {
        val input = EditText(requireContext()).apply {
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setText(currentValue)
            this.hint = hint
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty() && !text.startsWith("http://") && !text.startsWith("https://")) {
                    Toast.makeText(requireContext(), "URL harus diawali http:// atau https://", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                onSave(text)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun syncMirrorIndexFromGithub() {
        val indexUrl = dataUtil.mirrorIndexUrl
        binding.btnSyncMirrors.isEnabled = false
        binding.txtMirrorIndexStatus.text = "Mengunduh indeks mirror dari GitHub..."
        AppLogger.info("Mirror", "Mengunduh indeks: $indexUrl")

        lifecycleScope.launch {
            try {
                val mirrors = withContext(Dispatchers.IO) {
                    val raw = fetchText(indexUrl)
                    MirrorParser.parseMirrorIndex(raw)
                }
                if (mirrors.isEmpty()) {
                    binding.txtMirrorIndexStatus.text = "Indeks kosong atau format JSON tidak sesuai"
                } else {
                    dataUtil.cachedMirrorsJson = MirrorParser.serializeMirrors(mirrors)
                    AppLogger.success("Mirror", "Berhasil memperbarui ${mirrors.size} mirror dari GitHub")
                    if (isAdded) {
                        Toast.makeText(requireContext(), "Berhasil memuat ${mirrors.size} mirror", Toast.LENGTH_SHORT).show()
                        refreshUiValues()
                        showMirrorPickerDialog()
                    }
                }
            } catch (e: Exception) {
                AppLogger.error("Mirror", "Gagal memuat indeks mirror: ${e.message}")
                if (_binding != null) {
                    binding.txtMirrorIndexStatus.text = "Gagal: ${e.message}"
                }
            } finally {
                if (_binding != null) {
                    binding.btnSyncMirrors.isEnabled = true
                }
            }
        }
    }

    private fun fetchText(targetUrl: String): String {
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 20000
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

    override fun onDestroyView() {
        super.onDestroyView()
        engineStatusView = null
        _binding = null
    }
}