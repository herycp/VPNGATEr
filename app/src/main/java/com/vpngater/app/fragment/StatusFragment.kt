package com.vpngater.app.fragment

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telephony.TelephonyManager
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.edit
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.bumptech.glide.Glide
import com.vpngater.app.App
import com.vpngater.app.R
import com.vpngater.app.databinding.FragmentStatusBinding
import com.vpngater.app.engine.AltTrafficSnapshot
import com.vpngater.app.engine.AltTunnelPhase
import com.vpngater.app.engine.AltTunnelSnapshot
import com.vpngater.app.engine.AltTunnelStateHub
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.DataUtil
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.OpenVPNManagement
import de.blinkt.openvpn.core.VpnStatus
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.service.SstpTrafficSnapshot
import kittoku.osc.service.SstpVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import vn.unlimit.softether.SoftEtherTrafficSnapshot
import vn.unlimit.softether.SoftEtherVpnService
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.text.NumberFormat
import java.util.Locale

class StatusFragment : Fragment(),
    VpnStatus.StateListener,
    VpnStatus.ByteCountListener,
    AltTunnelStateHub.StateListener,
    AltTunnelStateHub.TrafficListener {

    private var _binding: FragmentStatusBinding? = null
    private val binding get() = _binding!!

    private lateinit var dataUtil: DataUtil
    private lateinit var prefs: SharedPreferences

    private var isMapLoaded = false
    private var pendingRouteArgs: RouteArgs? = null
    private var currentCheckIpUrl = "https://ipwho.is/"

    // Toggle expand/collapse untuk nama ISP panjang
    private var isServerIspExpanded = false
    private var isClientIspExpanded = false

    // State per-engine milik VPNGATEr sendiri
    private var isOpenVpnConnected = false
    private var isOpenVpnConnecting = false
    private var isSoftEtherConnected = false
    private var isSoftEtherConnecting = false
    private var isSstpConnected = false
    private var softEtherAssignedIp: String = ""
    private var altSnapshot: AltTunnelSnapshot = AltTunnelStateHub.currentSnapshot

    // Tracking sesi & statistik
    private var sessionGeneration: Long = 0L
    private var connectedStartMs: Long = 0L
    private var ipLookupJob: Job? = null
    private var isIpLookupRunning = false
    private var vpnCallbackRegistered = false
    private var lastKnownSystemVpnActive = false
    private var detectedLocalCountryCode: String = ""
    private var currentTotalRxBytes = 0L
    private var currentTotalTxBytes = 0L
    private var currentSessionSummaryText = ""

    private val durationHandler = Handler(Looper.getMainLooper())
    private val durationRunnable = object : Runnable {
        override fun run() {
            if (!isAdded || _binding == null) return
            if (connectedStartMs > 0L) {
                val elapsed = (System.currentTimeMillis() - connectedStartMs).coerceAtLeast(0L)
                val formatted = formatDuration(elapsed)
                _binding?.txtDurationBadge?.text = formatted
                _binding?.txtSessionDuration?.text = "Durasi: $formatted"
                durationHandler.postDelayed(this, 1000L)
            }
        }
    }

    private enum class OverallStatus {
        CONNECTED,
        CONNECTING,
        OTHER_VPN,
        DISCONNECTED
    }

    private data class RouteArgs(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val clientLabel: String,
        val serverLabel: String,
        val active: Boolean
    )

    private data class IpLookupResult(
        val ip: String,
        val isp: String,
        val countryCode: String,
        val source: String
    )

    private data class SessionMeta(
        val badge: String,
        val protocolName: String,
        val engineName: String,
        val modeLabel: String,
        val serverHost: String,
        val remoteIp: String,
        val assignedIp: String,
        val portText: String,
        val mtuText: String,
        val dnsText: String,
        val upstreamText: String,
        val serverIsp: String,
        val pingText: String,
        val scoreText: String,
        val countryCode: String,
        val isWireGuard: Boolean,
        val isProxyMode: Boolean,
        val isChainedWg: Boolean
    )

    private val vpnNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!isAdded || _binding == null) return
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                refreshConnectionSummary()
            }
        }

        override fun onLost(network: Network) {
            if (!isAdded || _binding == null) return
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                refreshConnectionSummary()
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (!isAdded || _binding == null) return
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                val nowActive = isSystemVpnActive()
                if (nowActive != lastKnownSystemVpnActive) {
                    lastKnownSystemVpnActive = nowActive
                    refreshConnectionSummary()
                }
            }
        }
    }

    private val softEtherStateListener = object : SoftEtherVpnService.StateListener {
        override fun onSoftEtherStateChanged(state: String, assignedIp: String) {
            if (!isAdded || _binding == null) return
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                when (state) {
                    SoftEtherVpnService.STATE_CONNECTED -> {
                        isSoftEtherConnected = true
                        isSoftEtherConnecting = false
                        softEtherAssignedIp = assignedIp
                        refreshConnectionSummary()
                    }
                    "CONNECTING" -> {
                        isSoftEtherConnecting = true
                        refreshConnectionSummary()
                    }
                    SoftEtherVpnService.STATE_DISCONNECTED,
                    SoftEtherVpnService.STATE_ERROR -> {
                        isSoftEtherConnected = false
                        isSoftEtherConnecting = false
                        softEtherAssignedIp = ""
                        refreshConnectionSummary()
                    }
                }
            }
        }
    }

    private val softEtherTrafficListener = object : SoftEtherVpnService.TrafficListener {
        override fun onSoftEtherTrafficUpdated(snapshot: SoftEtherTrafficSnapshot) {
            if (!isAdded || _binding == null || !isSoftEtherConnected) return
            activity?.runOnUiThread {
                if (!isAdded || _binding == null || !isSoftEtherConnected) return@runOnUiThread
                val rxRate = snapshot.inBytesPerSecond()
                val txRate = snapshot.outBytesPerSecond()
                currentTotalRxBytes += rxRate.coerceAtLeast(0L)
                currentTotalTxBytes += txRate.coerceAtLeast(0L)
                updateTrafficUi(rxRate, txRate, currentTotalRxBytes, currentTotalTxBytes)
            }
        }
    }

    private val sstpTrafficListener = object : SstpVpnService.TrafficListener {
        override fun onSstpTrafficUpdated(snapshot: SstpTrafficSnapshot) {
            if (!isAdded || _binding == null || !isSstpConnected) return
            activity?.runOnUiThread {
                if (!isAdded || _binding == null || !isSstpConnected) return@runOnUiThread
                val rxRate = snapshot.inBytesPerSecond()
                val txRate = snapshot.outBytesPerSecond()
                currentTotalRxBytes += rxRate.coerceAtLeast(0L)
                currentTotalTxBytes += txRate.coerceAtLeast(0L)
                updateTrafficUi(rxRate, txRate, currentTotalRxBytes, currentTotalTxBytes)
            }
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!isAdded || _binding == null) return@OnSharedPreferenceChangeListener
        if (key == OscPrefKey.ROOT_STATE.toString() || key == OscPrefKey.HOME_CONNECTED_IP.toString()) {
            syncSstpStateFromPrefs()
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
        detectedLocalCountryCode = prefs.getString(KEY_LAST_LOCAL_COUNTRY, "").orEmpty()

        isMapLoaded = false
        binding.webviewRouteMap.apply {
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

        // Toggle nama ISP server: default 1 baris + elipsis, ketuk untuk tampil penuh
        binding.txtServerIsp.setOnClickListener {
            isServerIspExpanded = !isServerIspExpanded
            applyServerIspExpansion()
        }

        // Toggle nama ISP client: default 2 baris, ketuk untuk tampil penuh
        binding.txtClientIsp.setOnClickListener {
            isClientIspExpanded = !isClientIspExpanded
            applyClientIspExpansion()
        }

        binding.btnCheckIp.setOnClickListener {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(currentCheckIpUrl)))
            }
        }

        binding.btnRefreshStatus?.setOnClickListener {
            if (isIpLookupRunning) {
                Toast.makeText(requireContext(), "Pengecekan IP sedang berjalan...", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            syncSstpStateFromPrefs()
            refreshConnectionSummary(forceIpRefresh = true)
        }

        binding.btnDisconnect?.setOnClickListener {
            disconnectOwnEngines()
        }

        binding.btnCopyTunnelInfo?.setOnClickListener {
            copyTunnelInfoToClipboard()
        }

        applyServerIspExpansion()
        applyClientIspExpansion()
        syncSstpStateFromPrefs()
        refreshConnectionSummary(forceIpRefresh = true)
    }

    private fun applyServerIspExpansion() {
        val tv = _binding?.txtServerIsp ?: return
        if (isServerIspExpanded) {
            tv.maxLines = 6
            tv.ellipsize = null
        } else {
            tv.maxLines = 1
            tv.ellipsize = TextUtils.TruncateAt.END
        }
    }

    private fun applyClientIspExpansion() {
        val tv = _binding?.txtClientIsp ?: return
        if (isClientIspExpanded) {
            tv.maxLines = 6
            tv.ellipsize = null
        } else {
            tv.maxLines = 2
            tv.ellipsize = TextUtils.TruncateAt.END
        }
    }

    override fun onResume() {
        super.onResume()
        VpnStatus.addStateListener(this)
        VpnStatus.addByteCountListener(this)
        SoftEtherVpnService.addStateListener(softEtherStateListener)
        SoftEtherVpnService.addTrafficListener(softEtherTrafficListener)
        SstpVpnService.addTrafficListener(sstpTrafficListener)
        AltTunnelStateHub.addStateListener(this)
        AltTunnelStateHub.addTrafficListener(this)
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        registerVpnNetworkCallback()
        syncSstpStateFromPrefs()
        altSnapshot = AltTunnelStateHub.currentSnapshot
        refreshConnectionSummary()
    }

    override fun onPause() {
        super.onPause()
        VpnStatus.removeStateListener(this)
        VpnStatus.removeByteCountListener(this)
        SoftEtherVpnService.removeStateListener(softEtherStateListener)
        SoftEtherVpnService.removeTrafficListener(softEtherTrafficListener)
        SstpVpnService.removeTrafficListener(sstpTrafficListener)
        AltTunnelStateHub.removeStateListener(this)
        AltTunnelStateHub.removeTrafficListener(this)
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        unregisterVpnNetworkCallback()
        stopDurationTimer()
    }

    override fun onDestroyView() {
        stopDurationTimer()
        ipLookupJob?.cancel()
        ipLookupJob = null
        isIpLookupRunning = false
        isMapLoaded = false
        super.onDestroyView()
        _binding = null
    }

    // --- AltTunnelStateHub callbacks ---

    override fun onAltHubStateChanged(snapshot: AltTunnelSnapshot) {
        if (!isAdded || _binding == null) return
        altSnapshot = snapshot
        if (snapshot.phase == AltTunnelPhase.DISCONNECTED || snapshot.phase == AltTunnelPhase.ERROR) {
            currentTotalRxBytes = 0L
            currentTotalTxBytes = 0L
        }
        refreshConnectionSummary()
    }

    override fun onAltHubTrafficUpdated(snapshot: AltTrafficSnapshot) {
        if (!isAdded || _binding == null) return
        if (!altSnapshot.isActiveOrPending) return
        currentTotalRxBytes = snapshot.inBytes
        currentTotalTxBytes = snapshot.outBytes
        updateTrafficUi(snapshot.inBps, snapshot.outBps, snapshot.inBytes, snapshot.outBytes)
    }

    // --- OpenVPN callbacks ---

    override fun updateState(
        state: String?,
        logmessage: String?,
        localizedResId: Int,
        level: ConnectionStatus?,
        intent: Intent?
    ) {
        if (!isAdded || _binding == null) return
        requireActivity().runOnUiThread {
            if (!isAdded || _binding == null) return@runOnUiThread
            isOpenVpnConnected = level == ConnectionStatus.LEVEL_CONNECTED
            isOpenVpnConnecting = level == ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET ||
                level == ConnectionStatus.LEVEL_CONNECTING_SERVER_REPLIED ||
                level == ConnectionStatus.LEVEL_START
            refreshConnectionSummary()
        }
    }

    override fun setConnectedVPN(uuid: String?) = Unit

    override fun updateByteCount(`in`: Long, out: Long, diffIn: Long, diffOut: Long) {
        if (!isAdded || _binding == null || !isOpenVpnConnected) return
        val interval = OpenVPNManagement.mBytecountInterval.coerceAtLeast(1)
        requireActivity().runOnUiThread {
            if (!isAdded || _binding == null || !isOpenVpnConnected) return@runOnUiThread
            currentTotalRxBytes = `in`.coerceAtLeast(0L)
            currentTotalTxBytes = out.coerceAtLeast(0L)
            updateTrafficUi(diffIn / interval, diffOut / interval, currentTotalRxBytes, currentTotalTxBytes)
        }
    }

    // --- Deteksi Anti False Positive ---

    private fun isSystemVpnActive(): Boolean {
        return try {
            val cm = requireContext().getSystemService(ConnectivityManager::class.java) ?: return false
            val activeCaps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                return true
            }
            @Suppress("DEPRECATION")
            cm.allNetworks.any { network ->
                cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun syncSstpStateFromPrefs() {
        val rootActive = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
        if (!rootActive) {
            isSstpConnected = false
            if (!prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").isNullOrEmpty()) {
                prefs.edit { remove(OscPrefKey.HOME_CONNECTED_IP.toString()) }
            }
        } else {
            val ip = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").orEmpty()
            isSstpConnected = ip.isNotEmpty() && isSystemVpnActive()
        }
    }

    private fun isOwnEngineConnected(): Boolean {
        return altSnapshot.isConnected ||
            isSstpConnected ||
            isSoftEtherConnected ||
            isOpenVpnConnected
    }

    private fun isOwnEngineConnecting(): Boolean {
        return altSnapshot.isConnecting ||
            isSoftEtherConnecting ||
            isOpenVpnConnecting
    }

    private fun resolveOverallStatus(systemVpnActive: Boolean): OverallStatus {
        return when {
            isOwnEngineConnected() -> OverallStatus.CONNECTED
            isOwnEngineConnecting() -> OverallStatus.CONNECTING
            systemVpnActive -> OverallStatus.OTHER_VPN
            else -> OverallStatus.DISCONNECTED
        }
    }

    private fun buildSessionMeta(): SessionMeta {
        val lastConn = dataUtil.lastVPNConnection
        val lastMethod = dataUtil.getStringSetting(DataUtil.LAST_CONNECT_METHOD, "").orEmpty()
        val rawEngine = altSnapshot.engineLabel

        val isProxyMode = rawEngine.contains("proxy", true) || lastMethod.contains("proxy", true)
        val isChainedWg = rawEngine.contains("+ WG", true) ||
            rawEngine.contains("WG+", true) ||
            lastMethod.contains("chain", true) ||
            lastMethod.contains("+wg", true)
        val isWireGuard = !isChainedWg && (
            rawEngine.contains("wireguard", true) ||
                rawEngine.contains("warp", true) ||
                rawEngine.contains("amnezia", true) ||
                lastMethod.contains("wireguard", true) ||
                lastMethod.contains("warp", true) ||
                lastMethod.contains("wg", true)
            )

        val protoName: String
        val engineName: String
        when {
            altSnapshot.isActiveOrPending -> {
                engineName = when {
                    rawEngine.contains("alt", true) -> "Alt Pure Kotlin"
                    rawEngine.contains("warp", true) || rawEngine.contains("wireguard", true) -> "Built-in WG"
                    rawEngine.contains("l2tp", true) -> "Built-in IPsec"
                    rawEngine.contains("proxy", true) -> "Proxy Engine"
                    else -> rawEngine.ifBlank { "Alt" }
                }
                protoName = when {
                    rawEngine.contains("sstp", true) -> "MS-SSTP"
                    rawEngine.contains("l2tp", true) -> "L2TP/IPsec"
                    rawEngine.contains("openvpn", true) -> "OpenVPN"
                    rawEngine.contains("warp", true) -> "WARP / WG"
                    rawEngine.contains("wireguard", true) -> "WireGuard"
                    rawEngine.contains("proxy", true) -> "Local Proxy"
                    else -> rawEngine.ifBlank { "VPN" }
                }
            }
            isSstpConnected -> {
                protoName = "MS-SSTP"
                engineName = "kittoku"
            }
            isSoftEtherConnected || isSoftEtherConnecting -> {
                protoName = "SoftEther"
                engineName = "Native"
            }
            isOpenVpnConnected || isOpenVpnConnecting -> {
                protoName = "OpenVPN"
                engineName = "Native (ICS)"
            }
            else -> {
                protoName = "-"
                engineName = "-"
            }
        }

        val modeLabel = when {
            isProxyMode -> "Proxy Mode"
            isChainedWg -> "VPN + WG"
            else -> "VPN"
        }

        val host = altSnapshot.serverHost.ifBlank {
            if (isWireGuard) "WireGuard / WARP" else lastConn?.calculateHostName.orEmpty().ifBlank { "-" }
        }
        val remoteIp = altSnapshot.serverIp.ifBlank {
            if (isWireGuard) "Memeriksa..." else lastConn?.ip.orEmpty().ifBlank { "-" }
        }
        val assignedIp = when {
            altSnapshot.assignedIp.isNotBlank() -> altSnapshot.assignedIp
            isSstpConnected -> prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").orEmpty()
            isSoftEtherConnected -> softEtherAssignedIp
            else -> ""
        }
        val countryCode = normalizeCountryCode(
            altSnapshot.countryShort.ifBlank {
                if (isWireGuard) "" else lastConn?.countryShort.orEmpty()
            }
        )
        val serverIsp = altSnapshot.operatorText.ifBlank {
            if (isWireGuard) "Memeriksa..." else lastConn?.operator.orEmpty().ifBlank { "-" }
        }
        val pingText = altSnapshot.pingText.ifBlank {
            if (isWireGuard) "-" else lastConn?.pingAsString.orEmpty().ifBlank { "-" }
        }
        val scoreText = altSnapshot.scoreText.ifBlank {
            if (isWireGuard) "-" else lastConn?.scoreAsString.orEmpty().ifBlank { "-" }
        }

        val portText = when {
            isProxyMode -> "127.0.0.1:${prefs.getInt("proxy_local_port", 1080)}"
            protoName == "MS-SSTP" -> "443"
            protoName == "L2TP/IPsec" -> "500 / 4500 / 1701 (UDP)"
            protoName == "SoftEther" -> "443 (auto)"
            protoName == "OpenVPN" -> "1194 / 443"
            isWireGuard -> "51820 / 2408"
            else -> "-"
        }
        val mtuText = when {
            isChainedWg -> "1220"
            protoName == "MS-SSTP" || protoName == "L2TP/IPsec" -> "1400"
            isWireGuard -> "1280"
            isProxyMode -> "-"
            else -> "1500 (auto)"
        }
        val dnsText = altSnapshot.dnsServer.ifBlank {
            prefs.getString("custom_dns", "").orEmpty().ifBlank { "Auto / System DNS" }
        }
        val upstreamText = when {
            isChainedWg -> "Chaining aktif (VPN + WireGuard)"
            isProxyMode -> "Local Proxy ($portText)"
            prefs.getBoolean("upstream_proxy_enabled", false) -> {
                val ph = prefs.getString("upstream_proxy_host", "").orEmpty()
                val pp = prefs.getInt("upstream_proxy_port", 8080)
                if (ph.isNotBlank()) "$ph:$pp" else "Aktif"
            }
            else -> "Tidak digunakan"
        }

        val badgeText = when {
            protoName == "-" -> "CONNECTED"
            isChainedWg -> "CONNECTED • $protoName + WG"
            isProxyMode -> "CONNECTED • Proxy Mode"
            else -> "CONNECTED • $protoName"
        }

        return SessionMeta(
            badge = badgeText,
            protocolName = protoName,
            engineName = engineName,
            modeLabel = modeLabel,
            serverHost = host,
            remoteIp = remoteIp,
            assignedIp = assignedIp,
            portText = portText,
            mtuText = mtuText,
            dnsText = dnsText,
            upstreamText = upstreamText,
            serverIsp = serverIsp,
            pingText = pingText,
            scoreText = scoreText,
            countryCode = countryCode,
            isWireGuard = isWireGuard,
            isProxyMode = isProxyMode,
            isChainedWg = isChainedWg
        )
    }

    private fun refreshConnectionSummary(forceIpRefresh: Boolean = false) {
        val b = _binding ?: return
        val systemVpnActive = isSystemVpnActive()
        lastKnownSystemVpnActive = systemVpnActive

        isOpenVpnConnected = try {
            VpnStatus.isVPNActive() && systemVpnActive
        } catch (_: Exception) {
            false
        }

        if (!systemVpnActive && !isSoftEtherConnected && !altSnapshot.isActiveOrPending) {
            isSstpConnected = false
        }

        val status = resolveOverallStatus(systemVpnActive)
        val localCode = resolveLocalCountryCode()
        val localIsp = detectLocalIspFallback()
        val localIp = detectLocalIpv4()

        when (status) {
            OverallStatus.CONNECTED -> {
                val meta = buildSessionMeta()
                val startedAt = when {
                    altSnapshot.connectedAtMs > 0L -> altSnapshot.connectedAtMs
                    connectedStartMs > 0L -> connectedStartMs
                    else -> System.currentTimeMillis()
                }
                startDurationTimer(startedAt)
                applySwitchState(connected = true)
                b.txtStatusBadge.text = meta.badge
                b.txtStatusBadge.setTextColor(Color.parseColor("#34D399"))
                b.txtEngineModeMeta?.text = "Engine: ${meta.engineName} • Mode: ${meta.modeLabel}"
                b.btnDisconnect?.isEnabled = true
                b.btnDisconnect?.alpha = 1f

                val flagCode = if (meta.countryCode != "ZZ") meta.countryCode else localCode
                bindCircularFlag(flagCode)

                b.txtServerHost.text = "Server: ${meta.serverHost}"
                b.txtRemoteIp.text = "Remote IP: ${meta.assignedIp.ifBlank { meta.remoteIp }}"
                b.txtServerIsp.text = "ISP: ${meta.serverIsp}"
                b.txtPingScore.text = "Ping: ${meta.pingText} • Score: ${meta.scoreText}"
                b.txtClientIp.text = "Local IP: $localIp • Exit IP: Memeriksa..."
                b.txtClientIsp.text = formatLocalAndExitIsp(localIsp, "Memeriksa...")

                updateTunnelInfoCard(meta, localIp, exitIp = "-")
                updateServerDetailsCards(meta)
                currentCheckIpUrl = if (meta.isWireGuard) "https://ipinfo.io/" else "https://ipleak.net/"

                val pinLabel = buildRoutePinLabel(meta, flagCode)
                if (!meta.isWireGuard || flagCode != localCode) {
                    updateRouteMap(localCode, flagCode, localCode, pinLabel, active = true)
                }
                if (forceIpRefresh || sessionGeneration == 0L) {
                    sessionGeneration++
                }
                fetchPublicIpInfo(expectOwnVpn = true, isWireGuard = meta.isWireGuard, meta = meta)
            }

            OverallStatus.CONNECTING -> {
                val meta = buildSessionMeta()
                stopDurationTimer(resetText = false)
                applySwitchState(connected = false)
                b.txtStatusBadge.text = if (meta.protocolName != "-") {
                    "CONNECTING • ${meta.protocolName}"
                } else {
                    "CONNECTING..."
                }
                b.txtStatusBadge.setTextColor(Color.parseColor("#FBBF24"))
                b.txtEngineModeMeta?.text = "Engine: ${meta.engineName} • Mode: ${meta.modeLabel}"
                b.btnDisconnect?.isEnabled = true
                b.btnDisconnect?.alpha = 1f

                val flagCode = if (meta.countryCode != "ZZ") meta.countryCode else localCode
                bindCircularFlag(flagCode)
                b.txtServerHost.text = "Server: ${meta.serverHost}"
                b.txtRemoteIp.text = "Remote IP: ${meta.remoteIp}"
                b.txtServerIsp.text = "ISP: Menghubungkan..."
                b.txtPingScore.text = "Ping: ${meta.pingText} • Score: ${meta.scoreText}"
                updateTunnelInfoCard(meta, localIp, exitIp = "Menghubungkan...")
                updateServerDetailsCards(meta)
                updateRouteMap(localCode, flagCode, localCode, "Menghubungkan", active = false)
            }

            OverallStatus.OTHER_VPN -> {
                stopDurationTimer(resetText = true)
                resetTrafficAndGraph()
                sessionGeneration++
                currentCheckIpUrl = "https://ipwho.is/"
                applySwitchState(connected = false)
                b.txtStatusBadge.text = "VPN LAIN AKTIF"
                b.txtStatusBadge.setTextColor(Color.parseColor("#FB923C"))
                b.txtEngineModeMeta?.text = "Engine VPNGATEr tidak aktif (VPN eksternal terdeteksi)"
                b.btnDisconnect?.isEnabled = false
                b.btnDisconnect?.alpha = 0.5f

                bindCircularFlag(localCode)
                b.txtServerHost.text = "Server: VPN Aplikasi Lain"
                b.txtRemoteIp.text = "Remote IP: -"
                b.txtServerIsp.text = "ISP: -"
                b.txtPingScore.text = "Ping: - • Score: -"
                b.txtClientIp.text = "Local IP: $localIp"
                b.txtClientIsp.text = "Local ISP: $localIsp"
                resetTunnelInfoCard(localIp, upstreamNote = "Interface TRANSPORT_VPN eksternal")
                resetServerDetailsCards()
                updateRouteMap(localCode, localCode, localCode, "VPN Lain", active = false)
                fetchPublicIpInfo(expectOwnVpn = false, isWireGuard = false, meta = null)
            }

            OverallStatus.DISCONNECTED -> {
                stopDurationTimer(resetText = true)
                resetTrafficAndGraph()
                sessionGeneration++
                currentCheckIpUrl = "https://ipwho.is/"
                applySwitchState(connected = false)
                b.txtStatusBadge.text = "DISCONNECTED"
                b.txtStatusBadge.setTextColor(Color.parseColor("#94A3B8"))
                b.txtEngineModeMeta?.text = "Engine: - • Mode: VPN"
                b.btnDisconnect?.isEnabled = false
                b.btnDisconnect?.alpha = 0.5f

                bindCircularFlag(localCode)
                b.txtServerHost.text = "Server: -"
                b.txtRemoteIp.text = "Remote IP: -"
                b.txtServerIsp.text = "ISP: -"
                b.txtPingScore.text = "Ping: - • Score: -"
                b.txtClientIp.text = "Local IP: $localIp"
                b.txtClientIsp.text = "Local ISP: $localIsp"
                resetTunnelInfoCard(localIp, upstreamNote = "Tidak digunakan")
                resetServerDetailsCards()
                updateRouteMap(localCode, localCode, localCode, "Local", active = false)
                fetchPublicIpInfo(expectOwnVpn = false, isWireGuard = false, meta = null)
            }
        }
    }

    // --- Helper Refleksi Aman untuk Detail Server ---

    private fun readConnRaw(target: Any?, vararg names: String): Any? {
        if (target == null) return null
        val cls = target.javaClass
        for (name in names) {
            val getterSuffix = name.replaceFirstChar { it.uppercase(Locale.US) }
            runCatching {
                val m = cls.getMethod("get$getterSuffix")
                val v = m.invoke(target)
                if (v != null && v.toString().isNotBlank()) return v
            }
            runCatching {
                val m = cls.getMethod(name)
                val v = m.invoke(target)
                if (v != null && v.toString().isNotBlank()) return v
            }
            runCatching {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                val v = f.get(target)
                if (v != null && v.toString().isNotBlank()) return v
            }
        }
        return null
    }

    private fun readConnString(target: Any?, vararg names: String): String {
        val raw = readConnRaw(target, *names)?.toString()?.trim().orEmpty()
        return if (raw.equals("null", true)) "" else raw
    }

    private fun readConnByKeyword(target: Any?, keyword: String): String {
        if (target == null) return ""
        val kw = keyword.lowercase(Locale.US)
        val cls = target.javaClass
        runCatching {
            val field = cls.declaredFields.firstOrNull { f ->
                f.name.lowercase(Locale.US).contains(kw)
            }
            if (field != null) {
                field.isAccessible = true
                val v = field.get(target)?.toString()?.trim().orEmpty()
                if (v.isNotBlank() && !v.equals("null", true)) return v
            }
        }
        runCatching {
            val method = cls.methods.firstOrNull { m ->
                m.parameterCount == 0 &&
                    m.returnType != Void.TYPE &&
                    m.name.lowercase(Locale.US).contains(kw)
            }
            if (method != null) {
                val v = method.invoke(target)?.toString()?.trim().orEmpty()
                if (v.isNotBlank() && !v.equals("null", true)) return v
            }
        }
        return ""
    }

    private fun formatServerSpeed(conn: Any?): String {
        val str = readConnString(conn, "speedAsString", "calculateSpeed", "speedText")
        if (str.isNotBlank()) {
            return if (str.contains("b/s", true)) str else "$str Mb/s"
        }
        val raw = readConnRaw(conn, "speed", "speedBps")
        val num = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull()
            else -> null
        } ?: return "-"
        val mbps = if (num > 1_000_000.0) num / 1_000_000.0 else num
        return String.format(Locale.US, "%,.3f Mb/s", mbps)
    }

    private fun formatServerUptime(conn: Any?): String {
        val str = readConnString(conn, "uptimeAsString", "calculateUpTime", "uptimeText")
        if (str.isNotBlank()) return str
        val raw = readConnRaw(conn, "uptime", "upTime")
        val num = when (raw) {
            is Number -> raw.toLong()
            is String -> raw.toLongOrNull()
            else -> null
        } ?: return "-"
        val hours = if (num > 100_000L) num / 3_600_000L else num
        return "${NumberFormat.getNumberInstance(Locale.US).format(hours)} hours"
    }

    private fun formatPortLabel(raw: String, fallback: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.isBlank() || trimmed == "0" || trimmed == "-1" -> fallback
            trimmed.startsWith("Port", true) -> trimmed
            else -> "Port $trimmed"
        }
    }

    private fun updateServerDetailsCards(meta: SessionMeta) {
        val b = _binding ?: return
        val conn = if (meta.isWireGuard) null else dataUtil.lastVPNConnection

        // 1. Strip Metrik: Speed | Ping | Uptime
        b.txtMetricSpeed?.text = formatServerSpeed(conn)
        val pingRaw = meta.pingText.trim()
        b.txtMetricPing?.text = when {
            pingRaw.isBlank() || pingRaw == "-" -> "-"
            pingRaw.endsWith("ms", true) -> pingRaw
            else -> "$pingRaw ms"
        }
        b.txtMetricUptime?.text = formatServerUptime(conn)

        // 2. Protokol & Port Jaringan
        val tcpPort = readConnString(conn, "tcpPort", "sslPort")
        val udpPort = readConnString(conn, "udpPort")
        val ovpnTcpPort = readConnString(conn, "openVpnTcpPort", "ovpnTcpPort", "tcpPort")
        val sstpPort = readConnString(conn, "sstpPort", "tcpPort")
        val l2tpPortText = readConnString(conn, "l2tpPort", "ipsecPort").let { custom ->
            when {
                custom.isNotBlank() && custom != "0" -> formatPortLabel(custom, "Port 500 / 4500 / 1701 (UDP)")
                conn != null -> "Port 500 / 4500 / 1701 (UDP)"
                else -> "-"
            }
        }
        val defaultPort = if (conn != null) "Port 443" else "-"
        b.txtProtoSeTcp?.text = formatPortLabel(tcpPort, defaultPort)
        b.txtProtoSeUdp?.text = formatPortLabel(udpPort, defaultPort)
        b.txtProtoOvpnTcp?.text = formatPortLabel(ovpnTcpPort, defaultPort)
        b.txtProtoSstp?.text = formatPortLabel(sstpPort, defaultPort)
        b.txtProtoL2tp?.text = l2tpPortText

        // 3. Informasi & Beban Server
        val sessionStr = readConnString(
            conn,
            "numVpnSession",
            "numVpnSessions",
            "numSession",
            "numSessions",
            "sessionCount",
            "vpnSession",
            "vpnSessions",
            "session",
            "sessions",
            "sessionAsString",
            "calculateNumVpnSessions",
            "calculateSession"
        ).ifBlank {
            readConnByKeyword(conn, "session")
        }.ifBlank { "-" }

        val totalUserStr = readConnString(conn, "totalUsers", "totalUser", "numTotalUsers").ifBlank { "-" }
        val totalTrafficStr = readConnString(conn, "totalTrafficAsString", "calculateTotalTraffic", "totalTraffic").ifBlank { "-" }
        val logTypeStr = readConnString(conn, "logType", "message").ifBlank { "-" }

        b.txtLoadSession?.text = sessionStr
        b.txtLoadTotalUser?.text = totalUserStr
        b.txtLoadTotalTraffic?.text = totalTrafficStr
        b.txtLoadScore?.text = meta.scoreText.ifBlank { "-" }
        b.txtLoadLogType?.text = logTypeStr
        b.txtLoadOwner?.text = meta.serverIsp.ifBlank { "-" }
    }

    private fun resetServerDetailsCards() {
        val b = _binding ?: return
        b.txtMetricSpeed?.text = "-"
        b.txtMetricPing?.text = "-"
        b.txtMetricUptime?.text = "-"
        b.txtProtoSeTcp?.text = "-"
        b.txtProtoSeUdp?.text = "-"
        b.txtProtoOvpnTcp?.text = "-"
        b.txtProtoSstp?.text = "-"
        b.txtProtoL2tp?.text = "-"
        b.txtLoadSession?.text = "-"
        b.txtLoadTotalUser?.text = "-"
        b.txtLoadTotalTraffic?.text = "-"
        b.txtLoadScore?.text = "-"
        b.txtLoadLogType?.text = "-"
        b.txtLoadOwner?.text = "-"
    }

    private fun buildRoutePinLabel(meta: SessionMeta, exitCode: String): String {
        val code = if (exitCode == "ZZ") "EXIT" else exitCode
        return when {
            meta.isProxyMode -> "$code • Proxy"
            meta.isChainedWg -> "$code • VPN+WG"
            meta.isWireGuard -> "$code • WG/WARP"
            meta.protocolName == "L2TP/IPsec" -> "$code • L2TP"
            meta.protocolName == "MS-SSTP" -> "$code • SSTP"
            meta.protocolName == "SoftEther" -> "$code • SE"
            meta.protocolName == "OpenVPN" -> "$code • OVPN"
            else -> code
        }
    }

    private fun updateTunnelInfoCard(meta: SessionMeta, localIp: String, exitIp: String) {
        val b = _binding ?: return
        val hasTunnelIp = meta.assignedIp.isNotBlank()

        b.txtInfoEndpoint?.text = meta.serverHost
        b.txtInfoPublicIp?.text = exitIp
        b.rowInfoTunnelIp?.visibility = if (hasTunnelIp) View.VISIBLE else View.GONE
        b.dividerInfoTunnelIp?.visibility = if (hasTunnelIp) View.VISIBLE else View.GONE
        b.txtInfoTunnelIp?.text = meta.assignedIp.ifBlank { "-" }
        b.txtInfoLocalIp?.text = localIp
        b.txtInfoProtoPort?.text = "${meta.protocolName} (${meta.engineName})"
        b.txtInfoPort?.text = meta.portText
        b.txtInfoMtu?.text = meta.mtuText
        b.txtInfoDns?.text = meta.dnsText
        b.txtInfoUpstream?.text = meta.upstreamText

        currentSessionSummaryText = buildString {
            appendLine("Status: ${meta.badge}")
            appendLine("Mode: ${meta.modeLabel}")
            appendLine("Endpoint: ${meta.serverHost}")
            appendLine("IP Publik: $exitIp")
            if (hasTunnelIp) appendLine("IP Tunnel: ${meta.assignedIp}")
            appendLine("IP Lokal: $localIp")
            appendLine("Protokol: ${meta.protocolName} (${meta.engineName})")
            appendLine("Port: ${meta.portText}")
            appendLine("MTU: ${meta.mtuText}")
            appendLine("DNS / DoH: ${meta.dnsText}")
            appendLine("Upstream / Chain: ${meta.upstreamText}")
        }
    }

    private fun resetTunnelInfoCard(localIp: String, upstreamNote: String) {
        val b = _binding ?: return
        b.txtInfoEndpoint?.text = "-"
        b.txtInfoPublicIp?.text = localIp
        b.rowInfoTunnelIp?.visibility = View.GONE
        b.dividerInfoTunnelIp?.visibility = View.GONE
        b.txtInfoTunnelIp?.text = "-"
        b.txtInfoLocalIp?.text = localIp
        b.txtInfoProtoPort?.text = "-"
        b.txtInfoPort?.text = "-"
        b.txtInfoMtu?.text = "-"
        b.txtInfoDns?.text = "-"
        b.txtInfoUpstream?.text = upstreamNote
        currentSessionSummaryText = "Status: ${b.txtStatusBadge.text}\nIP Lokal: $localIp"
    }

    private fun copyTunnelInfoToClipboard() {
        val text = currentSessionSummaryText.ifBlank { return }
        val cm = requireContext().getSystemService(ClipboardManager::class.java) ?: return
        cm.setPrimaryClip(ClipData.newPlainText("VPNGATEr Session Info", text))
        Toast.makeText(requireContext(), "Info tunnel disalin", Toast.LENGTH_SHORT).show()
    }

    private fun disconnectOwnEngines() {
        val ctx = requireContext()
        AltTunnelStateHub.markDisconnected()
        runCatching {
            val svcClass = Class.forName("com.vpngater.app.engine.AltTunnelVpnService")
            ctx.startService(Intent(ctx, svcClass).setAction("ACTION_DISCONNECT"))
            ctx.stopService(Intent(ctx, svcClass))
        }
        runCatching {
            val proxyClass = Class.forName("com.vpngater.app.engine.ProxyServerEngine")
            val stopMethod = proxyClass.getMethod("stop")
            val instance = proxyClass.getField("INSTANCE").get(null)
            stopMethod.invoke(instance)
        }
        runCatching {
            ctx.startService(Intent(ctx, SoftEtherVpnService::class.java).setAction("DISCONNECT"))
            ctx.stopService(Intent(ctx, SoftEtherVpnService::class.java))
        }
        prefs.edit {
            putBoolean(OscPrefKey.ROOT_STATE.toString(), false)
            remove(OscPrefKey.HOME_CONNECTED_IP.toString())
        }
        runCatching {
            ctx.stopService(Intent(ctx, SstpVpnService::class.java))
        }
        runCatching {
            val ovpnSvc = Class.forName("de.blinkt.openvpn.core.OpenVPNService")
            ctx.stopService(Intent(ctx, ovpnSvc))
        }

        isOpenVpnConnected = false
        isOpenVpnConnecting = false
        isSoftEtherConnected = false
        isSoftEtherConnecting = false
        isSstpConnected = false
        softEtherAssignedIp = ""
        altSnapshot = AltTunnelStateHub.currentSnapshot
        refreshConnectionSummary(forceIpRefresh = true)
        Toast.makeText(ctx, "Koneksi VPNGATEr diputus", Toast.LENGTH_SHORT).show()
    }

    // --- Trafik & Durasi ---

    private fun updateTrafficUi(inBps: Long, outBps: Long, totalInBytes: Long, totalOutBytes: Long) {
        val b = _binding ?: return
        val downKbps = inBps.coerceAtLeast(0L) / 1024f
        val upKbps = outBps.coerceAtLeast(0L) / 1024f
        b.trafficGraphView.addSample(downKbps, upKbps)
        b.txtDownloadSpeed.text = String.format(Locale.US, "↓ %.1f KB/s", downKbps)
        b.txtUploadSpeed.text = String.format(Locale.US, "↑ %.1f KB/s", upKbps)
        b.txtDownloadTotal?.text = "Total: ${formatBytes(totalInBytes)}"
        b.txtUploadTotal?.text = "Total: ${formatBytes(totalOutBytes)}"
    }

    private fun resetTrafficAndGraph() {
        currentTotalRxBytes = 0L
        currentTotalTxBytes = 0L
        val b = _binding ?: return
        b.trafficGraphView.reset()
        b.txtDownloadSpeed.text = "↓ 0.0 KB/s"
        b.txtUploadSpeed.text = "↑ 0.0 KB/s"
        b.txtDownloadTotal?.text = "Total: 0 B"
        b.txtUploadTotal?.text = "Total: 0 B"
    }

    private fun startDurationTimer(startTimeMs: Long) {
        if (connectedStartMs != startTimeMs) {
            connectedStartMs = startTimeMs
        }
        durationHandler.removeCallbacks(durationRunnable)
        durationHandler.post(durationRunnable)
    }

    private fun stopDurationTimer(resetText: Boolean = false) {
        durationHandler.removeCallbacks(durationRunnable)
        if (resetText) {
            connectedStartMs = 0L
            _binding?.txtDurationBadge?.text = "00:00:00"
            _binding?.txtSessionDuration?.text = "Durasi: 00:00:00"
        }
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    private fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", b / 1_073_741_824.0)
            b >= 1_048_576L -> String.format(Locale.US, "%.2f MB", b / 1_048_576.0)
            b >= 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            else -> "$b B"
        }
    }

    // --- Jaringan & Callback ---

    private fun registerVpnNetworkCallback() {
        if (vpnCallbackRegistered) return
        try {
            val cm = requireContext().getSystemService(ConnectivityManager::class.java) ?: return
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(request, vpnNetworkCallback)
            vpnCallbackRegistered = true
        } catch (_: Exception) {
            vpnCallbackRegistered = false
        }
    }

    private fun unregisterVpnNetworkCallback() {
        if (!vpnCallbackRegistered) return
        try {
            val cm = requireContext().getSystemService(ConnectivityManager::class.java)
            cm?.unregisterNetworkCallback(vpnNetworkCallback)
        } catch (_: Exception) {
        } finally {
            vpnCallbackRegistered = false
        }
    }

    private fun resolveLocalCountryCode(): String {
        val cached = detectedLocalCountryCode.trim().uppercase(Locale.US)
        if (cached.length == 2 && cached != "ZZ") return cached

        val fromPrefs = prefs.getString(KEY_LAST_LOCAL_COUNTRY, "").orEmpty().trim().uppercase(Locale.US)
        if (fromPrefs.length == 2 && fromPrefs != "ZZ") {
            detectedLocalCountryCode = fromPrefs
            return fromPrefs
        }

        val fromSimOrNet = try {
            val tm = requireContext().getSystemService(TelephonyManager::class.java)
            tm?.networkCountryIso?.trim().orEmpty()
                .ifBlank { tm?.simCountryIso?.trim().orEmpty() }
                .uppercase(Locale.US)
        } catch (_: Exception) {
            ""
        }
        if (fromSimOrNet.length == 2 && fromSimOrNet != "ZZ") return fromSimOrNet

        val fromLocale = Locale.getDefault().country.orEmpty().trim().uppercase(Locale.US)
        if (fromLocale.length == 2 && fromLocale != "ZZ") return fromLocale

        return "ZZ"
    }

    private fun bindCircularFlag(countryCode: String) {
        val flagView = _binding?.imgFlagCircle ?: return
        val normalized = normalizeCountryCode(countryCode)
        val lower = normalized.lowercase(Locale.US)

        if (normalized == "ZZ") {
            flagView.setImageResource(R.drawable.bg_node_circle)
            return
        }

        val resId = resources.getIdentifier("flag_$lower", "drawable", requireContext().packageName)
        if (resId != 0) {
            Glide.with(this)
                .load(resId)
                .circleCrop()
                .into(flagView)
        } else {
            Glide.with(this)
                .load("https://flagcdn.com/w160/$lower.png")
                .circleCrop()
                .placeholder(R.drawable.bg_node_circle)
                .error(R.drawable.bg_node_circle)
                .into(flagView)
        }
    }

    private fun detectLocalIspFallback(): String {
        return try {
            val cm = requireContext().getSystemService(ConnectivityManager::class.java)
            val active = cm?.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }

            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) {
                val tm = requireContext().getSystemService(TelephonyManager::class.java)
                val carrier = tm?.networkOperatorName?.trim().orEmpty()
                    .ifBlank { tm?.simOperatorName?.trim().orEmpty() }
                if (carrier.isNotEmpty()) return "$carrier (Cellular)"
            }
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                return "Wi-Fi Network"
            }
            "Local Network"
        } catch (_: Exception) {
            "Local Network"
        }
    }

    private fun normalizeIspLabel(raw: String?): String {
        val cleaned = raw.orEmpty().trim()
        if (cleaned.isEmpty()) return ""
        return cleaned.replace(Regex("^AS\\d+\\s+", RegexOption.IGNORE_CASE), "").trim()
    }

    private fun isLocalPlaceholderIsp(isp: String, localIsp: String): Boolean {
        val norm = normalizeIspLabel(isp).lowercase(Locale.US)
        val localNorm = normalizeIspLabel(localIsp)
            .replace("(Cellular)", "", ignoreCase = true)
            .trim()
            .lowercase(Locale.US)
        if (norm.isEmpty() || norm == "tidak terdeteksi" || norm == "local network" || norm == "wi-fi network") {
            return true
        }
        return localNorm.isNotEmpty() && (norm == localNorm || norm.contains(localNorm))
    }

    private fun formatLocalAndExitIsp(localIsp: String, exitIsp: String): String {
        val localText = "Local ISP: $localIsp"
        val exitText = "Exit ISP: $exitIsp"
        val combined = "$localText • $exitText"

        val tv = _binding?.txtClientIsp ?: return combined
        val availableWidth = (tv.width - tv.paddingLeft - tv.paddingRight).takeIf { it > 0 }
        if (availableWidth != null) {
            val measured = tv.paint.measureText(combined)
            return if (measured <= availableWidth * 0.96f) combined else "$localText\n$exitText"
        }
        return if (combined.length <= 54) combined else "$localText\n$exitText"
    }

    private fun queryCloudflareTrace(): IpLookupResult? {
        return try {
            val conn = (URL("https://1.1.1.1/cdn-cgi/trace").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 3500
                setRequestProperty("User-Agent", "VPNGATEr-Android")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val body = conn.inputStream.use { it.bufferedReader().readText() }
            conn.disconnect()
            var ip = ""
            var loc = ""
            var warp = ""
            for (line in body.lines()) {
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val k = line.substring(0, eq).trim().lowercase(Locale.US)
                val v = line.substring(eq + 1).trim()
                when (k) {
                    "ip" -> ip = v
                    "loc" -> loc = v.uppercase(Locale.US)
                    "warp" -> warp = v
                }
            }
            val ispLabel = if (warp.equals("on", true) || warp.equals("plus", true)) "Cloudflare WARP" else ""
            if (ip.isEmpty() && loc.isEmpty()) null else IpLookupResult(ip, ispLabel, loc, "cloudflare-trace")
        } catch (e: Exception) {
            AppLogger.warn("NET", "cloudflare trace gagal: ${e.message}")
            null
        }
    }

    private fun queryIpInfoIo(): IpLookupResult? {
        return try {
            val conn = (URL("https://ipinfo.io/json").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 3500
                setRequestProperty("User-Agent", "VPNGATEr-Android")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val body = conn.inputStream.use { it.bufferedReader().readText() }
            conn.disconnect()
            val json = JSONObject(body)
            val ip = json.optString("ip", "").trim()
            val isp = normalizeIspLabel(json.optString("org", ""))
            val cc = json.optString("country", "").trim().uppercase(Locale.US)
            if (ip.isEmpty() && isp.isEmpty()) null else IpLookupResult(ip, isp, cc, "ipinfo.io")
        } catch (e: Exception) {
            AppLogger.warn("NET", "ipinfo.io gagal: ${e.message}")
            null
        }
    }

    private fun queryIpWhoIs(): IpLookupResult? {
        return try {
            val conn = (URL("https://ipwho.is/?nocache=${System.currentTimeMillis()}").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 3500
                setRequestProperty("User-Agent", "VPNGATEr-Android")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val body = conn.inputStream.use { it.bufferedReader().readText() }
            conn.disconnect()
            val json = JSONObject(body)
            if (!json.optBoolean("success", false)) return null
            val ip = json.optString("ip", "").trim()
            val connObj = json.optJSONObject("connection")
            val isp = normalizeIspLabel(
                connObj?.optString("isp", "").orEmpty()
                    .ifBlank { connObj?.optString("org", "").orEmpty() }
            )
            val cc = json.optString("country_code", "").trim().uppercase(Locale.US)
            if (ip.isEmpty() && isp.isEmpty()) null else IpLookupResult(ip, isp, cc, "ipwho.is")
        } catch (e: Exception) {
            AppLogger.warn("NET", "ipwho.is gagal: ${e.message}")
            null
        }
    }

    private fun queryIpApiCo(): IpLookupResult? {
        return try {
            val conn = (URL("https://ipapi.co/json/").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 3500
                setRequestProperty("User-Agent", "VPNGATEr-Android")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val body = conn.inputStream.use { it.bufferedReader().readText() }
            conn.disconnect()
            val json = JSONObject(body)
            val ip = json.optString("ip", "").trim()
            val isp = normalizeIspLabel(json.optString("org", ""))
            val cc = json.optString("country_code", "").trim().uppercase(Locale.US)
            if (ip.isEmpty() && isp.isEmpty()) null else IpLookupResult(ip, isp, cc, "ipapi.co")
        } catch (e: Exception) {
            AppLogger.warn("NET", "ipapi.co gagal: ${e.message}")
            null
        }
    }

    private fun queryIfConfigCo(): IpLookupResult? {
        return try {
            val conn = (URL("https://ifconfig.co/json").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 3500
                setRequestProperty("User-Agent", "VPNGATEr-Android")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val body = conn.inputStream.use { it.bufferedReader().readText() }
            conn.disconnect()
            val json = JSONObject(body)
            val ip = json.optString("ip", "").trim()
            val isp = normalizeIspLabel(json.optString("asn_org", ""))
            val cc = json.optString("country_iso", "").trim().uppercase(Locale.US)
            if (ip.isEmpty() && isp.isEmpty()) null else IpLookupResult(ip, isp, cc, "ifconfig.co")
        } catch (e: Exception) {
            AppLogger.warn("NET", "ifconfig.co gagal: ${e.message}")
            null
        }
    }

    private fun fetchPublicIpInfo(
        expectOwnVpn: Boolean,
        isWireGuard: Boolean,
        meta: SessionMeta?
    ) {
        if (!isAdded) return
        val gen = sessionGeneration
        val localIp = detectLocalIpv4()
        val localIsp = detectLocalIspFallback()
        val localCode = resolveLocalCountryCode()
        val serverIspFallback = if (isWireGuard) "" else normalizeIspLabel(dataUtil.lastVPNConnection?.operator)

        ipLookupJob?.cancel()
        isIpLookupRunning = true
        ipLookupJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val candidates = if (isWireGuard) {
                    listOfNotNull(queryCloudflareTrace(), queryIpInfoIo(), queryIpWhoIs(), queryIfConfigCo())
                } else {
                    listOfNotNull(queryIpWhoIs(), queryIpInfoIo(), queryIpApiCo(), queryIfConfigCo())
                }

                val bestCountryCandidate = if (localCode != "ZZ") {
                    candidates.firstOrNull { it.countryCode.isNotBlank() && it.countryCode != localCode }
                        ?: candidates.firstOrNull { it.countryCode.isNotBlank() }
                } else {
                    candidates.firstOrNull { it.countryCode.isNotBlank() }
                }

                val primary = if (isWireGuard) {
                    bestCountryCandidate?.takeIf { it.isp.isNotBlank() }
                        ?: candidates.firstOrNull { it.isp.isNotBlank() && (localCode == "ZZ" || it.countryCode != localCode) }
                        ?: candidates.firstOrNull { it.isp.isNotBlank() }
                        ?: bestCountryCandidate
                        ?: candidates.firstOrNull()
                } else {
                    candidates.firstOrNull { it.isp.isNotBlank() } ?: candidates.firstOrNull()
                }

                withContext(Dispatchers.Main) {
                    val b = _binding ?: return@withContext
                    if (gen != sessionGeneration || expectOwnVpn != isOwnEngineConnected()) return@withContext

                    if (expectOwnVpn && meta != null) {
                        val exitIp = primary?.ip?.ifBlank { bestCountryCandidate?.ip.orEmpty() }
                            ?.ifBlank { "-" } ?: "-"
                        val exitIsp = when {
                            primary != null && !isLocalPlaceholderIsp(primary.isp, localIsp) -> primary.isp
                            serverIspFallback.isNotBlank() -> serverIspFallback
                            primary != null && primary.isp.isNotBlank() -> primary.isp
                            else -> "Tidak terdeteksi"
                        }
                        if (isWireGuard) {
                            b.txtRemoteIp.text = "Remote IP: $exitIp"
                            b.txtServerIsp.text = "ISP: $exitIsp"
                        }
                        b.txtClientIp.text = "Local IP: $localIp • Exit IP: $exitIp"
                        b.txtClientIsp.text = formatLocalAndExitIsp(localIsp, exitIsp)
                        updateTunnelInfoCard(meta, localIp, exitIp)

                        val apiCode = (bestCountryCandidate?.countryCode ?: primary?.countryCode)
                            ?.trim()?.uppercase(Locale.US)
                            ?.let { normalizeCountryCode(it) }
                            ?.takeIf { it != "ZZ" }

                        val exitCode = when {
                            !isWireGuard && meta.countryCode != "ZZ" && (apiCode == null || apiCode == localCode) -> {
                                meta.countryCode
                            }
                            apiCode != null -> apiCode
                            else -> meta.countryCode
                        }

                        if (exitCode != "ZZ") {
                            bindCircularFlag(exitCode)
                            updateRouteMap(localCode, exitCode, localCode, buildRoutePinLabel(meta, exitCode), active = true)
                        }
                    } else {
                        val finalIp = primary?.ip?.ifBlank { localIp } ?: localIp
                        val finalIsp = primary?.isp?.ifBlank { localIsp } ?: localIsp
                        val detectedCode = normalizeCountryCode(primary?.countryCode ?: localCode)
                        if (detectedCode != "ZZ" && !isSystemVpnActive()) {
                            detectedLocalCountryCode = detectedCode
                            prefs.edit { putString(KEY_LAST_LOCAL_COUNTRY, detectedCode) }
                        }
                        b.txtClientIp.text = "Local IP: $finalIp"
                        b.txtClientIsp.text = "Local ISP: $finalIsp"
                        bindCircularFlag(detectedCode)
                        val pinLabel = if (isSystemVpnActive()) "VPN Lain" else "Local"
                        updateRouteMap(detectedCode, detectedCode, detectedCode, pinLabel, active = false)
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    isIpLookupRunning = false
                }
            }
        }
    }

    private fun applySwitchState(connected: Boolean) {
        val b = _binding ?: return
        b.switchConnectionIndicator.apply {
            isChecked = connected
            isClickable = false
        }
    }

    private fun normalizeCountryCode(rawCode: String?): String {
        val cleaned = rawCode.orEmpty().trim().uppercase(Locale.US)
        return when (cleaned) {
            "", "UNKNOWN", "ZZ" -> "ZZ"
            "UK" -> "GB"
            else -> cleaned.take(2)
        }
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

    companion object {
        private const val KEY_LAST_LOCAL_COUNTRY = "last_local_country_code"
    }
}