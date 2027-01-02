package com.vpngater.app.fragment

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.vpngater.app.App
import com.vpngater.app.BuildConfig
import com.vpngater.app.R
import com.vpngater.app.activities.DetailActivity
import com.vpngater.app.activities.MainActivity
import com.vpngater.app.databinding.FragmentHomeBinding
import com.vpngater.app.dialog.ServerListBottomSheetDialog
import com.vpngater.app.dialog.TunnelFeatureDialogs
import com.vpngater.app.engine.AltEngineConfig
import com.vpngater.app.engine.AltTunnelOptions
import com.vpngater.app.engine.AltTunnelPhase
import com.vpngater.app.engine.AltTunnelSnapshot
import com.vpngater.app.engine.AltTunnelStateHub
import com.vpngater.app.engine.AltTunnelVpnService
import com.vpngater.app.engine.CloudflareMode
import com.vpngater.app.engine.ConnectionModeSync
import com.vpngater.app.engine.EnginePrefs
import com.vpngater.app.engine.FreeProxyRepository
import com.vpngater.app.engine.IpTunnel
import com.vpngater.app.engine.OpenVpnEngineType
import com.vpngater.app.engine.ProxyProtocol
import com.vpngater.app.engine.ProxyServerEngine
import com.vpngater.app.engine.ProxyTunnelConnector
import com.vpngater.app.engine.SocketDialer
import com.vpngater.app.engine.SocketProtector
import com.vpngater.app.engine.SstpEngineType
import com.vpngater.app.engine.TunnelDialer
import com.vpngater.app.engine.TunnelDns
import com.vpngater.app.engine.TunnelNetStack
import com.vpngater.app.engine.TunnelWatchdogService
import com.vpngater.app.engine.VpnEngineRouter
import com.vpngater.app.engine.VpnLogger
import com.vpngater.app.engine.WgChainPrefs
import com.vpngater.app.engine.WgProfile
import com.vpngater.app.engine.WgPublicListFetcher
import com.vpngater.app.engine.WireGuardChainManager
import com.vpngater.app.engine.WireGuardMenuDialogs
import com.vpngater.app.engine.WireGuardServerEntry
import com.vpngater.app.engine.WireGuardStore
import com.vpngater.app.models.AppFilterProfile
import com.vpngater.app.models.FilterMode
import com.vpngater.app.models.HostFilterProfile
import com.vpngater.app.models.IpRoutingMode
import com.vpngater.app.models.ResolvedTunnelRules
import com.vpngater.app.models.VPNGateConnection
import com.vpngater.app.models.VPNGateConnectionList
import com.vpngater.app.provider.BaseProvider
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.DataUtil
import com.vpngater.app.utils.ExcludeAppsManager
import com.vpngater.app.utils.TunnelConfigApplicator
import com.vpngater.app.utils.TunnelConfigPrefs
import de.blinkt.openvpn.core.ConfigParser
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.IOpenVPNServiceInternal
import de.blinkt.openvpn.core.OpenVPNService
import de.blinkt.openvpn.core.ProfileManager
import de.blinkt.openvpn.core.VPNLaunchHelper
import de.blinkt.openvpn.core.VpnStatus
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.service.SstpVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import vn.unlimit.softether.SoftEtherVpnService
import vn.unlimit.softether.model.ConnectionConfig
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

class HomeFragment : Fragment(), VpnStatus.StateListener, ConnectionModeSync.Listener {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private lateinit var dataUtil: DataUtil
    private lateinit var prefs: SharedPreferences
    private lateinit var excludeAppsManager: ExcludeAppsManager

    private var selectedServer: VPNGateConnection? = null
    private var selectedWgServer: WireGuardServerEntry? = null
    private var selectedProtocol: DashboardProtocol = DashboardProtocol.OPENVPN_TCP
    private var openVpnService: IOpenVPNServiceInternal? = null
    private var pendingConnectProtocol: DashboardProtocol? = null

    private var isUpdatingUi = false
    private var isConnecting = false
    private var isRulesExpanded = false
    private var isCatRoutingExpanded = true
    private var isCatFilterExpanded = true
    private var isCatDnsExpanded = true
    private var connectTimeoutJob: Job? = null
    private var statusPollJob: Job? = null

    private var userWantsConnected = false
    private var wasSessionConnected = false
    private var isNativeOvpnChained = false
    private var foregroundRetryAttempt = 0
    private var autoRetryJob: Job? = null
    private var isReconnectReceiverRegistered = false

    private var isOpenVpnConnected = false
    private var isSoftEtherConnected = false
    private var isSstpConnected = false
    private var isL2tpConnected = false
    private var isWgConnected = false
    private var isAltConnected = false

    @Volatile
    private var isLocalProxyRunning = false

    @Volatile
    private var localProxyServer: ProxyServerEngine? = null

    @Volatile
    private var localProxyTunnel: IpTunnel? = null

    @Volatile
    private var localNetStack: TunnelNetStack? = null
    private var localProxyEndpoint: String = ""
    private var statusDetailMessage: String = "Siap terhubung"

    private val activeVpnNetworks = mutableSetOf<Network>()
    private var isVpnCallbackRegistered = false

    @Volatile
    private var activeCustomTunnel: IpTunnel? = null

    private var pingJob: Job? = null

    private var appProfilesCache: List<AppFilterProfile> = emptyList()
    private var hostProfilesCache: List<HostFilterProfile> = emptyList()
    private var activeFilterKeyword: String = ""

    enum class DashboardProtocol(val label: String) {
        OPENVPN_TCP("OpenVPN TCP"),
        OPENVPN_UDP("OpenVPN UDP"),
        SOFTETHER_TCP("SoftEther TCP"),
        SOFTETHER_UDP("SoftEther UDP"),
        MS_SSTP("MS-SSTP"),
        L2TP("L2TP/IPsec"),
        WIREGUARD("WireGuard / WARP"),
        PROXY_TO_VPN("Proxy to VPN")
    }

    private fun createEngineLogger(tag: String): VpnLogger = object : VpnLogger {
        override fun log(level: Char, msg: String) {
            when (level) {
                'E' -> AppLogger.error(tag, msg)
                'W' -> AppLogger.warn(tag, msg)
                else -> AppLogger.info(tag, msg)
            }
        }
    }

    private fun syncWatchdog(start: Boolean) {
        val ctx = context ?: return
        try {
            val bgOn = EnginePrefs.isRunOnBackground(ctx)
            val retryOn = EnginePrefs.isAutoRetryEnabled(ctx)
            if (start && (bgOn || retryOn)) {
                val i = Intent(ctx, TunnelWatchdogService::class.java).apply {
                    action = TunnelWatchdogService.ACTION_START
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
            } else if (!start) {
                TunnelWatchdogService.stop(ctx)
            }
        } catch (_: Exception) {
        }
    }

    private fun resetWatchdogRetryCounter() {
        val ctx = context ?: return
        try {
            val i = Intent(ctx, TunnelWatchdogService::class.java).apply {
                action = TunnelWatchdogService.ACTION_RESET_RETRY
            }
            ctx.startService(i)
        } catch (_: Exception) {
        }
    }

    private fun markSessionConnected() {
        wasSessionConnected = true
        foregroundRetryAttempt = 0
        autoRetryJob?.cancel()
        syncWatchdog(true)
        resetWatchdogRetryCounter()
    }

    private fun scheduleReconnectAfterDrop(reason: String) {
        val ctx = context ?: return
        if (!userWantsConnected || !wasSessionConnected) return
        if (!EnginePrefs.isAutoRetryEnabled(ctx)) return
        if (isTunnelFullyConnected() || isConnecting) return

        val maxRetry = EnginePrefs.getAutoRetryMax(ctx).coerceAtLeast(1)
        if (foregroundRetryAttempt >= maxRetry) {
            statusDetailMessage = "Reconnect berhenti (batas $maxRetry× tercapai)"
            AppLogger.warn("AutoReconnect", statusDetailMessage)
            refreshHeroState()
            return
        }

        autoRetryJob?.cancel()
        val baseMs = EnginePrefs.getAutoRetryBaseMs(ctx).coerceAtLeast(1500L)
        val waitMs = (baseMs * (1L shl foregroundRetryAttempt.coerceAtMost(4))).coerceAtMost(60_000L)
        foregroundRetryAttempt++

        statusDetailMessage = "Putus ($reason) • reconnect #$foregroundRetryAttempt/$maxRetry dalam ${waitMs / 1000}s..."
        AppLogger.warn("AutoReconnect", statusDetailMessage)
        refreshHeroState()

        autoRetryJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(waitMs)
            if (!isAdded || _binding == null) return@launch
            if (!userWantsConnected || !wasSessionConnected || isTunnelFullyConnected() || isConnecting) return@launch
            AppLogger.info("AutoReconnect", "Menyambungkan ulang otomatis #$foregroundRetryAttempt ke ${selectedProtocol.label}")
            prepareAndConnect(selectedProtocol)
        }
    }

    private val watchdogReconnectReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != TunnelWatchdogService.ACTION_REQUEST_RECONNECT) return
            if (!isAdded || _binding == null) return
            val reason = intent.getStringExtra(TunnelWatchdogService.EXTRA_REASON).orEmpty().ifBlank { "Watchdog" }
            if (!userWantsConnected || !wasSessionConnected) return
            if (isTunnelFullyConnected() || isConnecting) return
            statusDetailMessage = "Watchdog reconnect ($reason)..."
            refreshHeroState()
            prepareAndConnect(selectedProtocol)
        }
    }

    private fun registerReconnectReceiver() {
        if (isReconnectReceiverRegistered) return
        val ctx = context ?: return
        try {
            val filter = IntentFilter(TunnelWatchdogService.ACTION_REQUEST_RECONNECT)
            ContextCompat.registerReceiver(ctx, watchdogReconnectReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            isReconnectReceiverRegistered = true
        } catch (_: Exception) {
            isReconnectReceiverRegistered = false
        }
    }

    private fun unregisterReconnectReceiver() {
        if (!isReconnectReceiverRegistered) return
        val ctx = context ?: return
        try {
            ctx.unregisterReceiver(watchdogReconnectReceiver)
        } catch (_: Exception) {
        } finally {
            isReconnectReceiverRegistered = false
        }
    }

    private fun isUpstreamProxyConfigured(): Boolean {
        val ctx = context ?: return false
        return EnginePrefs.isUpstreamProxyEnabled(ctx) &&
            EnginePrefs.getUpstreamProxyHost(ctx).isNotBlank() &&
            EnginePrefs.getUpstreamProxyPort(ctx) > 0
    }

    private fun isLocalProxyModeEnabled(): Boolean {
        val ctx = context ?: return false
        return EnginePrefs.isProxyModeEnabled(ctx)
    }

    private fun isLoopbackHost(host: String): Boolean {
        val h = host.trim().lowercase()
        return h == "127.0.0.1" || h == "localhost" || h == "::1" || h == "[::1]"
    }

    private fun isLocalPortListening(host: String, port: Int, timeoutMs: Int = 600): Boolean {
        return try {
            Socket().use { s -> s.connect(InetSocketAddress(host.trim(), port), timeoutMs) }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun isProxySupportedForProtocol(protocol: DashboardProtocol): Boolean {
        return protocol != DashboardProtocol.WIREGUARD
    }

    private fun injectHttpProxyIntoOvpn(rawOvpn: String, host: String, port: Int, user: String, pass: String): String {
        val sanitized = rawOvpn.lines()
            .filterNot { line ->
                val t = line.trim().lowercase()
                t.startsWith("http-proxy ") ||
                    t.startsWith("http-proxy-retry") ||
                    t.startsWith("http-proxy-option ")
            }
            .joinToString("\n")

        val proxyDirectives = buildString {
            appendLine()
            appendLine("# --- Injected by VPNGATEr Run-on-Proxy ---")
            if (user.isNotBlank()) appendLine("http-proxy $host $port stdin") else appendLine("http-proxy $host $port")
            appendLine("http-proxy-retry")
            appendLine("http-proxy-option VERSION 1.1")
        }
        return sanitized + proxyDirectives
    }

    private val openVpnConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            openVpnService = IOpenVPNServiceInternal.Stub.asInterface(service)
        }
        override fun onServiceDisconnected(name: ComponentName) { openVpnService = null }
    }

    private val vpnNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(activeVpnNetworks) { activeVpnNetworks.add(network) }
            activity?.runOnUiThread { if (isAdded && _binding != null) refreshHeroState() }
        }
        override fun onLost(network: Network) {
            synchronized(activeVpnNetworks) { activeVpnNetworks.remove(network) }
            activity?.runOnUiThread {
                if (isAdded && _binding != null) {
                    refreshHeroState()
                    if (userWantsConnected && wasSessionConnected && !isTunnelFullyConnected() && !isConnecting) {
                        scheduleReconnectAfterDrop("Tunnel terputus")
                    }
                }
            }
        }
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            synchronized(activeVpnNetworks) {
                if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) activeVpnNetworks.add(network)
                else activeVpnNetworks.remove(network)
            }
            activity?.runOnUiThread { if (isAdded && _binding != null) refreshHeroState() }
        }
    }

    private val vpnPermissionLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == AppCompatActivity.RESULT_OK) {
                executeProtocolConnect(pendingConnectProtocol ?: selectedProtocol)
            } else {
                userWantsConnected = false
                wasSessionConnected = false
                resetConnectingState("Izin VPN ditolak oleh pengguna")
            }
        }

    private val notifPermissionLauncher: ActivityResultLauncher<String> =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            prepareAndConnect(pendingConnectProtocol ?: selectedProtocol)
        }

    private val softEtherStateListener = object : SoftEtherVpnService.StateListener {
        override fun onSoftEtherStateChanged(state: String, assignedIp: String) {
            if (!isAdded || _binding == null) return
            activity?.runOnUiThread {
                when (state) {
                    SoftEtherVpnService.STATE_CONNECTING -> { isConnecting = true; isSoftEtherConnected = false; statusDetailMessage = "Menghubungkan ke server SoftEther..." }
                    SoftEtherVpnService.STATE_TLS_HANDSHAKE -> { isConnecting = true; isSoftEtherConnected = false; statusDetailMessage = "TLS Handshake..." }
                    SoftEtherVpnService.STATE_PROTOCOL_HANDSHAKE -> { isConnecting = true; isSoftEtherConnected = false; statusDetailMessage = "Protocol Handshake..." }
                    SoftEtherVpnService.STATE_AUTHENTICATING -> { isConnecting = true; isSoftEtherConnected = false; statusDetailMessage = "Autentikasi ke Virtual Hub..." }
                    SoftEtherVpnService.STATE_SESSION_SETUP -> { isConnecting = true; isSoftEtherConnected = false; statusDetailMessage = "Membentuk sesi & tunnel VPN..." }
                    SoftEtherVpnService.STATE_CONNECTED -> {
                        isSoftEtherConnected = true; connectTimeoutJob?.cancel(); isConnecting = false
                        markSessionConnected()
                        statusDetailMessage = if (assignedIp.isNotBlank()) "Terhubung • IP: $assignedIp" else "Terhubung melalui SoftEther"
                    }
                    SoftEtherVpnService.STATE_DISCONNECTED -> {
                        isSoftEtherConnected = false
                        if (!isTunnelFullyConnected()) {
                            isConnecting = false
                            if (userWantsConnected && wasSessionConnected) scheduleReconnectAfterDrop("SoftEther terputus")
                            else { syncWatchdog(false); statusDetailMessage = "Siap terhubung" }
                        }
                    }
                    SoftEtherVpnService.STATE_ERROR -> {
                        isSoftEtherConnected = false; isConnecting = false; connectTimeoutJob?.cancel()
                        if (userWantsConnected && wasSessionConnected) scheduleReconnectAfterDrop("Error SoftEther")
                        else { userWantsConnected = false; syncWatchdog(false); statusDetailMessage = "Gagal terhubung ke SoftEther" }
                    }
                }
                refreshHeroState()
            }
        }
    }

    private val sstpPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!isAdded || _binding == null) return@OnSharedPreferenceChangeListener
        if (key == OscPrefKey.ROOT_STATE.toString() || key == OscPrefKey.HOME_CONNECTED_IP.toString()) {
            val rootState = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
            val ip = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").orEmpty()
            val tunnelUp = isSystemVpnActive(allowTunFallback = rootState || isConnecting)
            if (rootState && !tunnelUp) {
                isConnecting = true; isSstpConnected = false; statusDetailMessage = "Menunggu tunnel MS-SSTP terbentuk..."
            } else if (rootState && tunnelUp) {
                connectTimeoutJob?.cancel(); isConnecting = false; isSstpConnected = true
                markSessionConnected()
                statusDetailMessage = if (ip.isNotBlank()) "Terhubung • IP: $ip" else "Terhubung melalui MS-SSTP"
            } else {
                isSstpConnected = false
                if (!isSoftEtherConnected && !isOpenVpnConnected && !isL2tpConnected && !isWgConnected && !isAltConnected && !isLocalProxyRunning) {
                    isConnecting = false
                    if (userWantsConnected && wasSessionConnected) scheduleReconnectAfterDrop("MS-SSTP terputus")
                    else { syncWatchdog(false); statusDetailMessage = "Siap terhubung" }
                }
            }
            refreshHeroState()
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
            if (phase == AltTunnelPhase.CONNECTED) markSessionConnected()
            else if (phase == AltTunnelPhase.DISCONNECTED && !isOpenVpnConnected && !isSoftEtherConnected && !isSstpConnected && !isLocalProxyRunning) {
                if (!userWantsConnected || !wasSessionConnected) syncWatchdog(false)
            }
        }
    }

    private val altHubStateListener = object : AltTunnelStateHub.StateListener {
        override fun onAltHubStateChanged(snapshot: AltTunnelSnapshot) {
            if (!isAdded || _binding == null) return
            applyAltHubSnapshot(snapshot)
            refreshHeroState()
        }
    }

    private fun applyAltHubSnapshot(snap: AltTunnelSnapshot) {
        val label = snap.engineLabel
        val isL2tp = label.contains("L2TP", ignoreCase = true)
        val isWg = label.startsWith("WireGuard", ignoreCase = true)

        when (snap.phase) {
            AltTunnelPhase.CONNECTING -> {
                isConnecting = true; isAltConnected = false; isL2tpConnected = false; isWgConnected = false
                statusDetailMessage = snap.serviceInfo.ifBlank { "Menghubungkan $label..." }
            }
            AltTunnelPhase.NEGOTIATED -> {
                isConnecting = true; isAltConnected = false; isL2tpConnected = false; isWgConnected = false
                statusDetailMessage = "Membentuk interface tunnel ${label.ifBlank { "VPN" }}..."
            }
            AltTunnelPhase.CONNECTED -> {
                connectTimeoutJob?.cancel(); isConnecting = false
                markSessionConnected()
                isL2tpConnected = isL2tp; isWgConnected = isWg; isAltConnected = !isL2tp && !isWg
                statusDetailMessage = if (snap.assignedIp.isNotBlank()) "Terhubung • ${label.ifBlank { "VPN" }} (${snap.assignedIp})"
                else "Terhubung • ${label.ifBlank { snap.serviceInfo.ifBlank { "VPN" } }}"
            }
            AltTunnelPhase.ERROR -> {
                connectTimeoutJob?.cancel()
                isAltConnected = false; isL2tpConnected = false; isWgConnected = false
                if (!isOpenVpnConnected && !isSoftEtherConnected && !isSstpConnected && !isLocalProxyRunning) {
                    isConnecting = false
                    if (userWantsConnected && wasSessionConnected) scheduleReconnectAfterDrop(snap.errorMessage.ifBlank { "Error tunnel" })
                    else { userWantsConnected = false; syncWatchdog(false); statusDetailMessage = "Gagal: ${snap.errorMessage.ifBlank { "koneksi terputus" }}" }
                }
            }
            AltTunnelPhase.DISCONNECTED -> {
                val hadAlt = isAltConnected || isL2tpConnected || isWgConnected
                isAltConnected = false; isL2tpConnected = false; isWgConnected = false
                if (!isOpenVpnConnected && !isSoftEtherConnected && !isSstpConnected && !isLocalProxyRunning) {
                    if (hadAlt || (isConnecting && !AltTunnelVpnService.isRunning)) {
                        isConnecting = false
                        if (hadAlt && userWantsConnected && wasSessionConnected) scheduleReconnectAfterDrop("${label.ifBlank { "VPN" }} terputus")
                        else { syncWatchdog(false); if (!statusDetailMessage.startsWith("Gagal")) statusDetailMessage = "Siap terhubung" }
                    }
                }
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dataUtil = (requireActivity().application as App).dataUtil!!
        prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
        excludeAppsManager = ExcludeAppsManager(requireActivity())

        // Pastikan sisa flag CloudflareDNS lama ikut dibersihkan saat HomeFragment dibuka
        TunnelConfigPrefs.setCloudflareRoutingEnabled(requireContext(), false)

        selectedProtocol = DashboardProtocol.entries.firstOrNull {
            it.name == TunnelConfigPrefs.getSelectedProtocol(requireContext())
        } ?: DashboardProtocol.OPENVPN_TCP

        selectedWgServer = WireGuardStore.getSelected(requireContext())

        bindModeDropdown()
        bindHeroActions()
        bindProtocolPills()
        bindRulesCollapsible()
        bindTunnelingControls()
        observeServerListFromActivity()

        resolveInitialSelectedServer()
        syncAllRuleControlsFromPrefs()
        updateModeBadge()
        refreshHeroState()
    }

    private fun bindModeDropdown() {
        binding.txtModeBadge.setOnClickListener { anchor ->
            val ctx = context ?: return@setOnClickListener
            val popup = PopupMenu(ctx, anchor)
            popup.menu.add(0, 1, 0, "VPN")
            popup.menu.add(0, 2, 1, "VPN on the proxy")
            popup.menu.add(0, 3, 2, "VPN + WG")

            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> {
                        EnginePrefs.setProxyModeEnabled(ctx, false)
                        WgChainPrefs.setEnabled(ctx, false)
                        updateModeBadge()
                        renderSelectedServerCard()
                        ConnectionModeSync.notifyChanged()
                        Toast.makeText(ctx, "Mode: VPN ONLY", Toast.LENGTH_SHORT).show()
                        true
                    }
                    2 -> {
                        EnginePrefs.setProxyModeEnabled(ctx, true)
                        WgChainPrefs.setEnabled(ctx, false)
                        updateModeBadge()
                        renderSelectedServerCard()
                        ConnectionModeSync.notifyChanged()
                        Toast.makeText(ctx, "Mode: VPN on the proxy (No TUN)", Toast.LENGTH_SHORT).show()
                        true
                    }
                    3 -> {
                        EnginePrefs.setProxyModeEnabled(ctx, false)
                        if (WgChainPrefs.getSelectedChainEntry(ctx) == null) {
                            Toast.makeText(ctx, "Tambahkan/pilih config WireGuard terlebih dahulu", Toast.LENGTH_SHORT).show()
                            showWireGuardListDialog()
                        } else {
                            WgChainPrefs.setEnabled(ctx, true)
                            updateModeBadge()
                            renderSelectedServerCard()
                            ConnectionModeSync.notifyChanged()
                            Toast.makeText(ctx, "Mode: VPN + WG (${WgChainPrefs.getSelectedChainEntry(ctx)?.name})", Toast.LENGTH_SHORT).show()
                        }
                        true
                    }
                    else -> false
                }
            }
            popup.show()
        }
    }

    private fun bindRulesCollapsible() {
        applyRulesExpandedUi()
        applyCategoryExpandedUi()
        binding.headerRulesToggle.setOnClickListener { isRulesExpanded = !isRulesExpanded; applyRulesExpandedUi() }
        binding.headerCatRouting.setOnClickListener { isCatRoutingExpanded = !isCatRoutingExpanded; applyCategoryExpandedUi() }
        binding.headerCatFilter.setOnClickListener { isCatFilterExpanded = !isCatFilterExpanded; applyCategoryExpandedUi() }
        binding.headerCatDns.setOnClickListener { isCatDnsExpanded = !isCatDnsExpanded; applyCategoryExpandedUi() }
    }

    private fun applyRulesExpandedUi() {
        val b = _binding ?: return
        b.layoutRulesBody.visibility = if (isRulesExpanded) View.VISIBLE else View.GONE
        b.txtRulesChevron.text = if (isRulesExpanded) "▾ Lipat" else "▸ Buka"
        b.txtRulesChevron.setTextColor(Color.parseColor("#38BDF8"))
        b.txtRulesChevron.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 16f
            setColor(Color.parseColor("#16283D"))
            setStroke(2, Color.parseColor("#38BDF8"))
        }
        updateRulesSummaryText()
    }

    private fun applyCategoryExpandedUi() {
        val b = _binding ?: return
        b.bodyCatRouting.visibility = if (isCatRoutingExpanded) View.VISIBLE else View.GONE
        b.txtChevronRouting.text = if (isCatRoutingExpanded) "▾ Lipat" else "▸ Buka"
        b.bodyCatFilter.visibility = if (isCatFilterExpanded) View.VISIBLE else View.GONE
        b.txtChevronFilter.text = if (isCatFilterExpanded) "▾ Lipat" else "▸ Buka"
        b.bodyCatDns.visibility = if (isCatDnsExpanded) View.VISIBLE else View.GONE
        b.txtChevronDns.text = if (isCatDnsExpanded) "▾ Lipat" else "▸ Buka"
    }

    private fun updateRulesSummaryText() {
        val b = _binding ?: return
        val ctx = context ?: return
        val activeCount = listOf(
            TunnelConfigPrefs.isBypassLanEnabled(ctx),
            TunnelConfigPrefs.isPrivateRoutingEnabled(ctx),
            TunnelConfigPrefs.isAppFilterEnabled(ctx),
            TunnelConfigPrefs.isHostFilterEnabled(ctx),
            TunnelConfigPrefs.isClientDnsEnabled(ctx),
            TunnelConfigPrefs.isDohOnlyEnabled(ctx),
            TunnelConfigPrefs.getIpRoutingMode(ctx) != IpRoutingMode.DUAL_STACK,
            TunnelConfigPrefs.isCustomMtuEnabled(ctx)
        ).count { it }
        b.txtRulesSummary.text = if (isRulesExpanded) "$activeCount aturan aktif" else "$activeCount aturan aktif • ketuk untuk buka"
    }

    private fun updateModeBadge() {
        val b = _binding ?: return
        val ctx = context ?: return
        val isProxy = isLocalProxyModeEnabled() && selectedProtocol != DashboardProtocol.PROXY_TO_VPN
        val isWgChain = WgChainPrefs.isEnabled(ctx) && WgChainPrefs.getSelectedChainEntry(ctx) != null

        val (label, textColor, bgColor, strokeColor) = when {
            selectedProtocol == DashboardProtocol.PROXY_TO_VPN -> Quad("TUN-TO-PROXY ▾", "#FBBF24", "#2A1F0A", "#F59E0B")
            isProxy -> Quad("PROXY MODE ▾", "#FBBF24", "#2A1F0A", "#F59E0B")
            isWgChain -> Quad("VPN + WG ▾", "#FB923C", "#2B180B", "#F97316")
            else -> Quad("VPN MODE ▾", "#38BDF8", "#16283D", "#38BDF8")
        }

        b.txtModeBadge.text = label
        b.txtModeBadge.setTextColor(Color.parseColor(textColor))
        b.txtModeBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 20f
            setColor(Color.parseColor(bgColor))
            setStroke(2, Color.parseColor(strokeColor))
        }
    }

    private data class Quad(val a: String, val b: String, val c: String, val d: String)

    override fun onResume() {
        super.onResume()
        ConnectionModeSync.addListener(this)
        registerVpnNetworkCallback()
        registerReconnectReceiver()
        VpnStatus.addStateListener(this)
        SoftEtherVpnService.addStateListener(softEtherStateListener)
        AltTunnelVpnService.addStateListener(altTunnelStateListener)
        AltTunnelStateHub.addStateListener(altHubStateListener)
        prefs.registerOnSharedPreferenceChangeListener(sstpPrefListener)

        try {
            val intent = Intent(requireContext(), OpenVPNService::class.java).apply { action = OpenVPNService.START_SERVICE }
            requireContext().bindService(intent, openVpnConn, Context.BIND_AUTO_CREATE)
        } catch (_: Exception) {
        }

        startStatusPollLoop()
        syncAllRuleControlsFromPrefs()
        updateModeBadge()
        renderSelectedServerCard()
        refreshHeroState()
    }

    override fun onPause() {
        super.onPause()
        ConnectionModeSync.removeListener(this)
        stopRealtimePing()
        stopStatusPollLoop()
        connectTimeoutJob?.cancel()
        unregisterVpnNetworkCallback()
        if (!userWantsConnected || !EnginePrefs.isRunOnBackground(requireContext())) unregisterReconnectReceiver()
        VpnStatus.removeStateListener(this)
        SoftEtherVpnService.removeStateListener(softEtherStateListener)
        AltTunnelVpnService.removeStateListener(altTunnelStateListener)
        AltTunnelStateHub.removeStateListener(altHubStateListener)
        prefs.unregisterOnSharedPreferenceChangeListener(sstpPrefListener)
        try { requireContext().unbindService(openVpnConn) } catch (_: Exception) {}
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            updateModeBadge()
            renderSelectedServerCard()
            refreshHeroState()
        }
    }

    override fun onConnectionModeChanged() {
        if (isAdded && _binding != null) {
            activity?.runOnUiThread {
                if (_binding != null) {
                    updateModeBadge()
                    renderSelectedServerCard()
                    refreshHeroState()
                }
            }
        }
    }

    override fun onDestroyView() {
        stopRealtimePing()
        stopStatusPollLoop()
        connectTimeoutJob?.cancel()
        autoRetryJob?.cancel()
        unregisterVpnNetworkCallback()
        unregisterReconnectReceiver()
        super.onDestroyView()
        _binding = null
    }

    private fun registerVpnNetworkCallback() {
        if (isVpnCallbackRegistered) return
        try {
            val cm = requireContext().getSystemService(ConnectivityManager::class.java) ?: return
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(request, vpnNetworkCallback)
            isVpnCallbackRegistered = true
        } catch (_: Exception) {
            isVpnCallbackRegistered = false
        }
    }

    private fun unregisterVpnNetworkCallback() {
        if (!isVpnCallbackRegistered) return
        try {
            requireContext().getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(vpnNetworkCallback)
        } catch (_: Exception) {
        } finally {
            isVpnCallbackRegistered = false
            synchronized(activeVpnNetworks) { activeVpnNetworks.clear() }
        }
    }

    private fun startStatusPollLoop() {
        stopStatusPollLoop()
        statusPollJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                if (isAdded && _binding != null) refreshHeroState()
                delay(600L)
            }
        }
    }

    private fun stopStatusPollLoop() {
        statusPollJob?.cancel()
        statusPollJob = null
    }

    fun openServerListFromHeader() {
        if (!isAdded) return
        when (selectedProtocol) {
            DashboardProtocol.WIREGUARD -> showWireGuardListDialog()
            DashboardProtocol.PROXY_TO_VPN -> showProxyListPicker()
            else -> openServerListSheet()
        }
    }

    fun openDetailFromHeader() {
        if (isAdded) openDetailForSelectedServer()
    }

    fun filter(keyword: String) {
        activeFilterKeyword = keyword
        if (keyword.isNotEmpty() && isAdded) openServerListSheet(initialQuery = keyword)
    }

    fun closeSearch() { activeFilterKeyword = "" }
    fun sort(property: String?, type: Int) { resolveInitialSelectedServer() }
    fun advanceFilter(filter: VPNGateConnectionList.Filter?) { resolveInitialSelectedServer() }

    private fun observeServerListFromActivity() {
        val main = activity as? MainActivity ?: return
        main.connectionListViewModel?.vpnGateConnectionList?.observe(viewLifecycleOwner) { list ->
            val count = list?.size() ?: 0
            if (selectedServer == null && count > 0) {
                resolveInitialSelectedServer()
            } else if (count > 0) {
                val savedHost = TunnelConfigPrefs.getSelectedServerHost(requireContext())
                val matched = (0 until count).mapNotNull { list?.get(it) }.firstOrNull { it.calculateHostName == savedHost }
                if (matched != null) {
                    selectedServer = matched
                    autoSelectSupportedProtocol(matched)
                    renderSelectedServerCard()
                }
            }
        }
    }

    private fun getAllServersSnapshot(): List<VPNGateConnection> {
        val list = (activity as? MainActivity)?.vpnGateConnectionList ?: return emptyList()
        return (0 until list.size()).map { list.get(it) }
    }

    private fun resolveInitialSelectedServer() {
        val servers = getAllServersSnapshot()
        val savedHost = TunnelConfigPrefs.getSelectedServerHost(requireContext())
        selectedServer = servers.firstOrNull { it.calculateHostName == savedHost }
            ?: dataUtil.lastVPNConnection?.takeIf { !it.ip.isNullOrBlank() }
            ?: servers.maxByOrNull { ServerListBottomSheetDialog.parseNumericLong(it.scoreAsString) }

        selectedWgServer = WireGuardStore.getSelected(requireContext())
        selectedServer?.let { autoSelectSupportedProtocol(it) }
        renderSelectedServerCard()
    }

    private fun showProxyListPicker() {
        val ctx = context ?: return
        FreeProxyRepository.showProxyListDialog(ctx, viewLifecycleOwner.lifecycleScope) { picked ->
            renderSelectedServerCard()
            Toast.makeText(
                ctx,
                "Proxy siap (TUN-to-Proxy): ${picked.protocol.uppercase()} ${picked.ip}:${picked.port} (${picked.country})",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun openServerListSheet(initialQuery: String = "") {
        val servers = getAllServersSnapshot()
        val sheet = ServerListBottomSheetDialog()
        sheet.setData(
            servers = servers,
            selectedHostname = selectedServer?.calculateHostName.orEmpty(),
            callback = object : ServerListBottomSheetDialog.Listener {
                override fun onServerSelected(connection: VPNGateConnection) {
                    selectedServer = connection
                    dataUtil.lastVPNConnection = connection
                    TunnelConfigPrefs.setSelectedServerHost(requireContext(), connection.calculateHostName)
                    if (selectedProtocol == DashboardProtocol.WIREGUARD || selectedProtocol == DashboardProtocol.PROXY_TO_VPN) {
                        selectedProtocol = DashboardProtocol.OPENVPN_TCP
                    }
                    autoSelectSupportedProtocol(connection)
                    _binding?.pingSparkline?.reset()
                    renderSelectedServerCard()
                    if (!isTunnelFullyConnected() && !isConnecting) startRealtimePing()
                }

                override fun onRefreshRequested() {
                    AppLogger.info("Dashboard", "Memuat ulang daftar server VPN Gate...")
                    (activity as? MainActivity)?.callDataServer()
                }
            }
        )
        sheet.show(parentFragmentManager, ServerListBottomSheetDialog.TAG)
    }

    private fun showWireGuardListDialog() {
        val ctx = requireContext()
        WireGuardMenuDialogs.showWireGuardHubDialog(ctx, viewLifecycleOwner.lifecycleScope) { picked ->
            selectedWgServer = picked
            if (picked != null && selectedProtocol == DashboardProtocol.WIREGUARD) {
                TunnelConfigPrefs.setSelectedProtocol(ctx, selectedProtocol.name)
            }
            updateModeBadge()
            renderSelectedServerCard()
            ConnectionModeSync.notifyChanged()
        }
    }

    private fun hasAnyOpenVpnConfig(conn: VPNGateConnection): Boolean {
        return !conn.getOpenVpnConfigDataString().isNullOrBlank() ||
            !conn.openVpnConfigDataUdp.isNullOrBlank() ||
            conn.tcpPort > 0 || conn.udpPort > 0
    }

    private fun isOpenVpnTcpSupported(conn: VPNGateConnection): Boolean {
        if (conn.isUdpOnly) return false
        return conn.tcpPort > 0 || !conn.getOpenVpnConfigDataString().isNullOrBlank()
    }

    private fun isOpenVpnUdpSupported(conn: VPNGateConnection): Boolean {
        return conn.udpPort > 0 || !conn.openVpnConfigDataUdp.isNullOrBlank()
    }

    private fun isSoftEtherTcpSupported(conn: VPNGateConnection): Boolean {
        if (conn.isUdpOnly) return false
        return conn.seTcpPort > 0 || conn.tcpPort > 0 || hasAnyOpenVpnConfig(conn)
    }

    private fun isSoftEtherUdpSupported(conn: VPNGateConnection): Boolean {
        return conn.seUdpPort > 0 || conn.udpPort > 0 || conn.seTcpPort > 0 || conn.tcpPort > 0 || hasAnyOpenVpnConfig(conn)
    }

    private fun isSstpSupported(conn: VPNGateConnection): Boolean {
        return conn.isSSTPSupport() || (!conn.isUdpOnly && (conn.seTcpPort > 0 || conn.tcpPort > 0))
    }

    private fun isL2tpSupported(conn: VPNGateConnection): Boolean {
        return conn.isL2TPSupport() && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
    }

    private fun isProtocolSupported(conn: VPNGateConnection, protocol: DashboardProtocol): Boolean =
        when (protocol) {
            DashboardProtocol.OPENVPN_TCP -> isOpenVpnTcpSupported(conn)
            DashboardProtocol.OPENVPN_UDP -> isOpenVpnUdpSupported(conn)
            DashboardProtocol.SOFTETHER_TCP -> isSoftEtherTcpSupported(conn)
            DashboardProtocol.SOFTETHER_UDP -> isSoftEtherUdpSupported(conn)
            DashboardProtocol.MS_SSTP -> isSstpSupported(conn)
            DashboardProtocol.L2TP -> isL2tpSupported(conn)
            DashboardProtocol.WIREGUARD, DashboardProtocol.PROXY_TO_VPN -> true
        }

    private fun autoSelectSupportedProtocol(conn: VPNGateConnection) {
        if (selectedProtocol == DashboardProtocol.WIREGUARD || selectedProtocol == DashboardProtocol.PROXY_TO_VPN) return
        if (isProtocolSupported(conn, selectedProtocol)) return
        selectedProtocol = when {
            isOpenVpnTcpSupported(conn) -> DashboardProtocol.OPENVPN_TCP
            isOpenVpnUdpSupported(conn) -> DashboardProtocol.OPENVPN_UDP
            isSoftEtherTcpSupported(conn) -> DashboardProtocol.SOFTETHER_TCP
            isSoftEtherUdpSupported(conn) -> DashboardProtocol.SOFTETHER_UDP
            isSstpSupported(conn) -> DashboardProtocol.MS_SSTP
            else -> DashboardProtocol.SOFTETHER_TCP
        }
        TunnelConfigPrefs.setSelectedProtocol(requireContext(), selectedProtocol.name)
    }

    private fun activeChainProfileOrNull(): WgProfile? {
        val ctx = context ?: return null
        if (!WgChainPrefs.isEnabled(ctx)) return null
        return WgChainPrefs.getSelectedChainProfile(ctx)
    }

    private fun currentEngineSubtitle(): String {
        val ctx = context ?: return selectedProtocol.label
        if (selectedProtocol == DashboardProtocol.PROXY_TO_VPN) {
            val host = EnginePrefs.getUpstreamProxyHost(ctx).trim()
            val port = EnginePrefs.getUpstreamProxyPort(ctx)
            val proto = FreeProxyRepository.getSelectedProtocol(ctx).uppercase()
            return if (host.isNotBlank()) "TUN→Proxy • $proto\n$host:$port" else "TUN→Proxy\nPilih Proxy"
        }

        val chainTag = if (selectedProtocol != DashboardProtocol.WIREGUARD &&
            selectedProtocol != DashboardProtocol.SOFTETHER_TCP &&
            selectedProtocol != DashboardProtocol.SOFTETHER_UDP &&
            WgChainPrefs.isEnabled(ctx) && WgChainPrefs.getSelectedChainEntry(ctx) != null
        ) " + WG" else ""

        if (isLocalProxyModeEnabled()) {
            val port = EnginePrefs.getProxyPort(ctx)
            return "${selectedProtocol.label}\nProxy Mode :$port"
        }

        val proxyTag = if (isUpstreamProxyConfigured() && isProxySupportedForProtocol(selectedProtocol)) "\nUpProxy" else ""

        return when (selectedProtocol) {
            DashboardProtocol.OPENVPN_TCP, DashboardProtocol.OPENVPN_UDP -> {
                val e = VpnEngineRouter.activeOpenVpnChoice(ctx)
                val engineName = if (e == OpenVpnEngineType.ALT_PURE_KOTLIN) "Alt" else "Native"
                val line2 = "$engineName$chainTag"
                if (proxyTag.isNotEmpty()) "${selectedProtocol.label}\n$line2 • UpProxy" else "${selectedProtocol.label} • $line2"
            }
            DashboardProtocol.MS_SSTP -> {
                val e = if (chainTag.isNotEmpty()) SstpEngineType.ALT_PURE_KOTLIN else VpnEngineRouter.activeSstpChoice(ctx)
                val engineName = if (e == SstpEngineType.ALT_PURE_KOTLIN) "Alt" else "Default"
                val line2 = "$engineName$chainTag"
                if (proxyTag.isNotEmpty()) "${selectedProtocol.label}\n$line2 • UpProxy" else "${selectedProtocol.label} • $line2"
            }
            DashboardProtocol.L2TP -> {
                val line2 = "Built-in$chainTag"
                if (proxyTag.isNotEmpty()) "${selectedProtocol.label}\n$line2 • UpProxy" else "${selectedProtocol.label} • $line2"
            }
            DashboardProtocol.WIREGUARD -> {
                val cfMode = EnginePrefs.getCloudflareMode(ctx)
                val modeShort = when (cfMode) {
                    CloudflareMode.WARP_TUNNEL -> "WARP"
                    CloudflareMode.WARP_ANTI_FILTER -> "WARP+Noise"
                }
                "WireGuard • $modeShort"
            }
            else -> if (proxyTag.isNotEmpty()) "${selectedProtocol.label}\nUpProxy" else selectedProtocol.label
        }
    }

    private fun readServerUptimeDisplay(conn: VPNGateConnection): String {
        val candidates = listOf("getUptime", "getUptimeAsString", "getUpTime", "getCalculateUpTime")
        for (methodName in candidates) {
            try {
                val raw = conn.javaClass.getMethod(methodName).invoke(conn) ?: continue
                return formatUptimeValue(raw)
            } catch (_: Exception) {
            }
        }
        return "--"
    }

    private fun formatUptimeValue(raw: Any): String {
        val str = raw.toString().trim()
        if (str.isBlank() || str == "0" || str == "-") return "--"
        val ms = str.toLongOrNull() ?: return str
        val totalMinutes = if (ms > 1_000_000L) ms / 60_000L else ms / 60L
        val days = totalMinutes / (60L * 24L)
        val hours = (totalMinutes % (60L * 24L)) / 60L
        val mins = totalMinutes % 60L
        return when {
            days > 0 -> "$days hari"
            hours > 0 -> "$hours jam"
            mins > 0 -> "$mins mnt"
            else -> "<1 mnt"
        }
    }

    private fun renderSelectedServerCard() {
        val b = _binding ?: return
        val ctx = requireContext()

        if (selectedProtocol == DashboardProtocol.PROXY_TO_VPN) {
            val host = EnginePrefs.getUpstreamProxyHost(ctx).trim()
            val port = EnginePrefs.getUpstreamProxyPort(ctx)
            val proto = FreeProxyRepository.getSelectedProtocol(ctx).uppercase()
            val country = FreeProxyRepository.getSelectedCountry(ctx)
            val anon = FreeProxyRepository.getSelectedAnonymity(ctx)

            b.txtCardFlag.text = "🔀"
            if (host.isBlank()) {
                b.txtCardHostname.text = "Pilih Proxy..."
                b.txtCardLocation.text = "📍 Belum dipilih"
                b.txtCardPing.text = "Siap"
                b.txtCardPing.setTextColor(Color.parseColor("#38BDF8"))
                b.txtCardIp.text = "🌐 Ketuk kartu ini"
                b.txtCardSpeed.text = "⚡ TUN→Proxy"
                b.txtCardSessions.text = "🛡 Tunnel Langsung"
                b.txtCardUptime.text = "⏱ --"
            } else {
                b.txtCardHostname.text = "$host:$port"
                b.txtCardLocation.text = "📍 $country ($anon)"
                b.txtCardPing.text = proto
                b.txtCardPing.setTextColor(Color.parseColor("#F59E0B"))
                b.txtCardIp.text = "🌐 $proto://$host:$port"
                b.txtCardSpeed.text = "⚡ TUN→Proxy"
                b.txtCardSessions.text = "↗ Mode: TUN-to-Proxy"
                b.txtCardUptime.text = "⏱ Direct"
            }
            b.txtHeroSub.text = currentEngineSubtitle()
            syncProtocolPillAvailability(selectedServer)
            highlightSelectedProtocolPill()
            return
        }

        if (selectedProtocol == DashboardProtocol.WIREGUARD) {
            val wg = selectedWgServer
            val cfMode = EnginePrefs.getCloudflareMode(ctx).let {
                if (it == CloudflareMode.DNS_ONLY) CloudflareMode.WARP_TUNNEL else it
            }
            val overrideEp = EnginePrefs.getWarpEndpointOverride(ctx)
            if (wg == null) {
                b.txtCardFlag.text = "🔐"
                b.txtCardHostname.text = "Pilih WireGuard..."
                b.txtCardLocation.text = "📍 ${cfMode.label}"
                b.txtCardPing.text = "Siap"
                b.txtCardPing.setTextColor(Color.parseColor("#38BDF8"))
                b.txtCardIp.text = "🌐 Ketuk kartu"
                b.txtCardSpeed.text = "⚡ Noise_IKpsk2"
                b.txtCardSessions.text = "🧾 ${WireGuardStore.list(ctx).size} config"
                b.txtCardUptime.text = "⏱ --"
            } else {
                val prof = WgPublicListFetcher.loadFullProfile(ctx, wg)
                val shownEp = overrideEp.ifBlank { wg.endpoint }
                b.txtCardFlag.text = "🔐"
                b.txtCardHostname.text = wg.name
                b.txtCardLocation.text = "📍 ${wg.source}"
                b.txtCardPing.text = "MTU ${prof?.effectiveMtu ?: 1280}"
                b.txtCardPing.setTextColor(Color.parseColor("#34D399"))
                b.txtCardIp.text = "🌐 $shownEp"
                b.txtCardSpeed.text = "⚡ ${cfMode.label}"
                b.txtCardSessions.text = "🧾 ${WireGuardStore.list(ctx).size} config"
                b.txtCardUptime.text = "⏱ Pure Kotlin"
            }
            b.txtHeroSub.text = currentEngineSubtitle()
            syncProtocolPillAvailability(selectedServer)
            highlightSelectedProtocolPill()
            return
        }

        val conn = selectedServer
        if (conn == null) {
            b.txtCardFlag.text = "🌐"
            b.txtCardHostname.text = "Pilih Server VPN Gate"
            b.txtCardLocation.text = "📍 --"
            b.txtCardPing.text = "Ping: -- ms"
            b.txtCardPing.setTextColor(Color.parseColor("#CBD5E1"))
            b.txtCardIp.text = "🌐 --"
            b.txtCardSpeed.text = "⚡ --"
            b.txtCardSessions.text = "👥 -- sessions"
            b.txtCardUptime.text = "⏱ --"
            b.txtHeroSub.text = currentEngineSubtitle()
            syncProtocolPillAvailability(null)
            highlightSelectedProtocolPill()
            return
        }

        val initialPing = ServerListBottomSheetDialog.parsePositivePing(conn.pingAsString)
        updatePingUi(if (initialPing == 99999) -1 else initialPing)

        b.txtCardFlag.text = ServerListBottomSheetDialog.countryToFlag(conn.countryShort)
        b.txtCardHostname.text = conn.calculateHostName
        b.txtCardLocation.text = "📍 ${conn.countryLong.orEmpty()} (${conn.countryShort.orEmpty()})"
        b.txtCardIp.text = "🌐 ${conn.ip.orEmpty()}"
        b.txtCardSpeed.text = "⚡ ${conn.calculateSpeed}"
        b.txtCardSessions.text = "👥 ${conn.numVpnSessionAsString} sessions"
        b.txtCardUptime.text = "⏱ ${readServerUptimeDisplay(conn)}"
        b.txtHeroSub.text = currentEngineSubtitle()

        syncProtocolPillAvailability(conn)
        highlightSelectedProtocolPill()
    }

    private fun syncProtocolPillAvailability(conn: VPNGateConnection?) {
        val b = _binding ?: return
        b.pillWireGuard.visibility = View.VISIBLE
        b.pillProxyToVpn.visibility = View.VISIBLE
        b.pillProxyToVpn.isEnabled = true
        b.pillProxyToVpn.alpha = 1f

        if (conn == null) {
            listOf(
                b.pillOpenVpnTcp, b.pillOpenVpnUdp, b.pillSoftEtherTcp,
                b.pillSoftEtherUdp, b.pillSstp, b.pillL2tp
            ).forEach {
                it.isEnabled = false
                it.alpha = 0.35f
            }
            return
        }

        fun applyPill(view: View, supported: Boolean) {
            view.visibility = View.VISIBLE
            view.isEnabled = supported
            view.alpha = if (supported) 1f else 0.35f
        }

        applyPill(b.pillOpenVpnTcp, isOpenVpnTcpSupported(conn))
        applyPill(b.pillOpenVpnUdp, isOpenVpnUdpSupported(conn))
        applyPill(b.pillSoftEtherTcp, isSoftEtherTcpSupported(conn))
        applyPill(b.pillSoftEtherUdp, isSoftEtherUdpSupported(conn))
        applyPill(b.pillSstp, isSstpSupported(conn))
        applyPill(b.pillL2tp, isL2tpSupported(conn))
    }

    private fun startRealtimePing() {
        stopRealtimePing()
        if (selectedProtocol == DashboardProtocol.WIREGUARD || selectedProtocol == DashboardProtocol.PROXY_TO_VPN) return
        val conn = selectedServer ?: return
        val host = conn.ip?.takeIf { it.isNotBlank() } ?: conn.calculateHostName
        if (host.isBlank()) return
        val port = when {
            conn.tcpPort > 0 -> conn.tcpPort
            conn.seTcpPort > 0 -> conn.seTcpPort
            else -> 443
        }

        pingJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                if (isTunnelFullyConnected() || isConnecting) break
                val rttMs = measureServerPingMs(host, port)
                withContext(Dispatchers.Main) {
                    if (isAdded && _binding != null && !isTunnelFullyConnected() && !isConnecting) {
                        updatePingUi(rttMs)
                    }
                }
                delay(1400L)
            }
        }
    }

    private fun stopRealtimePing() {
        pingJob?.cancel()
        pingJob = null
    }

    private fun measureServerPingMs(host: String, port: Int): Int {
        val start = System.nanoTime()
        return try {
            Socket().use { socket -> socket.connect(InetSocketAddress(host, port), 1300) }
            ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1)
        } catch (_: Exception) {
            try {
                val reachable = InetAddress.getByName(host).isReachable(1000)
                if (reachable) ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1) else -1
            } catch (_: Exception) {
                -1
            }
        }
    }

    private fun updatePingUi(pingMs: Int) {
        val b = _binding ?: return
        val (text, colorHex) = when {
            pingMs <= 0 -> "Ping: Timeout" to "#EF4444"
            pingMs < 80 -> "Ping: ${pingMs} ms" to "#34D399"
            pingMs <= 180 -> "Ping: ${pingMs} ms" to "#F59E0B"
            else -> "Ping: ${pingMs} ms" to "#EF4444"
        }
        b.txtCardPing.text = text
        b.txtCardPing.setTextColor(Color.parseColor(colorHex))
        b.pingSparkline.updateFromPingMs(if (pingMs <= 0) 0 else pingMs)
    }

    private fun highlightSelectedProtocolPill() {
        val b = _binding ?: return
        val normalStroke = 0x3364748B

        fun stylePill(view: View, active: Boolean, dotColorHex: String) {
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f
                setColor(if (active) Color.parseColor("#16283D") else Color.parseColor("#0C1726"))
                setStroke(if (active) 3 else 2, if (active) Color.parseColor(dotColorHex) else normalStroke)
            }
        }

        stylePill(b.pillOpenVpnTcp, selectedProtocol == DashboardProtocol.OPENVPN_TCP, "#38BDF8")
        stylePill(b.pillOpenVpnUdp, selectedProtocol == DashboardProtocol.OPENVPN_UDP, "#0EA5E9")
        stylePill(b.pillSoftEtherTcp, selectedProtocol == DashboardProtocol.SOFTETHER_TCP, "#A78BFA")
        stylePill(b.pillSoftEtherUdp, selectedProtocol == DashboardProtocol.SOFTETHER_UDP, "#C084FC")
        stylePill(b.pillSstp, selectedProtocol == DashboardProtocol.MS_SSTP, "#34D399")
        stylePill(b.pillL2tp, selectedProtocol == DashboardProtocol.L2TP, "#FB923C")
        stylePill(b.pillWireGuard, selectedProtocol == DashboardProtocol.WIREGUARD, "#22D3EE")
        stylePill(b.pillProxyToVpn, selectedProtocol == DashboardProtocol.PROXY_TO_VPN, "#F59E0B")
    }

    private fun bindHeroActions() {
        binding.cardSelectedServer.setOnClickListener {
            when (selectedProtocol) {
                DashboardProtocol.WIREGUARD -> showWireGuardListDialog()
                DashboardProtocol.PROXY_TO_VPN -> showProxyListPicker()
                else -> openServerListSheet()
            }
        }

        binding.heroRingOuter.setOnClickListener {
            if (isTunnelFullyConnected()) {
                disconnectAllVpns()
                return@setOnClickListener
            }
            val ovpnRawActive = try { VpnStatus.isVPNActive() } catch (_: Exception) { false }
            val sstpRawActive = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
            if (isConnecting || ovpnRawActive || sstpRawActive || AltTunnelStateHub.currentSnapshot.isActiveOrPending || autoRetryJob?.isActive == true) {
                disconnectAllVpns()
                resetConnectingState("Koneksi dibatalkan")
                return@setOnClickListener
            }
            if (selectedProtocol == DashboardProtocol.PROXY_TO_VPN) {
                val host = EnginePrefs.getUpstreamProxyHost(requireContext()).trim()
                if (host.isBlank()) {
                    showProxyListPicker()
                    return@setOnClickListener
                }
                userWantsConnected = true
                wasSessionConnected = false
                foregroundRetryAttempt = 0
                prepareAndConnect(DashboardProtocol.PROXY_TO_VPN)
                return@setOnClickListener
            }
            if (isLocalProxyModeEnabled()) {
                userWantsConnected = true
                wasSessionConnected = false
                foregroundRetryAttempt = 0
                startLocalProxyOnly()
                return@setOnClickListener
            }
            if (selectedProtocol == DashboardProtocol.WIREGUARD) {
                if (selectedWgServer == null) {
                    showWireGuardListDialog()
                    return@setOnClickListener
                }
                userWantsConnected = true
                wasSessionConnected = false
                foregroundRetryAttempt = 0
                prepareAndConnect(DashboardProtocol.WIREGUARD)
                return@setOnClickListener
            }
            val conn = selectedServer
            if (conn == null) {
                Toast.makeText(requireContext(), "Pilih server terlebih dahulu melalui tombol oranye Servers", Toast.LENGTH_SHORT).show()
                openServerListSheet()
                return@setOnClickListener
            }
            userWantsConnected = true
            wasSessionConnected = false
            foregroundRetryAttempt = 0
            autoSelectSupportedProtocol(conn)
            prepareAndConnect(selectedProtocol)
        }
    }

    private fun bindProtocolPills() {
        binding.pillOpenVpnTcp.setOnClickListener { selectProtocol(DashboardProtocol.OPENVPN_TCP) }
        binding.pillOpenVpnUdp.setOnClickListener { selectProtocol(DashboardProtocol.OPENVPN_UDP) }
        binding.pillSoftEtherTcp.setOnClickListener { selectProtocol(DashboardProtocol.SOFTETHER_TCP) }
        binding.pillSoftEtherUdp.setOnClickListener { selectProtocol(DashboardProtocol.SOFTETHER_UDP) }
        binding.pillSstp.setOnClickListener { selectProtocol(DashboardProtocol.MS_SSTP) }
        binding.pillL2tp.setOnClickListener { selectProtocol(DashboardProtocol.L2TP) }

        binding.pillWireGuard.setOnClickListener {
            selectProtocol(DashboardProtocol.WIREGUARD)
            if (selectedWgServer == null) showWireGuardListDialog()
        }
        binding.pillWireGuard.setOnLongClickListener {
            showWireGuardListDialog()
            true
        }

        // Pill Proxy to VPN selalu menjalankan mode TUN-to-Proxy (tidak membuka proxy lokal)
        binding.pillProxyToVpn.setOnClickListener {
            val ctx = requireContext()
            if (EnginePrefs.isProxyModeEnabled(ctx)) {
                EnginePrefs.setProxyModeEnabled(ctx, false)
                ConnectionModeSync.notifyChanged()
            }
            selectProtocol(DashboardProtocol.PROXY_TO_VPN)
            updateModeBadge()
            if (EnginePrefs.getUpstreamProxyHost(ctx).isBlank()) {
                showProxyListPicker()
            }
        }
        binding.pillProxyToVpn.setOnLongClickListener {
            showProxyListPicker()
            true
        }
    }

    private fun selectProtocol(protocol: DashboardProtocol) {
        selectedProtocol = protocol
        TunnelConfigPrefs.setSelectedProtocol(requireContext(), protocol.name)
        updateModeBadge()
        renderSelectedServerCard()
        Toast.makeText(requireContext(), "Protokol: ${currentEngineSubtitle().replace("\n", " • ")}", Toast.LENGTH_SHORT).show()
    }

    private fun openDetailForSelectedServer() {
        when (selectedProtocol) {
            DashboardProtocol.WIREGUARD -> showWireGuardListDialog()
            DashboardProtocol.PROXY_TO_VPN -> showProxyListPicker()
            else -> {
                val conn = selectedServer ?: run {
                    Toast.makeText(requireContext(), "Belum ada server dipilih", Toast.LENGTH_SHORT).show()
                    return
                }
                startActivity(Intent(requireContext(), DetailActivity::class.java).apply {
                    putExtra(BaseProvider.PASS_DETAIL_VPN_CONNECTION, conn)
                })
            }
        }
    }

    private fun bindTunnelingControls() {
        binding.swBypassLan.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) { TunnelConfigPrefs.setBypassLanEnabled(requireContext(), isChecked); updateRulesSummaryText() }
        }
        binding.btnInfoBypassLan.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(requireContext(), "Local Network Routing (Bypass LAN)", "Melewati jaringan lokal (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16) agar tidak lewat VPN.")
        }

        binding.swPrivateRouting.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) { TunnelConfigPrefs.setPrivateRoutingEnabled(requireContext(), isChecked); updateRulesSummaryText() }
        }
        binding.btnEditPrivateSubnets.setOnClickListener {
            TunnelFeatureDialogs.showPrivateSubnetsDialog(requireContext()) { updated ->
                binding.txtPrivateSubnetSummary.text = "${updated.size} subnet terkonfigurasi"
            }
        }
        binding.btnInfoPrivateRouting.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(requireContext(), "Private Network Routing", "Hanya subnet privat di daftar yang melewati VPN.")
        }

        binding.swAppFilter.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) {
                TunnelConfigPrefs.setAppFilterEnabled(requireContext(), isChecked)
                binding.spinnerAppFilterProfile.alpha = if (isChecked) 1f else 0.5f
                updateRulesSummaryText()
            }
        }
        binding.spinnerAppFilterProfile.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isUpdatingUi || position !in appProfilesCache.indices) return
                val picked = appProfilesCache[position]
                TunnelConfigPrefs.setActiveAppProfileId(requireContext(), picked.id)
                updateAppProfileBadge(picked)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        binding.btnEditAppFilterProfile.setOnClickListener {
            val active = TunnelConfigPrefs.getActiveAppProfile(requireContext())
            TunnelFeatureDialogs.showAppFilterProfileEditorDialog(
                context = requireContext(), scope = viewLifecycleOwner.lifecycleScope, existing = active,
                onSaved = { saved -> TunnelConfigPrefs.setActiveAppProfileId(requireContext(), saved.id); syncAllRuleControlsFromPrefs() },
                onDeleted = { syncAllRuleControlsFromPrefs() }
            )
        }
        binding.btnInfoAppFilter.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(requireContext(), "VPN Application Filter (Profil)", "Pilih profil Blacklist/Whitelist aplikasi.")
        }

        binding.swHostFilter.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) {
                TunnelConfigPrefs.setHostFilterEnabled(requireContext(), isChecked)
                binding.spinnerHostFilterProfile.alpha = if (isChecked) 1f else 0.5f
                updateRulesSummaryText()
            }
        }
        binding.spinnerHostFilterProfile.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isUpdatingUi || position !in hostProfilesCache.indices) return
                val picked = hostProfilesCache[position]
                TunnelConfigPrefs.setActiveHostProfileId(requireContext(), picked.id)
                updateHostProfileBadge(picked)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        binding.btnEditHostFilterProfile.setOnClickListener {
            val active = TunnelConfigPrefs.getActiveHostProfile(requireContext())
            TunnelFeatureDialogs.showHostFilterProfileEditorDialog(
                context = requireContext(), existing = active,
                onSaved = { saved -> TunnelConfigPrefs.setActiveHostProfileId(requireContext(), saved.id); syncAllRuleControlsFromPrefs() },
                onDeleted = { syncAllRuleControlsFromPrefs() }
            )
        }
        binding.btnInfoHostFilter.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(requireContext(), "IP / Host Filter (Profil)", "Saring trafik berdasarkan IP, CIDR, atau domain.")
        }

        binding.swClientDns.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) { TunnelConfigPrefs.setClientDnsEnabled(requireContext(), isChecked); updateRulesSummaryText() }
        }
        binding.btnInfoClientDns.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(requireContext(), "Client DNS (DoH Secured)", "Resolusi DNS aman via DoH.")
        }

        binding.swDohOnly.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) { TunnelConfigPrefs.setDohOnlyEnabled(requireContext(), isChecked); updateRulesSummaryText() }
        }
        binding.btnPickDohServer.setOnClickListener {
            TunnelFeatureDialogs.showDohProviderDialog(requireContext(), viewLifecycleOwner.lifecycleScope) { picked ->
                binding.txtSelectedDohLabel.text = "Server: ${picked.name}"
            }
        }
        binding.txtSelectedDohLabel.setOnClickListener { binding.btnPickDohServer.performClick() }
        binding.btnInfoDohOnly.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(requireContext(), "DNS over HTTPS Only", "Hanya permintaan DNS yang melalui tunnel VPN.")
        }

        binding.swIpv4Only.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            isUpdatingUi = true
            if (isChecked) { binding.swIpv6Only.isChecked = false; TunnelConfigPrefs.setIpRoutingMode(requireContext(), IpRoutingMode.IPV4_ONLY) }
            else if (!binding.swIpv6Only.isChecked) { TunnelConfigPrefs.setIpRoutingMode(requireContext(), IpRoutingMode.DUAL_STACK) }
            isUpdatingUi = false
            updateRulesSummaryText()
        }
        binding.btnInfoIpv4Only.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(requireContext(), "IPv4 Only Routing", "Hapus rute IPv6.")
        }

        binding.swIpv6Only.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            isUpdatingUi = true
            if (isChecked) { binding.swIpv4Only.isChecked = false; TunnelConfigPrefs.setIpRoutingMode(requireContext(), IpRoutingMode.IPV6_ONLY) }
            else if (!binding.swIpv4Only.isChecked) { TunnelConfigPrefs.setIpRoutingMode(requireContext(), IpRoutingMode.DUAL_STACK) }
            isUpdatingUi = false
            updateRulesSummaryText()
        }
        binding.btnInfoIpv6Only.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(requireContext(), "IPv6 Only Routing", "Hanya rute IPv6.")
        }

        binding.swCustomMtu.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingUi) {
                TunnelConfigPrefs.setCustomMtuEnabled(requireContext(), isChecked)
                updateMtuLabel()
                updateRulesSummaryText()
            }
        }
        binding.btnEditMtu.setOnClickListener {
            TunnelFeatureDialogs.showMtuDialog(requireContext()) { value ->
                TunnelConfigPrefs.setCustomMtuEnabled(requireContext(), true)
                isUpdatingUi = true; binding.swCustomMtu.isChecked = true; isUpdatingUi = false
                updateMtuLabel()
                updateRulesSummaryText()
                AppLogger.info("Rules", "Nilai MTU disimpan: $value")
            }
        }
        binding.btnInfoMtu.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(requireContext(), "Custom MTU", "Atur MTU 1280–1500.")
        }
    }

    private fun syncAllRuleControlsFromPrefs() {
        val b = _binding ?: return
        val ctx = requireContext()
        isUpdatingUi = true

        b.swBypassLan.isChecked = TunnelConfigPrefs.isBypassLanEnabled(ctx)
        b.swPrivateRouting.isChecked = TunnelConfigPrefs.isPrivateRoutingEnabled(ctx)
        b.txtPrivateSubnetSummary.text = "${TunnelConfigPrefs.getPrivateSubnets(ctx).size} subnet terkonfigurasi"

        b.swClientDns.isChecked = TunnelConfigPrefs.isClientDnsEnabled(ctx)
        b.swDohOnly.isChecked = TunnelConfigPrefs.isDohOnlyEnabled(ctx)
        b.txtSelectedDohLabel.text = "Server: ${TunnelConfigPrefs.getEffectiveDohProvider(ctx).name}"

        val ipMode = TunnelConfigPrefs.getIpRoutingMode(ctx)
        b.swIpv4Only.isChecked = ipMode == IpRoutingMode.IPV4_ONLY
        b.swIpv6Only.isChecked = ipMode == IpRoutingMode.IPV6_ONLY

        b.swCustomMtu.isChecked = TunnelConfigPrefs.isCustomMtuEnabled(ctx)
        updateMtuLabel()

        val appEnabled = TunnelConfigPrefs.isAppFilterEnabled(ctx)
        b.swAppFilter.isChecked = appEnabled
        b.spinnerAppFilterProfile.alpha = if (appEnabled) 1f else 0.5f
        appProfilesCache = TunnelConfigPrefs.getAppFilterProfiles(ctx)
        b.spinnerAppFilterProfile.adapter = ArrayAdapter(ctx, R.layout.item_dark_spinner, appProfilesCache.map { "${it.name} (${it.mode.displayLabel} • ${it.packages.size} app)" }).apply {
            setDropDownViewResource(R.layout.item_dark_spinner_dropdown)
        }
        val activeAppIdx = appProfilesCache.indexOfFirst { it.id == TunnelConfigPrefs.getActiveAppProfileId(ctx) }.coerceAtLeast(0)
        if (appProfilesCache.isNotEmpty()) { b.spinnerAppFilterProfile.setSelection(activeAppIdx, false); updateAppProfileBadge(appProfilesCache[activeAppIdx]) }

        val hostEnabled = TunnelConfigPrefs.isHostFilterEnabled(ctx)
        b.swHostFilter.isChecked = hostEnabled
        b.spinnerHostFilterProfile.alpha = if (hostEnabled) 1f else 0.5f
        hostProfilesCache = TunnelConfigPrefs.getHostFilterProfiles(ctx)
        b.spinnerHostFilterProfile.adapter = ArrayAdapter(ctx, R.layout.item_dark_spinner, hostProfilesCache.map { "${it.name} (${it.mode.displayLabel} • ${it.entries.size} item)" }).apply {
            setDropDownViewResource(R.layout.item_dark_spinner_dropdown)
        }
        val activeHostIdx = hostProfilesCache.indexOfFirst { it.id == TunnelConfigPrefs.getActiveHostProfileId(ctx) }.coerceAtLeast(0)
        if (hostProfilesCache.isNotEmpty()) { b.spinnerHostFilterProfile.setSelection(activeHostIdx, false); updateHostProfileBadge(hostProfilesCache[activeHostIdx]) }

        isUpdatingUi = false
        updateRulesSummaryText()
    }

    private fun updateAppProfileBadge(profile: AppFilterProfile) {
        val b = _binding ?: return
        b.txtAppFilterModeBadge.text = profile.mode.displayLabel.uppercase()
        b.txtAppFilterModeBadge.setTextColor(if (profile.mode == FilterMode.BLACKLIST) Color.parseColor("#FB923C") else Color.parseColor("#22D3EE"))
    }

    private fun updateHostProfileBadge(profile: HostFilterProfile) {
        val b = _binding ?: return
        b.txtHostFilterModeBadge.text = profile.mode.displayLabel.uppercase()
        b.txtHostFilterModeBadge.setTextColor(if (profile.mode == FilterMode.BLACKLIST) Color.parseColor("#FB923C") else Color.parseColor("#22D3EE"))
    }

    private fun updateMtuLabel() {
        val b = _binding ?: return
        val enabled = TunnelConfigPrefs.isCustomMtuEnabled(requireContext())
        val value = TunnelConfigPrefs.getCustomMtuValue(requireContext())
        b.txtMtuValueLabel.text = if (enabled) "Aktif: $value bytes" else "Default: 1500 (ketuk ✎ untuk ubah)"
    }

    /**
     * Mode TUN-to-Proxy:
     * Menguji proxy secara langsung (tanpa membuka proxy lokal), lalu memulai interface `tun0`
     * menggunakan `AltTunnelVpnService` yang diarahkan ke proxy terpilih.
     */
    private fun startProxyToVpnConnection() {
        val ctx = requireContext()
        val pHost = EnginePrefs.getUpstreamProxyHost(ctx).trim()
        val pPort = EnginePrefs.getUpstreamProxyPort(ctx)
        val pUser = EnginePrefs.getUpstreamProxyUser(ctx)
        val pPass = EnginePrefs.getUpstreamProxyPass(ctx)
        val pProtoName = FreeProxyRepository.getSelectedProtocol(ctx).lowercase()
        val pProto = ProxyProtocol.fromString(pProtoName)

        if (pHost.isBlank() || pPort <= 0) {
            Toast.makeText(ctx, "Pilih proxy terlebih dahulu", Toast.LENGTH_SHORT).show()
            showProxyListPicker()
            return
        }

        // Pastikan Proxy Mode (No TUN) dimatikan agar tidak membuka proxy lokal
        if (EnginePrefs.isProxyModeEnabled(ctx)) {
            EnginePrefs.setProxyModeEnabled(ctx, false)
            ConnectionModeSync.notifyChanged()
        }

        isConnecting = true
        statusDetailMessage = "TUN→Proxy (${pProtoName.uppercase()} $pHost:$pPort) • menguji proxy..."
        stopRealtimePing()
        syncWatchdog(true)
        refreshHeroState()

        viewLifecycleOwner.lifecycleScope.launch {
            val testRes = withContext(Dispatchers.IO) {
                ProxyTunnelConnector.testProxy(
                    proxyHost = pHost,
                    proxyPort = pPort,
                    protocol = pProto,
                    username = pUser,
                    password = pPass
                )
            }
            if (!isAdded || _binding == null) return@launch

            if (!testRes.alive) {
                userWantsConnected = false
                resetConnectingState("Proxy tidak merespons: ${testRes.message}")
                return@launch
            }

            // Proxy hidup — jalankan tunnel TUN-to-Proxy via AltTunnelVpnService
            val conn = selectedServer
            val rules = if (conn != null) {
                withContext(Dispatchers.IO) {
                    TunnelConfigApplicator.resolveRules(
                        context = ctx.applicationContext,
                        serverIp = conn.ip.orEmpty(),
                        countryCode = conn.countryShort.orEmpty(),
                        dataUtil = dataUtil
                    )
                }
            } else null

            val label = "TUN→Proxy (${pProtoName.uppercase()})"
            val serverHost = "$pHost:$pPort"
            val targetHost = conn?.ip.orEmpty().ifBlank { pHost }
            val cfg = AltEngineConfig(
                host = targetHost,
                fallbackIp = conn?.ip.orEmpty(),
                port = if (conn != null && conn.tcpPort > 0) conn.tcpPort else 443,
                useUdp = false,
                ovpnRawConfig = conn?.getOpenVpnConfigDataString(),
                trustAllCerts = dataUtil.isTrustAllCerts,
                pppAuthTimeoutSec = 35,
                proxyEnabled = true,
                proxyHost = pHost,
                proxyPort = pPort,
                proxyUser = pUser,
                proxyPass = pPass
            )

            AppLogger.info("TUN→Proxy", "Proxy OK (${testRes.latencyMs}ms) — membentuk tun0 lewat $pProtoName://$pHost:$pPort")
            AltTunnelStateHub.markStarting(label, serverHost, targetHost, "TUN-to-Proxy", FreeProxyRepository.getSelectedCountry(ctx))
            AltTunnelVpnService.start(
                ctx = ctx,
                options = buildAltOptions(label, rules, defaultMtu = 1400)
            ) { protector, log ->
                AltTunnelStateHub.wrap(
                    label, serverHost, targetHost, "TUN-to-Proxy", FreeProxyRepository.getSelectedCountry(ctx),
                    "", "", "",
                    VpnEngineRouter.buildSstpTunnel(cfg, log, protector, chainWgProfile = null)
                )
            }
        }
    }

    private fun startLocalProxyOnly() {
        val ctx = context?.applicationContext ?: return
        isConnecting = true
        stopRealtimePing()
        statusDetailMessage = "Membuka tunnel & Proxy Lokal (tanpa VPN TUN)..."
        refreshHeroState()

        val port = EnginePrefs.getProxyPort(ctx)
        val lanShare = EnginePrefs.isProxyLanShare(ctx)
        val bindHost = if (lanShare) "0.0.0.0" else "127.0.0.1"
        val auth = EnginePrefs.getProxyAuth(ctx)
        val protocol = selectedProtocol
        val logger = createEngineLogger("ProxyMode")

        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    localProxyServer?.stop(); localProxyServer = null
                    localNetStack?.close(); localNetStack = null
                    localProxyTunnel?.let { runCatching { it.disconnect() } }; localProxyTunnel = null

                    val chainWg = activeChainProfileOrNull()
                    val tunnel: IpTunnel = when (protocol) {
                        DashboardProtocol.WIREGUARD -> {
                            val entry = selectedWgServer ?: throw IllegalStateException("Pilih config WireGuard terlebih dahulu")
                            val baseProfile = WgPublicListFetcher.loadFullProfile(ctx, entry) ?: throw IllegalStateException("Konfigurasi WireGuard tidak valid")
                            val overrideStr = EnginePrefs.getWarpEndpointOverride(ctx).trim()
                            val endpointOverride = if (overrideStr.isNotBlank() && overrideStr.contains(':')) {
                                runCatching {
                                    val h = overrideStr.substringBeforeLast(':').removePrefix("[").removeSuffix("]")
                                    val p = overrideStr.substringAfterLast(':').toInt()
                                    InetSocketAddress(h, p)
                                }.getOrNull()
                            } else null
                            VpnEngineRouter.buildWireGuardTunnel(baseProfile, logger, SocketProtector.NONE, endpointOverride)
                        }
                        DashboardProtocol.OPENVPN_TCP, DashboardProtocol.OPENVPN_UDP -> {
                            val conn = selectedServer ?: throw IllegalStateException("Pilih server terlebih dahulu")
                            val useUdp = protocol == DashboardProtocol.OPENVPN_UDP
                            val raw = if (useUdp) conn.openVpnConfigDataUdp else conn.getOpenVpnConfigDataString()
                            val ovpnPort = if (useUdp) (if (conn.udpPort > 0) conn.udpPort else 1194) else (if (conn.tcpPort > 0) conn.tcpPort else 443)
                            val cfg = buildAltConfig(conn, port = ovpnPort, useUdp = useUdp, ovpnRaw = raw)
                            VpnEngineRouter.buildAltOpenVpnTunnel(cfg, logger, SocketProtector.NONE, chainWgProfile = chainWg)
                        }
                        DashboardProtocol.MS_SSTP -> {
                            val conn = selectedServer ?: throw IllegalStateException("Pilih server terlebih dahulu")
                            val cfg = buildAltConfig(conn, port = if (conn.seTcpPort > 0) conn.seTcpPort else 443)
                            VpnEngineRouter.buildSstpTunnel(cfg, logger, SocketProtector.NONE, chainWgProfile = chainWg)
                        }
                        DashboardProtocol.L2TP -> {
                            val conn = selectedServer ?: throw IllegalStateException("Pilih server terlebih dahulu")
                            val cfg = buildAltConfig(conn, port = 1701, useUdp = true)
                            VpnEngineRouter.buildL2tpTunnel(cfg, logger, SocketProtector.NONE, chainWgProfile = chainWg)
                        }
                        DashboardProtocol.PROXY_TO_VPN,
                        DashboardProtocol.SOFTETHER_TCP,
                        DashboardProtocol.SOFTETHER_UDP -> {
                            throw IllegalStateException("Proxy Mode (No TUN) mendukung WireGuard, OpenVPN, MS-SSTP, dan L2TP/IPsec")
                        }
                    }

                    val info = tunnel.connect()
                    val localIp = info.localIPv4 ?: throw IllegalStateException("Tunnel tidak memberikan alamat IPv4 lokal")
                    val stack = TunnelNetStack(localIp = localIp, mtu = 1400, sendPacket = { buf, off, len -> tunnel.sendIpPacket(buf, off, len) }, log = logger)
                    tunnel.packetSink = { buf, off, len -> stack.input(buf, off, len) }
                    val dns = TunnelDns(stack, info.dnsServers, logger)
                    val dialer = TunnelDialer(stack, dns)

                    val server = ProxyServerEngine(
                        tunnelDialer = dialer,
                        directDialer = SocketDialer(protect = null),
                        bindAddress = InetAddress.getByName(bindHost),
                        port = port,
                        log = logger,
                        appName = "VPNGATEr",
                        auth = auth,
                        privateOnly = lanShare
                    )
                    server.start()

                    localProxyTunnel = tunnel
                    localNetStack = stack
                    localProxyServer = server
                    "$bindHost:${server.boundPort} (${localIp.hostAddress})"
                }
            }
            if (!isAdded || _binding == null) return@launch
            result.onSuccess { endpoint ->
                isConnecting = false
                isLocalProxyRunning = true
                localProxyEndpoint = endpoint
                markSessionConnected()
                statusDetailMessage = "Terhubung • Proxy Mode (No TUN) $endpoint"
                refreshHeroState()
            }.onFailure { err ->
                localProxyServer?.stop(); localProxyServer = null
                localNetStack?.close(); localNetStack = null
                localProxyTunnel?.let { runCatching { it.disconnect() } }; localProxyTunnel = null
                isLocalProxyRunning = false
                localProxyEndpoint = ""
                userWantsConnected = false
                resetConnectingState("Gagal membuka Proxy Mode: ${err.message}")
            }
        }
    }

    private fun prepareAndConnect(protocol: DashboardProtocol) {
        if (isLocalProxyModeEnabled() && protocol != DashboardProtocol.PROXY_TO_VPN) {
            startLocalProxyOnly()
            return
        }
        pendingConnectProtocol = protocol
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val prepareIntent = VpnService.prepare(requireContext())
        if (prepareIntent != null) {
            try { vpnPermissionLauncher.launch(prepareIntent) } catch (_: ActivityNotFoundException) {
                userWantsConnected = false; wasSessionConnected = false
                resetConnectingState("Perangkat tidak mendukung VpnService")
            }
        } else {
            executeProtocolConnect(protocol)
        }
    }

    private fun executeProtocolConnect(protocol: DashboardProtocol) {
        if (protocol == DashboardProtocol.PROXY_TO_VPN) {
            startProxyToVpnConnection()
            return
        }
        if (isLocalProxyModeEnabled()) {
            startLocalProxyOnly()
            return
        }
        if (protocol == DashboardProtocol.WIREGUARD) {
            startWireGuardConnection()
            return
        }
        val conn = selectedServer ?: return
        isConnecting = true
        statusDetailMessage = "Menyiapkan koneksi ${currentEngineSubtitle().replace("\n", " • ")}..."
        stopRealtimePing()
        dataUtil.lastVPNConnection = conn
        TunnelConfigPrefs.setSelectedServerHost(requireContext(), conn.calculateHostName)
        syncWatchdog(true)
        refreshHeroState()

        connectTimeoutJob?.cancel()
        connectTimeoutJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(35_000L)
            if (isAdded && _binding != null && isConnecting && !isTunnelFullyConnected()) {
                isConnecting = false
                if (userWantsConnected && wasSessionConnected && EnginePrefs.isAutoRetryEnabled(requireContext())) {
                    scheduleReconnectAfterDrop("Timeout reconnect")
                } else {
                    userWantsConnected = false
                    if (isNativeOvpnChained) { WireGuardChainManager.stopActiveNativeRelay(); isNativeOvpnChained = false }
                    resetConnectingState("Timeout — tunnel VPN belum terbentuk")
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context?.applicationContext ?: return@launch

            if (isUpstreamProxyConfigured() && isProxySupportedForProtocol(protocol)) {
                val pHost = EnginePrefs.getUpstreamProxyHost(ctx).trim()
                val pPort = EnginePrefs.getUpstreamProxyPort(ctx)
                if (isLoopbackHost(pHost)) {
                    val reachable = withContext(Dispatchers.IO) { isLocalPortListening(pHost, pPort) }
                    if (!reachable) {
                        userWantsConnected = false
                        val msg = "Upstream Proxy $pHost:$pPort tidak aktif. Nyalakan proxy tersebut atau matikan Upstream Proxy di Pengaturan."
                        AppLogger.error("UpProxy", msg)
                        if (isAdded && _binding != null) resetConnectingState(msg)
                        return@launch
                    }
                }
            }

            val rules = withContext(Dispatchers.IO) {
                TunnelConfigApplicator.resolveRules(context = ctx, serverIp = conn.ip.orEmpty(), countryCode = conn.countryShort.orEmpty(), dataUtil = dataUtil)
            }
            if (!isAdded || _binding == null) return@launch

            when (protocol) {
                DashboardProtocol.OPENVPN_TCP -> startOpenVpnConnection(conn, useUdp = false, rules = rules)
                DashboardProtocol.OPENVPN_UDP -> startOpenVpnConnection(conn, useUdp = true, rules = rules)
                DashboardProtocol.SOFTETHER_TCP -> startSoftEtherConnection(conn, useTcp = true, rules = rules)
                DashboardProtocol.SOFTETHER_UDP -> startSoftEtherConnection(conn, useTcp = false, rules = rules)
                DashboardProtocol.MS_SSTP -> startSstpConnection(conn, rules = rules)
                DashboardProtocol.L2TP -> startL2tpConnection(conn, rules = rules)
                DashboardProtocol.WIREGUARD, DashboardProtocol.PROXY_TO_VPN -> Unit
            }
        }
    }

    private fun buildAltOptions(label: String, rules: ResolvedTunnelRules?, defaultMtu: Int = 1400): AltTunnelOptions {
        val ctx = requireContext()
        val dns = listOfNotNull(rules?.primaryDnsV4, rules?.secondaryDnsV4).filter { it.isNotBlank() }
        val excluded = if (rules != null) TunnelConfigApplicator.buildSoftEtherExcludedApps(ctx, rules).toSet() else emptySet()
        return AltTunnelOptions(
            label = label,
            mtu = rules?.mtuValue ?: defaultMtu,
            dnsServers = dns,
            excludedApps = excluded,
            bypassLan = TunnelConfigPrefs.isBypassLanEnabled(ctx),
            enableIpv6 = rules?.ipMode != IpRoutingMode.IPV4_ONLY
        )
    }

    private fun buildAltConfig(conn: VPNGateConnection, port: Int, useUdp: Boolean = false, ovpnRaw: String? = null): AltEngineConfig {
        val ctx = requireContext()
        val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
        val host = if (useDomain) conn.calculateHostName else conn.ip.orEmpty().ifBlank { conn.calculateHostName }
        val allowProxy = isUpstreamProxyConfigured()
        return AltEngineConfig(
            host = host, fallbackIp = conn.ip.orEmpty(), port = port, useUdp = useUdp,
            username = "vpn", password = "vpn", psk = "vpn", sni = conn.calculateHostName,
            trustAllCerts = dataUtil.isTrustAllCerts,
            pppAuthTimeoutSec = if (allowProxy) 35 else 25,
            enableIpv6 = TunnelConfigPrefs.getIpRoutingMode(ctx) != IpRoutingMode.IPV4_ONLY,
            ovpnRawConfig = ovpnRaw,
            proxyEnabled = allowProxy,
            proxyHost = EnginePrefs.getUpstreamProxyHost(ctx),
            proxyPort = EnginePrefs.getUpstreamProxyPort(ctx),
            proxyUser = EnginePrefs.getUpstreamProxyUser(ctx),
            proxyPass = EnginePrefs.getUpstreamProxyPass(ctx)
        )
    }

    private fun startWireGuardConnection() {
        val ctx = requireContext()
        val entry = selectedWgServer ?: run { showWireGuardListDialog(); return }
        val baseProfile = WgPublicListFetcher.loadFullProfile(ctx, entry) ?: run { resetConnectingState("Konfigurasi WireGuard tidak valid"); return }

        // Pastikan mode WireGuard selalu penuh (bukan DNS Only)
        val rawCfMode = EnginePrefs.getCloudflareMode(ctx)
        val cfMode = if (rawCfMode == CloudflareMode.DNS_ONLY) {
            EnginePrefs.setCloudflareMode(ctx, CloudflareMode.WARP_TUNNEL)
            CloudflareMode.WARP_TUNNEL
        } else rawCfMode

        val overrideStr = EnginePrefs.getWarpEndpointOverride(ctx).trim()
        val endpointOverride: InetSocketAddress? = if (overrideStr.isNotBlank() && overrideStr.contains(':')) {
            runCatching {
                val hostPart = overrideStr.substringBeforeLast(':').removePrefix("[").removeSuffix("]")
                val portPart = overrideStr.substringAfterLast(':').toInt()
                InetSocketAddress(hostPart, portPart)
            }.getOrNull()
        } else null
        val profile = if (cfMode == CloudflareMode.WARP_ANTI_FILTER && !baseProfile.hasNoise && !baseProfile.isAmnezia) {
            baseProfile.copy(noiseMode = "m4", noiseCount = "4", noiseSize = "40-100", noiseDelay = "1-5")
        } else baseProfile
        val err = profile.validate()
        if (err != null) { resetConnectingState(err); return }

        val wgEndpoint = overrideStr.ifBlank { profile.endpoint }
        val excluded = if (TunnelConfigPrefs.isAppFilterEnabled(ctx)) {
            TunnelConfigPrefs.getActiveAppProfile(ctx)?.let { ap -> if (ap.mode == FilterMode.BLACKLIST) ap.packages.toSet() else emptySet() }.orEmpty()
        } else emptySet()

        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "wireguard")
        isConnecting = true
        statusDetailMessage = "Menghubungkan WireGuard (${cfMode.label}) ke $wgEndpoint..."
        syncWatchdog(true)
        AltTunnelStateHub.markStarting("WireGuard", entry.name, wgEndpoint, "WireGuard / WARP", "", operatorText = entry.source)
        refreshHeroState()

        AltTunnelVpnService.start(
            ctx = ctx,
            options = AltTunnelOptions(label = "WireGuard", mtu = profile.effectiveMtu, dnsServers = profile.dns.ifEmpty { listOf("1.1.1.1", "1.0.0.1") }, excludedApps = excluded, bypassLan = TunnelConfigPrefs.isBypassLanEnabled(ctx), enableIpv6 = profile.hasIpv6Address)
        ) { protector, log ->
            AltTunnelStateHub.wrap("WireGuard", entry.name, wgEndpoint, "WireGuard / WARP", "", operatorText = entry.source,
                tunnel = VpnEngineRouter.buildWireGuardTunnel(profile, log, protector, endpointOverride = endpointOverride))
        }
    }

    private fun startOpenVpnConnection(conn: VPNGateConnection, useUdp: Boolean, rules: ResolvedTunnelRules) {
        val raw = if (useUdp) conn.openVpnConfigDataUdp else conn.getOpenVpnConfigDataString()
        val chosenEngine = VpnEngineRouter.activeOpenVpnChoice(requireContext())
        val chainWg = activeChainProfileOrNull()
        val proxyOn = isUpstreamProxyConfigured()

        if (chosenEngine == OpenVpnEngineType.ALT_PURE_KOTLIN) {
            val port = if (useUdp) (if (conn.udpPort > 0) conn.udpPort else 1194) else (if (conn.tcpPort > 0) conn.tcpPort else 443)
            val cfg = buildAltConfig(conn, port = port, useUdp = useUdp, ovpnRaw = raw)
            val engineLabel = buildString {
                append(if (useUdp) "OpenVPN-Alt UDP" else "OpenVPN-Alt TCP")
                if (chainWg != null) append(" + WG")
                if (proxyOn) append(" • UpProxy")
            }
            dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, useUdp)
            dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn_alt")
            statusDetailMessage = if (proxyOn) "$engineLabel: menghubungkan via proxy ${cfg.proxyHost}:${cfg.proxyPort}..." else "$engineLabel: menghubungkan ke ${cfg.host}:$port..."
            AltTunnelStateHub.markStarting(engineLabel, conn.calculateHostName, conn.ip.orEmpty(), conn.countryLong.orEmpty(), conn.countryShort.orEmpty(), conn.pingAsString.orEmpty(), conn.scoreAsString.orEmpty(), conn.operator.orEmpty())
            refreshHeroState()
            AltTunnelVpnService.start(requireContext(), buildAltOptions(engineLabel, rules, defaultMtu = if (chainWg != null) 1220 else 1400)) { protector, log ->
                AltTunnelStateHub.wrap(engineLabel, conn.calculateHostName, conn.ip.orEmpty(), conn.countryLong.orEmpty(), conn.countryShort.orEmpty(), conn.pingAsString.orEmpty(), conn.scoreAsString.orEmpty(), conn.operator.orEmpty(),
                    VpnEngineRouter.buildAltOpenVpnTunnel(cfg, log, protector, chainWgProfile = chainWg))
            }
            return
        }

        if (raw.isNullOrBlank()) { resetConnectingState("Profil OpenVPN tidak tersedia"); return }
        if (chainWg != null) {
            val ctx = requireContext()
            val logger = createEngineLogger("WG-Chain")
            statusDetailMessage = "Membuka outer WireGuard (${chainWg.name}) untuk OpenVPN Native..."
            refreshHeroState()
            viewLifecycleOwner.lifecycleScope.launch {
                val rewrittenRes = withContext(Dispatchers.IO) {
                    runCatching {
                        val rem = WireGuardChainManager.extractFirstOvpnRemote(raw)
                        val rHost = rem?.first ?: conn.ip.orEmpty().ifBlank { conn.calculateHostName }
                        val rPort = rem?.second ?: (if (useUdp) conn.udpPort else conn.tcpPort).takeIf { it > 0 } ?: 1194
                        WireGuardChainManager.prepareOvpnForChain(ctx, raw, rHost, rPort, useUdp, logger)
                    }
                }
                if (!isAdded || _binding == null) return@launch
                rewrittenRes.onSuccess { chainedOvpn -> isNativeOvpnChained = true; launchNativeOpenVpn(conn, chainedOvpn, useUdp, rules, isChained = true) }
                    .onFailure { err -> isNativeOvpnChained = false; resetConnectingState("Gagal WG-Chain OpenVPN: ${err.message}") }
            }
            return
        }
        isNativeOvpnChained = false
        launchNativeOpenVpn(conn, raw, useUdp, rules, isChained = false)
    }

    private fun launchNativeOpenVpn(conn: VPNGateConnection, ovpnText: String, useUdp: Boolean, rules: ResolvedTunnelRules, isChained: Boolean) {
        val ctx = requireContext()
        val proxyOn = !isChained && isUpstreamProxyConfigured()
        val effectiveOvpn = if (proxyOn) {
            injectHttpProxyIntoOvpn(ovpnText, EnginePrefs.getUpstreamProxyHost(ctx).trim(), EnginePrefs.getUpstreamProxyPort(ctx), EnginePrefs.getUpstreamProxyUser(ctx), EnginePrefs.getUpstreamProxyPass(ctx))
        } else ovpnText

        try {
            val cp = ConfigParser()
            cp.parseConfig(InputStreamReader(ByteArrayInputStream(effectiveOvpn.toByteArray())))
            val profile = cp.convertProfile().apply {
                mName = conn.getName(useUdp) + (if (isChained) " + WG" else "") + (if (proxyOn) " (Proxy)" else "")
                mCompatMode = App.VPN_PROFILE_COMPAT_MODE_24X
            }
            TunnelConfigApplicator.applyToOpenVpn(ctx, profile, rules, excludeAppsManager)
            ProfileManager.setTemporaryProfile(ctx.applicationContext, profile)
            dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, useUdp)
            dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn")
            statusDetailMessage = "Memulai OpenVPN Native (${if (useUdp) "UDP" else "TCP"})${if (isChained) " + WG" else ""}${if (proxyOn) " via Proxy" else ""}..."
            VPNLaunchHelper.startOpenVpn(profile, ctx.applicationContext, null, false)
        } catch (e: Exception) {
            if (isChained) { WireGuardChainManager.stopActiveNativeRelay(); isNativeOvpnChained = false }
            resetConnectingState("Gagal OpenVPN: ${e.message}")
        }
    }

    private fun startSoftEtherConnection(conn: VPNGateConnection, useTcp: Boolean, rules: ResolvedTunnelRules) {
        val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
        val serverHost = if (useDomain) conn.calculateHostName else conn.ip.orEmpty().ifBlank { conn.calculateHostName }
        val effectiveSeTcp = if (conn.seTcpPort > 0) conn.seTcpPort else 443
        val effectiveSeUdp = if (conn.seUdpPort > 0) conn.seUdpPort else 443
        val config = ConnectionConfig(
            serverHost = serverHost, serverPort = if (useTcp) effectiveSeTcp else effectiveSeUdp,
            username = "vpn", password = "vpn", virtualHub = "vpngate", sessionName = conn.getName(!useTcp, true),
            localAddress = "10.21.0.2", prefixLength = 19, dnsServer = rules.primaryDnsV4, secondaryDnsServer = rules.secondaryDnsV4,
            routes = TunnelConfigApplicator.buildSoftEtherRoutes(rules), mtu = rules.mtuValue,
            excludedApps = TunnelConfigApplicator.buildSoftEtherExcludedApps(requireContext(), rules),
            isMetered = false, useTcp = useTcp, udpPort = effectiveSeUdp, udpOnly = conn.isUdpOnly,
            clientProductName = "VPNGATEr", clientVersion = BuildConfig.VERSION_NAME, clientBuild = BuildConfig.VERSION_CODE
        )
        SoftEtherVpnService.notificationTargetActivity = DetailActivity::class.java
        val intent = Intent(requireContext(), SoftEtherVpnService::class.java).apply {
            action = SoftEtherVpnService.ACTION_CONNECT
            putExtra(SoftEtherVpnService.EXTRA_CONFIG, config)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) requireContext().startForegroundService(intent) else requireContext().startService(intent)
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, !useTcp)
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_SOFTETHER_USE_UDP, !useTcp)
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "softether")
        statusDetailMessage = "Memulai SoftEther (${if (useTcp) "TCP" else "UDP"})..."
    }

    private fun startSstpConnection(conn: VPNGateConnection, rules: ResolvedTunnelRules) {
        val chainWg = activeChainProfileOrNull()
        val proxyOn = isUpstreamProxyConfigured()
        val chosenSstp = if (chainWg != null) SstpEngineType.ALT_PURE_KOTLIN else VpnEngineRouter.activeSstpChoice(requireContext())

        if (chosenSstp == SstpEngineType.ALT_PURE_KOTLIN) {
            val sstpPort = if (conn.seTcpPort > 0) conn.seTcpPort else 443
            val cfg = buildAltConfig(conn, port = sstpPort)
            val label = buildString {
                append("SSTP-Alt")
                if (chainWg != null) append(" + WG")
                if (proxyOn) append(" • UpProxy")
            }
            dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "sstp_alt")
            statusDetailMessage = if (proxyOn) "$label: menghubungkan via proxy ${cfg.proxyHost}:${cfg.proxyPort}..." else "$label: menghubungkan ke ${cfg.host}:$sstpPort..."
            AltTunnelStateHub.markStarting(label, conn.calculateHostName, conn.ip.orEmpty(), conn.countryLong.orEmpty(), conn.countryShort.orEmpty(), conn.pingAsString.orEmpty(), conn.scoreAsString.orEmpty(), conn.operator.orEmpty())
            refreshHeroState()
            AltTunnelVpnService.start(requireContext(), buildAltOptions(label, rules, defaultMtu = if (chainWg != null) 1220 else 1400)) { protector, log ->
                AltTunnelStateHub.wrap(label, conn.calculateHostName, conn.ip.orEmpty(), conn.countryLong.orEmpty(), conn.countryShort.orEmpty(), conn.pingAsString.orEmpty(), conn.scoreAsString.orEmpty(), conn.operator.orEmpty(),
                    VpnEngineRouter.buildSstpTunnel(cfg, log, protector, chainWgProfile = chainWg))
            }
            return
        }

        val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
        val targetHost = if (useDomain) conn.calculateHostName else conn.ip.orEmpty().ifBlank { conn.calculateHostName }
        TunnelConfigApplicator.applyToSstpPrefs(requireContext(), prefs, targetHost, conn.countryShort.orEmpty(), conn.getName(false), if (conn.seTcpPort > 0) conn.seTcpPort else 443, rules)
        SstpVpnService.notificationTargetActivity = DetailActivity::class.java
        SstpVpnService.mDisplaySpeed = dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, true)
        val intent = Intent(requireContext().applicationContext, SstpVpnService::class.java).apply { action = DetailActivity.ACTION_VPN_CONNECT }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) requireContext().applicationContext.startForegroundService(intent) else requireContext().applicationContext.startService(intent)
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "sstp")
        statusDetailMessage = "Memulai MS-SSTP (kittoku) ke $targetHost..."
    }

    private fun startL2tpConnection(conn: VPNGateConnection, rules: ResolvedTunnelRules) {
        val chainWg = activeChainProfileOrNull()
        val proxyOn = isUpstreamProxyConfigured()
        val cfg = buildAltConfig(conn, port = 1701, useUdp = true)
        val label = buildString {
            append("L2TP/IPsec")
            if (chainWg != null) append(" + WG")
            if (proxyOn) append(" • UpProxy")
        }
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "l2tp")
        statusDetailMessage = if (proxyOn) "$label: menghubungkan via proxy ${cfg.proxyHost}:${cfg.proxyPort}..." else "$label: menghubungkan ke ${cfg.host}:1701..."
        AltTunnelStateHub.markStarting(label, conn.calculateHostName, conn.ip.orEmpty(), conn.countryLong.orEmpty(), conn.countryShort.orEmpty(), conn.pingAsString.orEmpty(), conn.scoreAsString.orEmpty(), conn.operator.orEmpty())
        refreshHeroState()
        AltTunnelVpnService.start(requireContext(), buildAltOptions(label, rules, defaultMtu = if (chainWg != null) 1220 else 1400)) { protector, log ->
            AltTunnelStateHub.wrap(label, conn.calculateHostName, conn.ip.orEmpty(), conn.countryLong.orEmpty(), conn.countryShort.orEmpty(), conn.pingAsString.orEmpty(), conn.scoreAsString.orEmpty(), conn.operator.orEmpty(),
                VpnEngineRouter.buildL2tpTunnel(cfg, log, protector, chainWgProfile = chainWg))
        }
    }

    private fun resetConnectingState(toastMessage: String? = null) {
        connectTimeoutJob?.cancel()
        if (isTunnelFullyConnected()) { refreshHeroState(); return }
        isConnecting = false
        statusDetailMessage = toastMessage ?: "Siap terhubung"
        refreshHeroState()
        if (!toastMessage.isNullOrBlank() && isAdded) Toast.makeText(requireContext(), toastMessage, Toast.LENGTH_SHORT).show()
    }

    private fun disconnectAllVpns() {
        userWantsConnected = false; wasSessionConnected = false; isNativeOvpnChained = false
        foregroundRetryAttempt = 0; autoRetryJob?.cancel(); connectTimeoutJob?.cancel()
        isConnecting = false
        isOpenVpnConnected = false; isSoftEtherConnected = false; isSstpConnected = false
        isL2tpConnected = false; isWgConnected = false; isAltConnected = false
        isLocalProxyRunning = false; localProxyEndpoint = ""
        localProxyServer?.let { localProxyServer = null; runCatching { it.stop() } }
        localNetStack?.let { localNetStack = null; runCatching { it.close() } }
        localProxyTunnel?.let { localProxyTunnel = null; runCatching { it.disconnect() } }
        syncWatchdog(false)
        statusDetailMessage = "Memutuskan koneksi..."
        WireGuardChainManager.stopActiveNativeRelay()
        AltTunnelStateHub.markDisconnected()
        runCatching { AltTunnelVpnService.stop(requireContext()) }
        activeCustomTunnel?.let { activeCustomTunnel = null; runCatching { it.disconnect() } }
        refreshHeroState()
        try { ProfileManager.setConnectedVpnProfileDisconnected(requireContext()); openVpnService?.stopVPN(false) } catch (_: RemoteException) {} catch (_: Exception) {}
        try { requireContext().startService(Intent(requireContext(), SoftEtherVpnService::class.java).apply { action = SoftEtherVpnService.ACTION_DISCONNECT }) } catch (_: Exception) {}
        try { requireContext().startService(Intent(requireContext(), SstpVpnService::class.java).apply { action = DetailActivity.ACTION_VPN_DISCONNECT }) } catch (_: Exception) {}
        Handler(Looper.getMainLooper()).postDelayed({
            if (!userWantsConnected) { statusDetailMessage = "Siap terhubung"; refreshHeroState() }
        }, 600)
    }

    override fun updateState(state: String?, logmessage: String?, localizedResId: Int, level: ConnectionStatus?, intent: Intent?) {
        if (!isAdded || _binding == null) return
        activity?.runOnUiThread {
            val readableMsg = logmessage?.takeIf { it.isNotBlank() } ?: state?.takeIf { it.isNotBlank() }
            when (level) {
                ConnectionStatus.LEVEL_CONNECTED -> {
                    if (isSystemVpnActive(allowTunFallback = true)) {
                        connectTimeoutJob?.cancel(); isConnecting = false; isOpenVpnConnected = true
                        markSessionConnected()
                        val useUdp = dataUtil.getBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, false)
                        statusDetailMessage = "Terhubung melalui ${if (useUdp) "OpenVPN UDP" else "OpenVPN TCP"}${if (isNativeOvpnChained) " + WG" else ""}"
                    } else {
                        isConnecting = true; isOpenVpnConnected = false; statusDetailMessage = "Menunggu tunnel OpenVPN terbentuk..."
                    }
                }
                ConnectionStatus.LEVEL_CONNECTING_SERVER_REPLIED,
                ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET,
                ConnectionStatus.LEVEL_START -> {
                    isConnecting = true; isOpenVpnConnected = false
                    statusDetailMessage = readableMsg ?: "Menghubungkan ke server OpenVPN..."
                }
                ConnectionStatus.LEVEL_NOTCONNECTED,
                ConnectionStatus.LEVEL_AUTH_FAILED -> {
                    val wasConnectingNow = isConnecting
                    if (isNativeOvpnChained && wasConnectingNow && level == ConnectionStatus.LEVEL_NOTCONNECTED && !wasSessionConnected) {
                        statusDetailMessage = readableMsg ?: "Membentuk sesi OpenVPN Native + WG..."
                        refreshHeroState()
                        return@runOnUiThread
                    }
                    connectTimeoutJob?.cancel(); isConnecting = false; isOpenVpnConnected = false
                    if (isNativeOvpnChained && (!userWantsConnected || level == ConnectionStatus.LEVEL_AUTH_FAILED)) {
                        WireGuardChainManager.stopActiveNativeRelay(); isNativeOvpnChained = false
                    }
                    if (!isSoftEtherConnected && !isSstpConnected && !isL2tpConnected && !isWgConnected && !isAltConnected && !isLocalProxyRunning) {
                        if (userWantsConnected && wasSessionConnected) scheduleReconnectAfterDrop(readableMsg ?: "OpenVPN terputus")
                        else { syncWatchdog(false); statusDetailMessage = readableMsg ?: "Siap terhubung" }
                    }
                }
                else -> if (!readableMsg.isNullOrBlank() && isConnecting) statusDetailMessage = readableMsg
            }
            refreshHeroState()
        }
    }

    override fun setConnectedVPN(uuid: String?) = Unit

    @Suppress("DEPRECATION")
    private fun isSystemVpnActive(allowTunFallback: Boolean): Boolean {
        val ctx = context ?: return false
        return try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
            synchronized(activeVpnNetworks) {
                val it = activeVpnNetworks.iterator()
                while (it.hasNext()) {
                    val net = it.next()
                    val caps = try { cm.getNetworkCapabilities(net) } catch (_: Exception) { null }
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true
                    else if (caps == null) it.remove()
                }
            }
            if (cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return true
            for (net in try { cm.allNetworks } catch (_: Exception) { emptyArray() }) {
                if (try { cm.getNetworkCapabilities(net) } catch (_: Exception) { null }?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return true
            }
            if (allowTunFallback) hasActiveTunOrPppInterface() else false
        } catch (_: Exception) {
            if (allowTunFallback) hasActiveTunOrPppInterface() else false
        }
    }

    private fun hasActiveTunOrPppInterface(): Boolean {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                val name = nif.name?.lowercase().orEmpty()
                if ((name.startsWith("tun") || name.startsWith("ppp")) && nif.isUp && !nif.isLoopback &&
                    nif.interfaceAddresses.any { it.address != null && !it.address.isLoopbackAddress }
                ) return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun isTunnelFullyConnected(): Boolean {
        if (isLocalProxyRunning) return true
        val ovpnRawActive = try { VpnStatus.isVPNActive() } catch (_: Exception) { false }
        val sstpRawActive = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
        val altSnap = AltTunnelStateHub.currentSnapshot
        val altEngineConnected = altSnap.isConnected || (altSnap.isNegotiated && AltTunnelVpnService.isRunning)
        val ownAllowFallback = isConnecting || ovpnRawActive || sstpRawActive || isSoftEtherConnected || isL2tpConnected || isWgConnected || isAltConnected || altSnap.isActiveOrPending
        val sysVpn = isSystemVpnActive(allowTunFallback = ownAllowFallback)
        return isSoftEtherConnected || (altEngineConnected && (altSnap.isConnected || sysVpn)) || (ovpnRawActive && sysVpn) || (sstpRawActive && sysVpn)
    }

    private fun refreshHeroState() {
        val b = _binding ?: return
        val ovpnRawActive = try { VpnStatus.isVPNActive() } catch (_: Exception) { false }
        val sstpRawActive = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
        var altSnap = AltTunnelStateHub.currentSnapshot
        val allowFallback = isConnecting || ovpnRawActive || sstpRawActive || isSoftEtherConnected || isL2tpConnected || isWgConnected || isAltConnected || altSnap.isActiveOrPending
        val sysVpn = isSystemVpnActive(allowTunFallback = allowFallback)

        if (altSnap.isNegotiated && sysVpn && AltTunnelVpnService.isRunning) {
            AltTunnelStateHub.promoteConnectedIfNegotiated(altSnap.sessionId)
            altSnap = AltTunnelStateHub.currentSnapshot
        }

        val altLabel = altSnap.engineLabel
        val altEngineConnected = altSnap.isConnected || (altSnap.isNegotiated && sysVpn && AltTunnelVpnService.isRunning)
        isL2tpConnected = altEngineConnected && altLabel.contains("L2TP", ignoreCase = true)
        isWgConnected = altEngineConnected && altLabel.startsWith("WireGuard", ignoreCase = true)
        isAltConnected = altEngineConnected && !isL2tpConnected && !isWgConnected

        isOpenVpnConnected = ovpnRawActive && sysVpn
        isSstpConnected = sstpRawActive && sysVpn

        val connected = isLocalProxyRunning || isOpenVpnConnected || isSstpConnected || isSoftEtherConnected || altEngineConnected
        val awaitingTunnel = !connected && (isConnecting || ovpnRawActive || sstpRawActive || altSnap.isConnecting || autoRetryJob?.isActive == true)
        val isExternalVpnActive = sysVpn && !connected && !awaitingTunnel

        val dotDrawable = (b.viewStatusDot.background as? GradientDrawable)
            ?: GradientDrawable().apply { shape = GradientDrawable.OVAL }

        when {
            connected -> {
                stopRealtimePing(); connectTimeoutJob?.cancel(); isConnecting = false
                if (!wasSessionConnected) markSessionConnected()
                if (!statusDetailMessage.startsWith("Terhubung")) {
                    statusDetailMessage = when {
                        isLocalProxyRunning -> "Terhubung • Proxy Lokal (No TUN) $localProxyEndpoint"
                        isSstpConnected -> {
                            val ip = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").orEmpty()
                            if (ip.isNotBlank()) "Terhubung • IP: $ip" else "Terhubung melalui MS-SSTP"
                        }
                        isOpenVpnConnected -> {
                            val useUdp = dataUtil.getBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, false)
                            "Terhubung melalui ${if (useUdp) "OpenVPN UDP" else "OpenVPN TCP"}${if (isNativeOvpnChained) " + WG" else ""}"
                        }
                        isSoftEtherConnected -> "Terhubung melalui SoftEther"
                        isL2tpConnected -> "Terhubung melalui $altLabel"
                        isWgConnected -> if (altSnap.assignedIp.isNotBlank()) "Terhubung • WireGuard (${altSnap.assignedIp})" else "Terhubung melalui WireGuard"
                        isAltConnected -> if (altSnap.assignedIp.isNotBlank()) "Terhubung • ${altLabel.ifBlank { currentEngineSubtitle().replace("\n", " • ") }} (${altSnap.assignedIp})" else "Terhubung melalui ${altLabel.ifBlank { currentEngineSubtitle().replace("\n", " • ") }}"
                        else -> "Terhubung • ${currentEngineSubtitle().replace("\n", " • ")}"
                    }
                }
                dotDrawable.setColor(Color.parseColor("#34D399"))
                b.viewStatusDot.background = dotDrawable
                b.txtDashboardStatus.text = "Status: Connected"
                b.txtDashboardStatus.setTextColor(Color.parseColor("#34D399"))
                b.txtDashboardStatusDetail.text = statusDetailMessage
                b.txtDashboardStatusDetail.setTextColor(Color.parseColor("#6EE7B7"))
                b.heroRingOuter.setBackgroundResource(R.drawable.bg_hero_ring_connected)
                b.txtHeroAction.text = "TAP TO DISCONNECT"
            }
            awaitingTunnel -> {
                stopRealtimePing()
                dotDrawable.setColor(Color.parseColor("#FBBF24"))
                b.viewStatusDot.background = dotDrawable
                b.txtDashboardStatus.text = if (autoRetryJob?.isActive == true) "Status: Reconnecting..." else "Status: Connecting..."
                b.txtDashboardStatus.setTextColor(Color.parseColor("#FBBF24"))
                b.txtDashboardStatusDetail.text = if (statusDetailMessage == "Siap terhubung") "Menunggu tunnel VPN terbentuk..." else statusDetailMessage
                b.txtDashboardStatusDetail.setTextColor(Color.parseColor("#FCD34D"))
                b.heroRingOuter.setBackgroundResource(R.drawable.bg_hero_ring_connecting)
                b.txtHeroAction.text = "CANCEL"
            }
            else -> {
                if (statusDetailMessage.startsWith("Terhubung") || statusDetailMessage.startsWith("Menunggu") || statusDetailMessage.startsWith("Memulai")) {
                    statusDetailMessage = "Siap terhubung"
                }
                dotDrawable.setColor(Color.parseColor(if (isExternalVpnActive) "#F59E0B" else "#F97316"))
                b.viewStatusDot.background = dotDrawable
                b.txtDashboardStatus.text = if (isExternalVpnActive) "Status: VPN Lain Aktif" else "Status: Disconnected"
                b.txtDashboardStatus.setTextColor(Color.parseColor(if (isExternalVpnActive) "#FBBF24" else "#E2E8F0"))
                b.txtDashboardStatusDetail.text = if (isExternalVpnActive) "VPN aplikasi lain aktif • ketuk untuk ambil alih" else statusDetailMessage
                b.txtDashboardStatusDetail.setTextColor(Color.parseColor(if (isExternalVpnActive) "#FCD34D" else "#94A3B8"))
                b.heroRingOuter.setBackgroundResource(R.drawable.bg_hero_ring)
                b.txtHeroAction.text = "TAP TO CONNECT"
                startRealtimePing()
            }
        }
        b.txtHeroSub.text = currentEngineSubtitle()
    }
}