package com.vpngater.app.fragment

import android.annotation.SuppressLint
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
import android.telephony.TelephonyManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebViewClient
import androidx.core.content.edit
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.bumptech.glide.Glide
import com.vpngater.app.App
import com.vpngater.app.R
import com.vpngater.app.databinding.FragmentStatusBinding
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
import java.util.Locale

class StatusFragment : Fragment(), VpnStatus.StateListener, VpnStatus.ByteCountListener {

    private var _binding: FragmentStatusBinding? = null
    private val binding get() = _binding!!

    private lateinit var dataUtil: DataUtil
    private lateinit var prefs: SharedPreferences

    private var isMapLoaded = false
    private var pendingRouteArgs: RouteArgs? = null
    private var currentCheckIpUrl = "https://ipwho.is/"

    private var isOpenVpnConnected = false
    private var isSoftEtherConnected = false
    private var isSstpConnected = false
    private var softEtherAssignedIp: String = ""
    private var sessionGeneration: Long = 0L
    private var ipLookupJob: Job? = null
    private var vpnCallbackRegistered = false
    private var lastKnownSystemVpnActive = false
    private var detectedLocalCountryCode: String = ""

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

        syncSstpStateFromPrefs()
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
        registerVpnNetworkCallback()
        syncSstpStateFromPrefs()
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
        unregisterVpnNetworkCallback()
    }

    override fun onDestroyView() {
        ipLookupJob?.cancel()
        ipLookupJob = null
        isMapLoaded = false
        super.onDestroyView()
        _binding = null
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
        val b = _binding ?: return
        val downKbps = `in` / 1024f
        val upKbps = out / 1024f
        b.trafficGraphView?.addSample(downKbps, upKbps)
        b.txtDownloadSpeed?.text = String.format(Locale.US, "↓ %.1f KB/s", downKbps)
        b.txtUploadSpeed?.text = String.format(Locale.US, "↑ %.1f KB/s", upKbps)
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

    private fun isAnyVpnActive(): Boolean =
        isSystemVpnActive() || isSoftEtherConnected || isOpenVpnConnected || isSstpConnected

    private fun refreshConnectionSummary() {
        val b = _binding ?: return
        val systemVpnActive = isSystemVpnActive()
        lastKnownSystemVpnActive = systemVpnActive

        isOpenVpnConnected = try {
            VpnStatus.isVPNActive() && systemVpnActive
        } catch (_: Exception) {
            false
        }

        if (!systemVpnActive && !isSoftEtherConnected) {
            isSstpConnected = false
        }

        val sstpIp = if (isSstpConnected) {
            prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").orEmpty()
        } else {
            ""
        }

        val lastMethod = dataUtil.getStringSetting(DataUtil.LAST_CONNECT_METHOD, "").orEmpty()
        val lastConn = dataUtil.lastVPNConnection

        when {
            isSstpConnected -> updateConnectedUi("CONNECTED • MS-SSTP", sstpIp)
            isSoftEtherConnected -> updateConnectedUi("CONNECTED • SoftEther", softEtherAssignedIp.ifEmpty { lastConn?.ip.orEmpty() })
            isOpenVpnConnected -> updateConnectedUi("CONNECTED • OpenVPN", lastConn?.ip.orEmpty())
            systemVpnActive -> {
                val badge = when {
                    lastMethod.contains("wireguard", true) || lastMethod.contains("wg", true) || lastMethod.contains("warp", true) ->
                        "CONNECTED • WireGuard"
                    lastMethod.equals("l2tp", true) -> "CONNECTED • L2TP/IPsec"
                    lastMethod.equals("sstp", true) -> "CONNECTED • MS-SSTP"
                    lastMethod.equals("softether", true) -> "CONNECTED • SoftEther"
                    lastMethod.equals("openvpn", true) -> "CONNECTED • OpenVPN"
                    else -> "CONNECTED • VPN"
                }
                val isWgMode = badge.contains("WireGuard", true)
                updateConnectedUi(badge, if (isWgMode) "" else lastConn?.ip.orEmpty(), isWireGuard = isWgMode)
            }
            else -> {
                sessionGeneration++
                val localIsp = detectLocalIspFallback()
                val localCode = resolveLocalCountryCode()
                val localName = if (localCode == "ZZ") "Mendeteksi lokasi..." else Locale("", localCode).displayCountry.ifBlank { localCode }
                currentCheckIpUrl = "https://ipwho.is/"
                applySwitchState(connected = false)
                b.txtStatusBadge?.apply {
                    text = "DISCONNECTED"
                    setTextColor(Color.parseColor("#94A3B8"))
                }
                bindCircularFlag(localCode, localName)
                b.txtServerHost?.text = "Server: -"
                b.txtRemoteIp?.text = "Remote IP: -"
                b.txtServerIsp?.text = "Server ISP: -"
                b.txtPingScore?.text = "Ping: - • Score: -"
                b.txtClientIp?.text = "Local IP: ${detectLocalIpv4()}"
                b.txtClientIsp?.text = "Local ISP: $localIsp"
                b.trafficGraphView?.reset()
                b.txtDownloadSpeed?.text = "↓ 0.0 KB/s"
                b.txtUploadSpeed?.text = "↑ 0.0 KB/s"
                updateRouteMap(localCode, localCode, localCode, "Local", active = false)
                fetchPublicIpInfo(vpnActive = false, isWireGuard = false)
            }
        }
    }

    private fun updateConnectedUi(badge: String, assignedIp: String, isWireGuard: Boolean = false) {
        val b = _binding ?: return
        sessionGeneration++

        val localCode = resolveLocalCountryCode()
        val lastConn = dataUtil.lastVPNConnection
        val rawCountryCode = if (isWireGuard) "" else lastConn?.countryShort?.trim().orEmpty()
        val hasKnownServerCountry = rawCountryCode.isNotEmpty() && !rawCountryCode.equals("UNKNOWN", true)

        val country: String = when {
            isWireGuard -> "Mendeteksi lokasi exit..."
            !lastConn?.countryLong.isNullOrBlank() -> lastConn?.countryLong.orEmpty()
            hasKnownServerCountry -> Locale("", normalizeCountryCode(rawCountryCode)).displayCountry
            else -> "Mendeteksi lokasi..."
        }
        val countryCode = if (hasKnownServerCountry) normalizeCountryCode(rawCountryCode) else localCode
        val serverHost = if (isWireGuard) "WireGuard / WARP" else lastConn?.calculateHostName?.takeIf { it.isNotBlank() } ?: "-"
        val remoteIp = if (isWireGuard) "Memeriksa..." else lastConn?.ip?.takeIf { it.isNotBlank() } ?: "-"
        val displayIp = assignedIp.ifEmpty { remoteIp }
        val pingText = if (isWireGuard) "-" else lastConn?.pingAsString?.takeIf { it.isNotBlank() } ?: "-"
        val scoreText = if (isWireGuard) "-" else lastConn?.scoreAsString?.takeIf { it.isNotBlank() } ?: "-"
        val serverIsp = if (isWireGuard) "Memeriksa..." else lastConn?.operator?.takeIf { it.isNotBlank() } ?: "-"
        val localIsp = detectLocalIspFallback()

        currentCheckIpUrl = if (isWireGuard) "https://ipinfo.io/" else "https://ipleak.net/"
        applySwitchState(connected = true)
        b.txtStatusBadge?.apply {
            text = badge
            setTextColor(Color.parseColor("#34D399"))
        }
        bindCircularFlag(countryCode, country)

        b.txtServerHost?.text = "Server: $serverHost"
        b.txtRemoteIp?.text = "Remote IP: $displayIp"
        b.txtServerIsp?.text = "Server ISP: $serverIsp"
        b.txtPingScore?.text = "Ping: $pingText • Score: $scoreText"
        b.txtClientIp?.text = "Local IP: ${detectLocalIpv4()} • Exit IP: Memeriksa..."
        b.txtClientIsp?.text = formatLocalAndExitIsp(localIsp, "Memeriksa...")

        if (!isWireGuard) {
            updateRouteMap(localCode, countryCode, localCode, countryCode, active = true)
        }
        fetchPublicIpInfo(vpnActive = true, isWireGuard = isWireGuard)
    }

    private fun bindCircularFlag(countryCode: String, countryName: String) {
        val b = _binding ?: return
        val flagView = b.imgFlagCircle ?: return
        val normalized = normalizeCountryCode(countryCode)
        val lower = normalized.lowercase(Locale.US)

        b.txtConnectedCountry?.text = countryName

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

    private fun fetchPublicIpInfo(vpnActive: Boolean, isWireGuard: Boolean) {
        if (!isAdded) return
        val gen = sessionGeneration
        val localIp = detectLocalIpv4()
        val localIsp = detectLocalIspFallback()
        val localCode = resolveLocalCountryCode()
        val serverIspFallback = if (isWireGuard) "" else normalizeIspLabel(dataUtil.lastVPNConnection?.operator)

        ipLookupJob?.cancel()
        ipLookupJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val candidates = if (isWireGuard) {
                listOfNotNull(queryCloudflareTrace(), queryIpInfoIo(), queryIpWhoIs(), queryIfConfigCo())
            } else {
                listOfNotNull(queryIpWhoIs(), queryIpInfoIo(), queryIpApiCo(), queryIfConfigCo())
            }

            val bestCountryCandidate = if (isWireGuard && localCode != "ZZ") {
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
                if (gen != sessionGeneration || vpnActive != isAnyVpnActive()) return@withContext

                if (vpnActive) {
                    val exitIp = primary?.ip?.ifBlank { bestCountryCandidate?.ip.orEmpty() }
                        ?.ifBlank { "-" } ?: "-"
                    val exitIsp = when {
                        primary != null && !isLocalPlaceholderIsp(primary.isp, localIsp) -> primary.isp
                        serverIspFallback.isNotBlank() -> serverIspFallback
                        primary != null && primary.isp.isNotBlank() -> primary.isp
                        else -> "Tidak terdeteksi"
                    }
                    if (isWireGuard) {
                        b.txtRemoteIp?.text = "Remote IP: $exitIp"
                        b.txtServerIsp?.text = "Server ISP: $exitIsp"
                    }
                    b.txtClientIp?.text = "Local IP: $localIp • Exit IP: $exitIp"
                    b.txtClientIsp?.text = formatLocalAndExitIsp(localIsp, exitIsp)

                    val apiCode = (bestCountryCandidate?.countryCode ?: primary?.countryCode)
                        ?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotBlank() }
                    val serverCode = dataUtil.lastVPNConnection?.countryShort?.trim()?.uppercase(Locale.US)
                        ?.takeIf { it.isNotBlank() && !it.equals("UNKNOWN", true) }

                    if (isWireGuard) {
                        if (apiCode != null) {
                            val exitCode = normalizeCountryCode(apiCode)
                            val exitName = Locale("", exitCode).displayCountry.ifBlank { exitCode }
                            bindCircularFlag(exitCode, exitName)
                            updateRouteMap(localCode, exitCode, localCode, exitCode, active = true)
                        }
                    } else if (serverCode == null && apiCode != null && apiCode != localCode) {
                        val exitCode = normalizeCountryCode(apiCode)
                        val exitName = Locale("", exitCode).displayCountry.ifBlank { exitCode }
                        bindCircularFlag(exitCode, exitName)
                        updateRouteMap(localCode, exitCode, localCode, exitCode, active = true)
                    }
                } else {
                    val finalIp = primary?.ip?.ifBlank { localIp } ?: localIp
                    val finalIsp = primary?.isp?.ifBlank { localIsp } ?: localIsp
                    val detectedCode = normalizeCountryCode(primary?.countryCode ?: localCode)
                    if (detectedCode != "ZZ") {
                        detectedLocalCountryCode = detectedCode
                        prefs.edit { putString(KEY_LAST_LOCAL_COUNTRY, detectedCode) }
                    }
                    val displayName = if (detectedCode == "ZZ") "Unknown" else Locale("", detectedCode).displayCountry.ifBlank { detectedCode }
                    b.txtClientIp?.text = "Local IP: $finalIp"
                    b.txtClientIsp?.text = "Local ISP: $finalIsp"
                    bindCircularFlag(detectedCode, displayName)
                    updateRouteMap(detectedCode, detectedCode, detectedCode, "Local", active = false)
                }
            }
        }
    }

    private fun applySwitchState(connected: Boolean) {
        val b = _binding ?: return
        b.switchConnectionIndicator?.apply {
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