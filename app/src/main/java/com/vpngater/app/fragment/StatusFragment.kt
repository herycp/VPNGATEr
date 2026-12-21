package com.vpngater.app.fragment

import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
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
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.OpenVPNManagement
import de.blinkt.openvpn.core.VpnStatus
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.service.SstpTrafficSnapshot
import kittoku.osc.service.SstpVpnService
import vn.unlimit.softether.SoftEtherTrafficSnapshot
import vn.unlimit.softether.SoftEtherVpnService
import java.net.Inet4Address
import java.util.Locale

class StatusFragment : Fragment(), VpnStatus.StateListener, VpnStatus.ByteCountListener {

    private var _binding: FragmentStatusBinding? = null
    private val binding get() = _binding!!

    private lateinit var dataUtil: DataUtil
    private lateinit var prefs: SharedPreferences

    private var isMapLoaded = false
    private var pendingRouteArgs: RouteArgs? = null
    private var currentCheckIpUrl = "https://ipleak.net"

    private var isOpenVpnConnected = false
    private var isSoftEtherConnected = false
    private var isSstpConnected = false

    private data class RouteArgs(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val clientLabel: String,
        val serverLabel: String,
        val active: Boolean
    )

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

        isMapLoaded = false
        binding.webviewRouteMap?.apply {
            settings.javaScriptEnabled = true
            @Suppress("DEPRECATION")
            settings.allowFileAccess = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: android.webkit.WebView?, url: String?) {
                    if (!isAdded || _binding == null) return
                    isMapLoaded = true
                    pendingRouteArgs?.let { pushRouteToWebView(it) }
                }
            }
            loadUrl("file:///android_asset/world_route_map.html")
        }

        binding.btnCheckIp?.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(currentCheckIpUrl)))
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
        isMapLoaded = false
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

    private fun isSystemVpnActive(): Boolean {
        return try {
            val cm = requireContext().getSystemService(ConnectivityManager::class.java) ?: return false
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } catch (_: Exception) {
            false
        }
    }

    private fun refreshConnectionSummary() {
        val currentBinding = _binding ?: return
        val sstpIp = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").orEmpty()
        isSstpConnected = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false) || sstpIp.isNotEmpty()
        isOpenVpnConnected = try {
            VpnStatus.isVPNActive()
        } catch (_: Exception) {
            false
        }

        val lastConn = dataUtil.lastVPNConnection
        when {
            isSstpConnected -> updateConnectedUi("CONNECTED • MS-SSTP", sstpIp)
            isSoftEtherConnected -> updateConnectedUi("CONNECTED • SoftEther", lastConn?.ip.orEmpty())
            isOpenVpnConnected -> updateConnectedUi("CONNECTED • OpenVPN", lastConn?.ip.orEmpty())
            isSystemVpnActive() -> updateConnectedUi("CONNECTED • VPN", lastConn?.ip.orEmpty())
            else -> {
                applySwitchState(connected = false)
                currentBinding.txtStatusBadge?.apply {
                    text = "DISCONNECTED"
                    setTextColor(Color.parseColor("#94A3B8"))
                }
                currentBinding.txtNetworkCircleCode?.text = "ID"
                currentBinding.txtCountryFlag?.text = "🇮🇩"
                currentBinding.txtConnectedCountry?.text = "Indonesia"
                currentBinding.txtServerHost?.text = "Server: -"
                currentBinding.txtRemoteIp?.text = "Remote IP: -"
                currentBinding.txtServerIsp?.text = "ISP: -"
                currentBinding.txtPingScore?.text = "Ping: - • Score: -"
                currentBinding.txtClientIp?.text = "Client IP: ${detectLocalIpv4()}"
                currentBinding.txtClientIsp?.text = "Client ISP: Local Network"
                currentBinding.trafficGraphView?.reset()
                currentBinding.txtDownloadSpeed?.text = "↓ 0.0 KB/s"
                currentBinding.txtUploadSpeed?.text = "↑ 0.0 KB/s"
                updateRouteMap("ID", "ID", "ID", "ID", active = false)
            }
        }
    }

    private fun updateConnectedUi(badge: String, assignedIp: String) {
        val currentBinding = _binding ?: return
        val lastConn = dataUtil.lastVPNConnection
        val country = lastConn?.countryLong ?: "Unknown Location"
        val countryCode = normalizeCountryCode(lastConn?.countryShort)
        val serverHost = lastConn?.calculateHostName ?: "-"
        val remoteIp = lastConn?.ip ?: "-"
        val displayIp = assignedIp.ifEmpty { remoteIp }
        val pingText = lastConn?.pingAsString ?: "-"
        val scoreText = lastConn?.scoreAsString ?: "-"
        val ispText = lastConn?.operator ?: "-"

        applySwitchState(connected = true)
        currentBinding.txtStatusBadge?.apply {
            text = badge
            setTextColor(Color.parseColor("#34D399"))
        }
        currentBinding.txtNetworkCircleCode?.text = countryCode
        currentBinding.txtCountryFlag?.text = countryCodeToFlagEmoji(countryCode)
        currentBinding.txtConnectedCountry?.text = country

        currentBinding.txtServerHost?.text = "Server: $serverHost"
        currentBinding.txtRemoteIp?.text = "Remote IP: $displayIp"
        currentBinding.txtServerIsp?.text = "ISP: $ispText"
        currentBinding.txtPingScore?.text = "Ping: $pingText • Score: $scoreText"
        currentBinding.txtClientIp?.text = "Client IP: ${detectLocalIpv4()}"
        currentBinding.txtClientIsp?.text = "Client ISP: Active Network"

        updateRouteMap("ID", countryCode, "ID", countryCode, active = true)
    }

    private fun applySwitchState(connected: Boolean) {
        val currentBinding = _binding ?: return
        currentBinding.switchConnectionIndicator?.apply {
            isChecked = connected
            isClickable = false
        }
    }

    private fun normalizeCountryCode(rawCode: String?): String {
        val cleaned = rawCode.orEmpty().trim().uppercase(Locale.US)
        return when (cleaned) {
            "", "UNKNOWN", "ZZ" -> "JP"
            "UK" -> "GB"
            else -> cleaned.take(2)
        }
    }

    private fun countryCodeToFlagEmoji(code: String): String {
        val normalized = normalizeCountryCode(code)
        if (normalized.length != 2 || !normalized.all { it in 'A'..'Z' }) return "🌐"
        val first = Character.codePointAt(normalized, 0) - 'A'.code + 0x1F1E6
        val second = Character.codePointAt(normalized, 1) - 'A'.code + 0x1F1E6
        return String(Character.toChars(first)) + String(Character.toChars(second))
    }

    private fun detectLocalIpv4(): String {
        return try {
            val cm = requireContext().getSystemService(ConnectivityManager::class.java)
            val active = cm?.activeNetwork ?: return "-"
            val props: LinkProperties = cm.getLinkProperties(active) ?: return "-"
            props.linkAddresses
                .map { it.address }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress ?: "-"
        } catch (_: Exception) {
            "-"
        }
    }

    private fun coordsForCode(code: String): Pair<Float, Float> {
        return when (normalizeCountryCode(code)) {
            "ID" -> 765f to 198f
            "JP" -> 845f to 124f
            "KR" -> 818f to 128f
            "SG" -> 755f to 184f
            "TW" -> 804f to 148f
            "TH" -> 758f to 160f
            "VN" -> 776f to 160f
            "US" -> 215f to 122f
            "CA" -> 205f to 84f
            "GB" -> 482f to 88f
            "DE" -> 514f to 96f
            "FR" -> 496f to 104f
            "NL" -> 502f to 92f
            "AU" -> 835f to 246f
            "BR" -> 325f to 224f
            else -> 640f to 136f
        }
    }

    private fun updateRouteMap(
        clientCode: String,
        serverCode: String,
        clientLabel: String,
        serverLabel: String,
        active: Boolean
    ) {
        val (x1, y1) = coordsForCode(clientCode)
        val (x2, y2) = coordsForCode(serverCode)
        val args = RouteArgs(x1, y1, x2, y2, clientLabel, serverLabel, active)
        pendingRouteArgs = args
        if (isMapLoaded) {
            pushRouteToWebView(args)
        }
    }

    private fun pushRouteToWebView(args: RouteArgs) {
        val webView = _binding?.webviewRouteMap ?: return
        val cEsc = args.clientLabel.replace("'", "\\'")
        val sEsc = args.serverLabel.replace("'", "\\'")
        val js = "if(window.updateRoute){window.updateRoute(${args.x1},${args.y1},${args.x2},${args.y2},'$cEsc','$sEsc',${args.active});}"
        webView.evaluateJavascript(js, null)
    }
}
