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
import android.telephony.TelephonyManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebViewClient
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
import com.vpngater.app.engine.AltTunnelVpnService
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import vn.unlimit.softether.SoftEtherTrafficSnapshot
import vn.unlimit.softether.SoftEtherVpnService
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.Locale

/**
 * Tab Status untuk memantau seluruh engine VPN:
 * - Engine native: OpenVPN (ics-openvpn), MS-SSTP (kittoku), SoftEther
 * - Engine Alt/Built-in via AltTunnelStateHub: OpenVPN-Alt TCP/UDP, SSTP-Alt, L2TP/IPsec, WireGuard
 */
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
    private var softEtherAssignedIp = ""
    private var isSstpConnected = false
    private var isAltConnected = false

    private var statusPollJob: Job? = null
    private var ipLookupJob: Job? = null

    // Cache hasil lookup IP/ISP agar refresh state berulang tidak memicu spam HTTP & UI flicker
    private var lastIpLookupKey: String? = null
    private var lastIpLookupSucceeded = false
    private var lastIpLookupAtMs = 0L
    private var cachedClientIpLine: String? = null
    private var cachedClientIspLine: String? = null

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

    private val softEtherStateListener = object : SoftEtherVpnService.StateListener {
        override fun onSoftEtherStateChanged(state: String, assignedIp: String) {
            if (!isAdded || _binding == null) return
            when (state) {
                SoftEtherVpnService.STATE_CONNECTED -> {
                    isSoftEtherConnected = true
                    softEtherAssignedIp = assignedIp
                    updateConnectedUi("CONNECTED • SoftEther", assignedIp)
                }
                SoftEtherVpnService.STATE_DISCONNECTED,
                SoftEtherVpnService.STATE_ERROR -> {
                    isSoftEtherConnected = false
                    softEtherAssignedIp = ""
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

    private val altTunnelStateListener = object : AltTunnelVpnService.Companion.StateListener {
        override fun onAltTunnelStateChanged(state: String, info: String) {
            if (!isAdded || _binding == null) return
            val phase = when (state) {
                AltTunnelVpnService.STATE_CONNECTING -> AltTunnelPhase.CONNECTING
                AltTunnelVpnService.STATE_CONNECTED -> AltTunnelPhase.CONNECTED
                AltTunnelVpnService.STATE_ERROR -> AltTunnelPhase.ERROR
                AltTunnelVpnService.STATE_DISCONNECTED -> AltTunnelPhase.DISCONNECTED
                else -> return
            }
            AltTunnelStateHub.onServiceState(phase, info, AltTunnelVpnService.isRunning)
        }
    }

    private val altHubStateListener = object : AltTunnelStateHub.StateListener {
        override fun onAltHubStateChanged(snapshot: AltTunnelSnapshot) {
            if (!isAdded || _binding == null) return
            isAltConnected = snapshot.isConnected
            refreshConnectionSummary()
        }
    }

    private val altHubTrafficListener = object : AltTunnelStateHub.TrafficListener {
        override fun onAltHubTrafficUpdated(snapshot: AltTrafficSnapshot) {
            if (!isAdded || _binding == null || !AltTunnelStateHub.currentSnapshot.isConnected) return
            updateTrafficGraph(snapshot.inBps, snapshot.outBps)
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!isAdded || _binding == null) return@OnSharedPreferenceChangeListener
        if (key == OscPrefKey.ROOT_STATE.toString() || key == OscPrefKey.HOME_CONNECTED_IP.toString()) {
            // Jangan menimpa isSstpConnected langsung dari pref; validasi lewat sysVpn di refreshConnectionSummary()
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

        binding.btnCheckIp.setOnClickListener {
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
        AltTunnelVpnService.addStateListener(altTunnelStateListener)
        AltTunnelStateHub.addStateListener(altHubStateListener)
        AltTunnelStateHub.addTrafficListener(altHubTrafficListener)
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        startStatusPollLoop()
        refreshConnectionSummary()
    }

    override fun onPause() {
        super.onPause()
        stopStatusPollLoop()
        VpnStatus.removeStateListener(this)
        VpnStatus.removeByteCountListener(this)
        SoftEtherVpnService.removeStateListener(softEtherStateListener)
        SoftEtherVpnService.removeTrafficListener(softEtherTrafficListener)
        SstpVpnService.removeTrafficListener(sstpTrafficListener)
        AltTunnelVpnService.removeStateListener(altTunnelStateListener)
        AltTunnelStateHub.removeStateListener(altHubStateListener)
        AltTunnelStateHub.removeTrafficListener(altHubTrafficListener)
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
    }

    override fun onDestroyView() {
        stopStatusPollLoop()
        ipLookupJob?.cancel()
        ipLookupJob = null
        isMapLoaded = false
        super.onDestroyView()
        _binding = null
    }

    private fun startStatusPollLoop() {
        stopStatusPollLoop()
        statusPollJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                if (isAdded && _binding != null && AltTunnelStateHub.currentSnapshot.isNegotiated) {
                    refreshConnectionSummary()
                }
                delay(600L)
            }
        }
    }

    private fun stopStatusPollLoop() {
        statusPollJob?.cancel()
        statusPollJob = null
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
            if (!isAdded || _binding == null) return@runOnUiThread
            isOpenVpnConnected = level == ConnectionStatus.LEVEL_CONNECTED
            refreshConnectionSummary()
        }
    }

    override fun setConnectedVPN(uuid: String?) = Unit

    override fun updateByteCount(`in`: Long, out: Long, diffIn: Long, diffOut: Long) {
        if (!isAdded || _binding == null || !isOpenVpnConnected) return
        val interval = OpenVPNManagement.mBytecountInterval.coerceAtLeast(1)
        requireActivity().runOnUiThread {
            if (!isAdded || _binding == null) return@runOnUiThread
            updateTrafficGraph(`in` = diffIn / interval, out = diffOut / interval)
        }
    }

    private fun updateTrafficGraph(`in`: Long, out: Long) {
        val b = _binding ?: return
        val downKbps = `in` / 1024f
        val upKbps = out / 1024f
        b.trafficGraphView.addSample(downKbps, upKbps)
        b.txtDownloadSpeed.text = String.format(Locale.US, "↓ %.1f KB/s", downKbps)
        b.txtUploadSpeed.text = String.format(Locale.US, "↑ %.1f KB/s", upKbps)
    }

    /**
     * Mengecek apakah VPN OS benar-benar aktif.
     * Fallback ke interface tun/ppp hanya diizinkan bila salah satu engine memang sedang aktif/pending
     * agar tidak memunculkan status CONNECTED palsu saat aplikasi baru dibuka ulang.
     */
    @Suppress("DEPRECATION")
    private fun isSystemVpnActive(allowTunFallback: Boolean): Boolean {
        val ctx = context ?: return false
        return try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
            val activeCaps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return true
            for (net in cm.allNetworks) {
                val caps = try {
                    cm.getNetworkCapabilities(net)
                } catch (_: Exception) {
                    null
                }
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return true
            }
            if (allowTunFallback) hasActiveTunOrPppInterface() else false
        } catch (_: Exception) {
            if (allowTunFallback) hasActiveTunOrPppInterface() else false
        }
    }

    private fun hasActiveTunOrPppInterface(): Boolean = try {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
        interfaces.toList().any { nif ->
            val name = nif.name?.lowercase(Locale.US).orEmpty()
            (name.startsWith("tun") || name.startsWith("ppp")) &&
                nif.isUp &&
                !nif.isLoopback &&
                nif.interfaceAddresses.any { it.address != null && !it.address.isLoopbackAddress }
        }
    } catch (_: Exception) {
        false
    }

    private fun refreshConnectionSummary() {
        val b = _binding ?: return
        val sstpRoot = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
        val sstpIp = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").orEmpty()
        val ovpnRaw = try {
            VpnStatus.isVPNActive()
        } catch (_: Exception) {
            false
        }

        var altSnap = AltTunnelStateHub.currentSnapshot
        val allowFallback = ovpnRaw || sstpRoot || isSoftEtherConnected || altSnap.isActiveOrPending
        val sysVpnStrict = isSystemVpnActive(allowTunFallback = false)
        val sysVpn = if (sysVpnStrict) true else if (allowFallback) hasActiveTunOrPppInterface() else false

        // Promosikan NEGOTIATED -> CONNECTED segera setelah interface VPN OS aktif
        if (altSnap.isNegotiated && sysVpn) {
            AltTunnelStateHub.promoteConnectedIfNegotiated(altSnap.sessionId)
            altSnap = AltTunnelStateHub.currentSnapshot
        }

        isAltConnected = altSnap.isConnected ||
            (altSnap.isNegotiated && sysVpn && AltTunnelVpnService.isRunning)
        // Gunakan ROOT_STATE + sysVpn (bukan HOME_CONNECTED_IP lama) agar bebas stale state
        isSstpConnected = sstpRoot && sysVpn
        isOpenVpnConnected = ovpnRaw && sysVpn

        val lastConn = dataUtil.lastVPNConnection
        when {
            isAltConnected -> updateConnectedUiForAlt(altSnap)
            isSstpConnected -> updateConnectedUi("CONNECTED • MS-SSTP", sstpIp)
            isSoftEtherConnected -> updateConnectedUi(
                "CONNECTED • SoftEther",
                softEtherAssignedIp.ifEmpty { lastConn?.ip.orEmpty() }
            )
            isOpenVpnConnected -> updateConnectedUi("CONNECTED • OpenVPN", lastConn?.ip.orEmpty())
            altSnap.isConnecting -> updateConnectingUiForAlt(altSnap)
            sysVpnStrict -> updateConnectedUi("CONNECTED • VPN", lastConn?.ip.orEmpty())
            altSnap.phase == AltTunnelPhase.ERROR -> updateErrorUiForAlt(altSnap)
            else -> {
                currentCheckIpUrl = "https://ipwho.is/"
                applySwitchState(connected = false)
                b.txtStatusBadge.apply {
                    text = "DISCONNECTED"
                    setTextColor(Color.parseColor("#94A3B8"))
                }
                bindCircularFlag("ID")
                b.txtServerHost.text = "Server: -"
                b.txtRemoteIp.text = "Remote IP: -"
                b.txtServerIsp.text = "Server ISP: -"
                b.txtPingScore.text = "Ping: - • Score: -"
                b.trafficGraphView.reset()
                b.txtDownloadSpeed.text = "↓ 0.0 KB/s"
                b.txtUploadSpeed.text = "↑ 0.0 KB/s"
                updateRouteMap("ID", "ID", "ID", "Local", active = false)
                fetchPublicIpInfo(
                    vpnActive = false,
                    lookupKey = "disconnected",
                    serverIspFallback = "",
                    updateFlagFromExitCountry = true
                )
            }
        }
    }

    private fun updateConnectedUi(badge: String, assignedIp: String) {
        val b = _binding ?: return
        val lastConn = dataUtil.lastVPNConnection
        val countryCode = normalizeCountryCode(lastConn?.countryShort)
        val serverHost = lastConn?.calculateHostName?.takeIf { it.isNotBlank() } ?: "-"
        val remoteIp = lastConn?.ip?.takeIf { it.isNotBlank() } ?: "-"
        val displayIp = assignedIp.ifEmpty { remoteIp }
        val pingText = lastConn?.pingAsString?.takeIf { it.isNotBlank() } ?: "-"
        val scoreText = lastConn?.scoreAsString?.takeIf { it.isNotBlank() } ?: "-"
        val serverIsp = lastConn?.operator?.takeIf { it.isNotBlank() } ?: "-"

        currentCheckIpUrl = "https://ipleak.net/"
        applySwitchState(connected = true)
        b.txtStatusBadge.apply {
            text = badge
            setTextColor(Color.parseColor("#34D399"))
        }
        bindCircularFlag(countryCode)

        b.txtServerHost.text = "Server: $serverHost"
        b.txtRemoteIp.text = "Remote IP: $displayIp"
        b.txtServerIsp.text = "Server ISP: $serverIsp"
        b.txtPingScore.text = "Ping: $pingText • Score: $scoreText"

        updateRouteMap("ID", countryCode, "ID", countryCode, active = true)
        fetchPublicIpInfo(
            vpnActive = true,
            lookupKey = "connected:$badge:$remoteIp:$assignedIp",
            serverIspFallback = normalizeIspLabel(lastConn?.operator),
            updateFlagFromExitCountry = false
        )
    }

    private fun updateConnectedUiForAlt(snap: AltTunnelSnapshot) {
        val b = _binding ?: return
        val label = snap.engineLabel.ifBlank { "VPN" }
        val isWg = label.contains("WireGuard", ignoreCase = true)
        val lastConn = if (!isWg) dataUtil.lastVPNConnection else null

        val rawCountry = snap.countryShort.ifBlank { lastConn?.countryShort.orEmpty() }
        val countryCode = normalizeCountryCode(rawCountry)
        val serverHost = snap.serverHost.ifBlank { lastConn?.calculateHostName.orEmpty() }.ifBlank { "-" }
        val remoteIp = snap.assignedIp
            .ifBlank { snap.serverIp }
            .ifBlank { lastConn?.ip.orEmpty() }
            .ifBlank { "-" }
        val pingText = snap.pingText.ifBlank { lastConn?.pingAsString.orEmpty() }.ifBlank { "-" }
        val scoreText = snap.scoreText.ifBlank { lastConn?.scoreAsString.orEmpty() }.ifBlank { "-" }
        val serverIsp = snap.operatorText.ifBlank { lastConn?.operator.orEmpty() }.ifBlank { "-" }

        currentCheckIpUrl = "https://ipleak.net/"
        applySwitchState(connected = true)
        b.txtStatusBadge.apply {
            text = "CONNECTED • $label"
            setTextColor(Color.parseColor("#34D399"))
        }
        bindCircularFlag(countryCode)

        b.txtServerHost.text = "Server: $serverHost"
        b.txtRemoteIp.text = "Remote IP: $remoteIp"
        b.txtServerIsp.text = "Server ISP: $serverIsp"
        b.txtPingScore.text = "Ping: $pingText • Score: $scoreText"

        updateRouteMap("ID", countryCode, "ID", countryCode, active = true)
        fetchPublicIpInfo(
            vpnActive = true,
            lookupKey = "connected:alt:${snap.sessionId}:$label:$remoteIp",
            serverIspFallback = normalizeIspLabel(serverIsp.takeIf { it != "-" }),
            updateFlagFromExitCountry = rawCountry.isBlank()
        )
    }

    private fun updateConnectingUiForAlt(snap: AltTunnelSnapshot) {
        val b = _binding ?: return
        val label = snap.engineLabel.ifBlank { "VPN" }
        val isWg = label.contains("WireGuard", ignoreCase = true)
        val lastConn = if (!isWg) dataUtil.lastVPNConnection else null

        val countryCode = normalizeCountryCode(snap.countryShort.ifBlank { lastConn?.countryShort.orEmpty() })
        val serverHost = snap.serverHost.ifBlank { lastConn?.calculateHostName.orEmpty() }.ifBlank { "-" }
        val remoteIp = snap.serverIp.ifBlank { lastConn?.ip.orEmpty() }.ifBlank { "-" }
        val pingText = snap.pingText.ifBlank { lastConn?.pingAsString.orEmpty() }.ifBlank { "-" }
        val scoreText = snap.scoreText.ifBlank { lastConn?.scoreAsString.orEmpty() }.ifBlank { "-" }
        val detail = if (snap.isNegotiated) {
            "Membentuk interface tunnel..."
        } else {
            snap.serviceInfo.ifBlank { "Menghubungkan..." }
        }

        currentCheckIpUrl = "https://ipleak.net/"
        applySwitchState(connected = false)
        b.txtStatusBadge.apply {
            text = "CONNECTING • $label"
            setTextColor(Color.parseColor("#FBBF24"))
        }
        bindCircularFlag(countryCode)

        b.txtServerHost.text = "Server: $serverHost"
        b.txtRemoteIp.text = "Remote IP: $remoteIp"
        b.txtServerIsp.text = "Status: $detail"
        b.txtPingScore.text = "Ping: $pingText • Score: $scoreText"
        b.trafficGraphView.reset()
        b.txtDownloadSpeed.text = "↓ 0.0 KB/s"
        b.txtUploadSpeed.text = "↑ 0.0 KB/s"

        updateRouteMap("ID", countryCode, "ID", countryCode, active = false)
        fetchPublicIpInfo(
            vpnActive = false,
            lookupKey = "disconnected",
            serverIspFallback = "",
            updateFlagFromExitCountry = false
        )
    }

    private fun updateErrorUiForAlt(snap: AltTunnelSnapshot) {
        val b = _binding ?: return
        val label = snap.engineLabel.ifBlank { "VPN" }
        val reason = snap.errorMessage.ifBlank { "Koneksi terputus" }

        currentCheckIpUrl = "https://ipwho.is/"
        applySwitchState(connected = false)
        b.txtStatusBadge.apply {
            text = "FAILED • $label"
            setTextColor(Color.parseColor("#F87171"))
        }
        bindCircularFlag("ID")

        b.txtServerHost.text = "Server: ${snap.serverHost.ifBlank { "-" }}"
        b.txtRemoteIp.text = "Remote IP: ${snap.serverIp.ifBlank { "-" }}"
        b.txtServerIsp.text = "Gagal: $reason"
        b.txtPingScore.text = "Ping: - • Score: -"
        b.trafficGraphView.reset()
        b.txtDownloadSpeed.text = "↓ 0.0 KB/s"
        b.txtUploadSpeed.text = "↑ 0.0 KB/s"

        updateRouteMap("ID", "ID", "ID", "Local", active = false)
        fetchPublicIpInfo(
            vpnActive = false,
            lookupKey = "disconnected",
            serverIspFallback = "",
            updateFlagFromExitCountry = true
        )
    }

    private fun bindCircularFlag(countryCode: String) {
        if (!isAdded) return
        val b = _binding ?: return
        val flagView = b.imgFlagCircle ?: return
        val normalized = normalizeCountryCode(countryCode)
        val lower = normalized.lowercase(Locale.US)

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
        val ctx = context ?: return "Local Network"
        return try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val active = cm?.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }

            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) {
                val tm = ctx.getSystemService(TelephonyManager::class.java)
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
            val cc = json.optString("country_code", "ID").trim().ifBlank { "ID" }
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
            val cc = json.optString("country_code", "ID").trim().ifBlank { "ID" }
            if (ip.isEmpty() && isp.isEmpty()) null else IpLookupResult(ip, isp, cc, "ipapi.co")
        } catch (e: Exception) {
            AppLogger.warn("NET", "ipapi.co gagal: ${e.message}")
            null
        }
    }

    private fun queryIpApiCom(): IpLookupResult? {
        return try {
            val conn = (URL("http://ip-api.com/json/?fields=status,query,isp,org,countryCode").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 3500
                setRequestProperty("User-Agent", "VPNGATEr-Android")
            }
            val body = conn.inputStream.use { it.bufferedReader().readText() }
            conn.disconnect()
            val json = JSONObject(body)
            if (json.optString("status") != "success") return null
            val ip = json.optString("query", "").trim()
            val isp = normalizeIspLabel(
                json.optString("isp", "").ifBlank { json.optString("org", "") }
            )
            val cc = json.optString("countryCode", "ID").trim().ifBlank { "ID" }
            if (ip.isEmpty() && isp.isEmpty()) null else IpLookupResult(ip, isp, cc, "ip-api.com")
        } catch (e: Exception) {
            AppLogger.warn("NET", "ip-api.com gagal: ${e.message}")
            null
        }
    }

    private fun fetchPublicIpInfo(
        vpnActive: Boolean,
        lookupKey: String,
        serverIspFallback: String,
        updateFlagFromExitCountry: Boolean
    ) {
        if (!isAdded) return
        val bNow = _binding ?: return
        val now = System.currentTimeMillis()
        val sameKey = lookupKey == lastIpLookupKey

        if (sameKey && cachedClientIpLine != null && cachedClientIspLine != null) {
            bNow.txtClientIp.text = cachedClientIpLine
            bNow.txtClientIsp.text = cachedClientIspLine
            if (ipLookupJob?.isActive == true || lastIpLookupSucceeded || (now - lastIpLookupAtMs < 5000L)) {
                return
            }
        }

        val localIp = detectLocalIpv4()
        val localIsp = detectLocalIspFallback()

        val initialIpLine = if (vpnActive) {
            "Local IP: $localIp • Exit IP: Memeriksa..."
        } else {
            "Local IP: $localIp"
        }
        val initialIspLine = if (vpnActive) {
            formatLocalAndExitIsp(localIsp, "Memeriksa...")
        } else {
            "Local ISP: $localIsp"
        }
        bNow.txtClientIp.text = initialIpLine
        bNow.txtClientIsp.text = initialIspLine

        ipLookupJob?.cancel()
        lastIpLookupKey = lookupKey
        lastIpLookupSucceeded = false
        lastIpLookupAtMs = now
        cachedClientIpLine = initialIpLine
        cachedClientIspLine = initialIspLine

        ipLookupJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val candidates = listOfNotNull(queryIpWhoIs(), queryIpApiCo(), queryIpApiCom())
            val primary = candidates.firstOrNull { it.isp.isNotBlank() } ?: candidates.firstOrNull()

            withContext(Dispatchers.Main) {
                val b = _binding ?: return@withContext
                if (!isAdded || lastIpLookupKey != lookupKey) return@withContext

                if (vpnActive) {
                    val exitIp = primary?.ip?.ifBlank { "-" } ?: "-"
                    val exitIsp = when {
                        primary != null && !isLocalPlaceholderIsp(primary.isp, localIsp) -> primary.isp
                        serverIspFallback.isNotBlank() -> serverIspFallback
                        primary != null && primary.isp.isNotBlank() -> primary.isp
                        else -> "Tidak terdeteksi"
                    }
                    val finalIpLine = "Local IP: $localIp • Exit IP: $exitIp"
                    val finalIspLine = formatLocalAndExitIsp(localIsp, exitIsp)
                    cachedClientIpLine = finalIpLine
                    cachedClientIspLine = finalIspLine
                    b.txtClientIp.text = finalIpLine
                    b.txtClientIsp.text = finalIspLine
                    if (updateFlagFromExitCountry && primary != null && primary.countryCode.isNotBlank()) {
                        val code = normalizeCountryCode(primary.countryCode)
                        bindCircularFlag(code)
                        updateRouteMap("ID", code, "ID", code, active = true)
                    }
                } else {
                    val finalIp = primary?.ip?.ifBlank { localIp } ?: localIp
                    val finalIsp = primary?.isp?.ifBlank { localIsp } ?: localIsp
                    val code = normalizeCountryCode(primary?.countryCode ?: "ID")
                    val finalIpLine = "Local IP: $finalIp"
                    val finalIspLine = "Local ISP: $finalIsp"
                    cachedClientIpLine = finalIpLine
                    cachedClientIspLine = finalIspLine
                    b.txtClientIp.text = finalIpLine
                    b.txtClientIsp.text = finalIspLine
                    if (updateFlagFromExitCountry) {
                        bindCircularFlag(code)
                        updateRouteMap("ID", code, "ID", code, active = false)
                    }
                }
                lastIpLookupSucceeded = primary != null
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
            "", "UNKNOWN", "ZZ" -> "ID"
            "UK" -> "GB"
            else -> cleaned.take(2)
        }
    }

    private fun detectLocalIpv4(): String {
        val ctx = context ?: return "-"
        return try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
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