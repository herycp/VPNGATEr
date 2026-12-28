package com.vpngater.app.fragment

import android.Manifest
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
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.util.Log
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
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.vpngater.app.App
import com.vpngater.app.BuildConfig
import com.vpngater.app.R
import com.vpngater.app.activities.DetailActivity
import com.vpngater.app.activities.L2TPConnectActivity
import com.vpngater.app.activities.MainActivity
import com.vpngater.app.databinding.FragmentHomeBinding
import com.vpngater.app.dialog.ServerListBottomSheetDialog
import com.vpngater.app.dialog.TunnelFeatureDialogs
import com.vpngater.app.dialog.VpnProtocolSelectionDialog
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
import de.blinkt.openvpn.VpnProfile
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import vn.unlimit.softether.SoftEtherVpnService
import vn.unlimit.softether.model.ConnectionConfig
import java.io.ByteArrayInputStream
import java.io.InputStreamReader

/**
 * Dashboard modern (HomeFragment) sesuai referensi Gambar 1:
 * - Daftar server VPN Gate disembunyikan dan dipicu lewat tombol ORANYE.
 * - Tombol hero roket TAP TO CONNECT terhubung langsung ke OpenVPN / SoftEther / MS-SSTP / L2TP.
 * - Panel lengkap Tunneling Rules: Bypass LAN, Private Network Routing, App Filter Profiles,
 *   IP/Host Filter Profiles, Cloudflare Routing, Client DNS, DoH Only + Pilihan Server DoH,
 *   IPv4 Only Routing, IPv6 Only Routing, dan Custom MTU.
 */
class HomeFragment : Fragment(), VpnStatus.StateListener {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private lateinit var dataUtil: DataUtil
    private lateinit var prefs: SharedPreferences
    private lateinit var excludeAppsManager: ExcludeAppsManager

    private var selectedServer: VPNGateConnection? = null
    private var selectedProtocol: DashboardProtocol = DashboardProtocol.OPENVPN_TCP
    private var openVpnService: IOpenVPNServiceInternal? = null
    private var pendingVpnProfile: VpnProfile? = null
    private var pendingConnectProtocol: DashboardProtocol? = null

    private var isUpdatingUi = false
    private var isConnecting = false
    private var isOpenVpnConnected = false
    private var isSoftEtherConnected = false
    private var isSstpConnected = false

    private var appProfilesCache: List<AppFilterProfile> = emptyList()
    private var hostProfilesCache: List<HostFilterProfile> = emptyList()
    private var activeFilterKeyword: String = ""

    enum class DashboardProtocol(val label: String) {
        OPENVPN_TCP("OpenVPN TCP"),
        OPENVPN_UDP("OpenVPN UDP"),
        SOFTETHER_TCP("SoftEther TCP"),
        SOFTETHER_UDP("SoftEther UDP"),
        MS_SSTP("MS-SSTP"),
        L2TP("L2TP")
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
                isConnecting = false
                refreshHeroState()
                Toast.makeText(requireContext(), "Izin VPN ditolak oleh pengguna", Toast.LENGTH_SHORT).show()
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
            when (state) {
                SoftEtherVpnService.STATE_CONNECTING,
                SoftEtherVpnService.STATE_TLS_HANDSHAKE,
                SoftEtherVpnService.STATE_PROTOCOL_HANDSHAKE,
                SoftEtherVpnService.STATE_AUTHENTICATING,
                SoftEtherVpnService.STATE_SESSION_SETUP -> {
                    isConnecting = true
                    isSoftEtherConnected = false
                    refreshHeroState()
                }
                SoftEtherVpnService.STATE_CONNECTED -> {
                    isConnecting = false
                    isSoftEtherConnected = true
                    refreshHeroState()
                }
                SoftEtherVpnService.STATE_DISCONNECTED,
                SoftEtherVpnService.STATE_ERROR -> {
                    isConnecting = false
                    isSoftEtherConnected = false
                    refreshHeroState()
                }
            }
        }
    }

    private val sstpPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!isAdded || _binding == null) return@OnSharedPreferenceChangeListener
        if (key == OscPrefKey.ROOT_STATE.toString() || key == OscPrefKey.HOME_CONNECTED_IP.toString()) {
            isSstpConnected = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
            if (isSstpConnected) isConnecting = false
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

        selectedProtocol = DashboardProtocol.entries.firstOrNull {
            it.name == TunnelConfigPrefs.getSelectedProtocol(requireContext())
        } ?: DashboardProtocol.OPENVPN_TCP

        bindHeaderAndHeroActions()
        bindProtocolPills()
        bindTunnelingControls()
        observeServerListFromActivity()

        resolveInitialSelectedServer()
        syncAllRuleControlsFromPrefs()
        refreshHeroState()
    }

    override fun onResume() {
        super.onResume()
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

        // Segarkan dropdown profil karena pengguna mungkin baru menambah profil di tab Settings.
        syncAllRuleControlsFromPrefs()
        refreshHeroState()
    }

    override fun onPause() {
        super.onPause()
        VpnStatus.removeStateListener(this)
        SoftEtherVpnService.removeStateListener(softEtherStateListener)
        prefs.unregisterOnSharedPreferenceChangeListener(sstpPrefListener)
        try {
            requireContext().unbindService(openVpnConn)
        } catch (_: Exception) {
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    // =========================================================================
    // KOMPATIBILITAS METHOD DENGAN MainActivity (SEARCH / SORT / FILTER)
    // =========================================================================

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

    // =========================================================================
    // OBSERVASI & PEMILIHAN SERVER
    // =========================================================================

    private fun observeServerListFromActivity() {
        val main = activity as? MainActivity ?: return
        main.connectionListViewModel?.vpnGateConnectionList?.observe(viewLifecycleOwner) { list ->
            val count = list?.size() ?: 0
            binding.txtOrangeTriggerLabel.text = if (count > 0) "Servers ($count)" else "Servers"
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
        binding.txtOrangeTriggerLabel.text = if (servers.isNotEmpty()) "Servers (${servers.size})" else "Servers"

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
                    renderSelectedServerCard()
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

    private fun autoSelectSupportedProtocol(conn: VPNGateConnection) {
        val hasOpenVpnTcp = conn.tcpPort > 0 || conn.openVpnConfigData != null
        val hasOpenVpnUdp = conn.udpPort > 0
        selectedProtocol = when {
            selectedProtocol == DashboardProtocol.OPENVPN_TCP && hasOpenVpnTcp -> selectedProtocol
            selectedProtocol == DashboardProtocol.OPENVPN_UDP && hasOpenVpnUdp -> selectedProtocol
            selectedProtocol == DashboardProtocol.SOFTETHER_TCP -> selectedProtocol
            selectedProtocol == DashboardProtocol.SOFTETHER_UDP -> selectedProtocol
            selectedProtocol == DashboardProtocol.MS_SSTP -> selectedProtocol
            hasOpenVpnTcp -> DashboardProtocol.OPENVPN_TCP
            hasOpenVpnUdp -> DashboardProtocol.OPENVPN_UDP
            else -> DashboardProtocol.SOFTETHER_TCP
        }
        TunnelConfigPrefs.setSelectedProtocol(requireContext(), selectedProtocol.name)
    }

    private fun renderSelectedServerCard() {
        val b = _binding ?: return
        val conn = selectedServer
        if (conn == null) {
            b.txtCardFlag.text = "🌐"
            b.txtCardHostname.text = "Pilih Server VPN Gate"
            b.txtCardPing.text = "Ping: -- ms"
            b.txtCardIpSpeed.text = "🌐 --   •   ⚡ Speed: --"
            b.txtCardLocation.text = "📍 Ketuk tombol oranye Servers di atas"
            b.txtCardOperator.text = "📶 Belum ada server aktif"
            b.txtHeroSub.text = selectedProtocol.label
            return
        }

        val pingVal = ServerListBottomSheetDialog.parsePositivePing(conn.pingAsString)
        b.pingSparkline.updateFromPingMs(if (pingVal == 99999) 45 else pingVal)
        b.txtCardPing.text = "Ping: ${conn.pingAsString}"
        b.txtCardFlag.text = ServerListBottomSheetDialog.countryToFlag(conn.countryShort)
        b.txtCardHostname.text = conn.calculateHostName
        b.txtCardIpSpeed.text = "🌐 ${conn.ip.orEmpty()}   •   ⚡ Speed: ${conn.calculateSpeed}"
        b.txtCardLocation.text = "📍 ${conn.countryLong.orEmpty()} • ${conn.countryShort.orEmpty()}"
        b.txtCardOperator.text = "📶 ${conn.operator.orEmpty().ifBlank { "Volunteer Node" }}"
        b.txtHeroSub.text = selectedProtocol.label

        val hasOvpn = conn.openVpnConfigData != null || conn.tcpPort > 0 || conn.udpPort > 0
        b.pillOpenVpn.alpha = if (hasOvpn) 1f else 0.4f
        b.pillSoftEther.alpha = 1f
        b.pillSstp.alpha = 1f
        b.pillL2tp.alpha = if (conn.isL2TPSupport() && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) 1f else 0.35f

        highlightSelectedProtocolPill()
    }

    private fun highlightSelectedProtocolPill() {
        val b = _binding ?: return
        val selectedStroke = 0xFFFFFFFF.toInt()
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

        stylePill(
            b.pillOpenVpn,
            selectedProtocol == DashboardProtocol.OPENVPN_TCP || selectedProtocol == DashboardProtocol.OPENVPN_UDP,
            "#38BDF8"
        )
        stylePill(
            b.pillSoftEther,
            selectedProtocol == DashboardProtocol.SOFTETHER_TCP || selectedProtocol == DashboardProtocol.SOFTETHER_UDP,
            "#A78BFA"
        )
        stylePill(b.pillSstp, selectedProtocol == DashboardProtocol.MS_SSTP, "#34D399")
        stylePill(b.pillL2tp, selectedProtocol == DashboardProtocol.L2TP, "#FB923C")
    }

    // =========================================================================
    // AKSI HEADER, HERO ROCKET & PROTOKOL
    // =========================================================================

    private fun bindHeaderAndHeroActions() {
        binding.btnOrangeServerTrigger.setOnClickListener { openServerListSheet() }
        binding.btnCardSwapServer.setOnClickListener { openServerListSheet() }
        binding.cardSelectedServer.setOnClickListener { openServerListSheet() }

        binding.btnQuickMenu.setOnClickListener { anchor ->
            val popup = PopupMenu(requireContext(), anchor)
            popup.menu.add(0, 1, 0, "Buka Detail Server")
            popup.menu.add(0, 2, 1, "Refresh Daftar Server")
            popup.menu.add(0, 3, 2, "Log Aplikasi (Diagnostik)")
            popup.menu.add(0, 4, 3, "Pengaturan Lengkap")
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> openDetailForSelectedServer()
                    2 -> (activity as? MainActivity)?.callDataServer()
                    3 -> openLogFragmentDirectly()
                    4 -> requireActivity().findViewById<BottomNavigationView>(R.id.bottom_nav)?.selectedItemId = R.id.nav_setting
                }
                true
            }
            popup.show()
        }

        binding.heroRingOuter.setOnClickListener {
            if (isAnyVpnActive() || isConnecting) {
                disconnectAllVpns()
            } else {
                val conn = selectedServer
                if (conn == null) {
                    Toast.makeText(requireContext(), "Pilih server terlebih dahulu melalui tombol oranye Servers", Toast.LENGTH_SHORT).show()
                    openServerListSheet()
                    return@setOnClickListener
                }
                prepareAndConnect(selectedProtocol)
            }
        }

        binding.cardShowMaps.setOnClickListener { navigateToStatusMaps() }
        binding.btnShowMaps.setOnClickListener { navigateToStatusMaps() }
    }

    private fun bindProtocolPills() {
        binding.pillOpenVpn.setOnClickListener {
            val conn = selectedServer ?: return@setOnClickListener
            val hasUdp = conn.udpPort > 0
            val next = if (selectedProtocol == DashboardProtocol.OPENVPN_TCP && hasUdp) {
                DashboardProtocol.OPENVPN_UDP
            } else {
                DashboardProtocol.OPENVPN_TCP
            }
            selectedProtocol = next
            TunnelConfigPrefs.setSelectedProtocol(requireContext(), next.name)
            renderSelectedServerCard()
            Toast.makeText(requireContext(), "Protokol: ${next.label}", Toast.LENGTH_SHORT).show()
        }

        binding.pillSoftEther.setOnClickListener {
            val next = if (selectedProtocol == DashboardProtocol.SOFTETHER_TCP) {
                DashboardProtocol.SOFTETHER_UDP
            } else {
                DashboardProtocol.SOFTETHER_TCP
            }
            selectedProtocol = next
            TunnelConfigPrefs.setSelectedProtocol(requireContext(), next.name)
            renderSelectedServerCard()
            Toast.makeText(requireContext(), "Protokol: ${next.label}", Toast.LENGTH_SHORT).show()
        }

        binding.pillSstp.setOnClickListener {
            selectedProtocol = DashboardProtocol.MS_SSTP
            TunnelConfigPrefs.setSelectedProtocol(requireContext(), selectedProtocol.name)
            renderSelectedServerCard()
            Toast.makeText(requireContext(), "Protokol: MS-SSTP", Toast.LENGTH_SHORT).show()
        }

        binding.pillL2tp.setOnClickListener {
            val conn = selectedServer ?: return@setOnClickListener
            if (!conn.isL2TPSupport() || Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Toast.makeText(requireContext(), "L2TP tidak tersedia di server / versi Android ini", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            selectedProtocol = DashboardProtocol.L2TP
            TunnelConfigPrefs.setSelectedProtocol(requireContext(), selectedProtocol.name)
            renderSelectedServerCard()
            val intent = Intent(requireContext(), L2TPConnectActivity::class.java).apply {
                putExtra(BaseProvider.PASS_DETAIL_VPN_CONNECTION, conn)
            }
            startActivity(intent)
        }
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

    private fun navigateToStatusMaps() {
        val bottomNav = requireActivity().findViewById<BottomNavigationView>(R.id.bottom_nav)
        if (bottomNav != null) {
            bottomNav.selectedItemId = R.id.nav_status
        }
    }

    private fun openLogFragmentDirectly() {
        try {
            val tx = parentFragmentManager.beginTransaction()
            val tag = LogFragment::class.java.name
            val existing = parentFragmentManager.findFragmentByTag(tag) ?: LogFragment()
            if (!existing.isAdded) {
                tx.add(R.id.frame_content, existing, tag)
            }
            tx.hide(this).show(existing).addToBackStack("log_from_dashboard").commit()
        } catch (e: Exception) {
            AppLogger.error("UI", "Gagal membuka tab Log: ${e.message}")
        }
    }

    // =========================================================================
    // KONTROL TUNNELING RULES & DROPDOWN PROFIL
    // =========================================================================

    private fun bindTunnelingControls() {
        // Bypass LAN
        binding.swBypassLan.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setBypassLanEnabled(requireContext(), isChecked)
            if (isChecked && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                Toast.makeText(
                    requireContext(),
                    "Android < 13: menggunakan fallback rute subnet otomatis",
                    Toast.LENGTH_SHORT
                ).show()
            }
            AppLogger.info("Rules", "Bypass LAN: $isChecked")
        }
        binding.btnInfoBypassLan.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "Local Network Routing (Bypass LAN)",
                "Secara default semua trafik diarahkan ke server VPN. Aktifkan fitur ini agar Anda tetap bisa mengakses jaringan lokal langsung tanpa VPN.\n\nSubnet yang diabaikan:\n• 10.0.0.0/8\n• 172.16.0.0/12\n• 192.168.0.0/16\n\nAPI native excludeRoute hanya mendukung Android 13+; di Android lebih lama aplikasi memakai fallback rute subnet otomatis pada OpenVPN/SoftEther."
            )
        }

        // Private Network Routing
        binding.swPrivateRouting.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setPrivateRoutingEnabled(requireContext(), isChecked)
            AppLogger.info("Rules", "Private Network Routing: $isChecked")
        }
        binding.btnEditPrivateSubnets.setOnClickListener {
            TunnelFeatureDialogs.showPrivateSubnetsDialog(requireContext()) { updated ->
                binding.txtPrivateSubnetSummary.text = "${updated.size} subnet terkonfigurasi"
                AppLogger.info("Rules", "Subnet private diperbarui (${updated.size})")
            }
        }
        binding.btnInfoPrivateRouting.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "Private Network Routing",
                "Saat aktif, HANYA subnet yang ada di daftar yang menggunakan koneksi VPN; trafik lain tetap memakai jaringan langsung.\n\nDefault: 10.0.0.0/8; 172.16.0.0/12; 192.168.0.0/16. Tekan ikon ✎ untuk menambah subnet kustom."
            )
        }

        // App Filter Profile
        binding.swAppFilter.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setAppFilterEnabled(requireContext(), isChecked)
            binding.spinnerAppFilterProfile.alpha = if (isChecked) 1f else 0.5f
            AppLogger.info("Rules", "App Filter: $isChecked")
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
                "Pilih profil yang sudah Anda buat di tab Settings lewat dropdown:\n\n• Blacklist Mode: aplikasi yang ditandai TIDAK memakai VPN (bypass langsung).\n• Whitelist Mode: HANYA aplikasi yang ditandai yang memakai VPN.\n\nTekan ikon ✎ untuk langsung mengedit aplikasi atau menambah package name ID manual."
            )
        }

        // IP / Host Filter Profile
        binding.swHostFilter.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setHostFilterEnabled(requireContext(), isChecked)
            binding.spinnerHostFilterProfile.alpha = if (isChecked) 1f else 0.5f
            AppLogger.info("Rules", "IP/Host Filter: $isChecked")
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
                "Sama seperti App Filtering, namun menyaring berdasarkan alamat IPv4, blok CIDR, IPv6, atau nama domain (di-resolve otomatis via DoH saat koneksi dimulai).\n\n• Blacklist Mode: host/IP yang ditandai bypass VPN.\n• Whitelist Mode: HANYA host/IP yang ditandai melewati VPN."
            )
        }

        // Cloudflare Routing
        binding.swCloudflareRouting.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setCloudflareRoutingEnabled(requireContext(), isChecked)
            AppLogger.info("Rules", "Cloudflare Routing: $isChecked")
        }
        binding.btnInfoCloudflare.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "Cloudflare Routing",
                "Saat diaktifkan, aplikasi mengarahkan resolusi DNS melalui Cloudflare (1.1.1.1 / DoH Cloudflare) sesuai lokasi server pilihan.\n\nCatatan teknis: pada server relawan VPN Gate standar, penggantian egress IP keluar menjadi IP Cloudflare penuh memerlukan endpoint proxy Cloudflare WARP/MASQUE tambahan di luar tunnel relawan."
            )
        }

        // Client DNS
        binding.swClientDns.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setClientDnsEnabled(requireContext(), isChecked)
            AppLogger.info("Rules", "Client DNS: $isChecked")
        }
        binding.btnInfoClientDns.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "Client DNS (DoH Secured)",
                "Secara default, permintaan DNS dikirim ke server VPN. Saat fitur ini aktif, klien secara aktif melakukan resolusi DNS aman menggunakan DoH (DNS over HTTPS) pilihan Anda sehingga memberi opsi resolusi berbeda sesuai lokasi geografis."
            )
        }

        // DoH Only + DoH Provider Picker
        binding.swDohOnly.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setDohOnlyEnabled(requireContext(), isChecked)
            AppLogger.info("Rules", "DNS over HTTPS Only: $isChecked")
        }
        binding.btnPickDohServer.setOnClickListener {
            TunnelFeatureDialogs.showDohProviderDialog(requireContext(), viewLifecycleOwner.lifecycleScope) { picked ->
                binding.txtSelectedDohLabel.text = "Server: ${picked.name}"
                AppLogger.info("DoH", "Server DoH diubah ke ${picked.name}")
            }
        }
        binding.txtSelectedDohLabel.setOnClickListener {
            binding.btnPickDohServer.performClick()
        }
        binding.btnInfoDohOnly.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "DNS over HTTPS Only",
                "Saat aktif, hanya permintaan resolusi DNS (server DoH pilihan) yang diarahkan melalui tunnel VPN; koneksi lain tetap langsung memakai jaringan normal Anda. Ketuk ikon 🔑 untuk memilih penyedia DoH (Cloudflare, Google, Quad9, AdGuard, Control D, atau Custom URL)."
            )
        }

        // IPv4 Only & IPv6 Only (Mutually Exclusive)
        binding.swIpv4Only.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            isUpdatingUi = true
            if (isChecked) {
                binding.swIpv6Only.isChecked = false
                TunnelConfigPrefs.setIpRoutingMode(requireContext(), IpRoutingMode.IPV4_ONLY)
                AppLogger.info("Rules", "Mode Routing: IPv4 Only")
            } else if (!binding.swIpv6Only.isChecked) {
                TunnelConfigPrefs.setIpRoutingMode(requireContext(), IpRoutingMode.DUAL_STACK)
                AppLogger.info("Rules", "Mode Routing: Dual Stack (IPv4 + IPv6)")
            }
            isUpdatingUi = false
        }
        binding.btnInfoIpv4Only.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "IPv4 Only Routing",
                "Seluruh routing IPv6 dihapus. Sangat disarankan apabila server VPN Gate memiliki dual-stack IPv6/IPv4 yang bermasalah sehingga koneksi menjadi lebih stabil."
            )
        }

        binding.swIpv6Only.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            isUpdatingUi = true
            if (isChecked) {
                binding.swIpv4Only.isChecked = false
                TunnelConfigPrefs.setIpRoutingMode(requireContext(), IpRoutingMode.IPV6_ONLY)
                AppLogger.info("Rules", "Mode Routing: IPv6 Only")
                Toast.makeText(
                    requireContext(),
                    "IPv6 Only aktif — pastikan server VPN pilihan mendukung IPv6 native",
                    Toast.LENGTH_LONG
                ).show()
            } else if (!binding.swIpv4Only.isChecked) {
                TunnelConfigPrefs.setIpRoutingMode(requireContext(), IpRoutingMode.DUAL_STACK)
                AppLogger.info("Rules", "Mode Routing: Dual Stack (IPv4 + IPv6)")
            }
            isUpdatingUi = false
        }
        binding.btnInfoIpv6Only.setOnClickListener {
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "IPv6 Only Routing",
                "Menghapus rute default IPv4 dan hanya meneruskan rute IPv6 melalui VPN. Catatan: sebagian besar server relawan VPN Gate berbasis IPv4-only; bila koneksi tidak bisa membuka situs, kembalikan ke IPv4 Only atau Dual Stack."
            )
        }

        // Custom MTU
        binding.swCustomMtu.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            TunnelConfigPrefs.setCustomMtuEnabled(requireContext(), isChecked)
            updateMtuLabel()
            AppLogger.info("Rules", "Custom MTU: $isChecked (${TunnelConfigPrefs.getCustomMtuValue(requireContext())})")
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
            TunnelFeatureDialogs.showFeatureInfoDialog(
                requireContext(),
                "Maximum Transmission Unit (MTU)",
                "Secara default MTU bernilai sekitar 1500. Pada jaringan seluler 4G/5G tertentu, operator menetapkan MTU lebih rendah yang dapat memicu masalah koneksi. Gunakan nilai 1420, 1400, atau 1280 jika koneksi sering putus."
            )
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

        // Dropdown App Filter Profiles
        val appEnabled = TunnelConfigPrefs.isAppFilterEnabled(ctx)
        b.swAppFilter.isChecked = appEnabled
        b.spinnerAppFilterProfile.alpha = if (appEnabled) 1f else 0.5f
        appProfilesCache = TunnelConfigPrefs.getAppFilterProfiles(ctx)
        val appLabels = appProfilesCache.map { "${it.name} (${it.mode.displayLabel} • ${it.packages.size} app)" }
        val appAdapter = ArrayAdapter(ctx, R.layout.item_dark_spinner, appLabels).apply {
            setDropDownViewResource(R.layout.item_dark_spinner_dropdown)
        }
        b.spinnerAppFilterProfile.adapter = appAdapter
        val activeAppIdx = appProfilesCache.indexOfFirst { it.id == TunnelConfigPrefs.getActiveAppProfileId(ctx) }.coerceAtLeast(0)
        if (appProfilesCache.isNotEmpty()) {
            b.spinnerAppFilterProfile.setSelection(activeAppIdx, false)
            updateAppProfileBadge(appProfilesCache[activeAppIdx])
        }

        // Dropdown IP/Host Filter Profiles
        val hostEnabled = TunnelConfigPrefs.isHostFilterEnabled(ctx)
        b.swHostFilter.isChecked = hostEnabled
        b.spinnerHostFilterProfile.alpha = if (hostEnabled) 1f else 0.5f
        hostProfilesCache = TunnelConfigPrefs.getHostFilterProfiles(ctx)
        val hostLabels = hostProfilesCache.map { "${it.name} (${it.mode.displayLabel} • ${it.entries.size} item)" }
        val hostAdapter = ArrayAdapter(ctx, R.layout.item_dark_spinner, hostLabels).apply {
            setDropDownViewResource(R.layout.item_dark_spinner_dropdown)
        }
        b.spinnerHostFilterProfile.adapter = hostAdapter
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

    // =========================================================================
    // KONEKSI LANGSUNG DARI DASHBOARD (OPENVPN / SOFTETHER / MS-SSTP)
    // =========================================================================

    private fun prepareAndConnect(protocol: DashboardProtocol) {
        val conn = selectedServer ?: return
        pendingConnectProtocol = protocol

        if (protocol == DashboardProtocol.L2TP) {
            val intent = Intent(requireContext(), L2TPConnectActivity::class.java).apply {
                putExtra(BaseProvider.PASS_DETAIL_VPN_CONNECTION, conn)
            }
            startActivity(intent)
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
                Toast.makeText(requireContext(), "Perangkat tidak mendukung VpnService", Toast.LENGTH_SHORT).show()
            }
        } else {
            executeProtocolConnect(protocol)
        }
    }

    private fun executeProtocolConnect(protocol: DashboardProtocol) {
        val conn = selectedServer ?: return
        isConnecting = true
        dataUtil.lastVPNConnection = conn
        TunnelConfigPrefs.setSelectedServerHost(requireContext(), conn.calculateHostName)
        refreshHeroState()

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
            isConnecting = false
            refreshHeroState()
            Toast.makeText(requireContext(), "Profil OpenVPN tidak tersedia, coba SoftEther atau MS-SSTP", Toast.LENGTH_LONG).show()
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
            pendingVpnProfile = profile
            ProfileManager.setTemporaryProfile(requireContext().applicationContext, profile)
            dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, useUdp)
            dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn")
            VPNLaunchHelper.startOpenVpn(profile, requireContext().applicationContext, null, true)
            AppLogger.info("OpenVPN", "Menghubungkan (${if (useUdp) "UDP" else "TCP"}) ke ${conn.ip}")
        } catch (e: Exception) {
            isConnecting = false
            refreshHeroState()
            AppLogger.error("OpenVPN", "Gagal memulai OpenVPN: ${e.message}")
            Toast.makeText(requireContext(), "Gagal OpenVPN: ${e.message}", Toast.LENGTH_SHORT).show()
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
        val serverPort = when {
            conn.isUdpOnly -> effectiveSeUdp
            useTcp -> effectiveSeTcp
            else -> effectiveSeUdp
        }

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
        AppLogger.info("MS-SSTP", "Menghubungkan ke $targetHost:$sstpPort")
    }

    private fun disconnectAllVpns() {
        isConnecting = false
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
        Handler(Looper.getMainLooper()).postDelayed({ refreshHeroState() }, 400)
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
            when (level) {
                ConnectionStatus.LEVEL_CONNECTED -> {
                    isConnecting = false
                    isOpenVpnConnected = true
                }
                ConnectionStatus.LEVEL_CONNECTING_SERVER_REPLIED,
                ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET,
                ConnectionStatus.LEVEL_START -> {
                    isConnecting = true
                    isOpenVpnConnected = false
                }
                ConnectionStatus.LEVEL_NOTCONNECTED,
                ConnectionStatus.LEVEL_AUTH_FAILED -> {
                    isConnecting = false
                    isOpenVpnConnected = false
                }
                else -> Unit
            }
            refreshHeroState()
        }
    }

    override fun setConnectedVPN(uuid: String?) = Unit

    private fun isAnyVpnActive(): Boolean {
        isOpenVpnConnected = try { VpnStatus.isVPNActive() } catch (_: Exception) { false }
        isSstpConnected = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
        val systemVpn = try {
            val cm = requireContext().getSystemService(ConnectivityManager::class.java)
            val net = cm?.activeNetwork
            val caps = if (net != null) cm.getNetworkCapabilities(net) else null
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } catch (_: Exception) {
            false
        }
        return isOpenVpnConnected || isSoftEtherConnected || isSstpConnected || systemVpn
    }

    private fun refreshHeroState() {
        val b = _binding ?: return
        val active = isAnyVpnActive()

        val dotDrawable = (b.viewStatusDot.background as? GradientDrawable)
            ?: GradientDrawable().apply { shape = GradientDrawable.OVAL }

        when {
            active -> {
                dotDrawable.setColor(Color.parseColor("#34D399"))
                b.viewStatusDot.background = dotDrawable
                b.txtDashboardStatus.text = "Status: Connected"
                b.txtDashboardStatus.setTextColor(Color.parseColor("#34D399"))
                b.heroRingOuter.setBackgroundResource(R.drawable.bg_hero_ring_connected)
                b.txtHeroAction.text = "TAP TO DISCONNECT"
            }
            isConnecting -> {
                dotDrawable.setColor(Color.parseColor("#FBBF24"))
                b.viewStatusDot.background = dotDrawable
                b.txtDashboardStatus.text = "Status: Connecting..."
                b.txtDashboardStatus.setTextColor(Color.parseColor("#FBBF24"))
                b.heroRingOuter.setBackgroundResource(R.drawable.bg_hero_ring_connecting)
                b.txtHeroAction.text = "CANCEL"
            }
            else -> {
                dotDrawable.setColor(Color.parseColor("#F97316"))
                b.viewStatusDot.background = dotDrawable
                b.txtDashboardStatus.text = "Status: Disconnected"
                b.txtDashboardStatus.setTextColor(Color.parseColor("#E2E8F0"))
                b.heroRingOuter.setBackgroundResource(R.drawable.bg_hero_ring)
                b.txtHeroAction.text = "TAP TO CONNECT"
            }
        }
        b.txtHeroSub.text = selectedProtocol.label
    }
}