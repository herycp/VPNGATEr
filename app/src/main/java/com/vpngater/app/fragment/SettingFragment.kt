package com.vpngater.app.fragment

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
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
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.vpngater.app.App
import com.vpngater.app.R
import com.vpngater.app.activities.MainActivity
import com.vpngater.app.databinding.FragmentSettingBinding
import com.vpngater.app.dialog.TunnelFeatureDialogs
import com.vpngater.app.engine.CloudflareMode
import com.vpngater.app.engine.DualEnginePresetManager
import com.vpngater.app.engine.EnginePrefs
import com.vpngater.app.engine.EnginePreset
import com.vpngater.app.engine.FreeProxyRepository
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

class SettingFragment : Fragment() {
    private var _binding: FragmentSettingBinding? = null
    private val binding get() = _binding!!
    private lateinit var dataUtil: DataUtil
    private var isUpdatingUi = false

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

        refreshUiValues()
        bindListeners()
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null) {
            refreshUiValues()
        }
    }

    private fun makeSegmentDrawable(selected: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = resources.displayMetrics.density * 9f
            setColor(if (selected) Color.parseColor("#0284C7") else Color.TRANSPARENT)
        }
    }

    private fun styleSegment(view: TextView, selected: Boolean) {
        view.background = makeSegmentDrawable(selected)
        view.setTextColor(Color.parseColor(if (selected) "#FFFFFF" else "#94A3B8"))
    }

    private fun refreshUiValues() {
        val ctx = requireContext()
        isUpdatingUi = true
        try {
            // Language selector
            val tags = AppCompatDelegate.getApplicationLocales().toLanguageTags().lowercase()
            val langIsEn = tags.startsWith("en")
            val langIsId = tags.startsWith("in") || tags.startsWith("id")
            val langIsSys = !langIsEn && !langIsId
            styleSegment(binding.segLangSystem, langIsSys)
            styleSegment(binding.segLangEn, langIsEn)
            styleSegment(binding.segLangId, langIsId)
            binding.txtLangDesc.text = when {
                langIsEn -> getString(R.string.set_lang_desc_en)
                langIsId -> getString(R.string.set_lang_desc_id)
                else -> getString(R.string.set_lang_desc_system)
            }

            // Connection Mode (VPN | Proxy)
            val proxyMode = EnginePrefs.isProxyModeEnabled(ctx)
            val proxyPort = EnginePrefs.getProxyPort(ctx)
            val lanShare = EnginePrefs.isProxyLanShare(ctx)
            val displayHost = if (lanShare) "0.0.0.0" else "127.0.0.1"
            styleSegment(binding.segModeVpn, !proxyMode)
            styleSegment(binding.segModeProxy, proxyMode)
            binding.containerLocalProxyOptions.visibility = if (proxyMode) View.VISIBLE else View.GONE
            binding.txtConnectionModeDesc.text = if (proxyMode) {
                getString(R.string.set_mode_proxy_desc, displayHost, proxyPort)
            } else {
                getString(R.string.set_mode_vpn_desc)
            }
            if (binding.edtLocalProxyPort.text.toString() != proxyPort.toString()) {
                binding.edtLocalProxyPort.setText(proxyPort.toString())
            }
            binding.swProxyLanShare.isChecked = lanShare

            // Upstream HTTP Proxy
            val upEnabled = EnginePrefs.isUpstreamProxyEnabled(ctx)
            binding.swUseUpstreamProxy.isChecked = upEnabled
            binding.containerUpstreamProxyFields.alpha = if (upEnabled) 1.0f else 0.45f
            setUpstreamInputsEnabled(upEnabled)

            val upHost = EnginePrefs.getUpstreamProxyHost(ctx)
            val upPort = EnginePrefs.getUpstreamProxyPort(ctx).toString()
            val upUser = EnginePrefs.getUpstreamProxyUser(ctx)
            val upPass = EnginePrefs.getUpstreamProxyPass(ctx)
            if (binding.edtUpstreamHost.text.toString() != upHost) binding.edtUpstreamHost.setText(upHost)
            if (binding.edtUpstreamPort.text.toString() != upPort) binding.edtUpstreamPort.setText(upPort)
            if (binding.edtUpstreamUser.text.toString() != upUser) binding.edtUpstreamUser.setText(upUser)
            if (binding.edtUpstreamPass.text.toString() != upPass) binding.edtUpstreamPass.setText(upPass)
            binding.swUpstreamForDiscover.isChecked = EnginePrefs.isUpstreamProxyForDiscover(ctx)

            // Engines & Cloudflare
            val ovpnAlt = EnginePrefs.getOpenVpnEngine(ctx) == OpenVpnEngineType.ALT_PURE_KOTLIN
            styleSegment(binding.segOvpnNative, !ovpnAlt)
            styleSegment(binding.segOvpnAlt, ovpnAlt)

            val sstpAlt = EnginePrefs.getSstpEngine(ctx) == SstpEngineType.ALT_PURE_KOTLIN
            styleSegment(binding.segSstpNative, !sstpAlt)
            styleSegment(binding.segSstpAlt, sstpAlt)

            binding.txtCloudflareModeValue.text = EnginePrefs.getCloudflareMode(ctx).label
            val warpEp = EnginePrefs.getWarpEndpointOverride(ctx)
            if (binding.edtWarpEndpoint.text.toString() != warpEp) {
                binding.edtWarpEndpoint.setText(warpEp)
            }
            binding.swRunOnBackground.isChecked = EnginePrefs.isRunOnBackground(ctx)
            binding.swAutoRetry.isChecked = EnginePrefs.isAutoRetryEnabled(ctx)

            // Mirrors & other settings
            val usingCustom = dataUtil.useCustomMirror && dataUtil.customMirrorUrl.isNotBlank()
            binding.btnSelectMirror.text = if (usingCustom) {
                getString(R.string.set_mirror_custom_label)
            } else {
                dataUtil.selectedMirrorName
            }
            binding.txtActiveSourceUrl.text = dataUtil.effectiveApiUrl
            binding.txtMirrorIndexUrl.text = dataUtil.mirrorIndexUrl

            binding.swUseCustomMirror.isChecked = dataUtil.useCustomMirror
            binding.rowCustomMirrorUrl.alpha = if (dataUtil.useCustomMirror) 1.0f else 0.5f
            binding.txtCustomMirrorUrl.text = dataUtil.customMirrorUrl.ifBlank {
                getString(R.string.set_custom_api_empty)
            }

            binding.swIncludeUdp.isChecked = dataUtil.getBooleanSetting(DataUtil.INCLUDE_UDP_SERVER, true)
            binding.swTrustAllCerts.isChecked = dataUtil.isTrustAllCerts
            binding.swUseDomain.isChecked = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
            binding.swNotifySpeed.isChecked = dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, true)

            val doh = TunnelConfigPrefs.getEffectiveDohProvider(ctx)
            binding.txtDohSettingValue.text = "${doh.name} (${TunnelConfigPrefs.getEffectiveDohUrl(ctx)})"
            val mtu = TunnelConfigPrefs.getCustomMtuValue(ctx)
            binding.txtMtuSettingValue.text = "$mtu bytes"

            val cachedCount = getAvailableMirrors().size
            binding.txtMirrorIndexStatus.text = getString(R.string.set_mirror_cached_count, cachedCount)
        } finally {
            isUpdatingUi = false
        }

        renderAppFilterProfiles()
        renderHostFilterProfiles()
        updateCacheInfo()
    }

    private fun setUpstreamInputsEnabled(enabled: Boolean) {
        binding.edtUpstreamHost.isEnabled = enabled
        binding.edtUpstreamPort.isEnabled = enabled
        binding.edtUpstreamUser.isEnabled = enabled
        binding.edtUpstreamPass.isEnabled = enabled
        binding.swUpstreamForDiscover.isEnabled = enabled
    }

    private fun saveUpstreamFromInputs(enabledOverride: Boolean? = null) {
        if (isUpdatingUi || _binding == null) return
        val ctx = requireContext()
        val enabled = enabledOverride ?: binding.swUseUpstreamProxy.isChecked
        val host = binding.edtUpstreamHost.text.toString().trim()
        val port = (binding.edtUpstreamPort.text.toString().trim().toIntOrNull() ?: 8080).coerceIn(1, 65535)
        val user = binding.edtUpstreamUser.text.toString().trim()
        val pass = binding.edtUpstreamPass.text.toString()
        EnginePrefs.setUpstreamProxy(ctx, enabled, host, port, user, pass)
    }

    private fun updateLocalProxySummary() {
        val ctx = requireContext()
        if (!EnginePrefs.isProxyModeEnabled(ctx)) return
        val port = EnginePrefs.getProxyPort(ctx)
        val host = if (EnginePrefs.isProxyLanShare(ctx)) "0.0.0.0" else "127.0.0.1"
        binding.txtConnectionModeDesc.text = getString(R.string.set_mode_proxy_desc, host, port)
    }

    private fun simpleWatcher(onChanged: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            if (!isUpdatingUi && _binding != null) {
                onChanged(s?.toString().orEmpty())
            }
        }
    }

    private fun bindListeners() {
        // Language switcher
        binding.segLangSystem.setOnClickListener {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
        }
        binding.segLangEn.setOnClickListener {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("en"))
        }
        binding.segLangId.setOnClickListener {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("in"))
        }

        // Connection Mode (VPN | Proxy)
        binding.segModeVpn.setOnClickListener {
            EnginePrefs.setProxyModeEnabled(requireContext(), false)
            refreshUiValues()
        }
        binding.segModeProxy.setOnClickListener {
            EnginePrefs.setProxyModeEnabled(requireContext(), true)
            refreshUiValues()
        }
        binding.edtLocalProxyPort.addTextChangedListener(simpleWatcher { raw ->
            val port = raw.trim().toIntOrNull() ?: return@simpleWatcher
            if (port in 1024..65535) {
                EnginePrefs.setProxyPort(requireContext(), port)
                updateLocalProxySummary()
            }
        })
        binding.swProxyLanShare.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            EnginePrefs.setProxyLanShare(requireContext(), isChecked)
            updateLocalProxySummary()
        }
        binding.rowCopyProxyAddress.setOnClickListener {
            val ctx = requireContext()
            val host = if (EnginePrefs.isProxyLanShare(ctx)) "0.0.0.0" else "127.0.0.1"
            val port = EnginePrefs.getProxyPort(ctx)
            val addr = "SOCKS5 $host:$port\nHTTP $host:$port"
            val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return@setOnClickListener
            cm.setPrimaryClip(ClipData.newPlainText("VPNGATEr Proxy", addr))
            Toast.makeText(ctx, getString(R.string.set_toast_proxy_copied), Toast.LENGTH_SHORT).show()
        }

        // Daftar Proxy Siap Pakai (Proxifly)
        binding.btnPickUpstreamProxyList.setOnClickListener {
            FreeProxyRepository.showProxyListDialog(requireContext(), viewLifecycleOwner.lifecycleScope) { picked ->
                refreshUiValues()
                Toast.makeText(
                    requireContext(),
                    "Proxy dipilih: ${picked.protocol.uppercase()} ${picked.ip}:${picked.port} (${picked.country})",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        // Upstream HTTP Proxy inline
        binding.swUseUpstreamProxy.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            saveUpstreamFromInputs(enabledOverride = isChecked)
            binding.containerUpstreamProxyFields.alpha = if (isChecked) 1.0f else 0.45f
            setUpstreamInputsEnabled(isChecked)
        }
        val upWatcher = simpleWatcher { saveUpstreamFromInputs() }
        binding.edtUpstreamHost.addTextChangedListener(upWatcher)
        binding.edtUpstreamPort.addTextChangedListener(upWatcher)
        binding.edtUpstreamUser.addTextChangedListener(upWatcher)
        binding.edtUpstreamPass.addTextChangedListener(upWatcher)
        binding.swUpstreamForDiscover.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            EnginePrefs.setUpstreamProxyForDiscover(requireContext(), isChecked)
        }

        // Protocol Engines & Cloudflare
        binding.btnEnginePreset.setOnClickListener { showDualEnginePresetDialog() }
        binding.segOvpnNative.setOnClickListener {
            EnginePrefs.setOpenVpnEngine(requireContext(), OpenVpnEngineType.ICS_NATIVE)
            refreshUiValues()
        }
        binding.segOvpnAlt.setOnClickListener {
            EnginePrefs.setOpenVpnEngine(requireContext(), OpenVpnEngineType.ALT_PURE_KOTLIN)
            refreshUiValues()
        }
        binding.segSstpNative.setOnClickListener {
            EnginePrefs.setSstpEngine(requireContext(), SstpEngineType.KITTOKU_OSC)
            refreshUiValues()
        }
        binding.segSstpAlt.setOnClickListener {
            EnginePrefs.setSstpEngine(requireContext(), SstpEngineType.ALT_PURE_KOTLIN)
            refreshUiValues()
        }
        binding.rowCloudflareMode.setOnClickListener {
            val ctx = requireContext()
            val modes = CloudflareMode.entries
            val labels = modes.map { it.label }.toTypedArray()
            val checked = modes.indexOf(EnginePrefs.getCloudflareMode(ctx)).coerceAtLeast(0)
            AlertDialog.Builder(ctx)
                .setTitle(getString(R.string.set_cf_mode_title))
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    EnginePrefs.setCloudflareMode(ctx, modes[which])
                    refreshUiValues()
                    dialog.dismiss()
                }
                .setNegativeButton(getString(R.string.set_close), null)
                .show()
        }
        binding.edtWarpEndpoint.addTextChangedListener(simpleWatcher { text ->
            EnginePrefs.setWarpEndpointOverride(requireContext(), text)
        })
        binding.btnResetWarpEndpoint.setOnClickListener {
            EnginePrefs.setWarpEndpointOverride(requireContext(), "")
            binding.edtWarpEndpoint.setText("")
        }
        binding.swRunOnBackground.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            val ctx = requireContext()
            EnginePrefs.setRunOnBackground(ctx, isChecked)
            if (isChecked) TunnelWatchdogService.start(ctx) else TunnelWatchdogService.stop(ctx)
        }
        binding.swAutoRetry.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            EnginePrefs.setAutoRetryEnabled(requireContext(), isChecked)
        }

        // Profiles, DoH & MTU
        binding.btnAddAppProfile.setOnClickListener {
            TunnelFeatureDialogs.showAppFilterProfileEditorDialog(
                context = requireContext(),
                scope = viewLifecycleOwner.lifecycleScope,
                existing = null,
                onSaved = { created ->
                    TunnelConfigPrefs.setActiveAppProfileId(requireContext(), created.id)
                    renderAppFilterProfiles()
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.set_toast_profile_created, created.name),
                        Toast.LENGTH_SHORT
                    ).show()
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
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.set_toast_profile_created, created.name),
                        Toast.LENGTH_SHORT
                    ).show()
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

        // Mirrors & API
        binding.rowSelectMirror.setOnClickListener { showMirrorPickerDialog() }
        binding.btnSyncMirrors.setOnClickListener { syncMirrorIndexFromGithub() }
        binding.rowMirrorIndexUrl.setOnClickListener {
            showUrlInputDialog(
                title = getString(R.string.set_dialog_url_index_title),
                currentValue = dataUtil.mirrorIndexUrl,
                hint = DataUtil.DEFAULT_MIRROR_INDEX_URL
            ) { newUrl ->
                dataUtil.mirrorIndexUrl = newUrl.ifBlank { DataUtil.DEFAULT_MIRROR_INDEX_URL }
                AppLogger.info("Setting", "URL indeks mirror diubah ke ${dataUtil.mirrorIndexUrl}")
                refreshUiValues()
            }
        }
        binding.swUseCustomMirror.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            dataUtil.useCustomMirror = isChecked
            AppLogger.info("Setting", "Gunakan Link API Kustom: $isChecked")
            refreshUiValues()
        }
        binding.rowCustomMirrorUrl.setOnClickListener {
            showUrlInputDialog(
                title = getString(R.string.set_dialog_url_custom_title),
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
            if (!isUpdatingUi) dataUtil.setBooleanSetting(DataUtil.INCLUDE_UDP_SERVER, isChecked)
        }
        binding.swTrustAllCerts.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) {
                dataUtil.isTrustAllCerts = isChecked
                AppLogger.info("Setting", "Percayai semua sertifikat VPNGate: $isChecked")
            }
        }
        binding.swUseDomain.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) dataUtil.setBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, isChecked)
        }
        binding.swNotifySpeed.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) dataUtil.setBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, isChecked)
        }

        binding.btnClearCache.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                App.instance?.vpnGateItemDao?.deleteAll()
                dataUtil.clearConnectionCache()
                withContext(Dispatchers.Main) {
                    if (!isAdded) return@withContext
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.set_toast_cache_cleared),
                        Toast.LENGTH_SHORT
                    ).show()
                    updateCacheInfo()
                    (activity as? MainActivity)?.connectionListViewModel?.getAPIData()
                }
            }
        }
    }

    private fun showDualEnginePresetDialog() {
        val ctx = requireContext()
        val presets = EnginePreset.entries
        val labels = presets.map { "${it.title}\n${it.description}" }.toTypedArray()

        AlertDialog.Builder(ctx)
            .setTitle(getString(R.string.set_dialog_preset_title))
            .setItems(labels) { _, which ->
                val picked = presets[which]
                DualEnginePresetManager.applyPreset(ctx, picked)
                if (EnginePrefs.isRunOnBackground(ctx)) {
                    TunnelWatchdogService.start(ctx)
                } else {
                    TunnelWatchdogService.stop(ctx)
                }
                AppLogger.info("Engine", "Preset diterapkan: ${picked.title}")
                refreshUiValues()
                Toast.makeText(
                    ctx,
                    getString(R.string.set_toast_preset_applied, picked.title),
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(getString(R.string.set_close), null)
            .show()
    }

    private fun renderAppFilterProfiles() {
        val container = binding.containerAppProfiles
        container.removeAllViews()
        val ctx = requireContext()
        val profiles = TunnelConfigPrefs.getAppFilterProfiles(ctx)
        val activeId = TunnelConfigPrefs.getActiveAppProfileId(ctx)

        profiles.forEach { profile ->
            val countLabel = getString(R.string.set_profile_apps_count, profile.packages.size)
            val activeLabel = if (profile.id == activeId) getString(R.string.set_profile_active_badge) else ""
            val row = buildProfileRowView(
                title = profile.name,
                subtitle = "$countLabel$activeLabel",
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
                    Toast.makeText(
                        ctx,
                        getString(R.string.set_toast_profile_active, profile.name),
                        Toast.LENGTH_SHORT
                    ).show()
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
            val countLabel = getString(R.string.set_profile_hosts_count, profile.entries.size)
            val activeLabel = if (profile.id == activeId) getString(R.string.set_profile_active_badge) else ""
            val row = buildProfileRowView(
                title = profile.name,
                subtitle = "$countLabel$activeLabel",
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
                    Toast.makeText(
                        ctx,
                        getString(R.string.set_toast_profile_active, profile.name),
                        Toast.LENGTH_SHORT
                    ).show()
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
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = resources.displayMetrics.density * 12f
                setColor(Color.parseColor("#0F172A"))
            }
            setPadding(28, 20, 20, 20)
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
            text = getString(R.string.set_btn_edit)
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
                if (_binding != null && isAdded) {
                    binding.txtCacheInfo.text = getString(R.string.set_cache_count, count)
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

    private fun showMirrorPickerDialog() {
        val mirrors = getAvailableMirrors()
        val labels = mirrors.map { "${it.name} [${it.type.uppercase()}]" }.toTypedArray()
        val activeUrl = dataUtil.selectedMirrorUrl
        val checked = mirrors.indexOfFirst { it.url == activeUrl }.coerceAtLeast(0)

        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.set_dialog_mirror_title))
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
            .setNeutralButton(getString(R.string.set_mirror_refresh)) { _, _ -> syncMirrorIndexFromGithub() }
            .setNegativeButton(getString(R.string.set_close), null)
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
            .setPositiveButton(getString(R.string.set_save)) { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty() && !text.startsWith("http://") && !text.startsWith("https://")) {
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.set_invalid_url),
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setPositiveButton
                }
                onSave(text)
            }
            .setNegativeButton(getString(R.string.set_cancel), null)
            .show()
    }

    private fun syncMirrorIndexFromGithub() {
        val indexUrl = dataUtil.mirrorIndexUrl
        binding.btnSyncMirrors.isEnabled = false
        binding.txtMirrorIndexStatus.text = getString(R.string.set_mirror_fetching)
        AppLogger.info("Mirror", "Mengunduh indeks: $indexUrl")

        lifecycleScope.launch {
            try {
                val mirrors = withContext(Dispatchers.IO) {
                    val raw = fetchText(indexUrl)
                    MirrorParser.parseMirrorIndex(raw)
                }
                if (mirrors.isEmpty()) {
                    binding.txtMirrorIndexStatus.text = getString(R.string.set_mirror_empty)
                } else {
                    dataUtil.cachedMirrorsJson = MirrorParser.serializeMirrors(mirrors)
                    AppLogger.success("Mirror", "Berhasil memperbarui ${mirrors.size} mirror dari GitHub")
                    if (isAdded) {
                        Toast.makeText(
                            requireContext(),
                            getString(R.string.set_mirror_loaded_toast, mirrors.size),
                            Toast.LENGTH_SHORT
                        ).show()
                        refreshUiValues()
                        showMirrorPickerDialog()
                    }
                }
            } catch (e: Exception) {
                AppLogger.error("Mirror", "Gagal memuat indeks mirror: ${e.message}")
                if (_binding != null && isAdded) {
                    binding.txtMirrorIndexStatus.text =
                        getString(R.string.set_mirror_failed, e.message.orEmpty())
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
        _binding = null
    }
}