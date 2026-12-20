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
            isSstpConnected -> {
                updateConnectedUi("CONNECTED • MS-SSTP", sstpIp)
            }
            isSoftEtherConnected -> {
                updateConnectedUi("CONNECTED • SoftEther", lastConn?.ip.orEmpty())
            }
            isOpenVpnConnected -> {
                updateConnectedUi("CONNECTED • OpenVPN", lastConn?.ip.orEmpty())
            }
            isSystemVpnActive() -> {
                updateConnectedUi("CONNECTED • VPN", lastConn?.ip.orEmpty())
            }
            else -> {
                applySwitchState(connected = false)
                currentBinding.txtStatusBadge?.apply {
                    text = "DISCONNECTED"
                    setTextColor(Color.parseColor("#94A3B8"))
                }
                currentBinding.txtConnectedCountry?.text = "Not Connected"
                currentBinding.imgCountryFlag?.setImageDrawable(null)
                currentBinding.txtServerDetail?.text = "Server: -\nRemote IP: -\nISP: -\nPing: - • Score: -"
                currentBinding.txtClientInfo?.text = "Client IP: ${detectLocalIpv4()}\nClient ISP: Local Network"
                currentBinding.trafficGraphView?.reset()
                currentBinding.txtDownloadSpeed?.text = "↓ 0.0 KB/s"
                currentBinding.txtUploadSpeed?.text = "↑ 0.0 KB/s"
                loadRouteMap("ID", "WORLD", "Indonesia", "World", active = false)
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
        currentBinding.txtConnectedCountry?.text = country
        bindCountryFlag(countryCode)

        currentBinding.txtServerDetail?.text =
            "Server: $serverHost\nRemote IP: $displayIp\nISP: $ispText\nPing: $pingText • Score: $scoreText"
        currentBinding.txtClientInfo?.text =
            "Client IP: ${detectLocalIpv4()}\nClient ISP: Active Network"

        currentMapQuery = "$country $remoteIp".trim()
        loadRouteMap("ID", countryCode, "ID", country, active = true)
    }

    private fun applySwitchState(connected: Boolean) {
        val currentBinding = _binding ?: return
        currentBinding.switchConnectionIndicator?.apply {
            isChecked = connected
            isClickable = false
        }
        currentBinding.txtConnectionStateLabel?.apply {
            text = if (connected) "Active" else "Off"
            setTextColor(
                if (connected) Color.parseColor("#34D399") else Color.parseColor("#94A3B8")
            )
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

    private fun bindCountryFlag(countryCode: String) {
        val currentBinding = _binding ?: return
        val flagView = currentBinding.imgCountryFlag ?: return

        // Jika Anda memiliki drawable bendera berformat flag_<cc> (mis. flag_jp), pakai otomatis;
        // jika tidak ada, fallback ke null agar tidak memicu error resource.
        val resName = "flag_${countryCode.lowercase(Locale.US)}"
        val resId = resources.getIdentifier(resName, "drawable", requireContext().packageName)
        if (resId != 0) {
            flagView.setImageResource(resId)
            flagView.contentDescription = countryCodeToFlagEmoji(countryCode)
        } else {
            flagView.setImageDrawable(null)
            flagView.contentDescription = countryCodeToFlagEmoji(countryCode)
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
            "ID" -> 765f to 175f
            "JP" -> 845f to 112f
            "KR" -> 818f to 115f
            "SG" -> 755f to 164f
            "TW" -> 804f to 132f
            "TH" -> 758f to 142f
            "VN" -> 776f to 142f
            "US" -> 215f to 108f
            "CA" -> 205f to 74f
            "GB" -> 482f to 78f
            "DE" -> 514f to 84f
            "FR" -> 496f to 92f
            "NL" -> 502f to 80f
            "AU" -> 835f to 218f
            "BR" -> 325f to 198f
            else -> 640f to 120f
        }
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
        val ctrlY = minOf(y1, y2) - 48f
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
                .land { fill:#1E293B; stroke:#334155; stroke-width:1.2; }
                .arc { fill:none; stroke:$arcStroke; stroke-width:3.2; stroke-dasharray:7 5; }
                .pin-ring { fill:none; stroke:$pinColor; stroke-width:2.5; }
                .pin-core { fill:#22D3EE; }
                .tag { fill:#0F172A; stroke:#38BDF8; stroke-width:1; rx:5; }
                .tag-text { fill:#F8FAFC; font-family:sans-serif; font-size:12px; font-weight:700; }
              </style>
            </head>
            <body>
              <svg viewBox="0 0 1000 280" preserveAspectRatio="xMidYMid slice">
                <path class="land" d="M95,55 L260,42 L310,85 L270,130 L215,148 L150,122 Z" />
                <path class="land" d="M275,152 L355,156 L405,198 L350,256 L305,244 L292,190 Z" />
                <path class="land" d="M465,48 L565,44 L595,95 L535,118 L472,102 Z" />
                <path class="land" d="M475,124 L568,126 L615,175 L575,242 L512,235 L485,176 Z" />
                <path class="land" d="M605,54 L820,48 L915,92 L880,152 L795,165 L730,178 L645,142 Z" />
                <path class="land" d="M735,164 L825,168 L836,192 L744,188 Z" />
                <path class="land" d="M785,198 L885,196 L905,242 L815,254 L782,226 Z" />

                <path class="arc" d="M $x1 $y1 Q $ctrlX $ctrlY $x2 $y2" />

                <circle class="pin-ring" cx="$x1" cy="$y1" r="11" />
                <circle class="pin-core" cx="$x1" cy="$y1" r="5" />
                <rect class="tag" x="${x1 - 24}" y="${y1 + 14}" width="48" height="22" />
                <text class="tag-text" x="$x1" y="${y1 + 29}" text-anchor="middle">$clientLabel</text>

                <circle class="pin-ring" cx="$x2" cy="$y2" r="12" />
                <circle class="pin-core" cx="$x2" cy="$y2" r="5.5" />
                <rect class="tag" x="${x2 - 42}" y="${y2 - 34}" width="84" height="22" />
                <text class="tag-text" x="$x2" y="${y2 - 19}" text-anchor="middle">$serverLabel</text>
              </svg>
            </body>
            </html>
        """.trimIndent()
        _binding?.webviewRouteMap?.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }
}