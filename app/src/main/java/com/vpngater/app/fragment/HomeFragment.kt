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
import android.widget.LinearLayout
import android.widget.TextView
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
import com.vpngater.app.engine.AltEngineConfig
import com.vpngater.app.engine.AltTunnelPhase
import com.vpngater.app.engine.AltTunnelSnapshot
import com.vpngater.app.engine.AltTunnelStateHub
import com.vpngater.app.engine.Dialer
import com.vpngater.app.engine.EnginePrefs
import com.vpngater.app.engine.HostResolver
import com.vpngater.app.engine.IpTunnel
import com.vpngater.app.engine.L2tpEngineType
import com.vpngater.app.engine.NegotiatedInfo
import com.vpngater.app.engine.OpenVpnEngineType
import com.vpngater.app.engine.ProxyAuth
import com.vpngater.app.engine.ProxyConn
import com.vpngater.app.engine.ProxyServerEngine
import com.vpngater.app.engine.SocketDialer
import com.vpngater.app.engine.SocketProtector
import com.vpngater.app.engine.SstpEngineType
import com.vpngater.app.engine.VpnEngineRouter
import com.vpngater.app.engine.VpnLogger
import com.vpngater.app.engine.WgProfile
import com.vpngater.app.engine.WgUriParser
import com.vpngater.app.engine.WireGuardMenuDialogs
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
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.UnknownHostException
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Collections
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class HomeFragment : Fragment(), VpnStatus.StateListener {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private lateinit var dataUtil: DataUtil
    private lateinit var prefs: SharedPreferences
    private lateinit var excludeAppsManager: ExcludeAppsManager

    private var selectedServer: VPNGateConnection? = null
    private var selectedWgServer: WgProfile? = null
    private var pillWireGuardView: TextView? = null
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
        L2TP("L2TP"),
        WIREGUARD("WireGuard")
    }

    private fun isAutoReconnectEnabled(ctx: Context): Boolean {
        val sp = PreferenceManager.getDefaultSharedPreferences(ctx)
        return sp.getBoolean(PREF_AUTO_RECONNECT, false) || EnginePrefs.isAutoRetryEnabled(ctx)
    }

    private fun isKeepInBackgroundEnabled(ctx: Context): Boolean {
        val sp = PreferenceManager.getDefaultSharedPreferences(ctx)
        return sp.getBoolean(PREF_KEEP_IN_BACKGROUND, false) || EnginePrefs.isRunOnBackground(ctx)
    }

    // =========================================================================
    // Helper Byte, Checksum & Sequence TCP/UDP/IPv4 untuk UserSpaceNetStack
    // =========================================================================
    private object NetStackUtil {
        const val FLAG_FIN = 0x01
        const val FLAG_SYN = 0x02
        const val FLAG_RST = 0x04
        const val FLAG_PSH = 0x08
        const val FLAG_ACK = 0x10
        const val MAX_RCV_BUF = 65_535
        const val MAX_IN_FLIGHT = 65_535
        val EMPTY_BYTES = ByteArray(0)

        fun seqDiff(a: Long, b: Long): Int = (a - b).toInt()

        fun bytesToInt(b: ByteArray): Int =
            ((b[0].toInt() and 0xFF) shl 24) or
                ((b[1].toInt() and 0xFF) shl 16) or
                ((b[2].toInt() and 0xFF) shl 8) or
                (b[3].toInt() and 0xFF)

        fun readU16(b: ByteArray, o: Int): Int =
            ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

        fun readI32(b: ByteArray, o: Int): Int =
            ((b[o].toInt() and 0xFF) shl 24) or
                ((b[o + 1].toInt() and 0xFF) shl 16) or
                ((b[o + 2].toInt() and 0xFF) shl 8) or
                (b[o + 3].toInt() and 0xFF)

        fun readU32(b: ByteArray, o: Int): Long = readI32(b, o).toLong() and 0xFFFFFFFFL

        fun writeU16(b: ByteArray, o: Int, v: Int) {
            b[o] = ((v ushr 8) and 0xFF).toByte()
            b[o + 1] = (v and 0xFF).toByte()
        }

        fun writeU32(b: ByteArray, o: Int, v: Long) {
            b[o] = ((v ushr 24) and 0xFF).toByte()
            b[o + 1] = ((v ushr 16) and 0xFF).toByte()
            b[o + 2] = ((v ushr 8) and 0xFF).toByte()
            b[o + 3] = (v and 0xFF).toByte()
        }

        fun onesComplementChecksum(buf: ByteArray, off: Int, len: Int): Int {
            var sum = 0L
            var i = 0
            while (i + 1 < len) {
                sum += (((buf[off + i].toInt() and 0xFF) shl 8) or (buf[off + i + 1].toInt() and 0xFF)).toLong()
                i += 2
            }
            if ((len and 1) == 1) {
                sum += ((buf[off + len - 1].toInt() and 0xFF) shl 8).toLong()
            }
            while ((sum ushr 16) != 0L) sum = (sum and 0xFFFFL) + (sum ushr 16)
            return sum.inv().toInt() and 0xFFFF
        }

        fun transportChecksum(
            srcIp: Int,
            dstIp: Int,
            proto: Int,
            buf: ByteArray,
            off: Int,
            len: Int
        ): Int {
            var sum = 0L
            sum += (srcIp ushr 16) and 0xFFFF
            sum += srcIp and 0xFFFF
            sum += (dstIp ushr 16) and 0xFFFF
            sum += dstIp and 0xFFFF
            sum += proto.toLong()
            sum += len.toLong()
            var i = 0
            while (i + 1 < len) {
                sum += (((buf[off + i].toInt() and 0xFF) shl 8) or (buf[off + i + 1].toInt() and 0xFF)).toLong()
                i += 2
            }
            if ((len and 1) == 1) {
                sum += ((buf[off + len - 1].toInt() and 0xFF) shl 8).toLong()
            }
            while ((sum ushr 16) != 0L) sum = (sum and 0xFFFFL) + (sum ushr 16)
            return sum.inv().toInt() and 0xFFFF
        }
    }

    // =========================================================================
    // Arsitektur Proxy Mode ala Tunnelix:
    // 1. Tetap menyambung ke IpTunnel (OpenVPN / MS-SSTP / L2TP / WireGuard) via
    //    VpnEngineRouter TANPA memanggil VpnService.prepare()/establish().
    // 2. Paket IP mentah dari IpTunnel dijembatani ke UserSpaceNetStack
    //    (IPv4 + ICMP Echo Reply + UDP DNS + TCP state machine RFC 793).
    // 3. ProxyServerEngine (SOCKS5 / SOCKS4 / HTTP CONNECT / HTTP absolute-URI)
    //    mengalirkan trafik melalui TunnelProxyDialer -> UserSpaceNetStack.
    // 4. Ketika IpTunnel putus, proxy langsung ditutup (anti-leak).
    // =========================================================================
    private object ProxyTunnelRuntime {

        interface Listener {
            fun onProxyStateChanged()
            fun onProxyTunnelLost(reason: String, isError: Boolean)
        }

        private val mainHandler = Handler(Looper.getMainLooper())
        private val sessionSeq = AtomicLong(0L)
        private val stateLock = Any()

        @Volatile var listener: Listener? = null
        @Volatile private var activeSessionId: Long = 0L
        @Volatile private var connecting: Boolean = false
        @Volatile private var active: Boolean = false
        @Volatile var activeEndpoint: String = ""
            private set
        @Volatile var activeProtocolLabel: String = ""
            private set
        @Volatile var activeServerIp: String = ""
            private set
        @Volatile var statusDetail: String = "Siap terhubung"
            private set
        @Volatile var lastError: String = ""
            private set

        @Volatile private var currentTunnel: IpTunnel? = null
        @Volatile private var currentStack: UserSpaceNetStack? = null
        @Volatile private var currentProxy: ProxyServerEngine? = null
        @Volatile private var workerThread: Thread? = null

        private val bridgeLogger = object : VpnLogger {
            override fun log(level: Char, msg: String) {
                when (level) {
                    'E', 'W' -> AppLogger.error("ProxyTunnel", msg)
                    'I' -> AppLogger.info("ProxyTunnel", msg)
                    else -> { /* Abaikan log debug verbose agar tab Log tetap rapi */ }
                }
            }
        }

        fun isConnecting(): Boolean = connecting

        fun isActive(): Boolean {
            val t = currentTunnel
            return active && t != null && !t.isClosed && currentProxy != null
        }

        fun start(
            protocolLabel: String,
            serverLabel: String,
            tunnelFactory: (VpnLogger) -> IpTunnel,
            port: Int,
            lanShare: Boolean,
            auth: ProxyAuth?,
            extraDnsV4: List<Inet4Address>,
            bypassHostMatcher: (String) -> Boolean
        ) {
            stop(notifyListener = false)

            val mySession = sessionSeq.incrementAndGet()
            synchronized(stateLock) {
                activeSessionId = mySession
                connecting = true
                active = false
                activeEndpoint = ""
                activeProtocolLabel = protocolLabel
                activeServerIp = ""
                lastError = ""
                statusDetail = "Menghubungkan $protocolLabel ke $serverLabel (Proxy Mode)..."
            }
            notifyChanged()

            val t = Thread({
                var tunnel: IpTunnel? = null
                var stack: UserSpaceNetStack? = null
                var proxy: ProxyServerEngine? = null
                try {
                    if (activeSessionId != mySession) return@Thread

                    bridgeLogger.i("Proxy Mode: memulai tunnel $protocolLabel ke $serverLabel (tanpa VpnService TUN)")
                    val created = tunnelFactory.invoke(bridgeLogger)
                    tunnel = created
                    synchronized(stateLock) {
                        if (activeSessionId != mySession) {
                            Thread { runCatching { created.disconnect() } }.start()
                            return@Thread
                        }
                        currentTunnel = created
                    }

                    // Callback saat tunnel terputus di tengah sesi
                    created.onClosed = { reason, isErr ->
                        handleTunnelClosed(mySession, reason.ifBlank { "Tunnel terputus" }, isErr)
                    }

                    val info: NegotiatedInfo = try {
                        created.connect()
                    } catch (e: Exception) {
                        throw IOException("Gagal konek $protocolLabel: ${e.message ?: e.javaClass.simpleName}", e)
                    }

                    if (activeSessionId != mySession || created.isClosed) {
                        runCatching { created.disconnect() }
                        return@Thread
                    }

                    val localIp = info.localIPv4
                        ?: throw IOException("Server $protocolLabel tidak memberi IPv4 (dibutuhkan untuk Proxy Mode)")
                    val effectiveMtu = info.mtu.coerceIn(576, 1500)

                    updateDetail(mySession, "Tunnel $protocolLabel tersambung (${localIp.hostAddress}). Menyiapkan stack TCP/IP & proxy...")
                    bridgeLogger.i(
                        "Tunnel $protocolLabel aktif • IP: ${localIp.hostAddress}, MTU: $effectiveMtu, " +
                            "TLS: ${info.tlsProtocol}, Auth: ${info.auth}"
                    )

                    // 1) Pasang User-Space IPv4 TCP/IP stack pada IpTunnel
                    val newStack = UserSpaceNetStack(
                        localIp = localIp,
                        mtu = effectiveMtu,
                        sendIp = { buf, off, len -> created.sendIpPacket(buf, off, len) },
                        log = bridgeLogger
                    )
                    stack = newStack
                    created.packetSink = { buf, off, len -> newStack.input(buf, off, len) }

                    // 2) Siapkan DNS resolver yang mengirim query UDP/53 melalui tunnel
                    val dnsCandidates = LinkedHashSet<Inet4Address>()
                    extraDnsV4.forEach { dnsCandidates.add(it) }
                    info.dnsServers.filterIsInstance<Inet4Address>().forEach { dnsCandidates.add(it) }
                    runCatching { InetAddress.getByName("1.1.1.1") as Inet4Address }.getOrNull()?.let { dnsCandidates.add(it) }
                    runCatching { InetAddress.getByName("8.8.8.8") as Inet4Address }.getOrNull()?.let { dnsCandidates.add(it) }
                    val tunnelDns = UserSpaceTunnelDns(newStack, dnsCandidates.toList(), bridgeLogger)

                    // 3) Siapkan dialer tunnel + dialer direct (hanya untuk host bypass / LAN)
                    val safePort = port.coerceIn(1024, 65535)
                    val bindAddr = InetAddress.getByName(if (lanShare) "0.0.0.0" else "127.0.0.1")
                    val directDialer = SocketDialer(protect = null)
                    val tunnelDialer = Dialer { host, targetPort ->
                        val addrs: List<InetAddress> = tunnelDns.resolve(host)
                        var lastEx: IOException? = null
                        for (addr in addrs.take(3)) {
                            try {
                                return@Dialer newStack.connectTcp(addr, targetPort, 15_000)
                            } catch (e: IOException) {
                                lastEx = e
                            }
                        }
                        throw lastEx ?: IOException("Tidak dapat terhubung ke $host:$targetPort melalui tunnel")
                    }

                    // 4) Jalankan ProxyServerEngine (SOCKS5 + SOCKS4/4a + HTTP CONNECT + HTTP biasa)
                    val newProxy = ProxyServerEngine(
                        tunnelDialer = tunnelDialer,
                        directDialer = directDialer,
                        bypassHostMatcher = bypassHostMatcher,
                        bindAddress = bindAddr,
                        port = safePort,
                        log = bridgeLogger,
                        appName = "VPNGATEr",
                        auth = auth,
                        privateOnly = lanShare
                    )
                    proxy = newProxy
                    newProxy.start()

                    val displayHost = if (lanShare) findLanIpv4() ?: "0.0.0.0" else "127.0.0.1"
                    val endpoint = "$displayHost:${newProxy.boundPort}"

                    synchronized(stateLock) {
                        if (activeSessionId != mySession) {
                            runCatching { newProxy.stop() }
                            runCatching { newStack.close() }
                            runCatching { created.disconnect() }
                            return@Thread
                        }
                        currentStack = newStack
                        currentProxy = newProxy
                        connecting = false
                        active = true
                        activeEndpoint = endpoint
                        activeServerIp = localIp.hostAddress.orEmpty()
                        statusDetail = "$protocolLabel • SOCKS5/HTTP $endpoint (Tanpa VPN)"
                    }

                    if (lanShare) {
                        if (auth != null) {
                            bridgeLogger.i("Proxy LAN aktif di $endpoint (login wajib: ${auth.user})")
                        } else {
                            bridgeLogger.w("Proxy LAN aktif tanpa login di $endpoint (perangkat se-jaringan bisa memakai proxy)")
                        }
                    } else {
                        bridgeLogger.i("Proxy Mode siap: set aplikasi ke SOCKS5 atau HTTP proxy $endpoint (trafik lewat $protocolLabel, tanpa ikon VPN)")
                    }
                    notifyChanged()
                } catch (e: Throwable) {
                    val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    runCatching { proxy?.stop() }
                    runCatching { stack?.close() }
                    runCatching { tunnel?.packetSink = null }
                    runCatching { tunnel?.disconnect() }

                    val stillMine = synchronized(stateLock) {
                        if (activeSessionId != mySession) {
                            false
                        } else {
                            connecting = false
                            active = false
                            activeEndpoint = ""
                            activeServerIp = ""
                            currentProxy = null
                            currentStack = null
                            currentTunnel = null
                            lastError = msg
                            statusDetail = "Gagal Proxy: $msg"
                            true
                        }
                    }
                    if (stillMine) {
                        bridgeLogger.e("Proxy Mode gagal: $msg")
                        notifyChanged()
                        mainHandler.post { listener?.onProxyTunnelLost(msg, true) }
                    }
                } finally {
                    synchronized(stateLock) {
                        if (workerThread === Thread.currentThread()) workerThread = null
                    }
                }
            }, "proxy-tunnel-worker").apply {
                isDaemon = true
            }

            workerThread = t
            t.start()
        }

        private fun handleTunnelClosed(sessionId: Long, reason: String, isError: Boolean) {
            val oldProxy: ProxyServerEngine?
            val oldStack: UserSpaceNetStack?
            val shouldNotify = synchronized(stateLock) {
                if (activeSessionId != sessionId) return
                // Kill-switch Proxy ala Tunnelix: langsung tutup port proxy saat tunnel putus
                activeSessionId = sessionSeq.incrementAndGet()
                connecting = false
                active = false
                activeEndpoint = ""
                activeServerIp = ""
                lastError = reason
                statusDetail = "Tunnel putus: $reason"
                oldProxy = currentProxy
                oldStack = currentStack
                currentProxy = null
                currentStack = null
                currentTunnel = null
                true
            }
            if (!shouldNotify) return
            bridgeLogger.w("Tunnel terputus ($reason) — proxy lokal ditutup agar trafik tidak bocor")
            Thread({
                runCatching { oldProxy?.stop() }
                runCatching { oldStack?.close() }
            }, "proxy-tunnel-cleanup").apply { isDaemon = true; start() }
            notifyChanged()
            mainHandler.post { listener?.onProxyTunnelLost(reason, isError) }
        }

        fun stop(notifyListener: Boolean = true) {
            val oldTunnel: IpTunnel?
            val oldStack: UserSpaceNetStack?
            val oldProxy: ProxyServerEngine?
            val oldWorker: Thread?

            synchronized(stateLock) {
                activeSessionId = sessionSeq.incrementAndGet()
                connecting = false
                active = false
                activeEndpoint = ""
                activeServerIp = ""
                statusDetail = "Siap terhubung"
                oldTunnel = currentTunnel
                oldStack = currentStack
                oldProxy = currentProxy
                oldWorker = workerThread
                currentTunnel = null
                currentStack = null
                currentProxy = null
                workerThread = null
            }

            oldWorker?.interrupt()
            if (oldTunnel != null || oldStack != null || oldProxy != null) {
                Thread({
                    runCatching { oldTunnel?.packetSink = null }
                    runCatching { oldTunnel?.onClosed = null }
                    runCatching { oldProxy?.stop() }
                    runCatching { oldStack?.close() }
                    runCatching { oldTunnel?.disconnect() }
                }, "proxy-tunnel-stop").apply { isDaemon = true; start() }
            }
            if (notifyListener) notifyChanged()
        }

        private fun updateDetail(sessionId: Long, detail: String) {
            synchronized(stateLock) {
                if (activeSessionId != sessionId) return
                statusDetail = detail
            }
            notifyChanged()
        }

        private fun notifyChanged() {
            mainHandler.post { listener?.onProxyStateChanged() }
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

    // =========================================================================
    // User-Space IPv4 TCP/IP Stack (pengganti tun0 untuk Proxy Mode ala Tunnelix)
    // =========================================================================
    private class UserSpaceNetStack(
        localIp: Inet4Address,
        private val mtu: Int,
        private val sendIp: (ByteArray, Int, Int) -> Unit,
        private val log: VpnLogger
    ) {
        private val localIpInt = NetStackUtil.bytesToInt(localIp.address)
        private val localMss = (mtu - 40).coerceIn(536, 1400)
        private val ipIdGen = AtomicInteger(1)
        private val portGen = AtomicInteger(40_000 + SecureRandom().nextInt(15_000))
        private val sendLock = Any()
        private val closed = AtomicBoolean(false)

        private data class TcpKey(val remoteIp: Int, val remotePort: Int, val localPort: Int)
        data class UdpPacket(val srcIp: Int, val srcPort: Int, val payload: ByteArray)

        private val tcpConns = ConcurrentHashMap<TcpKey, UserTcpConn>()
        private val udpListeners = ConcurrentHashMap<Int, LinkedBlockingQueue<UdpPacket>>()
        private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "netstack-timer").apply { isDaemon = true }
        }

        init {
            timer.scheduleAtFixedRate({
                try {
                    if (!closed.get()) {
                        val now = System.currentTimeMillis()
                        tcpConns.values.forEach { it.onTimerTick(now) }
                    }
                } catch (_: Exception) {
                }
            }, 150L, 150L, TimeUnit.MILLISECONDS)
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            timer.shutdownNow()
            tcpConns.values.forEach { it.forceAbort("Stack closed") }
            tcpConns.clear()
            udpListeners.clear()
        }

        fun allocateUdpPort(): Pair<Int, LinkedBlockingQueue<UdpPacket>> {
            val q = LinkedBlockingQueue<UdpPacket>(64)
            for (attempt in 0 until 64) {
                val p = 49152 + ((portGen.incrementAndGet() and 0x7FFF) % 15_000)
                if (udpListeners.putIfAbsent(p, q) == null) return p to q
            }
            val fallback = 49152 + SecureRandom().nextInt(15_000)
            udpListeners[fallback] = q
            return fallback to q
        }

        fun releaseUdpPort(port: Int) {
            udpListeners.remove(port)
        }

        fun sendUdp(localPort: Int, dstIp: Inet4Address, dstPort: Int, payload: ByteArray) {
            if (closed.get()) throw IOException("NetStack sudah ditutup")
            val dstIpInt = NetStackUtil.bytesToInt(dstIp.address)
            val udpLen = 8 + payload.size
            val totalLen = 20 + udpLen
            val pkt = ByteArray(totalLen)
            writeIpv4Header(pkt, totalLen, 17, dstIpInt)
            NetStackUtil.writeU16(pkt, 20, localPort)
            NetStackUtil.writeU16(pkt, 22, dstPort)
            NetStackUtil.writeU16(pkt, 24, udpLen)
            NetStackUtil.writeU16(pkt, 26, 0)
            System.arraycopy(payload, 0, pkt, 28, payload.size)
            val csum = NetStackUtil.transportChecksum(localIpInt, dstIpInt, 17, pkt, 20, udpLen)
            NetStackUtil.writeU16(pkt, 26, if (csum == 0) 0xFFFF else csum)
            sendIpSafe(pkt)
        }

        fun connectTcp(dstAddr: InetAddress, dstPort: Int, timeoutMs: Int): ProxyConn {
            if (closed.get()) throw IOException("NetStack sudah ditutup")
            if (dstAddr !is Inet4Address) throw IOException("Proxy Mode hanya mendukung tujuan IPv4: ${dstAddr.hostAddress}")
            val dstIpInt = NetStackUtil.bytesToInt(dstAddr.address)
            var key: TcpKey? = null
            var conn: UserTcpConn? = null
            for (attempt in 0 until 64) {
                val lp = 32768 + ((portGen.incrementAndGet() and 0x7FFF) % 27_000)
                val k = TcpKey(dstIpInt, dstPort, lp)
                val c = UserTcpConn(this, k, localMss)
                if (tcpConns.putIfAbsent(k, c) == null) {
                    key = k
                    conn = c
                    break
                }
            }
            val finalConn = conn ?: throw IOException("Port TCP lokal habis")
            try {
                finalConn.connect(timeoutMs)
                return finalConn
            } catch (e: IOException) {
                key?.let { tcpConns.remove(it, finalConn) }
                finalConn.abort()
                throw e
            }
        }

        internal fun removeTcp(key: TcpKey, conn: UserTcpConn) {
            tcpConns.remove(key, conn)
        }

        internal fun sendTcpSegment(
            dstIpInt: Int,
            localPort: Int,
            remotePort: Int,
            seq: Long,
            ack: Long,
            flags: Int,
            window: Int,
            options: ByteArray,
            payload: ByteArray,
            payloadOff: Int,
            payloadLen: Int
        ) {
            if (closed.get()) return
            val optPad = (4 - (options.size % 4)) % 4
            val tcpHdrLen = 20 + options.size + optPad
            val tcpLen = tcpHdrLen + payloadLen
            val totalLen = 20 + tcpLen
            val pkt = ByteArray(totalLen)
            writeIpv4Header(pkt, totalLen, 6, dstIpInt)

            val t = 20
            NetStackUtil.writeU16(pkt, t, localPort)
            NetStackUtil.writeU16(pkt, t + 2, remotePort)
            NetStackUtil.writeU32(pkt, t + 4, seq)
            NetStackUtil.writeU32(pkt, t + 8, ack)
            pkt[t + 12] = ((tcpHdrLen / 4) shl 4).toByte()
            pkt[t + 13] = (flags and 0xFF).toByte()
            NetStackUtil.writeU16(pkt, t + 14, window.coerceIn(0, 65535))
            NetStackUtil.writeU16(pkt, t + 16, 0)
            NetStackUtil.writeU16(pkt, t + 18, 0)
            if (options.isNotEmpty()) {
                System.arraycopy(options, 0, pkt, t + 20, options.size)
            }
            if (payloadLen > 0) {
                System.arraycopy(payload, payloadOff, pkt, t + tcpHdrLen, payloadLen)
            }
            val csum = NetStackUtil.transportChecksum(localIpInt, dstIpInt, 6, pkt, t, tcpLen)
            NetStackUtil.writeU16(pkt, t + 16, csum)
            sendIpSafe(pkt)
        }

        private fun sendIpSafe(pkt: ByteArray) {
            synchronized(sendLock) {
                if (!closed.get()) {
                    try {
                        sendIp(pkt, 0, pkt.size)
                    } catch (_: Exception) {
                    }
                }
            }
        }

        private fun writeIpv4Header(pkt: ByteArray, totalLen: Int, protocol: Int, dstIpInt: Int) {
            pkt[0] = 0x45.toByte()
            pkt[1] = 0
            NetStackUtil.writeU16(pkt, 2, totalLen)
            NetStackUtil.writeU16(pkt, 4, ipIdGen.incrementAndGet() and 0xFFFF)
            NetStackUtil.writeU16(pkt, 6, 0x4000) // DF
            pkt[8] = 64
            pkt[9] = protocol.toByte()
            NetStackUtil.writeU16(pkt, 10, 0)
            NetStackUtil.writeU32(pkt, 12, localIpInt.toLong() and 0xFFFFFFFFL)
            NetStackUtil.writeU32(pkt, 16, dstIpInt.toLong() and 0xFFFFFFFFL)
            NetStackUtil.writeU16(pkt, 10, NetStackUtil.onesComplementChecksum(pkt, 0, 20))
        }

        fun input(buf: ByteArray, off: Int, len: Int) {
            if (closed.get() || len < 20) return
            val ver = (buf[off].toInt() and 0xF0) ushr 4
            if (ver != 4) return
            val ihl = (buf[off].toInt() and 0x0F) * 4
            if (ihl < 20 || len < ihl) return
            val totalLen = NetStackUtil.readU16(buf, off + 2).coerceAtMost(len)
            if (totalLen < ihl) return
            val dstIpInt = NetStackUtil.readI32(buf, off + 16)
            if (dstIpInt != localIpInt) return
            val srcIpInt = NetStackUtil.readI32(buf, off + 12)
            val proto = buf[off + 9].toInt() and 0xFF
            val ipEnd = off + totalLen

            when (proto) {
                1 -> handleIcmp(buf, off + ihl, ipEnd - (off + ihl), srcIpInt)
                17 -> handleUdp(buf, off + ihl, ipEnd - (off + ihl), srcIpInt)
                6 -> handleTcp(buf, off + ihl, ipEnd - (off + ihl), srcIpInt)
            }
        }

        private fun handleIcmp(buf: ByteArray, icmpOff: Int, icmpLen: Int, srcIpInt: Int) {
            if (icmpLen < 8) return
            val type = buf[icmpOff].toInt() and 0xFF
            val code = buf[icmpOff + 1].toInt() and 0xFF
            if (type == 8 && code == 0) {
                val pkt = ByteArray(20 + icmpLen)
                writeIpv4Header(pkt, pkt.size, 1, srcIpInt)
                System.arraycopy(buf, icmpOff, pkt, 20, icmpLen)
                pkt[20] = 0 // Echo Reply
                pkt[21] = 0
                NetStackUtil.writeU16(pkt, 22, 0)
                NetStackUtil.writeU16(pkt, 22, NetStackUtil.onesComplementChecksum(pkt, 20, icmpLen))
                sendIpSafe(pkt)
            }
        }

        private fun handleUdp(buf: ByteArray, udpOff: Int, avail: Int, srcIpInt: Int) {
            if (avail < 8) return
            val srcPort = NetStackUtil.readU16(buf, udpOff)
            val dstPort = NetStackUtil.readU16(buf, udpOff + 2)
            val udpLen = NetStackUtil.readU16(buf, udpOff + 4).coerceAtMost(avail)
            if (udpLen < 8) return
            val q = udpListeners[dstPort] ?: return
            val payload = buf.copyOfRange(udpOff + 8, udpOff + udpLen)
            q.offer(UdpPacket(srcIpInt, srcPort, payload))
        }

        private fun handleTcp(buf: ByteArray, tcpOff: Int, avail: Int, srcIpInt: Int) {
            if (avail < 20) return
            val srcPort = NetStackUtil.readU16(buf, tcpOff)
            val dstPort = NetStackUtil.readU16(buf, tcpOff + 2)
            val seq = NetStackUtil.readU32(buf, tcpOff + 4)
            val ack = NetStackUtil.readU32(buf, tcpOff + 8)
            val dataOff = ((buf[tcpOff + 12].toInt() ushr 4) and 0x0F) * 4
            if (dataOff < 20 || dataOff > avail) return
            val flags = buf[tcpOff + 13].toInt() and 0xFF
            val window = NetStackUtil.readU16(buf, tcpOff + 14)

            val key = TcpKey(srcIpInt, srcPort, dstPort)
            val conn = tcpConns[key]
            if (conn == null) {
                if ((flags and NetStackUtil.FLAG_RST) == 0) {
                    val rstAck = if ((flags and (NetStackUtil.FLAG_SYN or NetStackUtil.FLAG_FIN)) != 0) (seq + 1L) and 0xFFFFFFFFL else seq
                    sendTcpSegment(
                        srcIpInt, dstPort, srcPort, ack, rstAck,
                        NetStackUtil.FLAG_RST or NetStackUtil.FLAG_ACK, 0,
                        NetStackUtil.EMPTY_BYTES, NetStackUtil.EMPTY_BYTES, 0, 0
                    )
                }
                return
            }

            var peerMssOpt = 0
            var optIdx = tcpOff + 20
            val optEnd = tcpOff + dataOff
            while (optIdx < optEnd) {
                val kind = buf[optIdx].toInt() and 0xFF
                if (kind == 0) break
                if (kind == 1) {
                    optIdx++
                    continue
                }
                if (optIdx + 1 >= optEnd) break
                val optLen = buf[optIdx + 1].toInt() and 0xFF
                if (optLen < 2 || optIdx + optLen > optEnd) break
                if (kind == 2 && optLen == 4) {
                    peerMssOpt = NetStackUtil.readU16(buf, optIdx + 2)
                }
                optIdx += optLen
            }

            val payloadOff = tcpOff + dataOff
            val payloadLen = avail - dataOff
            conn.onPacket(seq, ack, flags, window, peerMssOpt, buf, payloadOff, payloadLen)
        }

        private class ByteRingBuffer(val capacity: Int) {
            private val buf = ByteArray(capacity)
            private var head = 0
            private var tail = 0
            var size = 0
                private set
            val freeSpace get() = capacity - size

            fun write(src: ByteArray, off: Int, len: Int): Int {
                val toWrite = minOf(len, freeSpace)
                if (toWrite <= 0) return 0
                val first = minOf(toWrite, capacity - tail)
                System.arraycopy(src, off, buf, tail, first)
                val rem = toWrite - first
                if (rem > 0) System.arraycopy(src, off + first, buf, 0, rem)
                tail = (tail + toWrite) % capacity
                size += toWrite
                return toWrite
            }

            fun read(dst: ByteArray, off: Int, len: Int): Int {
                val toRead = minOf(len, size)
                if (toRead <= 0) return 0
                val first = minOf(toRead, capacity - head)
                System.arraycopy(buf, head, dst, off, first)
                val rem = toRead - first
                if (rem > 0) System.arraycopy(buf, 0, dst, off + first, rem)
                head = (head + toRead) % capacity
                size -= toRead
                return toRead
            }
        }

        private class UserTcpConn(
            private val stack: UserSpaceNetStack,
            private val key: TcpKey,
            private val localMss: Int
        ) : ProxyConn {

            private enum class State { SYN_SENT, ESTABLISHED, FIN_WAIT_1, CLOSE_WAIT, LAST_ACK, CLOSED }

            private class SentSeg(
                var seq: Long,
                var data: ByteArray,
                var flags: Int,
                var sentAt: Long,
                var retries: Int = 0
            ) {
                val seqLen: Int get() = data.size + (if ((flags and (NetStackUtil.FLAG_SYN or NetStackUtil.FLAG_FIN)) != 0) 1 else 0)
            }

            private val lock = Object()
            private val recvBuf = ByteRingBuffer(NetStackUtil.MAX_RCV_BUF)
            private val ooo = TreeMap<Int, Pair<Long, ByteArray>>()
            private val unacked = ArrayDeque<SentSeg>()

            private var state = State.SYN_SENT
            private var sndUna = (SecureRandom().nextInt().toLong() and 0xFFFFFFFFL)
            private var sndNxt = sndUna
            private var rcvNxt = 0L
            private var peerWnd = 16_384
            private var peerMss = localMss
            private var dupAckCount = 0

            private var peerFinSeq: Long = -1L
            private var peerFinReceived = false
            private var appClosed = false
            private var errorMsg: String? = null
            private var closedAtMs = 0L
            private var lastWindowAdvertised = NetStackUtil.MAX_RCV_BUF
            private var lastProbeAt = 0L

            fun connect(timeoutMs: Int) {
                val iss = sndUna
                val synOpts = byteArrayOf(2, 4, (localMss ushr 8).toByte(), localMss.toByte())
                val now = System.currentTimeMillis()
                synchronized(lock) {
                    sndNxt = (iss + 1L) and 0xFFFFFFFFL
                    unacked.addLast(SentSeg(iss, NetStackUtil.EMPTY_BYTES, NetStackUtil.FLAG_SYN, now))
                }
                stack.sendTcpSegment(
                    key.remoteIp, key.localPort, key.remotePort, iss, 0L,
                    NetStackUtil.FLAG_SYN, NetStackUtil.MAX_RCV_BUF, synOpts, NetStackUtil.EMPTY_BYTES, 0, 0
                )

                val deadline = now + timeoutMs
                synchronized(lock) {
                    while (state == State.SYN_SENT) {
                        val left = deadline - System.currentTimeMillis()
                        if (left <= 0) {
                            state = State.CLOSED
                            closedAtMs = System.currentTimeMillis()
                            errorMsg = "TCP connect timeout"
                            break
                        }
                        try {
                            lock.wait(left.coerceAtMost(250L))
                        } catch (_: InterruptedException) {
                            state = State.CLOSED
                            closedAtMs = System.currentTimeMillis()
                            errorMsg = "Interrupted"
                            break
                        }
                    }
                    if (state == State.CLOSED) {
                        stack.removeTcp(key, this)
                        throw IOException(errorMsg ?: "TCP connection failed")
                    }
                }
            }

            fun onPacket(
                segSeq: Long,
                segAck: Long,
                flags: Int,
                window: Int,
                peerMssOpt: Int,
                buf: ByteArray,
                payloadOff: Int,
                payloadLen: Int
            ) {
                var sendAckNow = false
                var ackVal = 0L
                var rcvWndVal = 0
                var retransmitSeg: SentSeg? = null
                val now = System.currentTimeMillis()

                synchronized(lock) {
                    if (state == State.CLOSED) return

                    if ((flags and NetStackUtil.FLAG_RST) != 0) {
                        val wasSynSent = (state == State.SYN_SENT)
                        state = State.CLOSED
                        closedAtMs = now
                        errorMsg = if (wasSynSent) "Connection refused" else "Connection reset by peer"
                        unacked.clear()
                        lock.notifyAll()
                        stack.removeTcp(key, this)
                        return
                    }

                    if (state == State.SYN_SENT) {
                        if ((flags and NetStackUtil.FLAG_SYN) != 0 && (flags and NetStackUtil.FLAG_ACK) != 0 && NetStackUtil.seqDiff(segAck, sndNxt) == 0) {
                            if (peerMssOpt > 0) peerMss = minOf(localMss, peerMssOpt).coerceIn(536, 1400)
                            rcvNxt = (segSeq + 1L) and 0xFFFFFFFFL
                            sndUna = segAck
                            peerWnd = window.coerceAtLeast(0)
                            unacked.clear()
                            state = State.ESTABLISHED
                            sendAckNow = true
                            ackVal = rcvNxt
                            rcvWndVal = recvBuf.freeSpace.coerceIn(0, NetStackUtil.MAX_RCV_BUF)
                            lastWindowAdvertised = rcvWndVal
                            lock.notifyAll()
                        } else {
                            return
                        }
                    } else {
                        if ((flags and NetStackUtil.FLAG_ACK) != 0) {
                            val ackAdvance = NetStackUtil.seqDiff(segAck, sndUna)
                            if (ackAdvance > 0 && NetStackUtil.seqDiff(segAck, sndNxt) <= 0) {
                                sndUna = segAck
                                dupAckCount = 0
                                while (unacked.isNotEmpty()) {
                                    val head = unacked.first
                                    val headEnd = (head.seq + head.seqLen) and 0xFFFFFFFFL
                                    if (NetStackUtil.seqDiff(headEnd, sndUna) <= 0) {
                                        unacked.removeFirst()
                                    } else {
                                        val partial = NetStackUtil.seqDiff(sndUna, head.seq)
                                        if (partial > 0 && partial < head.data.size) {
                                            head.data = head.data.copyOfRange(partial, head.data.size)
                                            head.seq = sndUna
                                        }
                                        break
                                    }
                                }
                                if (state == State.LAST_ACK && unacked.isEmpty()) {
                                    state = State.CLOSED
                                    closedAtMs = now
                                    stack.removeTcp(key, this)
                                } else if (state == State.FIN_WAIT_1 && peerFinReceived && unacked.isEmpty()) {
                                    state = State.CLOSED
                                    closedAtMs = now
                                    stack.removeTcp(key, this)
                                }
                                lock.notifyAll()
                            } else if (ackAdvance == 0 && unacked.isNotEmpty() && payloadLen == 0 && (flags and NetStackUtil.FLAG_FIN) == 0 && window == peerWnd) {
                                dupAckCount++
                                if (dupAckCount == 3) {
                                    val first = unacked.first
                                    first.sentAt = now
                                    retransmitSeg = SentSeg(first.seq, first.data, first.flags, now, first.retries)
                                }
                            }
                            if (window != peerWnd) {
                                peerWnd = window.coerceAtLeast(0)
                                lock.notifyAll()
                            }
                        }

                        if (payloadLen > 0) {
                            val offset = NetStackUtil.seqDiff(segSeq, rcvNxt)
                            if (offset <= 0) {
                                val skip = -offset
                                val rem = payloadLen - skip
                                if (rem > 0) {
                                    val written = recvBuf.write(buf, payloadOff + skip, rem)
                                    if (written > 0) {
                                        rcvNxt = (rcvNxt + written) and 0xFFFFFFFFL
                                        drainOoo()
                                        lock.notifyAll()
                                    }
                                }
                                sendAckNow = true
                            } else if (offset < NetStackUtil.MAX_RCV_BUF && ooo.size < 32) {
                                val chunk = buf.copyOfRange(payloadOff, payloadOff + payloadLen)
                                ooo[offset] = segSeq to chunk
                                sendAckNow = true
                            }
                        }

                        if ((flags and NetStackUtil.FLAG_FIN) != 0) {
                            peerFinSeq = (segSeq + payloadLen) and 0xFFFFFFFFL
                            sendAckNow = true
                        }
                        if (!peerFinReceived && peerFinSeq >= 0L && NetStackUtil.seqDiff(peerFinSeq, rcvNxt) == 0) {
                            peerFinReceived = true
                            rcvNxt = (rcvNxt + 1L) and 0xFFFFFFFFL
                            if (state == State.ESTABLISHED) {
                                state = State.CLOSE_WAIT
                            } else if (state == State.FIN_WAIT_1 && unacked.isEmpty()) {
                                state = State.CLOSED
                                closedAtMs = now
                                stack.removeTcp(key, this)
                            }
                            sendAckNow = true
                            lock.notifyAll()
                        }

                        if (sendAckNow) {
                            ackVal = rcvNxt
                            rcvWndVal = recvBuf.freeSpace.coerceIn(0, NetStackUtil.MAX_RCV_BUF)
                            lastWindowAdvertised = rcvWndVal
                        }
                    }
                }

                retransmitSeg?.let { s ->
                    val opts = if ((s.flags and NetStackUtil.FLAG_SYN) != 0) {
                        byteArrayOf(2, 4, (localMss ushr 8).toByte(), localMss.toByte())
                    } else NetStackUtil.EMPTY_BYTES
                    stack.sendTcpSegment(
                        key.remoteIp, key.localPort, key.remotePort, s.seq, rcvNxt, s.flags,
                        recvBuf.freeSpace.coerceIn(0, NetStackUtil.MAX_RCV_BUF), opts, s.data, 0, s.data.size
                    )
                }
                if (sendAckNow) {
                    stack.sendTcpSegment(
                        key.remoteIp, key.localPort, key.remotePort, sndNxt, ackVal,
                        NetStackUtil.FLAG_ACK, rcvWndVal, NetStackUtil.EMPTY_BYTES, NetStackUtil.EMPTY_BYTES, 0, 0
                    )
                }
            }

            private fun drainOoo() {
                while (ooo.isNotEmpty()) {
                    val it = ooo.entries.iterator()
                    var progressed = false
                    while (it.hasNext()) {
                        val (_, pair) = it.next()
                        val off = NetStackUtil.seqDiff(pair.first, rcvNxt)
                        if (off <= 0) {
                            val skip = -off
                            val data = pair.second
                            val rem = data.size - skip
                            if (rem <= 0) {
                                it.remove()
                                progressed = true
                            } else {
                                val written = recvBuf.write(data, skip, rem)
                                if (written > 0) {
                                    rcvNxt = (rcvNxt + written) and 0xFFFFFFFFL
                                    if (written == rem) it.remove()
                                    progressed = true
                                } else {
                                    return
                                }
                            }
                        }
                    }
                    if (!progressed) break
                }
                if (ooo.isNotEmpty()) {
                    val rebuilt = TreeMap<Int, Pair<Long, ByteArray>>()
                    ooo.values.forEach { p ->
                        val off = NetStackUtil.seqDiff(p.first, rcvNxt)
                        if (off > 0) rebuilt[off] = p
                    }
                    ooo.clear()
                    ooo.putAll(rebuilt)
                }
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                var pos = off
                var rem = len
                while (rem > 0) {
                    var segSeq = 0L
                    var segAck = 0L
                    var segData: ByteArray? = null
                    var wndAdv = 0

                    synchronized(lock) {
                        while (true) {
                            if (state == State.CLOSED || appClosed || state == State.FIN_WAIT_1 || state == State.LAST_ACK) {
                                throw IOException(errorMsg ?: "Socket closed")
                            }
                            val inFlight = NetStackUtil.seqDiff(sndNxt, sndUna).coerceAtLeast(0)
                            val sendLimit = minOf(peerWnd, NetStackUtil.MAX_IN_FLIGHT).coerceAtLeast(0)
                            val canSend = sendLimit - inFlight
                            if (canSend > 0) {
                                val chunk = minOf(rem, peerMss, canSend)
                                segData = b.copyOfRange(pos, pos + chunk)
                                segSeq = sndNxt
                                segAck = rcvNxt
                                wndAdv = recvBuf.freeSpace.coerceIn(0, NetStackUtil.MAX_RCV_BUF)
                                lastWindowAdvertised = wndAdv
                                sndNxt = (sndNxt + chunk) and 0xFFFFFFFFL
                                unacked.addLast(
                                    SentSeg(segSeq, segData!!, NetStackUtil.FLAG_PSH or NetStackUtil.FLAG_ACK, System.currentTimeMillis())
                                )
                                pos += chunk
                                rem -= chunk
                                break
                            }
                            try {
                                lock.wait(200L)
                            } catch (_: InterruptedException) {
                                throw IOException("Interrupted")
                            }
                        }
                    }

                    segData?.let { data ->
                        stack.sendTcpSegment(
                            key.remoteIp, key.localPort, key.remotePort, segSeq, segAck,
                            NetStackUtil.FLAG_PSH or NetStackUtil.FLAG_ACK, wndAdv, NetStackUtil.EMPTY_BYTES, data, 0, data.size
                        )
                    }
                }
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                var sendWindowUpdate = false
                var ackVal = 0L
                var wndAdv = 0
                var readCount = 0

                synchronized(lock) {
                    while (true) {
                        val n = recvBuf.read(b, off, len)
                        if (n > 0) {
                            readCount = n
                            val free = recvBuf.freeSpace.coerceIn(0, NetStackUtil.MAX_RCV_BUF)
                            if (lastWindowAdvertised < 16_384 && free >= 32_768 && state != State.CLOSED) {
                                sendWindowUpdate = true
                                ackVal = rcvNxt
                                wndAdv = free
                                lastWindowAdvertised = free
                            }
                            break
                        }
                        if (peerFinReceived) return -1
                        if (state == State.CLOSED || appClosed) {
                            val err = errorMsg
                            if (err != null) throw IOException(err)
                            return -1
                        }
                        try {
                            lock.wait(250L)
                        } catch (_: InterruptedException) {
                            return -1
                        }
                    }
                }

                if (sendWindowUpdate) {
                    stack.sendTcpSegment(
                        key.remoteIp, key.localPort, key.remotePort, sndNxt, ackVal,
                        NetStackUtil.FLAG_ACK, wndAdv, NetStackUtil.EMPTY_BYTES, NetStackUtil.EMPTY_BYTES, 0, 0
                    )
                }
                return readCount
            }

            override fun shutdownOutput() {
                var sendFin = false
                var finSeq = 0L
                var ackVal = 0L
                var wndAdv = 0
                synchronized(lock) {
                    if (state == State.ESTABLISHED || state == State.CLOSE_WAIT) {
                        finSeq = sndNxt
                        ackVal = rcvNxt
                        wndAdv = recvBuf.freeSpace.coerceIn(0, NetStackUtil.MAX_RCV_BUF)
                        sndNxt = (sndNxt + 1L) and 0xFFFFFFFFL
                        unacked.addLast(
                            SentSeg(finSeq, NetStackUtil.EMPTY_BYTES, NetStackUtil.FLAG_FIN or NetStackUtil.FLAG_ACK, System.currentTimeMillis())
                        )
                        state = if (state == State.ESTABLISHED) State.FIN_WAIT_1 else State.LAST_ACK
                        closedAtMs = System.currentTimeMillis()
                        sendFin = true
                        lock.notifyAll()
                    }
                }
                if (sendFin) {
                    stack.sendTcpSegment(
                        key.remoteIp, key.localPort, key.remotePort, finSeq, ackVal,
                        NetStackUtil.FLAG_FIN or NetStackUtil.FLAG_ACK, wndAdv, NetStackUtil.EMPTY_BYTES, NetStackUtil.EMPTY_BYTES, 0, 0
                    )
                }
            }

            override fun abort() {
                forceAbort("Aborted")
            }

            fun forceAbort(reason: String) {
                var sendRst = false
                var seq = 0L
                var ack = 0L
                synchronized(lock) {
                    if (state != State.CLOSED) {
                        sendRst = true
                        seq = sndNxt
                        ack = rcvNxt
                        state = State.CLOSED
                        closedAtMs = System.currentTimeMillis()
                    }
                    appClosed = true
                    errorMsg = reason
                    unacked.clear()
                    lock.notifyAll()
                }
                stack.removeTcp(key, this)
                if (sendRst) {
                    stack.sendTcpSegment(
                        key.remoteIp, key.localPort, key.remotePort, seq, ack,
                        NetStackUtil.FLAG_RST or NetStackUtil.FLAG_ACK, 0, NetStackUtil.EMPTY_BYTES, NetStackUtil.EMPTY_BYTES, 0, 0
                    )
                }
            }

            override fun close() {
                synchronized(lock) {
                    appClosed = true
                    lock.notifyAll()
                }
                shutdownOutput()
            }

            fun onTimerTick(now: Long) {
                var toRetransmit: SentSeg? = null
                var toAck = 0L
                var wndAdv = 0
                var shouldAbort = false

                synchronized(lock) {
                    if (state == State.CLOSED) {
                        if (now - closedAtMs > 5_000L) stack.removeTcp(key, this)
                        return
                    }
                    if (unacked.isNotEmpty()) {
                        val first = unacked.first
                        val rto = (1_000L shl first.retries.coerceAtMost(3)).coerceIn(800L, 6_000L)
                        if (now - first.sentAt >= rto) {
                            if (first.retries >= 6) {
                                shouldAbort = true
                            } else {
                                first.retries++
                                first.sentAt = now
                                toRetransmit = SentSeg(first.seq, first.data, first.flags, now, first.retries)
                                toAck = rcvNxt
                                wndAdv = recvBuf.freeSpace.coerceIn(0, NetStackUtil.MAX_RCV_BUF)
                            }
                        } else if (peerWnd == 0 && now - lastProbeAt >= 1_200L) {
                            lastProbeAt = now
                            toRetransmit = SentSeg(
                                first.seq, first.data.copyOfRange(0, minOf(1, first.data.size)),
                                NetStackUtil.FLAG_ACK, now, first.retries
                            )
                            toAck = rcvNxt
                            wndAdv = recvBuf.freeSpace.coerceIn(0, NetStackUtil.MAX_RCV_BUF)
                        }
                    } else if (state == State.FIN_WAIT_1 && closedAtMs > 0L && now - closedAtMs > 10_000L && appClosed) {
                        stack.removeTcp(key, this)
                    }
                }

                if (shouldAbort) {
                    forceAbort("TCP retransmit timeout")
                    return
                }
                toRetransmit?.let { seg ->
                    val opts = if ((seg.flags and NetStackUtil.FLAG_SYN) != 0) {
                        byteArrayOf(2, 4, (localMss ushr 8).toByte(), localMss.toByte())
                    } else NetStackUtil.EMPTY_BYTES
                    stack.sendTcpSegment(
                        key.remoteIp, key.localPort, key.remotePort, seg.seq, toAck,
                        seg.flags, wndAdv, opts, seg.data, 0, seg.data.size
                    )
                }
            }
        }
    }

    // =========================================================================
    // DNS Resolver di dalam UserSpaceNetStack (mencegah DNS leak & blokir ISP)
    // =========================================================================
    private class UserSpaceTunnelDns(
        private val stack: UserSpaceNetStack,
        private val servers: List<Inet4Address>,
        private val log: VpnLogger
    ) {
        private data class CacheEntry(val addrs: List<Inet4Address>, val expiresAt: Long)
        private val cache = ConcurrentHashMap<String, CacheEntry>()
        private val txSeq = AtomicInteger(SecureRandom().nextInt(0x7FFF))

        fun resolve(hostRaw: String): List<Inet4Address> {
            val host = hostRaw.trim().removePrefix("[").removeSuffix("]")
            if (host.isEmpty()) throw UnknownHostException("Host kosong")

            if (Regex("""^(\d{1,3}\.){3}\d{1,3}$""").matches(host)) {
                val parts = host.split('.')
                if (parts.all { it.toIntOrNull() in 0..255 }) {
                    val bytes = ByteArray(4) { parts[it].toInt().toByte() }
                    return listOf(InetAddress.getByAddress(bytes) as Inet4Address)
                }
            }

            val key = host.lowercase()
            val now = System.currentTimeMillis()
            cache[key]?.takeIf { it.expiresAt > now }?.let { return it.addrs }

            if (servers.isEmpty()) throw UnknownHostException("Tidak ada DNS server tunnel untuk $host")

            val (localPort, queue) = stack.allocateUdpPort()
            try {
                for (round in 0 until 3) {
                    for (srv in servers) {
                        val txid = txSeq.incrementAndGet() and 0xFFFF
                        val query = buildQuery(txid, host)
                        stack.sendUdp(localPort, srv, 53, query)

                        val deadline = System.currentTimeMillis() + 2_200L
                        while (true) {
                            val left = deadline - System.currentTimeMillis()
                            if (left <= 0) break
                            val pkt = queue.poll(left, TimeUnit.MILLISECONDS) ?: break
                            val resp = pkt.payload
                            if (resp.size < 12) continue
                            val rTx = ((resp[0].toInt() and 0xFF) shl 8) or (resp[1].toInt() and 0xFF)
                            if (rTx != txid) continue
                            if ((resp[2].toInt() and 0x80) == 0) continue

                            val rcode = resp[3].toInt() and 0x0F
                            if (rcode == 3) {
                                throw UnknownHostException("DNS NXDOMAIN: $host")
                            }
                            if (rcode != 0) continue

                            val (addrs, ttlSec) = parseResponse(resp)
                            if (addrs.isNotEmpty()) {
                                val ttlMs = ttlSec.coerceIn(60, 600) * 1000L
                                cache[key] = CacheEntry(addrs, System.currentTimeMillis() + ttlMs)
                                return addrs
                            }
                            break
                        }
                    }
                    if (round == 1) log.d("DNS tunnel retry untuk $host")
                }
            } finally {
                stack.releaseUdpPort(localPort)
            }
            throw UnknownHostException("DNS tunnel timeout untuk $host")
        }

        private fun buildQuery(txid: Int, host: String): ByteArray {
            val out = ByteArrayOutputStream()
            out.write((txid ushr 8) and 0xFF)
            out.write(txid and 0xFF)
            out.write(0x01) // RD = 1
            out.write(0x00)
            out.write(0x00); out.write(0x01) // QDCOUNT = 1
            out.write(0x00); out.write(0x00) // ANCOUNT = 0
            out.write(0x00); out.write(0x00) // NSCOUNT = 0
            out.write(0x00); out.write(0x00) // ARCOUNT = 0
            for (label in host.trimEnd('.').split('.')) {
                val bytes = label.toByteArray(Charsets.US_ASCII)
                if (bytes.isEmpty() || bytes.size > 63) continue
                out.write(bytes.size)
                out.write(bytes)
            }
            out.write(0x00)
            out.write(0x00); out.write(0x01) // QTYPE = A
            out.write(0x00); out.write(0x01) // QCLASS = IN
            return out.toByteArray()
        }

        private fun parseResponse(resp: ByteArray): Pair<List<Inet4Address>, Int> {
            val qd = ((resp[4].toInt() and 0xFF) shl 8) or (resp[5].toInt() and 0xFF)
            val an = ((resp[6].toInt() and 0xFF) shl 8) or (resp[7].toInt() and 0xFF)
            var pos = 12
            repeat(qd) {
                pos = skipName(resp, pos)
                pos += 4
                if (pos > resp.size) return emptyList<Inet4Address>() to 60
            }
            val result = ArrayList<Inet4Address>()
            var minTtl = 300
            repeat(an) {
                if (pos >= resp.size) return@repeat
                pos = skipName(resp, pos)
                if (pos + 10 > resp.size) return@repeat
                val type = ((resp[pos].toInt() and 0xFF) shl 8) or (resp[pos + 1].toInt() and 0xFF)
                val cls = ((resp[pos + 2].toInt() and 0xFF) shl 8) or (resp[pos + 3].toInt() and 0xFF)
                val ttl = ((resp[pos + 4].toInt() and 0xFF) shl 24) or
                    ((resp[pos + 5].toInt() and 0xFF) shl 16) or
                    ((resp[pos + 6].toInt() and 0xFF) shl 8) or
                    (resp[pos + 7].toInt() and 0xFF)
                val rdLen = ((resp[pos + 8].toInt() and 0xFF) shl 8) or (resp[pos + 9].toInt() and 0xFF)
                pos += 10
                if (pos + rdLen > resp.size) return@repeat
                if (type == 1 && cls == 1 && rdLen == 4) {
                    val addr = InetAddress.getByAddress(resp.copyOfRange(pos, pos + 4))
                    if (addr is Inet4Address) {
                        result.add(addr)
                        if (ttl > 0 && ttl < minTtl) minTtl = ttl
                    }
                }
                pos += rdLen
            }
            return result to minTtl
        }

        private fun skipName(pkt: ByteArray, start: Int): Int {
            var i = start
            while (i < pkt.size) {
                val len = pkt[i].toInt() and 0xFF
                if (len == 0) return i + 1
                if ((len and 0xC0) == 0xC0) return i + 2
                i += 1 + len
            }
            return pkt.size
        }
    }

    private val proxyRuntimeListener = object : ProxyTunnelRuntime.Listener {
        override fun onProxyStateChanged() {
            if (!isAdded || _binding == null) return
            refreshHeroState()
        }

        override fun onProxyTunnelLost(reason: String, isError: Boolean) {
            if (!isAdded || _binding == null) return
            connectTimeoutJob?.cancel()
            isConnecting = false
            isProxyRunning = false
            proxyEndpointLabel = ""
            statusDetailMessage = "Proxy terputus: $reason"

            if (userWantsConnected && EnginePrefs.isProxyModeEnabled(requireContext())) {
                if (isAutoReconnectEnabled(requireContext())) {
                    scheduleAutoReconnect("Proxy tunnel terputus")
                } else {
                    userWantsConnected = false
                    updateMonitorNotification("VPNGATEr • Proxy Terputus", statusDetailMessage, ongoing = false)
                }
            } else if (isError) {
                Toast.makeText(requireContext(), statusDetailMessage, Toast.LENGTH_SHORT).show()
            }
            refreshHeroState()
        }
    }

    private val altHubStateListener = object : AltTunnelStateHub.StateListener {
        override fun onAltHubStateChanged(snapshot: AltTunnelSnapshot) {
            if (!isAdded || _binding == null) return
            if (EnginePrefs.isProxyModeEnabled(requireContext())) return
            when (snapshot.phase) {
                AltTunnelPhase.CONNECTING, AltTunnelPhase.NEGOTIATED -> {
                    isConnecting = true
                    statusDetailMessage = if (snapshot.assignedIp.isNotBlank()) {
                        "${snapshot.engineLabel} • IP: ${snapshot.assignedIp}"
                    } else {
                        "Menghubungkan ${snapshot.engineLabel}..."
                    }
                }
                AltTunnelPhase.CONNECTED -> {
                    connectTimeoutJob?.cancel()
                    isConnecting = false
                    statusDetailMessage = if (snapshot.assignedIp.isNotBlank()) {
                        "Terhubung • ${snapshot.engineLabel} • IP: ${snapshot.assignedIp}"
                    } else {
                        "Terhubung melalui ${snapshot.engineLabel}"
                    }
                }
                AltTunnelPhase.ERROR -> {
                    connectTimeoutJob?.cancel()
                    isConnecting = false
                    statusDetailMessage = snapshot.errorMessage.ifBlank { "Gagal terhubung (${snapshot.engineLabel})" }
                }
                AltTunnelPhase.DISCONNECTED -> {
                    if (!isSystemVpnActive() && !isSoftEtherConnected) {
                        isConnecting = false
                        statusDetailMessage = "Siap terhubung"
                    }
                }
            }
            refreshHeroState()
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
                    if (userWantsConnected && !EnginePrefs.isProxyModeEnabled(requireContext()) && !isTunnelFullyConnected() && !isConnecting) {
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
            if (EnginePrefs.isProxyModeEnabled(requireContext())) {
                startTunnelBackedProxyMode(target)
            } else {
                prepareAndConnect(target)
            }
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
                        if (!isSystemVpnActive() && !ProxyTunnelRuntime.isActive()) {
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
        ProxyTunnelRuntime.listener = proxyRuntimeListener
        AltTunnelStateHub.addStateListener(altHubStateListener)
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
        ProxyTunnelRuntime.listener = null
        AltTunnelStateHub.removeStateListener(altHubStateListener)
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
        ProxyTunnelRuntime.listener = null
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
                description = "Memantau status tunnel VPN/Proxy asli dan percobaan sambung ulang otomatis"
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
        if (!userWantsConnected) return
        val proxyMode = EnginePrefs.isProxyModeEnabled(requireContext())
        if (!isAutoReconnectEnabled(requireContext())) {
            userWantsConnected = false
            isConnecting = false
            statusDetailMessage = reason
            updateMonitorNotification(
                if (proxyMode) "VPNGATEr • Proxy Terputus" else "VPNGATEr • Terputus",
                statusDetailMessage,
                ongoing = false
            )
            refreshHeroState()
            return
        }
        if (reconnectJob?.isActive == true) return
        if (reconnectAttempt >= MAX_RECONNECT_ATTEMPTS) {
            userWantsConnected = false
            isConnecting = false
            statusDetailMessage = "Gagal reconnect ($MAX_RECONNECT_ATTEMPTS percobaan). Ketuk untuk coba lagi."
            AppLogger.error("AutoRetry", statusDetailMessage)
            updateMonitorNotification(
                if (proxyMode) "VPNGATEr • Proxy Terputus" else "VPNGATEr • Terputus",
                statusDetailMessage,
                ongoing = false
            )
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
                if (EnginePrefs.isProxyModeEnabled(requireContext())) {
                    startTunnelBackedProxyMode(target)
                } else {
                    executeProtocolConnect(target)
                }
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
                    if (!isTunnelFullyConnected() && !isConnecting && !ProxyTunnelRuntime.isConnecting()) {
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
            DashboardProtocol.WIREGUARD -> true
        }

    private fun autoSelectSupportedProtocol(conn: VPNGateConnection) {
        if (selectedProtocol == DashboardProtocol.WIREGUARD) return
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
        val proxyMode = EnginePrefs.isProxyModeEnabled(requireContext())

        if (selectedProtocol == DashboardProtocol.WIREGUARD) {
            val wg = selectedWgServer
            b.txtCardFlag.text = "🛡️"
            b.txtCardHostname.text = wg?.name?.ifBlank { "WireGuard / WARP" } ?: "Pilih Config WireGuard"
            b.txtCardPing.text = "WG / WARP"
            b.txtCardPing.setTextColor(Color.parseColor("#38BDF8"))
            b.txtCardIpSpeed.text = "🌐 ${wg?.endpoint ?: "Ketuk untuk buka WireGuard Hub"}"
            b.txtCardLocation.text = "📍 ${if (wg != null) "Profil aktif" else "Belum ada profil dipilih"}"
            b.txtCardSessions.text = if (proxyMode) "🔌 Proxy Mode" else "🔒 VPN Mode"
            b.txtCardOperator.text = "📶 WireGuard / WARP Pure-Kotlin"
            b.txtHeroSub.text = if (proxyMode) "Proxy Mode • WireGuard" else "WireGuard"
            highlightSelectedProtocolPill()
            return
        }

        val conn = selectedServer
        if (conn == null) {
            b.txtCardFlag.text = "🌐"
            b.txtCardHostname.text = "Pilih Server VPN Gate"
            b.txtCardPing.text = "Ping: -- ms"
            b.txtCardPing.setTextColor(Color.parseColor("#CBD5E1"))
            b.txtCardIpSpeed.text = "🌐 --   •   ⚡ Speed: --"
            b.txtCardLocation.text = "📍 Ketuk tombol oranye Servers di atas"
            b.txtCardSessions.text = "👥 -- sessions"
            b.txtCardOperator.text = "📶 Belum ada server aktif"
            b.txtHeroSub.text = if (proxyMode) "Proxy Mode • ${selectedProtocol.label}" else selectedProtocol.label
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
        b.txtHeroSub.text = if (proxyMode) "Proxy Mode • ${selectedProtocol.label}" else selectedProtocol.label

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
        if (selectedProtocol == DashboardProtocol.WIREGUARD) return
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
                if (isTunnelFullyConnected() || isConnecting || ProxyTunnelRuntime.isConnecting()) break
                val rttMs = measureServerPingMs(host, port)
                withContext(Dispatchers.Main) {
                    if (isAdded && _binding != null && !isTunnelFullyConnected() && !isConnecting && !ProxyTunnelRuntime.isConnecting()) {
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
        pillWireGuardView?.let {
            stylePill(it, selectedProtocol == DashboardProtocol.WIREGUARD, "#38BDF8")
        }
    }

    private fun bindHeroActions() {
        binding.cardSelectedServer.setOnClickListener {
            if (selectedProtocol == DashboardProtocol.WIREGUARD) {
                showWireGuardListDialog()
            } else {
                openServerListSheet()
            }
        }

        binding.heroRingOuter.setOnClickListener {
            if (isConnecting || ProxyTunnelRuntime.isConnecting()) {
                disconnectAllVpns()
                resetConnectingState("Koneksi dibatalkan")
                return@setOnClickListener
            }
            if (isTunnelFullyConnected()) {
                disconnectAllVpns()
                return@setOnClickListener
            }

            if (selectedProtocol == DashboardProtocol.WIREGUARD) {
                if (selectedWgServer == null) {
                    Toast.makeText(requireContext(), "Pilih atau buat config WireGuard terlebih dahulu", Toast.LENGTH_SHORT).show()
                    showWireGuardListDialog()
                    return@setOnClickListener
                }
                if (EnginePrefs.isProxyModeEnabled(requireContext())) {
                    startTunnelBackedProxyMode(DashboardProtocol.WIREGUARD)
                } else {
                    prepareAndConnect(DashboardProtocol.WIREGUARD)
                }
                return@setOnClickListener
            }

            val conn = selectedServer
            if (conn == null) {
                Toast.makeText(requireContext(), "Pilih server terlebih dahulu melalui tombol oranye Servers", Toast.LENGTH_SHORT).show()
                openServerListSheet()
                return@setOnClickListener
            }
            autoSelectSupportedProtocol(conn)

            if (EnginePrefs.isProxyModeEnabled(requireContext())) {
                startTunnelBackedProxyMode(selectedProtocol)
                return@setOnClickListener
            }
            prepareAndConnect(selectedProtocol)
        }
    }

    /**
     * Membangun AltEngineConfig dari VPNGateConnection untuk Proxy Mode
     * (OpenVPN Pure-Kotlin TCP/UDP, MS-SSTP Pure-Kotlin, atau L2TP/IPsec).
     */
    private fun buildAltConfigForProxy(
        ctx: Context,
        conn: VPNGateConnection,
        protocol: DashboardProtocol
    ): AltEngineConfig {
        val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
        val fallbackIp = conn.ip.orEmpty().trim()
        val hostName = conn.calculateHostName.trim()
        val targetHost = if (useDomain && hostName.isNotBlank()) hostName else fallbackIp.ifBlank { hostName }
        val useUdp = (protocol == DashboardProtocol.OPENVPN_UDP)
        val rawOvpn = when (protocol) {
            DashboardProtocol.OPENVPN_UDP -> conn.openVpnConfigDataUdp ?: conn.getOpenVpnConfigDataString()
            DashboardProtocol.OPENVPN_TCP -> conn.getOpenVpnConfigDataString()
            else -> null
        }
        val port = when (protocol) {
            DashboardProtocol.OPENVPN_UDP -> if (conn.udpPort > 0) conn.udpPort else 1194
            DashboardProtocol.OPENVPN_TCP -> if (conn.tcpPort > 0) conn.tcpPort else 443
            DashboardProtocol.MS_SSTP -> if (conn.seTcpPort > 0) conn.seTcpPort else 443
            DashboardProtocol.L2TP -> 1701
            else -> 443
        }
        val sniHost = hostName.takeIf { it.isNotBlank() && !HostResolver.isIpLiteral(it) }.orEmpty()
        return AltEngineConfig(
            host = targetHost,
            fallbackIp = fallbackIp,
            port = port,
            useUdp = useUdp,
            username = "vpn",
            password = "vpn",
            psk = "vpn",
            sni = if (protocol == DashboardProtocol.MS_SSTP) sniHost else "",
            trustAllCerts = true,
            connectTimeoutMs = 15_000,
            pppAuthTimeoutSec = 20,
            enableIpv6 = TunnelConfigPrefs.getIpRoutingMode(ctx) == IpRoutingMode.IPV6_ONLY,
            ovpnRawConfig = rawOvpn,
            proxyEnabled = false
        )
    }

    /**
     * Memulai Proxy Mode ala Tunnelix:
     * - Tidak memanggil VpnService.prepare() & tidak membuat interface TUN Android.
     * - Tetap menyambung ke OpenVPN (Alt), MS-SSTP (Alt), L2TP/IPsec, atau WireGuard via VpnEngineRouter.
     * - Menjembatani ProxyServerEngine ke IpTunnel lewat UserSpaceNetStack & UserSpaceTunnelDns.
     */
    private fun startTunnelBackedProxyMode(protocol: DashboardProtocol) {
        if (protocol == DashboardProtocol.WIREGUARD) {
            val wg = selectedWgServer ?: run {
                Toast.makeText(requireContext(), "Pilih config WireGuard terlebih dahulu", Toast.LENGTH_SHORT).show()
                showWireGuardListDialog()
                return
            }
            pendingConnectProtocol = protocol

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }

            val ctx = requireContext()
            val appCtx = ctx.applicationContext
            val tunnelFactory: (VpnLogger) -> IpTunnel = { logger ->
                VpnEngineRouter.buildWireGuardTunnel(wg, logger, SocketProtector.NONE)
            }
            TunnelConfigPrefs.setSelectedProtocol(ctx, protocol.name)

            val port = EnginePrefs.getProxyPort(appCtx)
            val lanShare = EnginePrefs.isProxyLanShare(appCtx)
            val auth = EnginePrefs.getProxyAuth(appCtx)
            val extraDns = ArrayList<Inet4Address>()
            if (TunnelConfigPrefs.isCloudflareRoutingEnabled(appCtx)) {
                runCatching { InetAddress.getByName("1.1.1.1") as Inet4Address }.getOrNull()?.let { extraDns.add(it) }
                runCatching { InetAddress.getByName("1.0.0.1") as Inet4Address }.getOrNull()?.let { extraDns.add(it) }
            }
            val bypassMatcher = buildBypassHostMatcher(appCtx)

            if (isSystemVpnActive()) {
                disconnectSystemVpnsOnly()
            }

            isConnecting = true
            userWantsConnected = true
            lastConnectedProtocol = protocol
            statusDetailMessage = "Menghubungkan WireGuard untuk Proxy Mode (tanpa ikon VPN)..."
            updateMonitorNotification("VPNGATEr • Proxy Connecting...", statusDetailMessage, ongoing = true)
            stopRealtimePing()
            refreshHeroState()

            connectTimeoutJob?.cancel()
            connectTimeoutJob = viewLifecycleOwner.lifecycleScope.launch {
                delay(45_000L)
                if (isAdded && _binding != null && ProxyTunnelRuntime.isConnecting() && !ProxyTunnelRuntime.isActive()) {
                    ProxyTunnelRuntime.stop(notifyListener = true)
                    if (userWantsConnected && isAutoReconnectEnabled(requireContext())) {
                        scheduleAutoReconnect("Timeout — tunnel Proxy belum terbentuk")
                    } else {
                        userWantsConnected = false
                        resetConnectingState("Timeout — tunnel WireGuard belum terbentuk")
                    }
                }
            }

            ProxyTunnelRuntime.start(
                protocolLabel = protocol.label,
                serverLabel = wg.endpoint.ifBlank { wg.name },
                tunnelFactory = tunnelFactory,
                port = port,
                lanShare = lanShare,
                auth = auth,
                extraDnsV4 = extraDns,
                bypassHostMatcher = bypassMatcher
            )
            return
        }

        val conn = selectedServer ?: run {
            Toast.makeText(requireContext(), "Pilih server terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }
        pendingConnectProtocol = protocol

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        val ctx = requireContext()
        val appCtx = ctx.applicationContext
        val rawFactory: ((AltEngineConfig, VpnLogger, SocketProtector) -> IpTunnel)? = when (protocol) {
            DashboardProtocol.OPENVPN_TCP,
            DashboardProtocol.OPENVPN_UDP -> VpnEngineRouter.altOpenVpnFactory
            DashboardProtocol.MS_SSTP -> VpnEngineRouter.altSstpFactory
            DashboardProtocol.L2TP -> { cfg, logger, prot -> VpnEngineRouter.buildL2tpTunnel(cfg, logger, prot) }
            else -> null
        }

        if (rawFactory == null) {
            val reason = when (protocol) {
                DashboardProtocol.OPENVPN_TCP,
                DashboardProtocol.OPENVPN_UDP ->
                    "Proxy Mode (tanpa VPN) butuh engine OpenVPN Pure-Kotlin (VpnEngineRouter.altOpenVpnFactory) yang belum terdaftar."
                DashboardProtocol.MS_SSTP ->
                    "Proxy Mode (tanpa VPN) butuh engine MS-SSTP Pure-Kotlin (VpnEngineRouter.altSstpFactory) yang belum terdaftar."
                else ->
                    "Proxy Mode (tanpa VPN) hanya mendukung OpenVPN, MS-SSTP, L2TP, atau WireGuard pure-Kotlin."
            }
            AppLogger.error("Proxy", reason)
            resetConnectingState(reason)
            return
        }

        val altCfg = buildAltConfigForProxy(appCtx, conn, protocol)
        val tunnelFactory: (VpnLogger) -> IpTunnel = { logger ->
            rawFactory.invoke(altCfg, logger, SocketProtector.NONE)
        }

        dataUtil.lastVPNConnection = conn
        TunnelConfigPrefs.setSelectedServerHost(ctx, conn.calculateHostName)
        TunnelConfigPrefs.setSelectedProtocol(ctx, protocol.name)
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, protocol == DashboardProtocol.OPENVPN_UDP)
        dataUtil.setStringSetting(
            DataUtil.LAST_CONNECT_METHOD,
            when (protocol) {
                DashboardProtocol.MS_SSTP -> "sstp"
                DashboardProtocol.L2TP -> "l2tp"
                else -> "openvpn"
            }
        )

        val port = EnginePrefs.getProxyPort(appCtx)
        val lanShare = EnginePrefs.isProxyLanShare(appCtx)
        val auth = EnginePrefs.getProxyAuth(appCtx)

        val extraDns = ArrayList<Inet4Address>()
        if (TunnelConfigPrefs.isCloudflareRoutingEnabled(appCtx)) {
            runCatching { InetAddress.getByName("1.1.1.1") as Inet4Address }.getOrNull()?.let { extraDns.add(it) }
            runCatching { InetAddress.getByName("1.0.0.1") as Inet4Address }.getOrNull()?.let { extraDns.add(it) }
        }
        val bypassMatcher = buildBypassHostMatcher(appCtx)

        if (isSystemVpnActive()) {
            disconnectSystemVpnsOnly()
        }

        isConnecting = true
        userWantsConnected = true
        lastConnectedProtocol = protocol
        statusDetailMessage = "Menghubungkan ${protocol.label} untuk Proxy Mode (tanpa ikon VPN)..."
        updateMonitorNotification("VPNGATEr • Proxy Connecting...", statusDetailMessage, ongoing = true)
        stopRealtimePing()
        refreshHeroState()

        connectTimeoutJob?.cancel()
        connectTimeoutJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(45_000L)
            if (isAdded && _binding != null && ProxyTunnelRuntime.isConnecting() && !ProxyTunnelRuntime.isActive()) {
                ProxyTunnelRuntime.stop(notifyListener = true)
                if (userWantsConnected && isAutoReconnectEnabled(requireContext())) {
                    scheduleAutoReconnect("Timeout — tunnel Proxy belum terbentuk")
                } else {
                    userWantsConnected = false
                    resetConnectingState("Timeout — tunnel ${protocol.label} belum terbentuk")
                }
            }
        }

        ProxyTunnelRuntime.start(
            protocolLabel = protocol.label,
            serverLabel = conn.ip?.takeIf { it.isNotBlank() } ?: conn.calculateHostName,
            tunnelFactory = tunnelFactory,
            port = port,
            lanShare = lanShare,
            auth = auth,
            extraDnsV4 = extraDns,
            bypassHostMatcher = bypassMatcher
        )
    }

    private fun buildBypassHostMatcher(ctx: Context): (String) -> Boolean {
        val bypassLan = TunnelConfigPrefs.isBypassLanEnabled(ctx)
        val hostFilterEnabled = TunnelConfigPrefs.isHostFilterEnabled(ctx)
        val profile = if (hostFilterEnabled) TunnelConfigPrefs.getActiveHostProfile(ctx) else null
        val rules = profile?.entries
            ?.map { it.toString().trim().lowercase() }
            ?.filter { it.isNotEmpty() && !it.startsWith("#") }
            ?.toSet()
            .orEmpty()
        val isBlacklist = profile?.mode == FilterMode.BLACKLIST

        return matcher@{ hostRaw ->
            val host = hostRaw.trim().lowercase().removePrefix("[").removeSuffix("]")
            if (bypassLan && isPrivateHostLiteral(host)) return@matcher true
            if (!hostFilterEnabled || rules.isEmpty()) return@matcher false
            val matched = rules.any { rule ->
                host == rule || host.endsWith(".$rule")
            }
            if (isBlacklist) matched else !matched
        }
    }

    private fun isPrivateHostLiteral(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".local")) return true
        val m = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""").matchEntire(host) ?: return false
        val a = m.groupValues[1].toIntOrNull() ?: return false
        val b = m.groupValues[2].toIntOrNull() ?: return false
        return a == 127 || a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }

    private fun bindProtocolPills() {
        binding.pillOpenVpnTcp.setOnClickListener { selectProtocol(DashboardProtocol.OPENVPN_TCP) }
        binding.pillOpenVpnUdp.setOnClickListener { selectProtocol(DashboardProtocol.OPENVPN_UDP) }
        binding.pillSoftEtherTcp.setOnClickListener { selectProtocol(DashboardProtocol.SOFTETHER_TCP) }
        binding.pillSoftEtherUdp.setOnClickListener { selectProtocol(DashboardProtocol.SOFTETHER_UDP) }
        binding.pillSstp.setOnClickListener { selectProtocol(DashboardProtocol.MS_SSTP) }
        binding.pillL2tp.setOnClickListener {
            selectProtocol(DashboardProtocol.L2TP)
            if (EnginePrefs.isProxyModeEnabled(requireContext())) {
                Toast.makeText(requireContext(), "L2TP (Proxy Mode) dipilih — ketuk Start Proxy untuk menghubungkan", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val conn = selectedServer ?: return@setOnClickListener
            startActivity(Intent(requireContext(), L2TPConnectActivity::class.java).apply {
                putExtra(BaseProvider.PASS_DETAIL_VPN_CONNECTION, conn)
            })
        }
        ensureWireGuardPillAdded()
    }

    private fun ensureWireGuardPillAdded() {
        val parent = binding.pillL2tp.parent as? LinearLayout ?: return
        if (pillWireGuardView != null) return
        val tv = TextView(requireContext()).apply {
            text = "WireGuard"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 12f
            setPadding(30, 14, 30, 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = 12
            }
            setOnClickListener {
                selectProtocol(DashboardProtocol.WIREGUARD)
                showWireGuardListDialog()
            }
        }
        pillWireGuardView = tv
        parent.addView(tv)
        highlightSelectedProtocolPill()
    }

    private fun showWireGuardListDialog() {
        val ctx = requireContext()
        WireGuardMenuDialogs.showWireGuardHubDialog(ctx, viewLifecycleOwner.lifecycleScope) { picked ->
            // Konversi WireGuardServerEntry -> WgProfile agar cocok dengan selectedWgServer
            selectedWgServer = picked?.let { entry ->
                runCatching {
                    WgUriParser.parseAuto(entry.rawConfig).apply {
                        if (name.isBlank()) name = entry.name
                        if (endpoint.isBlank()) endpoint = entry.endpoint
                    }
                }.getOrNull()
            }
            if (selectedWgServer != null && selectedProtocol == DashboardProtocol.WIREGUARD) {
                TunnelConfigPrefs.setSelectedProtocol(ctx, selectedProtocol.name)
            }
            renderSelectedServerCard()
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
            startTunnelBackedProxyMode(protocol)
            return
        }

        if (protocol == DashboardProtocol.WIREGUARD) {
            if (selectedWgServer == null) {
                showWireGuardListDialog()
                return
            }
        } else {
            val conn = selectedServer ?: return
            if (protocol == DashboardProtocol.L2TP &&
                EnginePrefs.getL2tpEngine(requireContext()) != L2tpEngineType.BUILTIN_IPSEC
            ) {
                startActivity(Intent(requireContext(), L2TPConnectActivity::class.java).apply {
                    putExtra(BaseProvider.PASS_DETAIL_VPN_CONNECTION, conn)
                })
                return
            }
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
            startTunnelBackedProxyMode(protocol)
            return
        }

        if (protocol == DashboardProtocol.WIREGUARD) {
            val wg = selectedWgServer ?: return
            isConnecting = true
            userWantsConnected = true
            lastConnectedProtocol = protocol
            statusDetailMessage = "Menghubungkan WireGuard..."
            stopRealtimePing()
            refreshHeroState()
            AltTunnelStateHub.markStarting(
                engineLabel = "WireGuard (Pure Kotlin)",
                serverHost = wg.endpoint,
                serverIp = wg.endpoint
            )
            val tunnel = VpnEngineRouter.buildWireGuardTunnel(wg, object : VpnLogger {
                override fun log(level: Char, msg: String) {
                    if (level == 'E' || level == 'W') AppLogger.error("WireGuard", msg) else AppLogger.info("WireGuard", msg)
                }
            }, SocketProtector.NONE)
            startAltTunnelViaService("WireGuard (Pure Kotlin)", wg.name, wg.endpoint, tunnel)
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
                DashboardProtocol.L2TP -> startL2tpBuiltinConnection(conn)
                DashboardProtocol.WIREGUARD -> Unit
            }
        }
    }

    private fun startOpenVpnConnection(
        conn: VPNGateConnection,
        useUdp: Boolean,
        rules: com.vpngater.app.models.ResolvedTunnelRules
    ) {
        val ctx = requireContext()
        // Hormati pilihan engine OpenVPN di Pengaturan (ICS Native vs Pure Kotlin)
        if (VpnEngineRouter.activeOpenVpnChoice(ctx) == OpenVpnEngineType.ALT_PURE_KOTLIN) {
            val proto = if (useUdp) DashboardProtocol.OPENVPN_UDP else DashboardProtocol.OPENVPN_TCP
            val altCfg = buildAltConfigForProxy(ctx.applicationContext, conn, proto)
            val label = "OpenVPN Alt (${if (useUdp) "UDP" else "TCP"})"
            statusDetailMessage = "Memulai $label..."
            dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, useUdp)
            dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn")
            AppLogger.info("OpenVPN-Alt", "Menghubungkan (${if (useUdp) "UDP" else "TCP"}) ke ${altCfg.host}:${altCfg.port}")
            val tunnel = VpnEngineRouter.buildAltOpenVpnTunnel(altCfg, object : VpnLogger {
                override fun log(level: Char, msg: String) {
                    if (level == 'E' || level == 'W') AppLogger.error("OpenVPN-Alt", msg) else AppLogger.info("OpenVPN-Alt", msg)
                }
            }, SocketProtector.NONE)
            startAltTunnelViaService(label, conn.calculateHostName, conn.ip.orEmpty(), tunnel)
            return
        }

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
        val ctx = requireContext()
        // Hormati pilihan engine MS-SSTP di Pengaturan (kittoku.osc vs Pure Kotlin)
        if (VpnEngineRouter.activeSstpChoice(ctx) == SstpEngineType.ALT_PURE_KOTLIN) {
            val altCfg = buildAltConfigForProxy(ctx.applicationContext, conn, DashboardProtocol.MS_SSTP)
            val label = "MS-SSTP Alt (Pure Kotlin)"
            statusDetailMessage = "Memulai $label..."
            dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "sstp")
            AppLogger.info("MS-SSTP-Alt", "Menghubungkan ke ${altCfg.host}:${altCfg.port}")
            val tunnel = VpnEngineRouter.buildSstpTunnel(altCfg, object : VpnLogger {
                override fun log(level: Char, msg: String) {
                    if (level == 'E' || level == 'W') AppLogger.error("MS-SSTP-Alt", msg) else AppLogger.info("MS-SSTP-Alt", msg)
                }
            }, SocketProtector.NONE)
            startAltTunnelViaService(label, conn.calculateHostName, conn.ip.orEmpty(), tunnel)
            return
        }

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

    private fun startL2tpBuiltinConnection(conn: VPNGateConnection) {
        val ctx = requireContext()
        val altCfg = buildAltConfigForProxy(ctx.applicationContext, conn, DashboardProtocol.L2TP)
        val label = "L2TP/IPsec (Built-in)"
        statusDetailMessage = "Memulai $label..."
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "l2tp")
        AppLogger.info("L2TP", "Menghubungkan ke ${altCfg.host}")
        val tunnel = VpnEngineRouter.buildL2tpTunnel(altCfg, object : VpnLogger {
            override fun log(level: Char, msg: String) {
                if (level == 'E' || level == 'W') AppLogger.error("L2TP", msg) else AppLogger.info("L2TP", msg)
            }
        }, SocketProtector.NONE)
        startAltTunnelViaService(label, conn.calculateHostName, conn.ip.orEmpty(), tunnel)
    }

    private fun startAltTunnelViaService(
        engineLabel: String,
        serverHost: String,
        serverIp: String,
        tunnel: IpTunnel
    ) {
        val tracked = AltTunnelStateHub.wrap(
            engineLabel = engineLabel,
            serverHost = serverHost,
            serverIp = serverIp,
            tunnel = tunnel
        )
        runCatching {
            val svcClass = Class.forName("com.vpngater.app.engine.AltTunnelVpnService")
            val startMethod = svcClass.methods.firstOrNull { m ->
                m.name == "start" && m.parameterTypes.size >= 2
            }
            if (startMethod != null) {
                when (startMethod.parameterTypes.size) {
                    2 -> startMethod.invoke(null, requireContext().applicationContext, tracked)
                    3 -> startMethod.invoke(null, requireContext().applicationContext, engineLabel, tracked)
                    else -> startMethod.invoke(null, requireContext().applicationContext, tracked)
                }
            } else {
                AppLogger.error("AltTunnel", "Method start() pada AltTunnelVpnService tidak ditemukan")
                resetConnectingState("Service $engineLabel tidak tersedia")
            }
        }.onFailure { e ->
            AppLogger.error("AltTunnel", "Gagal menjalankan $engineLabel: ${e.message}")
            resetConnectingState("Gagal memulai $engineLabel: ${e.message}")
        }
    }

    private fun resetConnectingState(toastMessage: String? = null) {
        connectTimeoutJob?.cancel()
        if (isTunnelFullyConnected()) {
            refreshHeroState()
            return
        }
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
        isProxyRunning = false
        proxyEndpointLabel = ""
        statusDetailMessage = "Memutuskan koneksi..."
        cancelMonitorNotification()
        refreshHeroState()

        ProxyTunnelRuntime.stop(notifyListener = false)
        disconnectSystemVpnsOnly()

        Handler(Looper.getMainLooper()).postDelayed({
            if (isAdded && _binding != null) {
                statusDetailMessage = "Siap terhubung"
                refreshHeroState()
            }
        }, 600)
    }

    private fun disconnectSystemVpnsOnly() {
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
        try {
            AltTunnelStateHub.markDisconnected()
            val svcClass = Class.forName("com.vpngater.app.engine.AltTunnelVpnService")
            val stopMethod = svcClass.methods.firstOrNull { it.name == "stop" && it.parameterTypes.size == 1 }
            stopMethod?.invoke(null, requireContext())
        } catch (_: Exception) {
        }
    }

    override fun setConnectedVPN(uuid: String?) = Unit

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
                        val useUdp = dataUtil.getBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, false)
                        statusDetailMessage = "Terhubung melalui ${if (useUdp) "OpenVPN UDP" else "OpenVPN TCP"}"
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
        val altConnected = AltTunnelStateHub.currentSnapshot.isConnected
        return sysVpn || isSoftEtherConnected || altConnected || ProxyTunnelRuntime.isActive()
    }

    private fun refreshHeroState() {
        val b = _binding ?: return
        val proxyMode = EnginePrefs.isProxyModeEnabled(requireContext())
        isProxyRunning = ProxyTunnelRuntime.isActive()
        val proxyConnecting = ProxyTunnelRuntime.isConnecting()
        if (isProxyRunning) {
            proxyEndpointLabel = ProxyTunnelRuntime.activeEndpoint
        }

        val sysVpn = isSystemVpnActive()
        val ovpnRawActive = try { VpnStatus.isVPNActive() } catch (_: Exception) { false }
        val sstpRawActive = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
        val altSnap = AltTunnelStateHub.currentSnapshot

        isOpenVpnConnected = ovpnRawActive && sysVpn
        isSstpConnected = sstpRawActive && sysVpn

        val connected = isProxyRunning || sysVpn || isSoftEtherConnected || altSnap.isConnected
        val awaitingTunnel = !connected && (isConnecting || proxyConnecting || ovpnRawActive || sstpRawActive || altSnap.isConnecting || reconnectJob?.isActive == true)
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
                    "${ProxyTunnelRuntime.activeProtocolLabel} → SOCKS5/HTTP $proxyEndpointLabel (Tanpa VPN)"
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
                b.txtDashboardStatus.text = when {
                    reconnectAttempt > 0 -> "Status: Reconnecting..."
                    proxyConnecting || proxyMode -> "Status: Connecting Proxy..."
                    else -> "Status: Connecting..."
                }
                b.txtDashboardStatus.setTextColor(Color.parseColor("#FBBF24"))
                b.txtDashboardStatusDetail.text = when {
                    proxyConnecting -> ProxyTunnelRuntime.statusDetail
                    statusDetailMessage == "Siap terhubung" ->
                        if (proxyMode) "Menghubungkan ${selectedProtocol.label} untuk Proxy..." else "Menunggu tunnel VPN terbentuk..."
                    else -> statusDetailMessage
                }
                b.txtDashboardStatusDetail.setTextColor(Color.parseColor("#FCD34D"))
                b.heroRingOuter.setBackgroundResource(R.drawable.bg_hero_ring_connecting)
                b.txtHeroAction.text = "CANCEL"
                updateMonitorNotification(
                    if (reconnectAttempt > 0) "VPNGATEr • Reconnecting..." else if (proxyMode) "VPNGATEr • Proxy Connecting..." else "VPNGATEr • Connecting...",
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
                    "Mode Proxy siap (${selectedProtocol.label}) • Port ${EnginePrefs.getProxyPort(requireContext())}"
                } else {
                    statusDetailMessage
                }
                b.txtDashboardStatusDetail.setTextColor(Color.parseColor("#94A3B8"))
                b.heroRingOuter.setBackgroundResource(R.drawable.bg_hero_ring)
                b.txtHeroAction.text = if (proxyMode) "START PROXY" else "TAP TO CONNECT"
                if (userWantsConnected) {
                    if (isAutoReconnectEnabled(requireContext())) {
                        scheduleAutoReconnect(if (proxyMode) "Proxy tunnel terputus" else "Koneksi VPN terputus")
                    } else {
                        userWantsConnected = false
                    }
                }
                startRealtimePing()
            }
        }
        b.txtHeroSub.text = if (proxyMode || isProxyRunning) {
            val activeLbl = if (isProxyRunning && ProxyTunnelRuntime.activeProtocolLabel.isNotBlank()) {
                ProxyTunnelRuntime.activeProtocolLabel
            } else {
                selectedProtocol.label
            }
            "Proxy Mode • $activeLbl"
        } else {
            selectedProtocol.label
        }
    }
}