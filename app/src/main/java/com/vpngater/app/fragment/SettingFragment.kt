package com.vpngater.app.fragment

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.vpngater.app.App
import com.vpngater.app.activities.MainActivity
import com.vpngater.app.databinding.FragmentSettingBinding
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.DataUtil
import com.vpngater.app.utils.MirrorParser
import com.vpngater.app.utils.MirrorSource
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

    private fun refreshUiValues() {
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

        val cachedCount = getAvailableMirrors().size
        binding.txtMirrorIndexStatus.text = "Tersimpan $cachedCount pilihan sumber di lokal"
        updateCacheInfo()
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
                if (newUrl.isNotBlank()) {
                    dataUtil.useCustomMirror = true
                }
                AppLogger.info("Setting", "Link API kustom disimpan: $newUrl")
                refreshUiValues()
            }
        }

        binding.swIncludeUdp.setOnCheckedChangeListener { _, isChecked ->
            dataUtil.setBooleanSetting(DataUtil.INCLUDE_UDP_SERVER, isChecked)
            AppLogger.info("Setting", "Sertakan server UDP: $isChecked")
        }

        binding.swTrustAllCerts.setOnCheckedChangeListener { _, isChecked ->
            dataUtil.isTrustAllCerts = isChecked
            AppLogger.info("Setting", "Percayai semua sertifikat VPNGate: $isChecked")
        }

        binding.swUseDomain.setOnCheckedChangeListener { _, isChecked ->
            dataUtil.setBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, isChecked)
            AppLogger.info("Setting", "Gunakan domain .opengw.net: $isChecked")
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
            .setNeutralButton("Segarkan Indeks") { _, _ ->
                syncMirrorIndexFromGithub()
            }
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
                    AppLogger.warn("Mirror", "0 mirror ditemukan dari $indexUrl")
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
        _binding = null
    }
}