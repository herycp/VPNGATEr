package com.vpngater.app.fragment

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.vpngater.app.App
import com.vpngater.app.BuildConfig
import com.vpngater.app.R
import com.vpngater.app.activities.DetailActivity
import com.vpngater.app.activities.L2TPConnectActivity
import com.vpngater.app.activities.MainActivity
import com.vpngater.app.databinding.FragmentHomeBinding
import com.vpngater.app.dialog.ServerListBottomSheetDialog
import com.vpngater.app.dialog.TunnelFeatureDialogs
import com.vpngater.app.engine.EnginePrefs
import com.vpngater.app.engine.NetGuards
import com.vpngater.app.engine.ProxyAuth
import com.vpngater.app.models.AppFilterProfile
import com.vpngater.app.models.FilterMode
import com.vpngater.app.models.HostFilterProfile
import com.vpngater.app.models.IpRoutingMode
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
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class HomeFragment : Fragment(), VpnStatus.StateListener {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private lateinit var dataUtil: DataUtil
    private lateinit var prefs: SharedPreferences
    private lateinit var excludeAppsManager: ExcludeAppsManager

    private var selectedServer: VPNGateConnection? = null
    private var selectedProtocol: DashboardProtocol = DashboardProtocol.OPENVPN_TCP
    private var openVpnService: IOpenVPNServiceInternal? = null
    private var pendingConnectProtocol: DashboardProtocol? = null

    private var isUpdatingUi = false
    private var isConnecting = false
    private var connectTimeoutJob: Job? = null
    private var statusPollJob: Job? = null

    private var isOpenVpnConnected = false
    private var isSoftEtherConnected = false
    private var isSstpConnected = false
    private var isProxyRunning = false
    private var proxyEndpointLabel: String = ""
    private var statusDetailMessage: String = "Siap terhubung"

    // Status keinginan pengguna & mekanisme Auto-Reconnect (OPSIONAL sesuai pengaturan)
    private var userWantsConnected = false
    private var lastConnectedProtocol: DashboardProtocol? = null
    private var reconnectAttempt = 0
    private var reconnectJob: Job? = null
    private var lastNotifText: String = ""

    private val activeVpnNetworks = mutableSetOf<Network>()
    private var isVpnCallbackRegistered = false

    private var pingJob: Job? = null

    private var appProfilesCache: List<AppFilterProfile> = emptyList()
    private var hostProfilesCache: List<HostFilterProfile> = emptyList()
    private var activeFilterKeyword: String = ""

    companion object {
        private const val MONITOR_NOTIF_CHANNEL_ID = "vpngater_conn_monitor"
        private const val MONITOR_NOTIF_ID = 9421
        private const val MAX_RECONNECT_ATTEMPTS = 5

        // Key pengaturan (default false / opsional)
        private const val PREF_AUTO_RECONNECT = "auto_reconnect"
        private const val PREF_KEEP_IN_BACKGROUND = "keep_in_background"
    }

    enum class DashboardProtocol(val label: String) {
        OPENVPN_TCP("OpenVPN TCP"),
        OPENVPN_UDP("OpenVPN UDP"),
        SOFTETHER_TCP("SoftEther TCP"),
        SOFTETHER_UDP("SoftEther UDP"),
        MS_SSTP("MS-SSTP"),
        L2TP("L2TP")
    }

    private fun isAutoReconnectEnabled(ctx: Context): Boolean {
        val sp = PreferenceManager.getDefaultSharedPreferences(ctx)
        return sp.getBoolean(PREF_AUTO_RECONNECT, false)
    }

    private fun isKeepInBackgroundEnabled(ctx: Context): Boolean {
        val sp = PreferenceManager.getDefaultSharedPreferences(ctx)
        return sp.getBoolean(PREF_KEEP_IN_BACKGROUND, false)
    }

    /**
     * Server proxy lokal mandiri (SOCKS5 + HTTP CONNECT) tanpa membuat VpnService TUN.
     */
    private object LocalProxyRuntime {
        private val running = AtomicBoolean(false)
        @Volatile private var serverSocket: ServerSocket? = null
        @Volatile private var pool = Executors.newCachedThreadPool()
        private val clients = ConcurrentHashMap.newKeySet<Socket>()
        @Volatile var activeEndpoint: String = ""
            private set

        fun isRunning(): Boolean = running.get()

        fun start(
            bindHost: String,
            port: Int,
            lanShare: Boolean,
            auth: ProxyAuth?
        ): String {
            stop()
            val bindAddr = InetAddress.getByName(bindHost)
            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddr, port), 128)
            }
            serverSocket = ss
            val localPool = Executors.newCachedThreadPool { r ->
                Thread(r, "local-proxy-worker").apply { isDaemon = true }
            }
            pool = localPool
            running.set(true)

            val displayHost = if (lanShare) findLanIpv4() ?: "0.0.0.0" else "127.0.0.1"
            activeEndpoint = "$displayHost:${ss.localPort}"

            Thread({
                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: IOException) {
                        break
                    }
                    clients.add(client)
                    localPool.execute { handleClient(client, lanShare, auth) }
                }
            }, "local-proxy-accept").apply {
                isDaemon = true
                start()
            }
            return activeEndpoint
        }

        fun stop() {
            running.set(false)
            activeEndpoint = ""
            try { serverSocket?.close() } catch (_: Exception) {}
            serverSocket = null
            clients.forEach { try { it.close() } catch (_: Exception) {} }
            clients.clear()
            try { pool.shutdownNow() } catch (_: Exception) {}
        }

        private fun handleClient(s: Socket, lanShare: Boolean, auth: ProxyAuth?) {
            try {
                val peer = s.inetAddress
                if (lanShare && !NetGuards.isPrivateClient(peer)) return
                val needAuth = auth != null && !peer.isLoopbackAddress
                s.tcpNoDelay = true
                s.soTimeout = 30_000
                val ins = PushbackInputStream(s.getInputStream(), 1)
                val out = s.getOutputStream()
                val first = ins.read()
                if (first < 0) return
                ins.unread(first)
                if (first == 5) {
                    handleSocks5(s, ins, out, needAuth, auth)
                } else {
                    handleHttp(s, ins, out, needAuth, auth)
                }
            } catch (_: Exception) {
            } finally {
                try { s.close() } catch (_: Exception) {}
                clients.remove(s)
            }
        }

        private fun handleSocks5(
            s: Socket,
            ins: InputStream,
            out: OutputStream,
            needAuth: Boolean,
            auth: ProxyAuth?
        ) {
            val hdr = readN(ins, 2)
            val methods = readN(ins, hdr[1].toInt() and 0xFF)
            if (needAuth && auth != null) {
                if (methods.none { it.toInt() == 2 }) {
                    out.write(byteArrayOf(5, 0xFF.toByte()))
                    out.flush()
                    return
                }
                out.write(byteArrayOf(5, 2))
                out.flush()
                readN(ins, 1)
                val u = String(readN(ins, readN(ins, 1)[0].toInt() and 0xFF), Charsets.UTF_8)
                val p = String(readN(ins, readN(ins, 1)[0].toInt() and 0xFF), Charsets.UTF_8)
                val ok = auth.check(u, p)
                out.write(byteArrayOf(1, if (ok) 0 else 1))
                out.flush()
                if (!ok) return
            } else {
                if (methods.none { it.toInt() == 0 }) {
                    out.write(byteArrayOf(5, 0xFF.toByte()))
                    out.flush()
                    return
                }
                out.write(byteArrayOf(5, 0))
                out.flush()
            }

            val req = readN(ins, 4)
            val cmd = req[1].toInt()
            val atyp = req[3].toInt()
            val host = when (atyp) {
                1 -> InetAddress.getByAddress(readN(ins, 4)).hostAddress ?: return
                3 -> String(readN(ins, readN(ins, 1)[0].toInt() and 0xFF), Charsets.US_ASCII)
                else -> {
                    out.write(byteArrayOf(5, 8, 0, 1, 0, 0, 0, 0, 0, 0))
                    out.flush()
                    return
                }
            }
            val pb = readN(ins, 2)
            val port = ((pb[0].toInt() and 0xFF) shl 8) or (pb[1].toInt() and 0xFF)
            if (cmd != 1) {
                out.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0))
                out.flush()
                return
            }

            val upstream = try {
                Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(host, port), 15_000)
                }
            } catch (_: Exception) {
                out.write(byteArrayOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0))
                out.flush()
                return
            }
            out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            out.flush()
            relay(s, ins, out, upstream)
        }

        private fun handleHttp(
            s: Socket,
            ins: InputStream,
            out: OutputStream,
            needAuth: Boolean,
            auth: ProxyAuth?
        ) {
            val head = readHttpHead(ins) ?: return
            val lines = head.split("\r\n")
            val parts = lines[0].split(' ')
            if (parts.size < 3) return
            val method = parts[0]
            val target = parts[1]

            if (needAuth && auth != null) {
                val cred = lines.drop(1)
                    .firstOrNull { it.substringBefore(':').trim().equals("proxy-authorization", true) }
                    ?.substringAfter(':')?.trim()
                val ok = cred != null && cred.startsWith("Basic ", true) && try {
                    val decoded = String(android.util.Base64.decode(cred.substring(6).trim(), android.util.Base64.DEFAULT), Charsets.UTF_8)
                    auth.check(decoded.substringBefore(':'), decoded.substringAfter(':', ""))
                } catch (_: Exception) {
                    false
                }
                if (!ok) {
                    out.write(
                        ("HTTP/1.1 407 Proxy Authentication Required\r\n" +
                            "Proxy-Authenticate: Basic realm=\"VPNGATEr\"\r\n" +
                            "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    out.flush()
                    return
                }
            }

            if (method.equals("CONNECT", true)) {
                val host = target.substringBefore(':')
                val port = target.substringAfter(':', "443").toIntOrNull() ?: 443
                val upstream = try {
                    Socket().apply {
                        tcpNoDelay = true
                        connect(InetSocketAddress(host, port), 15_000)
                    }
                } catch (_: Exception) {
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                out.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                out.flush()
                relay(s, ins, out, upstream)
            } else {
                val body = "VPNGATEr Proxy aktif di $activeEndpoint"
                out.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                        "Content-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body").toByteArray()
                )
                out.flush()
            }
        }

        private fun relay(client: Socket, cIn: InputStream, cOut: OutputStream, upstream: Socket) {
            client.soTimeout = 0
            upstream.soTimeout = 0
            val uIn = upstream.getInputStream()
            val uOut = upstream.getOutputStream()
            val up = Thread({
                val buf = ByteArray(16 * 1024)
                try {
                    while (true) {
                        val n = cIn.read(buf)
                        if (n < 0) break
                        uOut.write(buf, 0, n)
                        uOut.flush()
                    }
                    try { upstream.shutdownOutput() } catch (_: Exception) {}
                } catch (_: Exception) {
                    try { upstream.close() } catch (_: Exception) {}
                }
            }, "local-proxy-up").apply {
                isDaemon = true
                start()
            }
            val buf = ByteArray(32 * 1024)
            try {
                while (true) {
                    val n = uIn.read(buf)
                    if (n < 0) break
                    cOut.write(buf, 0, n)
                    cOut.flush()
                }
                try { client.shutdownOutput() } catch (_: Exception) {}
            } catch (_: Exception) {
            } finally {
                try { upstream.close() } catch (_: Exception) {}
                try { client.close() } catch (_: Exception) {}
                try { up.join(1000) } catch (_: Exception) {}
            }
        }

        private fun readN(ins: InputStream, n: Int): ByteArray {
            val b = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = ins.read(b, off, n - off)
                if (r < 0) throw IOException("EOF")
                off += r
            }
            return b
        }

        private fun readHttpHead(ins: InputStream): String? {
            val buf = ByteArrayOutputStream()
            var state = 0
            while (buf.size() < 16_384) {
                val c = ins.read()
                if (c < 0) return null
                buf.write(c)
                state = when {
                    c == '\r'.code && (state == 0 || state == 2) -> state + 1
                    c == '\n'.code && (state == 1 || state == 3) -> state + 1
                    else -> 0
                }
                if (state == 4) return String(buf.toByteArray(), Charsets.ISO_8859_1)
            }
            return null
        }

        private fun findLanIpv4(): String? = try {
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .filter { it.isUp && !it.isLoopback && !it.name.startsWith("tun") && !it.name.startsWith("ppp") }
                .flatMap { Collections.list(it.inetAddresses) }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?.hostAddress
        } catch (_: Exception) {
            null
        }
    }

    private val vpnNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(activeVpnNetworks) {
                activeVpnNetworks.add(network)
            }
            activity?.runOnUiThread {
                if (isAdded && _binding != null) refreshHeroState()
            }
        }

        override fun onLost(network: Network) {
            synchronized(activeVpnNetworks) {
                activeVpnNetworks.remove(network)
            }
            activity?.runOnUiThread {
                if (isAdded && _binding != null) {
                    refreshHeroState()
                    if (userWantsConnected && !isTunnelFullyConnected() && !isConnecting) {
                        if (isAutoReconnectEnabled(requireContext())) {
                            scheduleAutoReconnect("Tunnel VPN terputus")
                        } else {
                            userWantsConnected = false
                            statusDetailMessage = "Koneksi VPN terputus"
                            updateMonitorNotification("VPNGATEr • Terputus", statusDetailMessage, ongoing = false)
                            refreshHeroState()
                        }
                    }
                }
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            synchronized(activeVpnNetworks) {
                if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    activeVpnNetworks.add(network)
                } else {
                    activeVpnNetworks.remove(network)
                }
            }
            activity?.runOnUiThread {
                if (isAdded && _binding != null) refreshHeroState()
            }
        }
    }

    private val openVpnConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            openVpnService = IOpenVPNServiceInternal.Stub.asInterface(service)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            openVpnService = null
        }
    }

    private val vpnPermissionLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == AppCompatActivity.RESULT_OK) {
                val target = pendingConnectProtocol ?: selectedProtocol
                executeProtocolConnect(target)
            } else {
                resetConnectingState("Izin VPN ditolak oleh pengguna")
            }
        }

    private val notifPermissionLauncher: ActivityResultLauncher<String> =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            val target = pendingConnectProtocol ?: selectedProtocol
            prepareAndConnect(target)
        }

    private val softEtherStateListener = object : SoftEtherVpnService.StateListener {
        override fun onSoftEtherStateChanged(state: String, assignedIp: String) {
            if (!isAdded || _binding == null) return
            activity?.runOnUiThread {
                when (state) {
                    SoftEtherVpnService.STATE_CONNECTING -> {
                        isConnecting = true
                        isSoftEtherConnected = false
                        statusDetailMessage = "Menghubungkan ke server SoftEther..."
                    }
                    SoftEtherVpnService.STATE_TLS_HANDSHAKE -> {
                        isConnecting = true
                        isSoftEtherConnected = false
                        statusDetailMessage = "TLS Handshake..."
                    }
                    SoftEtherVpnService.STATE_PROTOCOL_HANDSHAKE -> {
                        isConnecting = true
                        isSoftEtherConnected = false
                        statusDetailMessage = "Protocol Handshake..."
                    }
                    SoftEtherVpnService.STATE_AUTHENTICATING -> {
                        isConnecting = true
                        isSoftEtherConnected = false
                        statusDetailMessage = "Autentikasi ke Virtual Hub..."
                    }
                    SoftEtherVpnService.STATE_SESSION_SETUP -> {
                        isConnecting = true
                        isSoftEtherConnected = false
                        statusDetailMessage = "Membentuk sesi & tunnel VPN..."
                    }
                    SoftEtherVpnService.STATE_CONNECTED -> {
                        isSoftEtherConnected = true
                        connectTimeoutJob?.cancel()
                        isConnecting = false
                        statusDetailMessage = if (assignedIp.isNotBlank()) {
                            "Terhubung • IP: $assignedIp"
                        } else {
                            "Terhubung melalui SoftEther"
                        }
                    }
                    SoftEtherVpnService.STATE_DISCONNECTED -> {
                        isSoftEtherConnected = false
                        if (!isSystemVpnActive() && !LocalProxyRuntime.isRunning()) {
                            isConnecting = false
                            statusDetailMessage = "Siap terhubung"
                        }
                    }
                    SoftEtherVpnService.STATE_ERROR -> {
                        isSoftEtherConnected = false
                        isConnecting = false
                        connectTimeoutJob?.cancel()
                        statusDetailMessage = "Gagal terhubung ke SoftEther"
                    }
                }
                refreshHeroState()
            }
        }
    }

    private val sstpPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!isAdded || _binding == null) return@OnSharedPreferenceChangeListener
        if (EnginePrefs.isProxyModeEnabled(requireContext())) return@OnSharedPreferenceChangeListener
        if (key == OscPrefKey.ROOT_STATE.toString() || key == OscPrefKey.HOME_CONNECTED_IP.toString()) {
            val rootState = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
            val ip = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").orEmpty()
            val tunnelUp = isSystemVpnActive()
            if (rootState && !tunnelUp) {
                isConnecting = true
                isSstpConnected = false
                statusDetailMessage = "Menunggu tunnel MS-SSTP terbentuk..."
            } else if (rootState && tunnelUp) {
                connectTimeoutJob?.cancel()
                isConnecting = false
                isSstpConnected = true
                statusDetailMessage = if (ip.isNotBlank()) "Terhubung • IP: $ip" else "Terhubung melalui MS-SSTP"
            } else {
                isSstpConnected = false
            }
            refreshHeroState()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dataUtil = (requireActivity().application as App).dataUtil!!
        prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
        excludeAppsManager = ExcludeAppsManager(requireActivity())

        createMonitorNotificationChannel()

        selectedProtocol = DashboardProtocol.entries.firstOrNull {
            it.name == TunnelConfigPrefs.getSelectedProtocol(requireContext())
        } ?: DashboardProtocol.OPENVPN_TCP

        bindHeroActions()
        bindProtocolPills()
        bindTunnelingControls()
        observeServerListFromActivity()

        resolveInitialSelectedServer()
        syncAllRuleControlsFromPrefs()
        refreshHeroState()
    }

    override fun onResume() {
        super.onResume()
        registerVpnNetworkCallback()
        VpnStatus.addStateListener(this)
        SoftEtherVpnService.addStateListener(softEtherStateListener)
        prefs.registerOnSharedPreferenceChangeListener(sstpPrefListener)

        try {
            val intent = Intent(requireContext(), OpenVPNService::class.java).apply {
                action = OpenVPNService.START_SERVICE
            }
            requireContext().bindService(intent, openVpnConn, Context.BIND_AUTO_CREATE)
        } catch (_: Exception) {
        }

        startStatusPollLoop()
        syncAllRuleControlsFromPrefs()
        refreshHeroState()
    }

    override fun onPause() {
        super.onPause()
        stopRealtimePing()
        // Hanya pertahankan polling/reconnect di background jika opsi di pengaturan aktif
        if (!isKeepInBackgroundEnabled(requireContext())) {
            stopStatusPollLoop()
            reconnectJob?.cancel()
        }
        VpnStatus.removeStateListener(this)
        SoftEtherVpnService.removeStateListener(softEtherStateListener)
        prefs.unregisterOnSharedPreferenceChangeListener(sstpPrefListener)
        try {
            requireContext().unbindService(openVpnConn)
        } catch (_: Exception) {
        }
    }

    override fun onDestroyView() {
        stopRealtimePing()
        stopStatusPollLoop()
        connectTimeoutJob?.cancel()
        reconnectJob?.cancel()
        unregisterVpnNetworkCallback()
        super.onDestroyView()
        _binding = null
    }

    private fun startStatusPollLoop() {
        stopStatusPollLoop()
        statusPollJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                if (isAdded && _binding != null) {
                    refreshHeroState()
                }
                delay(800L)
            }
        }
    }

    private fun stopStatusPollLoop() {
        statusPollJob?.cancel()
        statusPollJob = null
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
            val cm = requireContext().getSystemService(ConnectivityManager::class.java)
            cm?.unregisterNetworkCallback(vpnNetworkCallback)
        } catch (_: Exception) {
        } finally {
            isVpnCallbackRegistered = false
            synchronized(activeVpnNetworks) { activeVpnNetworks.clear() }
        }
    }

    private fun createMonitorNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = requireContext().getSystemService(NotificationManager::class.java) ?: return
            val ch = NotificationChannel(
                MONITOR_NOTIF_CHANNEL_ID,
                "Status & Reconnect VPN",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Memantau status tunnel VPN asli dan percobaan sambung ulang otomatis"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun updateMonitorNotification(title: String, detail: String, ongoing: Boolean) {
        val ctx = context?.applicationContext ?: return
        val key = "$title|$detail|$ongoing"
        if (key == lastNotifText) return
        lastNotifText = key

        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val launchIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            ctx,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(ctx, MONITOR_NOTIF_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(detail)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()

        try {
            nm.notify(MONITOR_NOTIF_ID, notification)
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    private fun cancelMonitorNotification() {
        lastNotifText = ""
        try {
            val nm = context?.applicationContext?.getSystemService(NotificationManager::class.java)
            nm?.cancel(MONITOR_NOTIF_ID)
        } catch (_: Exception) {
        }
    }

    private fun scheduleAutoReconnect(reason: String) {
        if (!userWantsConnected || EnginePrefs.isProxyModeEnabled(requireContext())) return
        if (!isAutoReconnectEnabled(requireContext())) {
            userWantsConnected = false
            isConnecting = false
            statusDetailMessage = reason
            updateMonitorNotification("VPNGATEr • Terputus", statusDetailMessage, ongoing = false)
            refreshHeroState()
            return
        }
        if (reconnectJob?.isActive == true) return
        if (reconnectAttempt >= MAX_RECONNECT_ATTEMPTS) {
            userWantsConnected = false
            isConnecting = false
            statusDetailMessage = "Gagal reconnect ($MAX_RECONNECT_ATTEMPTS percobaan). Ketuk untuk coba lagi."
            AppLogger.error("AutoRetry", statusDetailMessage)
            updateMonitorNotification("VPNGATEr • Terputus", statusDetailMessage, ongoing = false)
            refreshHeroState()
            return
        }

        val target = lastConnectedProtocol ?: selectedProtocol
        reconnectAttempt++
        val delaySec = minOf(30, 3 * (1 shl (reconnectAttempt - 1)))
        statusDetailMessage = "$reason — Reconnect $reconnectAttempt/$MAX_RECONNECT_ATTEMPTS dalam ${delaySec}d..."
        AppLogger.info("AutoRetry", statusDetailMessage)
        updateMonitorNotification("VPNGATEr • Reconnecting...", statusDetailMessage, ongoing = true)
        refreshHeroState()

        reconnectJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(delaySec * 1000L)
            if (!isActive || !userWantsConnected || isTunnelFullyConnected()) return@launch
            if (isAdded && _binding != null) {
                executeProtocolConnect(target)
            }
        }
    }

    fun openServerListFromHeader() {
        if (isAdded) openServerListSheet()
    }

    fun openDetailFromHeader() {
        if (isAdded) openDetailForSelectedServer()
    }

    fun filter(keyword: String) {
        activeFilterKeyword = keyword
        if (keyword.isNotEmpty() && isAdded) {
            openServerListSheet(initialQuery = keyword)
        }
    }

    fun closeSearch() {
        activeFilterKeyword = ""
    }

    fun sort(property: String?, type: Int) {
        resolveInitialSelectedServer()
    }

    fun advanceFilter(filter: VPNGateConnectionList.Filter?) {
        resolveInitialSelectedServer()
    }

    private fun observeServerListFromActivity() {
        val main = activity as? MainActivity ?: return
        main.connectionListViewModel?.vpnGateConnectionList?.observe(viewLifecycleOwner) { list ->
            val count = list?.size() ?: 0
            if (selectedServer == null && count > 0) {
                resolveInitialSelectedServer()
            } else if (count > 0) {
                val savedHost = TunnelConfigPrefs.getSelectedServerHost(requireContext())
                val matched = (0 until count).mapNotNull { list?.get(it) }
                    .firstOrNull { it.calculateHostName == savedHost }
                if (matched != null) {
                    selectedServer = matched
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

        renderSelectedServerCard()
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
                    autoSelectSupportedProtocol(connection)
                    _binding?.pingSparkline?.reset()
                    renderSelectedServerCard()
                    if (!isTunnelFullyConnected() && !isConnecting) {
                        startRealtimePing()
                    }
                    AppLogger.info("Dashboard", "Server dipilih: ${connection.calculateHostName} (${connection.countryLong})")
                }

                override fun onRefreshRequested() {
                    AppLogger.info("Dashboard", "Memuat ulang daftar server VPN Gate...")
                    (activity as? MainActivity)?.callDataServer()
                }
            }
        )
        sheet.show(parentFragmentManager, ServerListBottomSheetDialog.TAG)
    }

    private fun isOpenVpnTcpSupported(conn: VPNGateConnection): Boolean =
        conn.tcpPort > 0 || !conn.openVpnConfigData.isNullOrBlank()

    private fun isOpenVpnUdpSupported(conn: VPNGateConnection): Boolean =
        conn.udpPort > 0 || !conn.openVpnConfigDataUdp.isNullOrBlank()

    private fun isSoftEtherTcpSupported(conn: VPNGateConnection): Boolean =
        !conn.isUdpOnly && conn.seTcpPort > 0

    private fun isSoftEtherUdpSupported(conn: VPNGateConnection): Boolean =
        conn.seUdpPort > 0

    private fun isSstpSupported(conn: VPNGateConnection): Boolean =
        conn.isSSTPSupport()

    private fun isL2tpSupported(conn: VPNGateConnection): Boolean =
        conn.isL2TPSupport() && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU

    private fun isProtocolSupported(conn: VPNGateConnection, protocol: DashboardProtocol): Boolean =
        when (protocol) {
            DashboardProtocol.OPENVPN_TCP -> isOpenVpnTcpSupported(conn)
            DashboardProtocol.OPENVPN_UDP -> isOpenVpnUdpSupported(conn)
            DashboardProtocol.SOFTETHER_TCP -> isSoftEtherTcpSupported(conn)
            DashboardProtocol.SOFTETHER_UDP -> isSoftEtherUdpSupported(conn)
            DashboardProtocol.MS_SSTP -> isSstpSupported(conn)
            DashboardProtocol.L2TP -> isL2tpSupported(conn)
        }

    private fun autoSelectSupportedProtocol(conn: VPNGateConnection) {
        if (isProtocolSupported(conn, selectedProtocol)) return
        selectedProtocol = when {
            isOpenVpnTcpSupported(conn) -> DashboardProtocol.OPENVPN_TCP
            isOpenVpnUdpSupported(conn) -> DashboardProtocol.OPENVPN_UDP
            isSoftEtherTcpSupported(conn) -> DashboardProtocol.SOFTETHER_TCP
            isSoftEtherUdpSupported(conn) -> DashboardProtocol.SOFTETHER_UDP
            isSstpSupported(conn) -> DashboardProtocol.MS_SSTP
            else -> DashboardProtocol.OPENVPN_TCP
        }
        TunnelConfigPrefs.setSelectedProtocol(requireContext(), selectedProtocol.name)
    }

    private fun renderSelectedServerCard() {
        val b = _binding ?: return
        val conn = selectedServer
        val proxyMode = EnginePrefs.isProxyModeEnabled(requireContext())
        if (conn == null) {
            b.txtCardFlag.text = "🌐"
            b.txtCardHostname.text = "Pilih Server VPN Gate"
            b.txtCardPing.text = "Ping: -- ms"
            b.txtCardPing.setTextColor(Color.parseColor("#CBD5E1"))
            b.txtCardIpSpeed.text = "🌐 --   •   ⚡ Speed: --"
            b.txtCardLocation.text = "📍 Ketuk tombol oranye Servers di atas"
            b.txtCardSessions.text = "👥 -- sessions"
            b.txtCardOperator.text = "📶 Belum ada server aktif"
            b.txtHeroSub.text = if (proxyMode) "Proxy Mode (SOCKS5 / HTTP)" else selectedProtocol.label
            syncProtocolPillAvailability(null)
            return
        }

        val initialPing = ServerListBottomSheetDialog.parsePositivePing(conn.pingAsString)
        val displayPing = if (initialPing == 99999) -1 else initialPing
        updatePingUi(displayPing)

        b.txtCardFlag.text = ServerListBottomSheetDialog.countryToFlag(conn.countryShort)
        b.txtCardHostname.text = conn.calculateHostName
        b.txtCardIpSpeed.text = "🌐 ${conn.ip.orEmpty()}   •   ⚡ Speed: ${conn.calculateSpeed}"
        b.txtCardLocation.text = "📍 ${conn.countryLong.orEmpty()} • ${conn.countryShort.orEmpty()}"
        b.txtCardSessions.text = "👥 ${conn.numVpnSessionAsString} sessions"
        b.txtCardOperator.text = "📶 ${conn.operator.orEmpty().ifBlank { "Volunteer Node" }}"
        b.txtHeroSub.text = if (proxyMode) "Proxy Mode (SOCKS5 / HTTP)" else selectedProtocol.label

        syncProtocolPillAvailability(conn)
        highlightSelectedProtocolPill()
    }

    private fun syncProtocolPillAvailability(conn: VPNGateConnection?) {
        val b = _binding ?: return
        if (conn == null) {
            listOf(
                b.pillOpenVpnTcp, b.pillOpenVpnUdp, b.pillSoftEtherTcp,
                b.pillSoftEtherUdp, b.pillSstp, b.pillL2tp
            ).forEach { it.visibility = View.GONE }
            return
        }

        fun applyPill(view: View, supported: Boolean) {
            view.visibility = if (supported) View.VISIBLE else View.GONE
            view.isEnabled = supported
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
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 1300)
            }
            ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1)
        } catch (_: Exception) {
            try {
                val reachable = InetAddress.getByName(host).isReachable(1000)
                if (reachable) {
                    ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1)
                } else {
                    -1
                }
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
            val drawable = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 28f
                setColor(if (active) Color.parseColor("#16283D") else Color.parseColor("#0C1726"))
                setStroke(if (active) 3 else 2, if (active) Color.parseColor(dotColorHex) else normalStroke)
            }
            view.background = drawable
        }

        stylePill(b.pillOpenVpnTcp, selectedProtocol == DashboardProtocol.OPENVPN_TCP, "#38BDF8")
        stylePill(b.pillOpenVpnUdp, selectedProtocol == DashboardProtocol.OPENVPN_UDP, "#0EA5E9")
        stylePill(b.pillSoftEtherTcp, selectedProtocol == DashboardProtocol.SOFTETHER_TCP, "#A78BFA")
        stylePill(b.pillSoftEtherUdp, selectedProtocol == DashboardProtocol.SOFTETHER_UDP, "#C084FC")
        stylePill(b.pillSstp, selectedProtocol == DashboardProtocol.MS_SSTP, "#34D399")
        stylePill(b.pillL2tp, selectedProtocol == DashboardProtocol.L2TP, "#FB923C")
    }

    private fun bindHeroActions() {
        binding.cardSelectedServer.setOnClickListener { openServerListSheet() }

        binding.heroRingOuter.setOnClickListener {
            if (isConnecting) {
                disconnectAllVpns()
                resetConnectingState("Koneksi dibatalkan")
                return@setOnClickListener
            }
            if (isTunnelFullyConnected()) {
                disconnectAllVpns()
                return@setOnClickListener
            }

            if (EnginePrefs.isProxyModeEnabled(requireContext())) {
                startLocalProxyMode()
                return@setOnClickListener
            }

            val conn = selectedServer
            if (conn == null) {
                Toast.makeText(requireContext(), "Pilih server terlebih dahulu melalui tombol oranye Servers", Toast.LENGTH_SHORT).show()
                openServerListSheet()
                return@setOnClickListener
            }
            autoSelectSupportedProtocol(conn)
            prepareAndConnect(selectedProtocol)
        }
    }

    private fun startLocalProxyMode() {
        val ctx = requireContext().applicationContext
        val port = EnginePrefs.getProxyPort(ctx)
        val lanShare = EnginePrefs.isProxyLanShare(ctx)
        val auth = EnginePrefs.getProxyAuth(ctx)
        val bindHost = if (lanShare) "0.0.0.0" else "127.0.0.1"

        isConnecting = true
        statusDetailMessage = "Menyalakan Proxy lokal di $bindHost:$port..."
        stopRealtimePing()
        refreshHeroState()

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (isSystemVpnActive()) {
                    withContext(Dispatchers.Main) {
                        disconnectAllVpns()
                    }
                    delay(400)
                }

                val endpoint = LocalProxyRuntime.start(
                    bindHost = bindHost,
                    port = port,
                    lanShare = lanShare,
                    auth = auth
                )
                withContext(Dispatchers.Main) {
                    if (!isAdded || _binding == null) return@withContext
                    isConnecting = false
                    isProxyRunning = true
                    proxyEndpointLabel = endpoint
                    statusDetailMessage = "Proxy aktif • $endpoint (Tanpa VPN)"
                    AppLogger.info("Proxy", "Server proxy lokal aktif di $endpoint (SOCKS5/HTTP, tanpa VpnService TUN)")
                    Toast.makeText(requireContext(), "Proxy aktif di $endpoint", Toast.LENGTH_SHORT).show()
                    refreshHeroState()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (!isAdded || _binding == null) return@withContext
                    isProxyRunning = false
                    proxyEndpointLabel = ""
                    AppLogger.error("Proxy", "Gagal menyalakan proxy lokal: ${e.message}")
                    resetConnectingState("Gagal Proxy: ${e.message}")
                }
            }
        }
    }

    private fun bindProtocolPills() {
        binding.pillOpenVpnTcp.setOnClickListener { selectProtocol(DashboardProtocol.OPENVPN_TCP) }
        binding.pillOpenVpnUdp.setOnClickListener { selectProtocol(DashboardProtocol.OPENVPN_UDP) }
        binding.pillSoftEtherTcp.setOnClickListener { selectProtocol(DashboardProtocol.SOFTETHER_TCP) }
        binding.pillSoftEtherUdp.setOnClickListener { selectProtocol(DashboardProtocol.SOFTETHER_UDP) }
        binding.pillSstp.setOnClickListener { selectProtocol(DashboardProtocol.MS_SSTP) }
        binding.pillL2tp.setOnClickListener {
            val conn = selectedServer ?: return@setOnClickListener
            selectProtocol(DashboardProtocol.L2TP)
            startActivity(Intent(requireContext(), L2TPConnectActivity::class.java).apply {
                putExtra(BaseProvider.PASS_DETAIL_VPN_CONNECTION, conn)
            })
        }
    }

    private fun selectProtocol(protocol: DashboardProtocol) {
        selectedProtocol = protocol
        TunnelConfigPrefs.setSelectedProtocol(requireContext(), protocol.name)
        renderSelectedServerCard()
        Toast.makeText(requireContext(), "Protokol: ${protocol.label}", Toast.LENGTH_SHORT).show()
    }

    private fun openDetailForSelectedServer() {
        val conn = selectedServer
        if (conn == null) {
            Toast.makeText(requireContext(), "Belum ada server dipilih", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(requireContext(), DetailActivity::class.java).apply {
            putExtra(BaseProvider.PASS_DETAIL_VPN_CONNECTION, conn)
        }
        startActivity(intent)
    }

    private fun bindTunnelingControls() {
        binding.swBypassLan.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setBypassLanEnabled(requireContext(), isChecked)
        }
        binding.btnInfoBypassLan.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "Local Network Routing (Bypass LAN)",
                "Melewati jaringan lokal (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16) agar tidak lewat VPN."
            )
        }

        binding.swPrivateRouting.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setPrivateRoutingEnabled(requireContext(), isChecked)
        }
        binding.btnEditPrivateSubnets.setOnClickListener {
            TunnelFeatureDialogs.showPrivateSubnetsDialog(requireContext()) { updated ->
                binding.txtPrivateSubnetSummary.text = "${updated.size} subnet terkonfigurasi"
            }
        }
        binding.btnInfoPrivateRouting.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "Private Network Routing",
                "Hanya subnet privat di daftar yang melewati VPN."
            )
        }

        binding.swAppFilter.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setAppFilterEnabled(requireContext(), isChecked)
            binding.spinnerAppFilterProfile.alpha = if (isChecked) 1f else 0.5f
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
                context = requireContext(),
                scope = viewLifecycleOwner.lifecycleScope,
                existing = active,
                onSaved = { saved ->
                    TunnelConfigPrefs.setActiveAppProfileId(requireContext(), saved.id)
                    syncAllRuleControlsFromPrefs()
                },
                onDeleted = { syncAllRuleControlsFromPrefs() }
            )
        }
        binding.btnInfoAppFilter.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "VPN Application Filter (Profil)",
                "Pilih profil Blacklist/Whitelist aplikasi."
            )
        }

        binding.swHostFilter.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setHostFilterEnabled(requireContext(), isChecked)
            binding.spinnerHostFilterProfile.alpha = if (isChecked) 1f else 0.5f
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
                context = requireContext(),
                existing = active,
                onSaved = { saved ->
                    TunnelConfigPrefs.setActiveHostProfileId(requireContext(), saved.id)
                    syncAllRuleControlsFromPrefs()
                },
                onDeleted = { syncAllRuleControlsFromPrefs() }
            )
        }
        binding.btnInfoHostFilter.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "IP / Host Filter (Profil)",
                "Saring trafik berdasarkan IP, CIDR, atau domain."
            )
        }

        binding.swCloudflareRouting.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setCloudflareRoutingEnabled(requireContext(), isChecked)
        }
        binding.btnInfoCloudflare.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "Cloudflare Routing",
                "Arahkan DNS melalui Cloudflare."
            )
        }

        binding.swClientDns.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setClientDnsEnabled(requireContext(), isChecked)
        }
        binding.btnInfoClientDns.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "Client DNS (DoH Secured)",
                "Resolusi DNS aman via DoH."
            )
        }

        binding.swDohOnly.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setDohOnlyEnabled(requireContext(), isChecked)
        }
        binding.btnPickDohServer.setOnClickListener {
            TunnelFeatureDialogs.showDohProviderDialog(requireContext(), viewLifecycleOwner.lifecycleScope) { picked ->
                binding.txtSelectedDohLabel.text = "Server: ${picked.name}"
            }
        }
        binding.txtSelectedDohLabel.setOnClickListener { binding.btnPickDohServer.performClick() }
        binding.btnInfoDohOnly.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "DNS over HTTPS Only",
                "Hanya permintaan DNS yang melalui tunnel VPN."
            )
        }

        binding.swIpv4Only.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            isUpdatingUi = true
            if (isChecked) {
                binding.swIpv6Only.isChecked = false
                TunnelConfigPrefs.setIpRoutingMode(requireContext(), IpRoutingMode.IPV4_ONLY)
            } else if (!binding.swIpv6Only.isChecked) {
                TunnelConfigPrefs.setIpRoutingMode(requireContext(), IpRoutingMode.DUAL_STACK)
            }
            isUpdatingUi = false
        }
        binding.btnInfoIpv4Only.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(requireContext(), "IPv4 Only Routing", "Hapus rute IPv6.")
        }

        binding.swIpv6Only.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            isUpdatingUi = true
            if (isChecked) {
                binding.swIpv4Only.isChecked = false
                TunnelConfigPrefs.setIpRoutingMode(requireContext(), IpRoutingMode.IPV6_ONLY)
            } else if (!binding.swIpv4Only.isChecked) {
                TunnelConfigPrefs.setIpRoutingMode(requireContext(), IpRoutingMode.DUAL_STACK)
            }
            isUpdatingUi = false
        }
        binding.btnInfoIpv6Only.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(requireContext(), "IPv6 Only Routing", "Hanya rute IPv6.")
        }

        binding.swCustomMtu.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setCustomMtuEnabled(requireContext(), isChecked)
            updateMtuLabel()
        }
        binding.btnEditMtu.setOnClickListener {
            TunnelFeatureDialogs.showMtuDialog(requireContext()) { value ->
                TunnelConfigPrefs.setCustomMtuEnabled(requireContext(), true)
                isUpdatingUi = true
                binding.swCustomMtu.isChecked = true
                isUpdatingUi = false
                updateMtuLabel()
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

        b.swCloudflareRouting.isChecked = TunnelConfigPrefs.isCloudflareRoutingEnabled(ctx)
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
        val appLabels = appProfilesCache.map { "${it.name} (${it.mode.displayLabel} • ${it.packages.size} app)" }
        b.spinnerAppFilterProfile.adapter = ArrayAdapter(ctx, R.layout.item_dark_spinner, appLabels).apply {
            setDropDownViewResource(R.layout.item_dark_spinner_dropdown)
        }
        val activeAppIdx = appProfilesCache.indexOfFirst { it.id == TunnelConfigPrefs.getActiveAppProfileId(ctx) }.coerceAtLeast(0)
        if (appProfilesCache.isNotEmpty()) {
            b.spinnerAppFilterProfile.setSelection(activeAppIdx, false)
            updateAppProfileBadge(appProfilesCache[activeAppIdx])
        }

        val hostEnabled = TunnelConfigPrefs.isHostFilterEnabled(ctx)
        b.swHostFilter.isChecked = hostEnabled
        b.spinnerHostFilterProfile.alpha = if (hostEnabled) 1f else 0.5f
        hostProfilesCache = TunnelConfigPrefs.getHostFilterProfiles(ctx)
        val hostLabels = hostProfilesCache.map { "${it.name} (${it.mode.displayLabel} • ${it.entries.size} item)" }
        b.spinnerHostFilterProfile.adapter = ArrayAdapter(ctx, R.layout.item_dark_spinner, hostLabels).apply {
            setDropDownViewResource(R.layout.item_dark_spinner_dropdown)
        }
        val activeHostIdx = hostProfilesCache.indexOfFirst { it.id == TunnelConfigPrefs.getActiveHostProfileId(ctx) }.coerceAtLeast(0)
        if (hostProfilesCache.isNotEmpty()) {
            b.spinnerHostFilterProfile.setSelection(activeHostIdx, false)
            updateHostProfileBadge(hostProfilesCache[activeHostIdx])
        }

        isUpdatingUi = false
    }

    private fun updateAppProfileBadge(profile: AppFilterProfile) {
        val b = _binding ?: return
        b.txtAppFilterModeBadge.text = profile.mode.displayLabel.uppercase()
        b.txtAppFilterModeBadge.setTextColor(
            if (profile.mode == FilterMode.BLACKLIST) Color.parseColor("#FB923C") else Color.parseColor("#22D3EE")
        )
    }

    private fun updateHostProfileBadge(profile: HostFilterProfile) {
        val b = _binding ?: return
        b.txtHostFilterModeBadge.text = profile.mode.displayLabel.uppercase()
        b.txtHostFilterModeBadge.setTextColor(
            if (profile.mode == FilterMode.BLACKLIST) Color.parseColor("#FB923C") else Color.parseColor("#22D3EE")
        )
    }

    private fun updateMtuLabel() {
        val b = _binding ?: return
        val enabled = TunnelConfigPrefs.isCustomMtuEnabled(requireContext())
        val value = TunnelConfigPrefs.getCustomMtuValue(requireContext())
        b.txtMtuValueLabel.text = if (enabled) "Aktif: $value bytes" else "Default: 1500 (ketuk ✎ untuk ubah)"
    }

    private fun prepareAndConnect(protocol: DashboardProtocol) {
        if (EnginePrefs.isProxyModeEnabled(requireContext())) {
            startLocalProxyMode()
            return
        }

        val conn = selectedServer ?: return
        pendingConnectProtocol = protocol

        if (protocol == DashboardProtocol.L2TP) {
            startActivity(Intent(requireContext(), L2TPConnectActivity::class.java).apply {
                putExtra(BaseProvider.PASS_DETAIL_VPN_CONNECTION, conn)
            })
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        val prepareIntent = VpnService.prepare(requireContext())
        if (prepareIntent != null) {
            try {
                vpnPermissionLauncher.launch(prepareIntent)
            } catch (_: ActivityNotFoundException) {
                resetConnectingState("Perangkat tidak mendukung VpnService")
            }
        } else {
            executeProtocolConnect(protocol)
        }
    }

    private fun executeProtocolConnect(protocol: DashboardProtocol) {
        if (EnginePrefs.isProxyModeEnabled(requireContext())) {
            startLocalProxyMode()
            return
        }

        val conn = selectedServer ?: return
        isConnecting = true
        userWantsConnected = true
        lastConnectedProtocol = protocol
        statusDetailMessage = "Menyiapkan koneksi ${protocol.label}..."
        updateMonitorNotification("VPNGATEr • Connecting...", statusDetailMessage, ongoing = true)
        stopRealtimePing()
        dataUtil.lastVPNConnection = conn
        TunnelConfigPrefs.setSelectedServerHost(requireContext(), conn.calculateHostName)
        refreshHeroState()

        connectTimeoutJob?.cancel()
        connectTimeoutJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(22_000L)
            if (isAdded && _binding != null && isConnecting && !isTunnelFullyConnected()) {
                if (userWantsConnected && isAutoReconnectEnabled(requireContext())) {
                    scheduleAutoReconnect("Timeout — tunnel belum terbentuk")
                } else {
                    resetConnectingState("Timeout — tunnel VPN belum terbentuk")
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context?.applicationContext ?: return@launch
            val rules = withContext(Dispatchers.IO) {
                TunnelConfigApplicator.resolveRules(
                    context = ctx,
                    serverIp = conn.ip.orEmpty(),
                    countryCode = conn.countryShort.orEmpty(),
                    dataUtil = dataUtil
                )
            }
            if (!isAdded || _binding == null) return@launch

            when (protocol) {
                DashboardProtocol.OPENVPN_TCP -> startOpenVpnConnection(conn, useUdp = false, rules = rules)
                DashboardProtocol.OPENVPN_UDP -> startOpenVpnConnection(conn, useUdp = true, rules = rules)
                DashboardProtocol.SOFTETHER_TCP -> startSoftEtherConnection(conn, useTcp = true, rules = rules)
                DashboardProtocol.SOFTETHER_UDP -> startSoftEtherConnection(conn, useTcp = false, rules = rules)
                DashboardProtocol.MS_SSTP -> startSstpConnection(conn, rules = rules)
                DashboardProtocol.L2TP -> Unit
            }
        }
    }

    private fun startOpenVpnConnection(
        conn: VPNGateConnection,
        useUdp: Boolean,
        rules: com.vpngater.app.models.ResolvedTunnelRules
    ) {
        val raw = if (useUdp) conn.openVpnConfigDataUdp else conn.getOpenVpnConfigDataString()
        val bytes = raw?.toByteArray()
        if (bytes == null) {
            resetConnectingState("Profil OpenVPN tidak tersedia")
            return
        }
        try {
            val cp = ConfigParser()
            cp.parseConfig(InputStreamReader(ByteArrayInputStream(bytes)))
            val profile = cp.convertProfile().apply {
                mName = conn.getName(useUdp)
                mCompatMode = App.VPN_PROFILE_COMPAT_MODE_24X
            }
            TunnelConfigApplicator.applyToOpenVpn(requireContext(), profile, rules, excludeAppsManager)
            ProfileManager.setTemporaryProfile(requireContext().applicationContext, profile)
            dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, useUdp)
            dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn")
            statusDetailMessage = "Memulai OpenVPN (${if (useUdp) "UDP" else "TCP"})..."
            VPNLaunchHelper.startOpenVpn(profile, requireContext().applicationContext, null, false)
            AppLogger.info("OpenVPN", "Menghubungkan (${if (useUdp) "UDP" else "TCP"}) ke ${conn.ip}")
        } catch (e: Exception) {
            AppLogger.error("OpenVPN", "Gagal memulai OpenVPN: ${e.message}")
            resetConnectingState("Gagal OpenVPN: ${e.message}")
        }
    }

    private fun startSoftEtherConnection(
        conn: VPNGateConnection,
        useTcp: Boolean,
        rules: com.vpngater.app.models.ResolvedTunnelRules
    ) {
        val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
        val serverHost = if (useDomain) conn.calculateHostName else conn.ip.orEmpty().ifBlank { conn.calculateHostName }
        val effectiveSeTcp = if (conn.seTcpPort > 0) conn.seTcpPort else 443
        val effectiveSeUdp = if (conn.seUdpPort > 0) conn.seUdpPort else 443
        val serverPort = if (useTcp) effectiveSeTcp else effectiveSeUdp

        val config = ConnectionConfig(
            serverHost = serverHost,
            serverPort = serverPort,
            username = "vpn",
            password = "vpn",
            virtualHub = "vpngate",
            sessionName = conn.getName(!useTcp, true),
            localAddress = "10.21.0.2",
            prefixLength = 19,
            dnsServer = rules.primaryDnsV4,
            secondaryDnsServer = rules.secondaryDnsV4,
            routes = TunnelConfigApplicator.buildSoftEtherRoutes(rules),
            mtu = rules.mtuValue,
            excludedApps = TunnelConfigApplicator.buildSoftEtherExcludedApps(requireContext(), rules),
            isMetered = false,
            useTcp = useTcp,
            udpPort = effectiveSeUdp,
            udpOnly = conn.isUdpOnly,
            clientProductName = "VPNGATEr",
            clientVersion = BuildConfig.VERSION_NAME,
            clientBuild = BuildConfig.VERSION_CODE
        )

        SoftEtherVpnService.notificationTargetActivity = DetailActivity::class.java
        val intent = Intent(requireContext(), SoftEtherVpnService::class.java).apply {
            action = SoftEtherVpnService.ACTION_CONNECT
            putExtra(SoftEtherVpnService.EXTRA_CONFIG, config)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            requireContext().startForegroundService(intent)
        } else {
            requireContext().startService(intent)
        }
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, !useTcp)
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_SOFTETHER_USE_UDP, !useTcp)
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "softether")
        statusDetailMessage = "Memulai SoftEther (${if (useTcp) "TCP" else "UDP"})..."
        AppLogger.info("SoftEther", "Menghubungkan (${if (useTcp) "TCP" else "UDP"}) ke $serverHost:$serverPort")
    }

    private fun startSstpConnection(
        conn: VPNGateConnection,
        rules: com.vpngater.app.models.ResolvedTunnelRules
    ) {
        val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
        val targetHost = if (useDomain) conn.calculateHostName else conn.ip.orEmpty().ifBlank { conn.calculateHostName }
        val sstpPort = if (conn.seTcpPort > 0) conn.seTcpPort else 443

        TunnelConfigApplicator.applyToSstpPrefs(
            context = requireContext(),
            prefs = prefs,
            targetHost = targetHost,
            countryCode = conn.countryShort.orEmpty(),
            serverName = conn.getName(false),
            sstpPort = sstpPort,
            rules = rules
        )

        SstpVpnService.notificationTargetActivity = DetailActivity::class.java
        SstpVpnService.mDisplaySpeed = dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, true)
        val intent = Intent(requireContext().applicationContext, SstpVpnService::class.java).apply {
            action = DetailActivity.ACTION_VPN_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            requireContext().applicationContext.startForegroundService(intent)
        } else {
            requireContext().applicationContext.startService(intent)
        }
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "sstp")
        statusDetailMessage = "Memulai MS-SSTP ke $targetHost..."
        AppLogger.info("MS-SSTP", "Menghubungkan ke $targetHost:$sstpPort")
    }

    private fun resetConnectingState(toastMessage: String? = null) {
        connectTimeoutJob?.cancel()
        isConnecting = false
        statusDetailMessage = toastMessage ?: "Siap terhubung"
        refreshHeroState()
        if (!toastMessage.isNullOrBlank() && isAdded) {
            Toast.makeText(requireContext(), toastMessage, Toast.LENGTH_SHORT).show()
        }
    }

    private fun disconnectAllVpns() {
        userWantsConnected = false
        reconnectAttempt = 0
        reconnectJob?.cancel()
        connectTimeoutJob?.cancel()
        isConnecting = false
        isOpenVpnConnected = false
        isSoftEtherConnected = false
        isSstpConnected = false

        if (LocalProxyRuntime.isRunning()) {
            LocalProxyRuntime.stop()
            isProxyRunning = false
            proxyEndpointLabel = ""
            AppLogger.info("Proxy", "Server proxy lokal dihentikan")
        }

        cancelMonitorNotification()
        statusDetailMessage = "Memutuskan koneksi..."
        refreshHeroState()
        try {
            ProfileManager.setConnectedVpnProfileDisconnected(requireContext())
            openVpnService?.stopVPN(false)
        } catch (_: RemoteException) {
        } catch (_: Exception) {
        }
        try {
            requireContext().startService(Intent(requireContext(), SoftEtherVpnService::class.java).apply {
                action = SoftEtherVpnService.ACTION_DISCONNECT
            })
        } catch (_: Exception) {
        }
        try {
            requireContext().startService(Intent(requireContext(), SstpVpnService::class.java).apply {
                action = DetailActivity.ACTION_VPN_DISCONNECT
            })
        } catch (_: Exception) {
        }
        Handler(Looper.getMainLooper()).postDelayed({
            statusDetailMessage = "Siap terhubung"
            refreshHeroState()
        }, 600)
    }

    override fun updateState(
        state: String?,
        logmessage: String?,
        localizedResId: Int,
        level: ConnectionStatus?,
        intent: Intent?
    ) {
        if (!isAdded || _binding == null) return
        if (EnginePrefs.isProxyModeEnabled(requireContext())) return
        activity?.runOnUiThread {
            val readableMsg = logmessage?.takeIf { it.isNotBlank() }
                ?: state?.takeIf { it.isNotBlank() }
            when (level) {
                ConnectionStatus.LEVEL_CONNECTED -> {
                    val tunnelUp = isSystemVpnActive()
                    if (tunnelUp) {
                        connectTimeoutJob?.cancel()
                        isConnecting = false
                        isOpenVpnConnected = true
                        statusDetailMessage = "Terhubung melalui OpenVPN"
                    } else {
                        isConnecting = true
                        isOpenVpnConnected = false
                        statusDetailMessage = "Menunggu tunnel OpenVPN terbentuk..."
                    }
                }
                ConnectionStatus.LEVEL_CONNECTING_SERVER_REPLIED,
                ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET,
                ConnectionStatus.LEVEL_START -> {
                    isConnecting = true
                    isOpenVpnConnected = false
                    statusDetailMessage = readableMsg ?: "Menghubungkan ke server OpenVPN..."
                }
                ConnectionStatus.LEVEL_NOTCONNECTED,
                ConnectionStatus.LEVEL_AUTH_FAILED -> {
                    connectTimeoutJob?.cancel()
                    isConnecting = false
                    isOpenVpnConnected = false
                    if (!isSoftEtherConnected && !isSstpConnected) {
                        statusDetailMessage = readableMsg ?: "Siap terhubung"
                    }
                }
                else -> if (!readableMsg.isNullOrBlank() && isConnecting) {
                    statusDetailMessage = readableMsg
                }
            }
            refreshHeroState()
        }
    }

    override fun setConnectedVPN(uuid: String?) = Unit

    private fun isSystemVpnActive(): Boolean {
        val ctx = context ?: return false
        return try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false

            synchronized(activeVpnNetworks) {
                val it = activeVpnNetworks.iterator()
                while (it.hasNext()) {
                    val net = it.next()
                    val caps = try { cm.getNetworkCapabilities(net) } catch (_: Exception) { null }
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        return true
                    } else if (caps == null) {
                        it.remove()
                    }
                }
            }

            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } catch (_: Exception) {
            false
        }
    }

    private fun isTunnelFullyConnected(): Boolean {
        val sysVpn = isSystemVpnActive()
        return sysVpn || isSoftEtherConnected || LocalProxyRuntime.isRunning()
    }

    private fun refreshHeroState() {
        val b = _binding ?: return
        val proxyMode = EnginePrefs.isProxyModeEnabled(requireContext())
        isProxyRunning = LocalProxyRuntime.isRunning()
        if (isProxyRunning) {
            proxyEndpointLabel = LocalProxyRuntime.activeEndpoint
        }

        val sysVpn = isSystemVpnActive()
        val ovpnRawActive = try { VpnStatus.isVPNActive() } catch (_: Exception) { false }
        val sstpRawActive = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)

        isOpenVpnConnected = ovpnRawActive && sysVpn
        isSstpConnected = sstpRawActive && sysVpn

        val connected = isProxyRunning || sysVpn || isSoftEtherConnected
        val awaitingTunnel = !connected && (isConnecting || ovpnRawActive || sstpRawActive || reconnectJob?.isActive == true)

        val dotDrawable = (b.viewStatusDot.background as? GradientDrawable)
            ?: GradientDrawable().apply { shape = GradientDrawable.OVAL }

        when {
            connected -> {
                stopRealtimePing()
                connectTimeoutJob?.cancel()
                reconnectJob?.cancel()
                reconnectAttempt = 0
                isConnecting = false
                dotDrawable.setColor(Color.parseColor("#34D399"))
                b.viewStatusDot.background = dotDrawable
                b.txtDashboardStatus.text = if (isProxyRunning) "Status: Proxy Active" else "Status: Connected"
                b.txtDashboardStatus.setTextColor(Color.parseColor("#34D399"))
                b.txtDashboardStatusDetail.text = if (isProxyRunning) {
                    "SOCKS5/HTTP • $proxyEndpointLabel (Tanpa VPN)"
                } else if (statusDetailMessage == "Siap terhubung") {
                    "Terhubung • ${selectedProtocol.label}"
                } else {
                    statusDetailMessage
                }
                b.txtDashboardStatusDetail.setTextColor(Color.parseColor("#6EE7B7"))
                b.heroRingOuter.setBackgroundResource(R.drawable.bg_hero_ring_connected)
                b.txtHeroAction.text = if (isProxyRunning) "STOP PROXY" else "TAP TO DISCONNECT"
                updateMonitorNotification(
                    if (isProxyRunning) "VPNGATEr • Proxy Active" else "VPNGATEr • Connected",
                    b.txtDashboardStatusDetail.text.toString(),
                    ongoing = true
                )
            }
            awaitingTunnel -> {
                stopRealtimePing()
                dotDrawable.setColor(Color.parseColor("#FBBF24"))
                b.viewStatusDot.background = dotDrawable
                b.txtDashboardStatus.text = if (proxyMode) {
                    "Status: Starting Proxy..."
                } else if (reconnectAttempt > 0) {
                    "Status: Reconnecting..."
                } else {
                    "Status: Connecting..."
                }
                b.txtDashboardStatus.setTextColor(Color.parseColor("#FBBF24"))
                b.txtDashboardStatusDetail.text = if (statusDetailMessage == "Siap terhubung") {
                    if (proxyMode) "Menyalakan server proxy lokal..." else "Menunggu tunnel VPN terbentuk..."
                } else {
                    statusDetailMessage
                }
                b.txtDashboardStatusDetail.setTextColor(Color.parseColor("#FCD34D"))
                b.heroRingOuter.setBackgroundResource(R.drawable.bg_hero_ring_connecting)
                b.txtHeroAction.text = "CANCEL"
                updateMonitorNotification(
                    if (reconnectAttempt > 0) "VPNGATEr • Reconnecting..." else "VPNGATEr • Connecting...",
                    b.txtDashboardStatusDetail.text.toString(),
                    ongoing = true
                )
            }
            else -> {
                dotDrawable.setColor(Color.parseColor("#F97316"))
                b.viewStatusDot.background = dotDrawable
                b.txtDashboardStatus.text = "Status: Disconnected"
                b.txtDashboardStatus.setTextColor(Color.parseColor("#E2E8F0"))
                b.txtDashboardStatusDetail.text = if (proxyMode && statusDetailMessage == "Siap terhubung") {
                    "Mode Proxy siap • Port ${EnginePrefs.getProxyPort(requireContext())}"
                } else {
                    statusDetailMessage
                }
                b.txtDashboardStatusDetail.setTextColor(Color.parseColor("#94A3B8"))
                b.heroRingOuter.setBackgroundResource(R.drawable.bg_hero_ring)
                b.txtHeroAction.text = if (proxyMode) "START PROXY" else "TAP TO CONNECT"
                if (userWantsConnected && !proxyMode) {
                    if (isAutoReconnectEnabled(requireContext())) {
                        scheduleAutoReconnect("Koneksi VPN terputus")
                    } else {
                        userWantsConnected = false
                    }
                }
                startRealtimePing()
            }
        }
        b.txtHeroSub.text = if (proxyMode || isProxyRunning) "Proxy Mode (SOCKS5 / HTTP)" else selectedProtocol.label
    }
}