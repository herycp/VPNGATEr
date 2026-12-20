package com.vpngater.app.fragment

import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebViewClient
import androidx.fragment.app.Fragment
import androidx.preference.PreferenceManager
import com.vpngater.app.App
import com.vpngater.app.databinding.FragmentStatusBinding
import com.vpngater.app.utils.DataUtil
import com.vpngater.app.utils.ExcludeAppsManager
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.OpenVPNManagement
import de.blinkt.openvpn.core.VpnStatus
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.service.SstpTrafficSnapshot
import kittoku.osc.service.SstpVpnService
import vn.unlimit.softether.SoftEtherTrafficSnapshot
import vn.unlimit.softether.SoftEtherVpnService
import java.util.Locale

class StatusFragment : Fragment(), VpnStatus.StateListener, VpnStatus.ByteCountListener {

    private var _binding: FragmentStatusBinding? = null
    private val binding get() = _binding!!

    private lateinit var dataUtil: DataUtil
    private lateinit var prefs: SharedPreferences
    private lateinit var excludeAppsManager: ExcludeAppsManager

    private var currentMapQuery = "Japan"
    private var isOpenVpnConnected = false
    private var isSoftEtherConnected = false
    private var isSstpConnected = false

    private val softEtherStateListener = object : SoftEtherVpnService.StateListener {
        override fun onSoftEtherStateChanged(state: String, assignedIp: String) {
            if (!isAdded || _binding == null) return
            when (state) {
                SoftEtherVpnService.STATE_CONNECTED -> {
                    isSoftEtherConnected = true
                    updateConnectedUi("CONNECTED • SoftEther", assignedIp)
                }
                SoftEtherVpnService.STATE_DISCONNECTED,
                SoftEtherVpnService.STATE_ERROR -> {
                    isSoftEtherConnected = false
                    refreshConnectionSummary()
                }
            }
        }
    }

    private val softEtherTrafficListener = object : SoftEtherVpnService.TrafficListener {
        override fun onSoftEtherTrafficUpdated(snapshot: SoftEtherTrafficSnapshot) {
            if (!isAdded || _binding == null || !isSoftEtherConnected) return
            updateTrafficGraph(snapshot.inBytesPerSecond(), snapshot.outBytesPerSecond())
        }
    }

    private val sstpTrafficListener = object : SstpVpnService.TrafficListener {
        override fun onSstpTrafficUpdated(snapshot: SstpTrafficSnapshot) {
            if (!isAdded || _binding == null || !isSstpConnected) return
            updateTrafficGraph(snapshot.inBytesPerSecond(), snapshot.outBytesPerSecond())
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!isAdded || _binding == null) return@OnSharedPreferenceChangeListener
        if (key == OscPrefKey.ROOT_STATE.toString() || key == OscPrefKey.HOME_CONNECTED_IP.toString()) {
            isSstpConnected = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
            refreshConnectionSummary()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentStatusBinding.inflate(inflater, container, false)
        return binding.root
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        dataUtil = (requireActivity().application as App).dataUtil!!
        prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
        excludeAppsManager = ExcludeAppsManager(requireActivity())

        binding.webviewRouteMap?.apply {
            settings.javaScriptEnabled = true
            webViewClient = WebViewClient()
        }

        binding.btnShowMaps?.setOnClickListener {
            val uri = Uri.parse("geo:0,0?q=${Uri.encode(currentMapQuery)}")
            val mapIntent = Intent(Intent.ACTION_VIEW, uri)
            if (mapIntent.resolveActivity(requireContext().packageManager) != null) {
                startActivity(mapIntent)
            } else {
                startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://www.google.com/maps/search/?api=1&query=${Uri.encode(currentMapQuery)}")
                    )
                )
            }
        }

        binding.switchBypassLan?.apply {
            isChecked = prefs.getBoolean("setting_bypass_lan", false)
            setOnCheckedChangeListener { _, isChecked ->
                prefs.edit().putBoolean("setting_bypass_lan", isChecked).apply()
            }
        }

        binding.switchCustomMtu?.apply {
            isChecked = prefs.getBoolean("setting_custom_mtu", false)
            setOnCheckedChangeListener { _, isChecked ->
                prefs.edit().putBoolean("setting_custom_mtu", isChecked).apply()
            }
        }

        binding.btnAppFilter?.setOnClickListener {
            excludeAppsManager.openExcludeAppsManager(parentFragmentManager)
        }

        refreshConnectionSummary()
    }

    override fun onResume() {
        super.onResume()
        VpnStatus.addStateListener(this)
        VpnStatus.addByteCountListener(this)
        SoftEtherVpnService.addStateListener(softEtherStateListener)
        SoftEtherVpnService.addTrafficListener(softEtherTrafficListener)
        SstpVpnService.addTrafficListener(sstpTrafficListener)
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        refreshConnectionSummary()
    }

    override fun onPause() {
        super.onPause()
        VpnStatus.removeStateListener(this)
        VpnStatus.removeByteCountListener(this)
        SoftEtherVpnService.removeStateListener(softEtherStateListener)
        SoftEtherVpnService.removeTrafficListener(softEtherTrafficListener)
        SstpVpnService.removeTrafficListener(sstpTrafficListener)
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun updateState(
        state: String?,
        logmessage: String?,
        localizedResId: Int,
        level: ConnectionStatus?,
        intent: Intent?
    ) {
        if (!isAdded || _binding == null) return
        requireActivity().runOnUiThread {
            isOpenVpnConnected = level == ConnectionStatus.LEVEL_CONNECTED
            refreshConnectionSummary()
        }
    }

    override fun setConnectedVPN(uuid: String?) = Unit

    override fun updateByteCount(`in`: Long, out: Long, diffIn: Long, diffOut: Long) {
        if (!isAdded || _binding == null || !isOpenVpnConnected) return
        val interval = OpenVPNManagement.mBytecountInterval.coerceAtLeast(1)
        requireActivity().runOnUiThread {
            updateTrafficGraph(`in` = diffIn / interval, out = diffOut / interval)
        }
    }

    private fun updateTrafficGraph(`in`: Long, out: Long) {
        val currentBinding = _binding ?: return
        val downKbps = `in` / 1024f
        val upKbps = out / 1024f
        currentBinding.trafficGraphView?.addSample(downKbps, upKbps)
        currentBinding.txtDownloadSpeed?.text = String.format(Locale.US, "↓ %.1f KB/s", downKbps)
        currentBinding.txtUploadSpeed?.text = String.format(Locale.US, "↑ %.1f KB/s", upKbps)
    }

    private fun refreshConnectionSummary() {
        val currentBinding = _binding ?: return
        isSstpConnected = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
        isOpenVpnConnected = try {
            VpnStatus.isVPNActive()
        } catch (_: Exception) {
            false
        }

        val lastConn = dataUtil.lastVPNConnection
        when {
            isSstpConnected -> {
                val ip = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").orEmpty()
                updateConnectedUi("CONNECTED • MS-SSTP", ip)
            }
            isSoftEtherConnected -> {
                updateConnectedUi("CONNECTED • SoftEther", lastConn?.ip.orEmpty())
            }
            isOpenVpnConnected -> {
                updateConnectedUi("CONNECTED • OpenVPN", lastConn?.ip.orEmpty())
            }
            else -> {
                currentBinding.txtStatusBadge?.text = "DISCONNECTED"
                currentBinding.txtConnectedCountry?.text = "Not Connected"
                currentBinding.txtServerDetail?.text = "Server: - • IP: -"
                currentBinding.txtClientInfo?.text = "Pilih server di tab Home untuk memulai"
                currentBinding.trafficGraphView?.reset()
                currentBinding.txtDownloadSpeed?.text = "↓ 0.0 KB/s"
                currentBinding.txtUploadSpeed?.text = "↑ 0.0 KB/s"
                loadDarkMapPreview("World")
            }
        }
    }

    private fun updateConnectedUi(badge: String, assignedIp: String) {
        val currentBinding = _binding ?: return
        val lastConn = dataUtil.lastVPNConnection
        val country = lastConn?.countryLong ?: "Unknown Location"
        val serverHost = lastConn?.calculateHostName ?: "-"
        val remoteIp = lastConn?.ip ?: "-"
        val displayIp = assignedIp.ifEmpty { remoteIp }

        currentBinding.txtStatusBadge?.text = badge
        currentBinding.txtConnectedCountry?.text = country
        currentBinding.txtServerDetail?.text = "Server: $serverHost • IP: $displayIp"
        currentBinding.txtClientInfo?.text = "ISP: ${lastConn?.operator ?: "-"}"

        currentMapQuery = "$country $remoteIp".trim()
        loadDarkMapPreview(country)
    }

    private fun loadDarkMapPreview(location: String) {
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <style>
                body {
                  margin: 0;
                  background: radial-gradient(circle at 60% 45%, #163042 0%, #0F1117 70%);
                  color: #22D3EE;
                  font-family: sans-serif;
                  display: flex;
                  flex-direction: column;
                  align-items: center;
                  justify-content: center;
                  height: 100vh;
                }
                .dot {
                  width: 14px;
                  height: 14px;
                  background: #22D3EE;
                  border-radius: 50%;
                  box-shadow: 0 0 18px #22D3EE, 0 0 36px #10B981;
                  margin-bottom: 10px;
                }
                .label {
                  font-size: 13px;
                  color: #E2E8F0;
                  letter-spacing: 0.5px;
                }
              </style>
            </head>
            <body>
              <div class="dot"></div>
              <div class="label">Route Node: $location</div>
            </body>
            </html>
        """.trimIndent()
        _binding?.webviewRouteMap?.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }
}