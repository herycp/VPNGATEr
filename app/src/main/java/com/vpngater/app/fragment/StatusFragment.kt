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
import androidx.lifecycle.lifecycleScope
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
import kotlinx.coroutines.Dispatchers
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

        binding.webviewRouteMap.apply {
            settings.javaScriptEnabled = true
            setInitialScale(0)
            webViewClient = WebViewClient()
        }

        binding.btnCheckIp.setOnClickListener {
            val checkUrl = if (isAnyVpnActive()) {
                "https://ipleak.net/"
            } else {
                "https://ipwho.is/"
            }
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(checkUrl))
            if (intent.resolveActivity(requireContext().packageManager) != null) {
                startActivity(intent)
            }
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
        val b = _binding ?: return
        val downKbps = `in` / 1024f
        val upKbps = out / 1024f
        b.trafficGraphView.addSample(downKbps, upKbps)
        b.txtDownloadSpeed.text = String.format(Locale.US, "↓ %.1f KB/s", downKbps)
        b.txtUploadSpeed.text = String.format(Locale.US, "↑ %.1f KB/s", upKbps)
    }

    private fun isAnyVpnActive(): Boolean {
        return isSstpConnected || isSoftEtherConnected || isOpenVpnConnected || isSystemVpnActive()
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
        val b = _binding ?: return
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
                b.txtStatusBadge.apply {
                    text = "DISCONNECTED"
                    setTextColor(Color.parseColor("#94A3B8"))
                }
                b.txtNetworkCircleCode.text = "ID"
                b.txtCountryFlag.text = countryCodeToFlagEmoji("ID")
                b.txtConnectedCountry.text = "Indonesia"
                b.txtServerHost.text = "Server: -"
                b.txtRemoteIp.text = "Remote IP: -"
                b.txtServerIsp.text = "ISP: -"
                b.txtPingScore.text = "Ping: - • Score: -"
                b.txtClientIp.text = "Client IP: ${detectLocalIpv4()}"
                b.txtClientIsp.text = "Client ISP: Mendeteksi..."
                b.trafficGraphView.reset()
                b.txtDownloadSpeed.text = "↓ 0.0 KB/s"
                b.txtUploadSpeed.text = "↑ 0.0 KB/s"
                loadRouteMap("ID", "ID", "ID", "Local", active = false)
                fetchPublicIpInfo()
            }
        }
    }

    private fun updateConnectedUi(badge: String, assignedIp: String) {
        val b = _binding ?: return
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
        b.txtStatusBadge.apply {
            text = badge
            setTextColor(Color.parseColor("#34D399"))
        }
        b.txtNetworkCircleCode.text = countryCode
        b.txtCountryFlag.text = countryCodeToFlagEmoji(countryCode)
        b.txtConnectedCountry.text = country

        b.txtServerHost.text = "Server: $serverHost"
        b.txtRemoteIp.text = "Remote IP: $displayIp"
        b.txtServerIsp.text = "ISP: $ispText"
        b.txtPingScore.text = "Ping: $pingText • Score: $scoreText"
        b.txtClientIp.text = "Client IP: ${detectLocalIpv4()}"
        b.txtClientIsp.text = "Client ISP: Memeriksa..."

        currentMapQuery = "$country $remoteIp".trim()
        loadRouteMap("ID", countryCode, "ID", countryCode, active = true)
        fetchPublicIpInfo()
    }

    private fun fetchPublicIpInfo() {
        if (!isAdded) return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val fallbackIp = detectLocalIpv4()
            var publicIp = fallbackIp
            var ispName = "Active Network"
            var countryCode = "ID"

            try {
                val url = URL("https://ipwho.is/")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 4000
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                if (json.optBoolean("success", false)) {
                    publicIp = json.optString("ip", fallbackIp).ifBlank { fallbackIp }
                    val connObj = json.optJSONObject("connection")
                    val isp = connObj?.optString("isp").orEmpty()
                    val org = connObj?.optString("org").orEmpty()
                    ispName = isp.ifBlank { org }.ifBlank { "Active Network" }
                    countryCode = json.optString("country_code", "ID").ifBlank { "ID" }
                }
            } catch (_: Exception) {
                // Pertahankan fallback lokal
            }

            withContext(Dispatchers.Main) {
                val b = _binding ?: return@withContext
                b.txtClientIp.text = "Client IP: $publicIp"
                b.txtClientIsp.text = "Client ISP: $ispName"

                if (!isAnyVpnActive()) {
                    val code = normalizeCountryCode(countryCode)
                    b.txtNetworkCircleCode.text = code
                    b.txtCountryFlag.text = countryCodeToFlagEmoji(code)
                    b.txtConnectedCountry.text = Locale("", code).displayCountry.ifBlank { "Indonesia" }
                    loadRouteMap("ID", code, "ID", code, active = false)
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
            "", "UNKNOWN", "ZZ" -> "ID"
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
        val raw = when (normalizeCountryCode(code)) {
            "ID" -> 735f to 198f
            "JP" -> 825f to 124f
            "KR" -> 795f to 128f
            "SG" -> 720f to 184f
            "TW" -> 778f to 148f
            "TH" -> 725f to 160f
            "VN" -> 748f to 162f
            "US" -> 210f to 126f
            "CA" -> 200f to 88f
            "GB" -> 476f to 96f
            "DE" -> 508f to 104f
            "FR" -> 490f to 112f
            "NL" -> 496f to 98f
            "AU" -> 810f to 248f
            "BR" -> 320f to 224f
            else -> 610f to 140f
        }
        return raw.first.coerceIn(90f, 870f) to raw.second.coerceIn(70f, 260f)
    }

    private fun loadRouteMap(
        clientCode: String,
        serverCode: String,
        clientLabel: String,
        serverLabel: String,
        active: Boolean
    ) {
        val (x1, y1) = coordsForCode(clientCode)
        val (x2, y2) = coordsForCode(serverCode)
        val ctrlX = (x1 + x2) / 2f
        val ctrlY = (minOf(y1, y2) - 48f).coerceAtLeast(36f)
        val arcStroke = if (active) "#22D3EE" else "#475569"
        val pinColor = if (active) "#10B981" else "#64748B"

        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <style>
                html, body { margin:0; padding:0; width:100%; height:100%; background:#0B121D; overflow:hidden; }
                svg { width:100%; height:100%; display:block; }
                .land { fill:#1E293B; stroke:#334155; stroke-width:1.4; }
                .arc { fill:none; stroke:$arcStroke; stroke-width:3.2; stroke-dasharray:7 5; }
                .pin-ring { fill:none; stroke:$pinColor; stroke-width:2.5; }
                .pin-core { fill:#22D3EE; }
                .tag { fill:#0F172A; stroke:#38BDF8; stroke-width:1.2; rx:6; }
                .tag-text { fill:#F8FAFC; font-family:sans-serif; font-size:13px; font-weight:700; }
              </style>
            </head>
            <body>
              <svg viewBox="0 0 960 320" preserveAspectRatio="xMidYMid meet">
                <path class="land" d="M95,62 L265,48 L315,96 L275,144 L218,164 L150,136 Z" />
                <path class="land" d="M278,170 L360,174 L412,218 L355,280 L308,266 L294,210 Z" />
                <path class="land" d="M462,56 L568,52 L600,106 L538,132 L470,114 Z" />
                <path class="land" d="M474,140 L570,142 L620,194 L578,264 L512,256 L484,194 Z" />
                <path class="land" d="M608,62 L826,56 L915,104 L880,168 L792,182 L724,196 L645,158 Z" />
                <path class="land" d="M726,184 L820,188 L832,214 L736,210 Z" />
                <path class="land" d="M774,220 L880,218 L902,268 L808,280 L772,250 Z" />

                <path class="arc" d="M $x1 $y1 Q $ctrlX $ctrlY $x2 $y2" />

                <circle class="pin-ring" cx="$x1" cy="$y1" r="11" />
                <circle class="pin-core" cx="$x1" cy="$y1" r="5" />
                <rect class="tag" x="${x1 - 28}" y="${y1 + 14}" width="56" height="24" />
                <text class="tag-text" x="$x1" y="${y1 + 31}" text-anchor="middle">$clientLabel</text>

                <circle class="pin-ring" cx="$x2" cy="$y2" r="12" />
                <circle class="pin-core" cx="$x2" cy="$y2" r="5.5" />
                <rect class="tag" x="${x2 - 36}" y="${y2 - 38}" width="72" height="24" />
                <text class="tag-text" x="$x2" y="${y2 - 21}" text-anchor="middle">$serverLabel</text>
              </svg>
            </body>
            </html>
        """.trimIndent()
        _binding?.webviewRouteMap?.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }
}