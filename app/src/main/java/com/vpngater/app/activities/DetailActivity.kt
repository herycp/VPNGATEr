package com.vpngater.app.activities

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.util.Log
import android.view.View
import android.widget.RelativeLayout
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.bumptech.glide.Glide
import com.vpngater.app.App
import com.vpngater.app.BuildConfig
import com.vpngater.app.R
import com.vpngater.app.databinding.ActivityDetailBinding
import com.vpngater.app.dialog.MessageDialog
import com.vpngater.app.dialog.VpnProtocolSelectionDialog
import com.vpngater.app.engine.AltEngineConfig
import com.vpngater.app.engine.AltTrafficSnapshot
import com.vpngater.app.engine.AltTunnelOptions
import com.vpngater.app.engine.AltTunnelPhase
import com.vpngater.app.engine.AltTunnelSnapshot
import com.vpngater.app.engine.AltTunnelStateHub
import com.vpngater.app.engine.AltTunnelVpnService
import com.vpngater.app.engine.EnginePrefs
import com.vpngater.app.engine.OpenVpnEngineType
import com.vpngater.app.engine.SstpEngineType
import com.vpngater.app.engine.TunnelWatchdogService
import com.vpngater.app.engine.VpnEngineRouter
import com.vpngater.app.models.IpRoutingMode
import com.vpngater.app.models.ResolvedTunnelRules
import com.vpngater.app.models.VPNGateConnection
import com.vpngater.app.provider.BaseProvider
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.DataUtil
import com.vpngater.app.utils.ExcludeAppsManager
import com.vpngater.app.utils.InsetUtils
import com.vpngater.app.utils.NotificationUtil
import com.vpngater.app.utils.TunnelConfigApplicator
import com.vpngater.app.utils.TunnelConfigPrefs
// Fix: tambahkan import VpnProfile dan ConfigParser yang sebelumnya hilang
import de.blinkt.openvpn.VpnProfile
import de.blinkt.openvpn.core.ConfigParser
import de.blinkt.openvpn.core.ConfigParser.ConfigParseError
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.IOpenVPNServiceInternal
import de.blinkt.openvpn.core.OpenVPNManagement
import de.blinkt.openvpn.core.OpenVPNService
import de.blinkt.openvpn.core.ProfileManager
import de.blinkt.openvpn.core.VPNLaunchHelper
import de.blinkt.openvpn.core.VpnStatus
import de.blinkt.openvpn.core.VpnStatus.ByteCountListener
import de.blinkt.openvpn.utils.TotalTraffic
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.service.SstpTrafficSnapshot
import kittoku.osc.service.SstpVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import vn.unlimit.softether.SoftEtherTrafficSnapshot
import vn.unlimit.softether.SoftEtherVpnService
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStreamReader

/**
 * Halaman detail server yang tersinkronisasi penuh dengan TunnelConfigApplicator
 * serta mendukung Dual Engine Router (OpenVPN Native/Alt, MS-SSTP kittoku/Alt)
 * dan TunnelWatchdogService (Background & Auto-Retry).
 */
class DetailActivity : AppCompatActivity(), View.OnClickListener, VpnStatus.StateListener,
    ByteCountListener {

    private val mConnection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            mVPNService = IOpenVPNServiceInternal.Stub.asInterface(service)
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            mVPNService = null
        }
    }

    private lateinit var dataUtil: DataUtil
    private lateinit var binding: ActivityDetailBinding
    private lateinit var excludeAppsManager: ExcludeAppsManager
    private lateinit var prefs: SharedPreferences
    private lateinit var listener: OnSharedPreferenceChangeListener
    private lateinit var vpnProfile: VpnProfile

    private var mVpnGateConnection: VPNGateConnection? = null
    private var isConnecting = false
    private var isAuthFailed = false
    private var isSSTPConnectOrDisconnecting = false
    private var isSSTPConnected = false
    private var isSoftEtherConnected = false
    @Volatile
    private var isSoftEtherConnecting = false
    private var lastDisconnectTime: Long = 0
    private val disconnectCooldownMS = 1000L
    private var pendingSoftEtherUseTcp: Boolean = true
    private var pendingOpenVpnUseUdp: Boolean = false
    private var pendingAltLauncherAction: (() -> Unit)? = null

    private val altTunnelStateListener = object : AltTunnelVpnService.Companion.StateListener {
        override fun onAltTunnelStateChanged(state: String, info: String) {
            val phase = when (state) {
                AltTunnelVpnService.STATE_CONNECTING -> AltTunnelPhase.CONNECTING
                AltTunnelVpnService.STATE_CONNECTED -> AltTunnelPhase.CONNECTED
                AltTunnelVpnService.STATE_ERROR -> AltTunnelPhase.ERROR
                AltTunnelVpnService.STATE_DISCONNECTED -> AltTunnelPhase.DISCONNECTED
                else -> return
            }
            AltTunnelStateHub.onServiceState(phase, info, AltTunnelVpnService.isRunning)
            runOnUiThread {
                when (phase) {
                    AltTunnelPhase.CONNECTING -> {
                        isConnecting = true
                        setButtonState(R.drawable.selector_apply_button, R.string.cancel)
                        binding.txtStatus.text = info
                    }
                    AltTunnelPhase.CONNECTED -> {
                        isConnecting = false
                        syncWatchdog(true)
                        val snap = AltTunnelStateHub.currentSnapshot
                        val label = snap.engineLabel.ifBlank { "VPN" }
                        setButtonState(R.drawable.selector_red_button, R.string.disconnect)
                        binding.txtStatus.text = if (snap.assignedIp.isNotBlank()) {
                            "Terhubung • $label (${snap.assignedIp})"
                        } else {
                            "Terhubung • $label ($info)"
                        }
                        binding.txtCheckIp.visibility = View.VISIBLE
                    }
                    AltTunnelPhase.ERROR -> {
                        isConnecting = false
                        syncWatchdog(false)
                        setButtonState(R.drawable.selector_primary_button, R.string.retry_connect)
                        binding.txtStatus.text = "Gagal: $info"
                        hideStatsAndCheckIp()
                    }
                    AltTunnelPhase.DISCONNECTED -> {
                        if (!isSoftEtherConnected && !isSSTPConnected && !checkStatus()) {
                            isConnecting = false
                            syncWatchdog(false)
                            setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
                            binding.txtStatus.setText(R.string.disconnected)
                            hideStatsAndCheckIp()
                        }
                    }
                    AltTunnelPhase.NEGOTIATED -> Unit
                }
            }
        }
    }

    private val altHubStateListener = object : AltTunnelStateHub.StateListener {
        override fun onAltHubStateChanged(snapshot: AltTunnelSnapshot) {
            if (!isAltForCurrentServer(snapshot)) return
            when (snapshot.phase) {
                AltTunnelPhase.CONNECTED -> {
                    isConnecting = false
                    setButtonState(R.drawable.selector_red_button, R.string.disconnect)
                    binding.txtStatus.text = if (snapshot.assignedIp.isNotBlank()) {
                        "Terhubung • ${snapshot.engineLabel} (${snapshot.assignedIp})"
                    } else {
                        "Terhubung • ${snapshot.engineLabel}"
                    }
                    binding.txtCheckIp.visibility = View.VISIBLE
                }
                AltTunnelPhase.CONNECTING, AltTunnelPhase.NEGOTIATED -> {
                    isConnecting = true
                    setButtonState(R.drawable.selector_apply_button, R.string.cancel)
                    binding.txtStatus.text = if (snapshot.phase == AltTunnelPhase.NEGOTIATED) {
                        "Membentuk interface tunnel ${snapshot.engineLabel}..."
                    } else {
                        "Menghubungkan ${snapshot.engineLabel}..."
                    }
                }
                AltTunnelPhase.ERROR -> {
                    isConnecting = false
                    setButtonState(R.drawable.selector_primary_button, R.string.retry_connect)
                    binding.txtStatus.text = "Gagal: ${snapshot.errorMessage.ifBlank { "koneksi terputus" }}"
                    hideStatsAndCheckIp()
                }
                AltTunnelPhase.DISCONNECTED -> {
                    if (!isSoftEtherConnected && !isSSTPConnected && !checkStatus()) {
                        isConnecting = false
                        setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
                        binding.txtStatus.setText(R.string.disconnected)
                        hideStatsAndCheckIp()
                    }
                }
            }
        }
    }

    private val altHubTrafficListener = object : AltTunnelStateHub.TrafficListener {
        override fun onAltHubTrafficUpdated(snapshot: AltTrafficSnapshot) {
            val cur = AltTunnelStateHub.currentSnapshot
            if (cur.isConnected && isAltForCurrentServer(cur)) {
                renderTraffic(snapshot.inBytes, snapshot.inBps, snapshot.outBytes, snapshot.outBps)
            }
        }
    }

    private fun isAltForCurrentServer(snapshot: AltTunnelSnapshot): Boolean {
        val conn = mVpnGateConnection ?: return false
        return (conn.ip.orEmpty().isNotBlank() && snapshot.serverIp == conn.ip) ||
            (conn.calculateHostName.isNotBlank() && snapshot.serverHost == conn.calculateHostName)
    }
                    AltTunnelVpnService.STATE_CONNECTED -> {
                        isConnecting = false
                        setButtonState(R.drawable.selector_red_button, R.string.disconnect)
                        binding.txtStatus.text = "Terhubung • $info"
                        binding.txtCheckIp.visibility = View.VISIBLE
                    }
                    AltTunnelVpnService.STATE_ERROR -> {
                        isConnecting = false
                        setButtonState(R.drawable.selector_primary_button, R.string.retry_connect)
                        binding.txtStatus.text = "Gagal: $info"
                        hideStatsAndCheckIp()
                    }
                    AltTunnelVpnService.STATE_DISCONNECTED -> {
                        if (!isSoftEtherConnected && !isSSTPConnected && !checkStatus()) {
                            isConnecting = false
                            setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
                            binding.txtStatus.setText(R.string.disconnected)
                            hideStatsAndCheckIp()
                        }
                    }
                }
            }
        }
    }

    private val startActivityIntentAltVpn: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == RESULT_OK) pendingAltLauncherAction?.invoke()
            pendingAltLauncherAction = null
        }

    private fun launchAltVpnWithPermission(action: () -> Unit) {
        val prep = VpnService.prepare(this)
        if (prep != null) {
            pendingAltLauncherAction = action
            startActivityIntentAltVpn.launch(prep)
        } else {
            action()
        }
    }

    private fun buildAltOptions(label: String, rules: ResolvedTunnelRules): AltTunnelOptions {
        val dns = listOfNotNull(rules.primaryDnsV4, rules.secondaryDnsV4).filter { it.isNotBlank() }
        return AltTunnelOptions(
            label = label,
            mtu = rules.mtuValue,
            dnsServers = dns,
            excludedApps = TunnelConfigApplicator.buildSoftEtherExcludedApps(this, rules).toSet(),
            bypassLan = TunnelConfigPrefs.isBypassLanEnabled(this),
            enableIpv6 = rules.ipMode != IpRoutingMode.IPV4_ONLY
        )
    }

    private fun buildAltConfig(
        conn: VPNGateConnection,
        port: Int,
        useUdp: Boolean = false,
        ovpnRaw: String? = null
    ): AltEngineConfig {
        val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
        val host = if (useDomain) conn.calculateHostName else conn.ip.orEmpty().ifBlank { conn.calculateHostName }
        return AltEngineConfig(
            host = host,
            fallbackIp = conn.ip.orEmpty(),
            port = port,
            useUdp = useUdp,
            username = "vpn",
            password = "vpn",
            psk = "vpn",
            sni = conn.calculateHostName,
            trustAllCerts = dataUtil.isTrustAllCerts,
            enableIpv6 = TunnelConfigPrefs.getIpRoutingMode(this) != IpRoutingMode.IPV4_ONLY,
            ovpnRawConfig = ovpnRaw,
            proxyEnabled = EnginePrefs.isUpstreamProxyEnabled(this),
            proxyHost = EnginePrefs.getUpstreamProxyHost(this),
            proxyPort = EnginePrefs.getUpstreamProxyPort(this),
            proxyUser = EnginePrefs.getUpstreamProxyUser(this),
            proxyPass = EnginePrefs.getUpstreamProxyPass(this)
        )
    }

    private fun syncWatchdog(start: Boolean) {
        try {
            if (start && EnginePrefs.isRunOnBackground(this)) {
                TunnelWatchdogService.start(this)
            } else if (!start) {
                TunnelWatchdogService.stop(this)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Watchdog sync warning: ${e.message}")
        }
    }

    private fun stopAltTunnelIfRunning() {
        AltTunnelStateHub.markDisconnected()
        runCatching { AltTunnelVpnService.stop(this) }
    }

    private val softEtherStateListener = object : SoftEtherVpnService.StateListener {
        override fun onSoftEtherStateChanged(state: String, assignedIp: String) {
            if ((state == SoftEtherVpnService.STATE_DISCONNECTED || state == SoftEtherVpnService.STATE_ERROR) &&
                !isSoftEtherConnected && !isSoftEtherConnecting
            ) return

            AppLogger.info(
                "SoftEther",
                "State: $state${if (assignedIp.isNotEmpty()) " ($assignedIp)" else ""}"
            )

            when (state) {
                SoftEtherVpnService.STATE_CONNECTING -> showSoftEtherConnecting(R.string.softether_connecting)
                SoftEtherVpnService.STATE_TLS_HANDSHAKE -> showSoftEtherConnecting(R.string.softether_tls_handshake)
                SoftEtherVpnService.STATE_PROTOCOL_HANDSHAKE -> showSoftEtherConnecting(R.string.softether_protocol_handshake)
                SoftEtherVpnService.STATE_AUTHENTICATING -> showSoftEtherConnecting(R.string.softether_authenticating)
                SoftEtherVpnService.STATE_SESSION_SETUP -> showSoftEtherConnecting(R.string.softether_session_setup)

                SoftEtherVpnService.STATE_CONNECTED -> {
                    isSoftEtherConnected = true
                    isConnecting = false
                    isSoftEtherConnecting = false
                    syncWatchdog(true)
                    if (isCurrent) {
                        setButtonState(R.drawable.selector_red_button, R.string.disconnect)
                        binding.txtStatus.text = getString(R.string.softether_connected, assignedIp)
                        binding.txtNetStats.visibility = View.VISIBLE
                        renderSoftEtherTraffic(SoftEtherVpnService.currentTrafficSnapshot)
                        binding.txtCheckIp.visibility = View.VISIBLE
                    }
                }

                SoftEtherVpnService.STATE_DISCONNECTING -> {
                    isSoftEtherConnected = true
                    isConnecting = false
                    isSoftEtherConnecting = false
                    setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
                    binding.txtStatus.setText(R.string.softether_disconnecting)
                    hideStatsAndCheckIp()
                }

                SoftEtherVpnService.STATE_DISCONNECTED -> {
                    isSoftEtherConnected = false
                    isConnecting = false
                    isSoftEtherConnecting = false
                    syncWatchdog(false)
                    setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
                    binding.txtStatus.setText(R.string.softether_disconnected)
                    hideStatsAndCheckIp()
                }

                SoftEtherVpnService.STATE_ERROR -> {
                    isSoftEtherConnected = false
                    isConnecting = false
                    isSoftEtherConnecting = false
                    AppLogger.error("SoftEther", "Koneksi terputus karena error")
                    setButtonState(R.drawable.selector_primary_button, R.string.retry_connect)
                    binding.txtStatus.setText(R.string.softether_disconnected_by_error)
                    hideStatsAndCheckIp()
                }
            }
        }
    }

    private fun showSoftEtherConnecting(statusResId: Int) {
        isSoftEtherConnected = false
        isConnecting = true
        isSoftEtherConnecting = true
        setButtonState(R.drawable.selector_apply_button, R.string.cancel)
        binding.txtStatus.setText(statusResId)
        hideStatsAndCheckIp()
    }

    private fun setButtonState(bgRes: Int, textRes: Int) {
        binding.btnConnect.background = ResourcesCompat.getDrawable(resources, bgRes, null)
        binding.btnConnect.setText(textRes)
    }

    private fun hideStatsAndCheckIp() {
        binding.txtNetStats.visibility = View.GONE
        binding.txtCheckIp.visibility = View.GONE
    }

    private val softEtherTrafficListener = object : SoftEtherVpnService.TrafficListener {
        override fun onSoftEtherTrafficUpdated(snapshot: SoftEtherTrafficSnapshot) {
            if (isSoftEtherConnected && isCurrent) renderSoftEtherTraffic(snapshot)
        }
    }

    private val sstpTrafficListener = object : SstpVpnService.TrafficListener {
        override fun onSstpTrafficUpdated(snapshot: SstpTrafficSnapshot) {
            if (isSSTPConnected && isCurrent) renderSstpTraffic(snapshot)
        }
    }

    private fun renderSoftEtherTraffic(snapshot: SoftEtherTrafficSnapshot) {
        renderTraffic(snapshot.inBytes, snapshot.inBytesPerSecond(), snapshot.outBytes, snapshot.outBytesPerSecond())
    }

    private fun renderSstpTraffic(snapshot: SstpTrafficSnapshot) {
        renderTraffic(snapshot.inBytes, snapshot.inBytesPerSecond(), snapshot.outBytes, snapshot.outBytesPerSecond())
    }

    private fun renderTraffic(inBytes: Long, inBps: Long, outBytes: Long, outBps: Long) {
        binding.txtNetStats.visibility = View.VISIBLE
        binding.txtNetStats.text = String.format(
            getString(de.blinkt.openvpn.R.string.statusline_bytecount),
            OpenVPNService.humanReadableByteCount(inBytes, false, resources),
            OpenVPNService.humanReadableByteCount(inBps, true, resources),
            OpenVPNService.humanReadableByteCount(outBytes, false, resources),
            OpenVPNService.humanReadableByteCount(outBps, true, resources)
        )
    }

    private fun startVpnSSTPService(action: String) {
        if (action == ACTION_VPN_CONNECT) {
            SstpVpnService.notificationTargetActivity = DetailActivity::class.java
            SstpVpnService.mDisplaySpeed = dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, true)
        }
        val intent = Intent(applicationContext, SstpVpnService::class.java).setAction(action)
        if (action == ACTION_VPN_CONNECT && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            applicationContext.startForegroundService(intent)
        } else {
            applicationContext.startService(intent)
        }
    }

    private fun initSSTP() {
        prefs = PreferenceManager.getDefaultSharedPreferences(this)
        listener = OnSharedPreferenceChangeListener { _, key ->
            if (OscPrefKey.ROOT_STATE.toString() == key && !prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)) {
                val msg = when {
                    isSSTPConnectOrDisconnecting && isSSTPConnected -> "Disconnected"
                    isSSTPConnectOrDisconnecting -> "Canceled"
                    else -> "Disconnected by error"
                }
                AppLogger.info("MS-SSTP", msg)
                binding.txtStatus.setText(
                    when {
                        isSSTPConnectOrDisconnecting && isSSTPConnected -> R.string.sstp_disconnected
                        isSSTPConnectOrDisconnecting -> R.string.canceled
                        else -> R.string.sstp_disconnected_by_error
                    }
                )
                isSSTPConnected = false
                isConnecting = false
                isSSTPConnectOrDisconnecting = false
                syncWatchdog(false)
                hideStatsAndCheckIp()
                setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
            }
            if (OscPrefKey.HOME_CONNECTED_IP.toString() == key) {
                val connectedIp = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").orEmpty()
                if (connectedIp.isNotEmpty()) {
                    isSSTPConnected = true
                    isConnecting = false
                    isSSTPConnectOrDisconnecting = false
                    syncWatchdog(true)
                    AppLogger.success("MS-SSTP", "Terhubung ($connectedIp)")
                    dataUtil.setBooleanSetting(DataUtil.IS_LAST_CONNECTED_PAID, false)
                    val sstpHostName = prefs.getString(OscPrefKey.HOME_HOSTNAME.toString(), "")
                    val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
                    val targetHost = if (useDomain) mVpnGateConnection?.calculateHostName else mVpnGateConnection?.ip
                    if (mVpnGateConnection != null &&
                        (sstpHostName == mVpnGateConnection!!.calculateHostName || sstpHostName == targetHost)
                    ) {
                        binding.txtStatus.text = getString(R.string.sstp_connected, connectedIp)
                        binding.txtCheckIp.visibility = View.VISIBLE
                        renderSstpTraffic(SstpVpnService.currentTrafficSnapshot)
                        setButtonState(R.drawable.selector_red_button, R.string.disconnect)
                    }
                    sendConnectVPN()
                }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        isSSTPConnected = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
        val sstpHostName = prefs.getString(OscPrefKey.HOME_HOSTNAME.toString(), "")
        if (isSSTPConnected && mVpnGateConnection != null &&
            (sstpHostName == mVpnGateConnection!!.calculateHostName || sstpHostName == mVpnGateConnection!!.ip)
        ) {
            binding.txtCheckIp.visibility = View.VISIBLE
            renderSstpTraffic(SstpVpnService.currentTrafficSnapshot)
            setButtonState(R.drawable.selector_red_button, R.string.disconnect)
        }
    }

    public override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dataUtil = (application as App).dataUtil!!
        excludeAppsManager = ExcludeAppsManager(this)

        if (intent.action == SoftEtherVpnService.ACTION_DISCONNECT) {
            disconnectSoftEther()
            finish()
            return
        }

        if (intent.getIntExtra(TYPE_START, TYPE_NORMAL) == TYPE_FROM_NOTIFY) {
            mVpnGateConnection = dataUtil.lastVPNConnection
        } else {
            mVpnGateConnection = IntentCompat.getParcelableExtra(
                intent, BaseProvider.PASS_DETAIL_VPN_CONNECTION, VPNGateConnection::class.java
            )
        }

        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT))
        binding = ActivityDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()

        excludeAppsManager.setCallback(object : ExcludeAppsManager.ExcludeAppsCallback {
            override fun updateButtonText(count: Int) {
                binding.btnExcludeApps.text = getString(R.string.exclude_apps_text, count)
            }

            override fun restartVpnIfRunning() {
                val useUdp = dataUtil.getBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, false)
                var restarted = false
                if (isCurrent && checkStatus()) {
                    stopVpn()
                    Handler(mainLooper).postDelayed({ handleConnection(useUdp) }, 500)
                    restarted = true
                } else if (isSSTPConnected) {
                    startVpnSSTPService(ACTION_VPN_DISCONNECT)
                    Handler(mainLooper).postDelayed({ connectSSTPVPN() }, 500)
                    restarted = true
                } else if (isSoftEtherConnected || isSoftEtherConnecting) {
                    disconnectSoftEther()
                    Handler(mainLooper).postDelayed({ startSoftEtherConnection(!useUdp) }, 500)
                    restarted = true
                }
                if (restarted) {
                    Toast.makeText(this@DetailActivity, R.string.vpn_restarted_for_settings, Toast.LENGTH_LONG).show()
                }
            }
        })

        binding.btnBack.setOnClickListener(this)
        binding.btnConnect.setOnClickListener(this)
        binding.txtCheckIp.setOnClickListener(this)
        binding.btnL2tpConnect.setOnClickListener(this)
        binding.btnExcludeApps.setOnClickListener(this)
        excludeAppsManager.updateExcludeAppsButtonText { binding.btnExcludeApps.text = it }

        initSSTP()
        bindData()
        VpnStatus.addStateListener(this)
        VpnStatus.addByteCountListener(this)
        binding.txtStatus.text = ""
    }

    private fun applyInsets() {
        val initRootLeft = binding.root.paddingLeft
        val initRootRight = binding.root.paddingRight
        val initNavHeight = binding.navDetail.layoutParams.height
        val initNavTop = binding.navDetail.paddingTop
        val initNavLeft = binding.navDetail.paddingLeft
        val initNavRight = binding.navDetail.paddingRight
        val initNavBottom = binding.navDetail.paddingBottom
        val initBackTopMargin = (binding.btnBack.layoutParams as RelativeLayout.LayoutParams).topMargin
        val initScrollBottom = binding.scrollView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val insets = InsetUtils.getSystemBarsInsets(windowInsets)
            binding.root.updatePadding(left = initRootLeft + insets.left, right = initRootRight + insets.right)
            binding.navDetail.updateLayoutParams { height = initNavHeight + insets.top }
            binding.navDetail.updatePadding(
                top = initNavTop,
                left = initNavLeft + insets.left,
                right = initNavRight + insets.right,
                bottom = initNavBottom
            )
            binding.btnBack.updateLayoutParams<RelativeLayout.LayoutParams> {
                addRule(RelativeLayout.CENTER_VERTICAL, 0)
                addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE)
                topMargin = initBackTopMargin + initNavTop + insets.top
            }
            binding.scrollView.updatePadding(bottom = initScrollBottom + insets.bottom)
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    public override fun onDestroy() {
        super.onDestroy()
        VpnStatus.removeStateListener(this)
        VpnStatus.removeByteCountListener(this)
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    override fun setConnectedVPN(uuid: String) = Unit

    override fun updateState(
        state: String,
        logmessage: String,
        localizedResId: Int,
        status: ConnectionStatus,
        intent: Intent?
    ) {
        runOnUiThread {
            if (isSoftEtherConnected || isSoftEtherConnecting || isSSTPConnected || isSSTPConnectOrDisconnecting) return@runOnUiThread
            AppLogger.info("OpenVPN", "$state: $logmessage")
            binding.txtStatus.text = VpnStatus.getLastCleanLogMessage(this)
            when (status) {
                ConnectionStatus.LEVEL_CONNECTED -> {
                    if (isCurrent) {
                        syncWatchdog(true)
                        AppLogger.success("OpenVPN", "Terhubung ke ${mVpnGateConnection?.ip}")
                        setButtonState(R.drawable.selector_red_button, R.string.disconnect)
                        binding.txtNetStats.visibility = View.VISIBLE
                        if (isConnecting && !mVpnGateConnection?.message.isNullOrEmpty() &&
                            dataUtil.getIntSetting(DataUtil.SETTING_HIDE_OPERATOR_MESSAGE_COUNT, 0) == 0 &&
                            !isFinishing && !isDestroyed
                        ) {
                            MessageDialog.newInstance(mVpnGateConnection!!.message, dataUtil)
                                .show(supportFragmentManager, MessageDialog::class.java.name)
                        }
                        OpenVPNService.setNotificationActivityClass(DetailActivity::class.java)
                        dataUtil.setBooleanSetting(DataUtil.IS_LAST_CONNECTED_PAID, false)
                    }
                    isConnecting = false
                    isAuthFailed = false
                    binding.txtCheckIp.visibility = View.VISIBLE
                }

                ConnectionStatus.LEVEL_NOTCONNECTED -> if (!isConnecting && !isAuthFailed) {
                    syncWatchdog(false)
                    if (!isSSTPConnected) binding.txtCheckIp.visibility = View.GONE
                    setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
                    binding.txtStatus.setText(R.string.disconnected)
                    binding.txtNetStats.visibility = View.GONE
                }

                ConnectionStatus.LEVEL_AUTH_FAILED -> {
                    isAuthFailed = true
                    isConnecting = false
                    AppLogger.error("OpenVPN", "Autentikasi gagal")
                    setButtonState(R.drawable.selector_primary_button, R.string.retry_connect)
                    binding.txtStatus.setText(R.string.vpn_auth_failure)
                    binding.txtCheckIp.visibility = View.GONE
                }

                else -> binding.txtCheckIp.visibility = View.GONE
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun bindData() {
        val conn = mVpnGateConnection ?: return
        try {
            Glide.with(this)
                .load(dataUtil.baseUrl + "/images/flags/" + conn.countryShort + ".png")
                .placeholder(R.color.colorOverlay)
                .error(R.color.colorOverlay)
                .into(binding.imgFlag)

            binding.txtCountry.text = conn.countryLong
            binding.txtIp.text = conn.ip
            binding.txtHostname.text = conn.calculateHostName
            binding.txtScore.text = conn.scoreAsString
            binding.txtUptime.text = conn.getCalculateUpTime(applicationContext)
            binding.txtSpeed.text = conn.calculateSpeed
            binding.txtPing.text = conn.pingAsString
            binding.txtSession.text = conn.numVpnSessionAsString
            binding.txtOwner.text = conn.operator
            binding.txtTotalUser.text = conn.totalUser.toString()
            binding.txtTotalTraffic.text = conn.calculateTotalTraffic
            binding.txtLogType.text = conn.logType

            val badges = mutableListOf<String>()
            val seTcp = if (conn.seTcpPort > 0) conn.seTcpPort else 443
            val seUdp = if (conn.seUdpPort > 0) conn.seUdpPort else 443
            binding.lnSoftetherTcp.visibility = View.VISIBLE
            binding.txtSoftetherTcpPort.text = "Port $seTcp"
            badges.add("SoftEther TCP")

            binding.lnSoftetherUdp.visibility = View.VISIBLE
            binding.txtSoftetherUdpPort.text = "Port $seUdp"
            badges.add("SoftEther UDP")

            when {
                conn.tcpPort > 0 && conn.openVpnConfigData != null -> {
                    binding.lnTcp.visibility = View.VISIBLE
                    binding.txtTcpPort.text = "Port ${conn.tcpPort}"
                    badges.add("OpenVPN TCP")
                }
                conn.openVpnConfigData != null && conn.tcpPort == 0 && conn.udpPort == 0 -> {
                    binding.lnTcp.visibility = View.VISIBLE
                    binding.txtTcpPort.text = "Auto (Config)"
                    badges.add("OpenVPN")
                }
                else -> binding.lnTcp.visibility = View.GONE
            }

            if (conn.udpPort > 0) {
                binding.lnUdp.visibility = View.VISIBLE
                binding.txtUdpPort.text = "Port ${conn.udpPort}"
                badges.add("OpenVPN UDP")
            } else {
                binding.lnUdp.visibility = View.GONE
            }

            binding.lnSstp.visibility = View.VISIBLE
            binding.txtSstpSupport.text = "Port $seTcp"
            badges.add("MS-SSTP")

            if (conn.isL2TPSupport()) {
                binding.lnL2tp.visibility = View.VISIBLE
                binding.txtL2tpSupport.text = "Built-in L2TP/IPsec (Pure Kotlin)"
                binding.lnL2tpBtn.visibility = View.VISIBLE
                badges.add("L2TP/IPsec")
            } else {
                binding.lnL2tp.visibility = View.GONE
                binding.lnL2tpBtn.visibility = View.GONE
            }

            binding.txtSupportedProtocolsBadge.text = badges.joinToString("  •  ")
            binding.txtSupportedProtocolsBadge.setOnClickListener {
                if (!isConnecting && !isSoftEtherConnected && !isSSTPConnected && !checkStatus()) {
                    showVpnProtocolSelectionDialog()
                }
            }

            if (isCurrent && (checkStatus() || isSSTPConnected || isSoftEtherConnected)) {
                setButtonState(R.drawable.selector_red_button, R.string.disconnect)
                if (isSSTPConnected) {
                    val connectedIp = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").orEmpty()
                    binding.txtStatus.text =
                        if (connectedIp.isNotEmpty()) getString(R.string.sstp_connected, connectedIp)
                        else getString(R.string.sstp_connecting)
                    renderSstpTraffic(SstpVpnService.currentTrafficSnapshot)
                } else {
                    binding.txtStatus.text = VpnStatus.getLastCleanLogMessage(this)
                    binding.txtNetStats.visibility = View.VISIBLE
                    if (isSoftEtherConnected) renderSoftEtherTraffic(SoftEtherVpnService.currentTrafficSnapshot)
                }
                binding.txtCheckIp.visibility = View.VISIBLE
            } else if (AltTunnelStateHub.currentSnapshot.isConnected && isAltForCurrentServer(AltTunnelStateHub.currentSnapshot)) {
                val snap = AltTunnelStateHub.currentSnapshot
                val t = AltTunnelStateHub.currentTraffic
                setButtonState(R.drawable.selector_red_button, R.string.disconnect)
                binding.txtStatus.text = if (snap.assignedIp.isNotBlank()) {
                    "Terhubung • ${snap.engineLabel} (${snap.assignedIp})"
                } else {
                    "Terhubung • ${snap.engineLabel}"
                }
                renderTraffic(t.inBytes, t.inBps, t.outBytes, t.outBps)
                binding.txtCheckIp.visibility = View.VISIBLE
            } else {
                binding.txtNetStats.visibility = View.GONE
            }
        } catch (e: Exception) {
            Log.e(TAG, "bindData error", e)
        }
    }

    private val isCurrent: Boolean
        get() {
            val last = dataUtil.lastVPNConnection
            return last != null && mVpnGateConnection != null && last.name == mVpnGateConnection!!.name
        }

    public override fun onResume() {
        super.onResume()
        SoftEtherVpnService.addStateListener(softEtherStateListener)
        SoftEtherVpnService.addTrafficListener(softEtherTrafficListener)
        SstpVpnService.addTrafficListener(sstpTrafficListener)
        AltTunnelVpnService.addStateListener(altTunnelStateListener)
        AltTunnelStateHub.addStateListener(altHubStateListener)
        AltTunnelStateHub.addTrafficListener(altHubTrafficListener)
            OpenVPNService.mDisplaySpeed = displaySpeed
            SoftEtherVpnService.mDisplaySpeed = displaySpeed
            SstpVpnService.mDisplaySpeed = displaySpeed
            val intent = Intent(this, OpenVPNService::class.java).apply {
                action = OpenVPNService.START_SERVICE
            }
            bindService(intent, mConnection, BIND_AUTO_CREATE)
        }, 300)
    }

    public override fun onPause() {
        super.onPause()
        try {
            SoftEtherVpnService.removeStateListener(softEtherStateListener)
            SoftEtherVpnService.removeTrafficListener(softEtherTrafficListener)
            SstpVpnService.removeTrafficListener(sstpTrafficListener)
            AltTunnelVpnService.removeStateListener(altTunnelStateListener)
            AltTunnelStateHub.removeStateListener(altHubStateListener)
            AltTunnelStateHub.removeTrafficListener(altHubTrafficListener)
            TotalTraffic.saveTotal(this)
            unbindService(mConnection)
        } catch (e: Exception) {
            Log.e(TAG, "onPause error", e)
        }
    }

    private fun handleConnection(useUdp: Boolean) {
        pendingOpenVpnUseUdp = useUdp
        stopAltTunnelIfRunning()
        val chosenEngine = VpnEngineRouter.activeOpenVpnChoice(this)
        AppLogger.info(
            "OpenVPN",
            "Memulai koneksi (${if (useUdp) "UDP" else "TCP"}, Engine=${chosenEngine.name}) ke ${mVpnGateConnection?.ip}"
        )

        if (chosenEngine == OpenVpnEngineType.ALT_PURE_KOTLIN) {
            runAltOpenVpnHandshake(useUdp)
            return
        }

        if (isSSTPConnected) startVpnSSTPService(ACTION_VPN_DISCONNECT)
        val needToStopSoftEther = isSoftEtherConnected || isSoftEtherConnecting
        if (needToStopSoftEther) disconnectSoftEther()

        setButtonState(R.drawable.selector_apply_button, R.string.cancel)
        binding.txtStatus.setText(R.string.connecting)
        isConnecting = true
        dataUtil.lastVPNConnection = mVpnGateConnection
        sendConnectVPN()

        val delay = if (needToStopSoftEther) 1000L else if (checkStatus()) {
            stopVpn()
            500L
        } else 0L

        Handler(Looper.getMainLooper()).postDelayed({
            if (!isFinishing && !isDestroyed) prepareVpn(useUdp)
        }, delay)
    }

    private fun runAltOpenVpnHandshake(useUdp: Boolean) {
        val conn = mVpnGateConnection ?: return
        val factory = VpnEngineRouter.altOpenVpnFactory ?: return
        val raw = if (useUdp) conn.openVpnConfigDataUdp else conn.getOpenVpnConfigDataString()
        val port = if (useUdp) {
            if (conn.udpPort > 0) conn.udpPort else 1194
        } else {
            if (conn.tcpPort > 0) conn.tcpPort else 443
        }
        val engineLabel = if (useUdp) "OpenVPN-Alt UDP" else "OpenVPN-Alt TCP"
        val serverHost = conn.calculateHostName
        val serverIp = conn.ip.orEmpty()
        val countryLong = conn.countryLong.orEmpty()
        val countryShort = conn.countryShort.orEmpty()
        val pingText = conn.pingAsString.orEmpty()
        val scoreText = conn.scoreAsString.orEmpty()
        val operatorText = conn.operator.orEmpty()

        val cfg = buildAltConfig(conn, port = port, useUdp = useUdp, ovpnRaw = raw)
        dataUtil.lastVPNConnection = conn
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, useUdp)
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn_alt")
        isConnecting = true
        setButtonState(R.drawable.selector_apply_button, R.string.cancel)
        binding.txtStatus.text = "$engineLabel: menghubungkan ke ${cfg.host}:$port..."

        launchAltVpnWithPermission {
            AltTunnelStateHub.markStarting(
                engineLabel = engineLabel,
                serverHost = serverHost,
                serverIp = serverIp,
                countryLong = countryLong,
                countryShort = countryShort,
                pingText = pingText,
                scoreText = scoreText,
                operatorText = operatorText
            )
            lifecycleScope.launch {
                val rules = withContext(Dispatchers.IO) {
                    TunnelConfigApplicator.resolveRules(
                        context = applicationContext,
                        serverIp = serverIp,
                        countryCode = countryShort,
                        dataUtil = dataUtil
                    )
                }
                if (isFinishing || isDestroyed) return@launch
                AltTunnelVpnService.start(
                    ctx = this@DetailActivity,
                    options = buildAltOptions(engineLabel, rules)
                ) { protector, log ->
                    AltTunnelStateHub.wrap(
                        engineLabel = engineLabel,
                        serverHost = serverHost,
                        serverIp = serverIp,
                        countryLong = countryLong,
                        countryShort = countryShort,
                        pingText = pingText,
                        scoreText = scoreText,
                        operatorText = operatorText,
                        tunnel = factory(cfg, log, protector)
                    )
                }
            }
        }
    }

    private fun runBuiltInL2tpConnect() {
        val conn = mVpnGateConnection ?: return
        val cfg = buildAltConfig(conn, port = 1701, useUdp = true)
        val serverHost = conn.calculateHostName
        val serverIp = conn.ip.orEmpty()
        val countryLong = conn.countryLong.orEmpty()
        val countryShort = conn.countryShort.orEmpty()
        val pingText = conn.pingAsString.orEmpty()
        val scoreText = conn.scoreAsString.orEmpty()
        val operatorText = conn.operator.orEmpty()

        dataUtil.lastVPNConnection = conn
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "l2tp")
        isConnecting = true
        setButtonState(R.drawable.selector_apply_button, R.string.cancel)
        binding.txtStatus.text = "L2TP/IPsec: menghubungkan ke ${cfg.host}..."

        launchAltVpnWithPermission {
            AltTunnelStateHub.markStarting(
                engineLabel = "L2TP/IPsec",
                serverHost = serverHost,
                serverIp = serverIp,
                countryLong = countryLong,
                countryShort = countryShort,
                pingText = pingText,
                scoreText = scoreText,
                operatorText = operatorText
            )
            lifecycleScope.launch {
                val rules = withContext(Dispatchers.IO) {
                    TunnelConfigApplicator.resolveRules(
                        context = applicationContext,
                        serverIp = serverIp,
                        countryCode = countryShort,
                        dataUtil = dataUtil
                    )
                }
                if (isFinishing || isDestroyed) return@launch
                AltTunnelVpnService.start(
                    ctx = this@DetailActivity,
                    options = buildAltOptions("L2TP/IPsec", rules)
                ) { protector, log ->
                    AltTunnelStateHub.wrap(
                        engineLabel = "L2TP/IPsec",
                        serverHost = serverHost,
                        serverIp = serverIp,
                        countryLong = countryLong,
                        countryShort = countryShort,
                        pingText = pingText,
                        scoreText = scoreText,
                        operatorText = operatorText,
                        tunnel = VpnEngineRouter.buildL2tpTunnel(cfg, log, protector)
                    )
                }
            }
        }
    }

    private fun runBuiltInL2tpConnect() {
        val conn = mVpnGateConnection ?: return
        val cfg = buildAltConfig(conn, port = 1701, useUdp = true)
        isConnecting = true
        setButtonState(R.drawable.selector_apply_button, R.string.cancel)
        binding.txtStatus.text = "L2TP/IPsec: menghubungkan ke ${cfg.host}..."

        launchAltVpnWithPermission {
            lifecycleScope.launch {
                val rules = withContext(Dispatchers.IO) {
                    TunnelConfigApplicator.resolveRules(
                        context = applicationContext,
                        serverIp = conn.ip.orEmpty(),
                        countryCode = conn.countryShort.orEmpty(),
                        dataUtil = dataUtil
                    )
                }
                if (isFinishing || isDestroyed) return@launch
                AltTunnelVpnService.start(
                    ctx = this@DetailActivity,
                    options = buildAltOptions("L2TP/IPsec", rules)
                ) { protector, log ->
                    VpnEngineRouter.buildL2tpTunnel(cfg, log, protector)
                }
            }
        }
    }

    override fun onClick(view: View) {
        when (view) {
            binding.btnBack -> finish()
            binding.btnExcludeApps -> excludeAppsManager.openExcludeAppsManager(supportFragmentManager)
            binding.txtCheckIp -> startActivity(Intent(Intent.ACTION_VIEW, "https://ipleak.net/".toUri()))
            binding.btnL2tpConnect -> runBuiltInL2tpConnect()
            binding.btnConnect -> handleMainConnectButtonClick()
        }
    }

    private fun handleMainConnectButtonClick() {
        if (isConnecting) {
            stopAltTunnelIfRunning()
            when {
                isSoftEtherConnecting -> disconnectSoftEther()
                isSSTPConnectOrDisconnecting -> startVpnSSTPService(ACTION_VPN_DISCONNECT)
                else -> stopVpn()
            }
            syncWatchdog(false)
            setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
            binding.txtStatus.setText(R.string.canceled)
            isConnecting = false
            isSoftEtherConnecting = false
            return
        }

        if (AltTunnelVpnService.isRunning || AltTunnelStateHub.currentSnapshot.isActiveOrPending) {
            stopAltTunnelIfRunning()
            syncWatchdog(false)
            setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
            binding.txtStatus.setText(R.string.disconnected)
            hideStatsAndCheckIp()
            return
        }

        when {
            isSoftEtherConnected && isCurrent -> {
                disconnectSoftEther()
                setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
                binding.txtStatus.setText(R.string.softether_disconnecting)
                hideStatsAndCheckIp()
            }
            isSSTPConnected -> handleSSTPBtn()
            checkStatus() && isCurrent -> {
                stopVpn()
                setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
                binding.txtStatus.setText(R.string.disconnecting)
            }
            else -> showVpnProtocolSelectionDialog()
        }
    }

    private fun connectSSTPVPN() {
        val conn = mVpnGateConnection ?: return
        stopAltTunnelIfRunning()
        val chosenSstp = VpnEngineRouter.activeSstpChoice(this)
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "sstp")

        if (chosenSstp == SstpEngineType.ALT_PURE_KOTLIN) {
            runAltSstpHandshake(conn)
            return
        }

        val needToStopSoftEther = isSoftEtherConnected || isSoftEtherConnecting
        if (needToStopSoftEther) disconnectSoftEther()

        isConnecting = true
        setButtonState(R.drawable.selector_apply_button, R.string.cancel)
        binding.txtStatus.setText(R.string.sstp_connecting)

        lifecycleScope.launch {
            val rules = withContext(Dispatchers.IO) {
                TunnelConfigApplicator.resolveRules(
                    context = applicationContext,
                    serverIp = conn.ip.orEmpty(),
                    countryCode = conn.countryShort.orEmpty(),
                    dataUtil = dataUtil
                )
            }
            if (isFinishing || isDestroyed) return@launch

            val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
            val targetHost = if (useDomain) conn.calculateHostName else conn.ip.orEmpty().ifBlank { conn.calculateHostName }
            val sstpPort = if (conn.seTcpPort > 0) conn.seTcpPort else 443
            AppLogger.info("MS-SSTP", "Memulai koneksi ke $targetHost:$sstpPort (IP=${rules.ipMode.name})")

            TunnelConfigApplicator.applyToSstpPrefs(
                context = this@DetailActivity,
                prefs = prefs,
                targetHost = targetHost,
                countryCode = conn.countryShort.orEmpty(),
                serverName = conn.getName(false),
                sstpPort = sstpPort,
                rules = rules
            )

            if (needToStopSoftEther) {
                Handler(mainLooper).postDelayed({
                    if (!isFinishing && !isDestroyed) startVpnSSTPService(ACTION_VPN_CONNECT)
                }, 1000L)
            } else {
                startVpnSSTPService(ACTION_VPN_CONNECT)
            }
        }
    }

    private fun runAltSstpHandshake(conn: VPNGateConnection) {
        val factory = VpnEngineRouter.altSstpFactory ?: return
        val sstpPort = if (conn.seTcpPort > 0) conn.seTcpPort else 443
        val cfg = buildAltConfig(conn, port = sstpPort)
        val serverHost = conn.calculateHostName
        val serverIp = conn.ip.orEmpty()
        val countryLong = conn.countryLong.orEmpty()
        val countryShort = conn.countryShort.orEmpty()
        val pingText = conn.pingAsString.orEmpty()
        val scoreText = conn.scoreAsString.orEmpty()
        val operatorText = conn.operator.orEmpty()

        dataUtil.lastVPNConnection = conn
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "sstp_alt")
        isConnecting = true
        setButtonState(R.drawable.selector_apply_button, R.string.cancel)
        binding.txtStatus.text = "SSTP-Alt: menghubungkan ke ${cfg.host}:$sstpPort..."

        launchAltVpnWithPermission {
            AltTunnelStateHub.markStarting(
                engineLabel = "SSTP-Alt",
                serverHost = serverHost,
                serverIp = serverIp,
                countryLong = countryLong,
                countryShort = countryShort,
                pingText = pingText,
                scoreText = scoreText,
                operatorText = operatorText
            )
            lifecycleScope.launch {
                val rules = withContext(Dispatchers.IO) {
                    TunnelConfigApplicator.resolveRules(
                        context = applicationContext,
                        serverIp = serverIp,
                        countryCode = countryShort,
                        dataUtil = dataUtil
                    )
                }
                if (isFinishing || isDestroyed) return@launch
                AltTunnelVpnService.start(
                    ctx = this@DetailActivity,
                    options = buildAltOptions("SSTP-Alt", rules)
                ) { protector, log ->
                    AltTunnelStateHub.wrap(
                        engineLabel = "SSTP-Alt",
                        serverHost = serverHost,
                        serverIp = serverIp,
                        countryLong = countryLong,
                        countryShort = countryShort,
                        pingText = pingText,
                        scoreText = scoreText,
                        operatorText = operatorText,
                        tunnel = factory(cfg, log, protector)
                    )
                }
            }
        }
    }

    private val startActivityIntentSSTPVPN: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            handleActivityResult(START_VPN_SSTP, it.resultCode)
        }

    private val startActivityIntentSoftEther: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) startSoftEtherConnection(pendingSoftEtherUseTcp)
        }

    private val startActivityIntentOpenVPN: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            handleActivityResult(START_VPN_PROFILE, it.resultCode)
        }

    private fun startSSTPVPN() {
        if (checkStatus()) stopVpn()
        val intent = VpnService.prepare(this)
        if (intent != null) {
            try {
                startActivityIntentSSTPVPN.launch(intent)
            } catch (_: ActivityNotFoundException) {
                Log.e(TAG, "OS does not support VPN")
            }
        } else {
            handleActivityResult(START_VPN_SSTP, RESULT_OK)
        }
    }

    private fun handleSSTPBtn() {
        val conn = mVpnGateConnection ?: return
        val sstpHostName = prefs.getString(OscPrefKey.HOME_HOSTNAME.toString(), "")
        when {
            isSSTPConnected && sstpHostName != conn.calculateHostName && sstpHostName != conn.ip -> {
                isSSTPConnectOrDisconnecting = true
                startVpnSSTPService(ACTION_VPN_DISCONNECT)
                binding.txtCheckIp.visibility = View.GONE
                Handler(mainLooper).postDelayed({ connectSSTPVPN() }, 150)
            }
            !isSSTPConnected && !isConnecting -> {
                isSSTPConnectOrDisconnecting = false
                dataUtil.lastVPNConnection = conn
                startSSTPVPN()
            }
            else -> {
                isSSTPConnectOrDisconnecting = true
                startVpnSSTPService(ACTION_VPN_DISCONNECT)
                isConnecting = false
                setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
                binding.txtStatus.setText(R.string.sstp_disconnecting)
            }
        }
    }

    private fun prepareVpn(useUdp: Boolean) {
        val conn = mVpnGateConnection ?: return
        lifecycleScope.launch {
            val rules = withContext(Dispatchers.IO) {
                TunnelConfigApplicator.resolveRules(
                    context = applicationContext,
                    serverIp = conn.ip.orEmpty(),
                    countryCode = conn.countryShort.orEmpty(),
                    dataUtil = dataUtil
                )
            }
            if (isFinishing || isDestroyed) return@launch

            if (loadVpnProfile(useUdp, rules)) {
                startOpenVpn()
            } else {
                isConnecting = false
                setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
                AppLogger.error("OpenVPN", "Gagal memuat profil .ovpn")
                Toast.makeText(this@DetailActivity, R.string.error_load_profile, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadVpnProfile(
        useUDP: Boolean,
        rules: ResolvedTunnelRules
    ): Boolean {
        val raw = if (useUDP) mVpnGateConnection?.openVpnConfigDataUdp else mVpnGateConnection?.getOpenVpnConfigDataString()
        val data = raw?.toByteArray() ?: return false
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, useUDP)
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn")

        return try {
            val cp = ConfigParser()
            cp.parseConfig(InputStreamReader(ByteArrayInputStream(data)))
            vpnProfile = cp.convertProfile().apply {
                mName = mVpnGateConnection!!.getName(useUDP)
                mCompatMode = App.VPN_PROFILE_COMPAT_MODE_24X
            }
            TunnelConfigApplicator.applyToOpenVpn(this, vpnProfile, rules, excludeAppsManager)
            ProfileManager.setTemporaryProfile(applicationContext, vpnProfile)
            true
        } catch (e: IOException) {
            Log.e(TAG, "loadVpnProfile error", e)
            false
        } catch (e: ConfigParseError) {
            Log.e(TAG, "loadVpnProfile parse error", e)
            false
        }
    }

    private fun checkStatus(): Boolean = try {
        VpnStatus.isVPNActive()
    } catch (_: Exception) {
        false
    }

    private fun stopVpn() {
        ProfileManager.setConnectedVpnProfileDisconnected(this)
        try {
            mVPNService?.stopVPN(false)
        } catch (e: RemoteException) {
            VpnStatus.logException(e)
        }
    }

    private fun startOpenVpn() {
        val intent = VpnService.prepare(this)
        if (intent != null) {
            VpnStatus.updateStateString(
                "USER_VPN_PERMISSION", "", R.string.state_user_vpn_permission,
                ConnectionStatus.LEVEL_WAITING_FOR_USER_INPUT
            )
            try {
                startActivityIntentOpenVPN.launch(intent)
            } catch (_: ActivityNotFoundException) {
                VpnStatus.logError(de.blinkt.openvpn.R.string.no_vpn_support_image)
            }
        } else {
            handleActivityResult(START_VPN_PROFILE, RESULT_OK)
        }
    }

    private fun handleActivityResult(requestCode: Int, resultCode: Int) {
        if (resultCode == RESULT_OK) {
            when (requestCode) {
                START_VPN_PROFILE -> VPNLaunchHelper.startOpenVpn(vpnProfile, baseContext, null, true)
                START_VPN_SSTP -> connectSSTPVPN()
            }
            NotificationUtil(this).requestPermission()
            dataUtil.setBooleanSetting(DataUtil.USER_ALLOWED_VPN, true)
        } else {
            dataUtil.setBooleanSetting(DataUtil.USER_ALLOWED_VPN, false)
        }
    }

    private fun sendConnectVPN() {
        sendBroadcast(Intent(BaseProvider.ACTION.ACTION_CONNECT_VPN))
    }

    override fun updateByteCount(`in`: Long, out: Long, diffIn: Long, diffOut: Long) {
        if (!isCurrent || isSSTPConnected || isSoftEtherConnected) return
        runOnUiThread {
            renderTraffic(
                `in`,
                diffIn / OpenVPNManagement.mBytecountInterval,
                out,
                diffOut / OpenVPNManagement.mBytecountInterval
            )
        }
    }

    private fun showVpnProtocolSelectionDialog() {
        if (isFinishing || isDestroyed || mVpnGateConnection == null) return
        val dialog = VpnProtocolSelectionDialog.newInstance(mVpnGateConnection, true)
        dialog.setProtocolSelectionListener(object : VpnProtocolSelectionDialog.ProtocolSelectionListener {
            override fun onProtocolSelected(protocol: VpnProtocolSelectionDialog.VpnProtocol) {
                if (isFinishing || isDestroyed) return
                when (protocol) {
                    VpnProtocolSelectionDialog.VpnProtocol.OPENVPN_TCP -> handleConnection(false)
                    VpnProtocolSelectionDialog.VpnProtocol.OPENVPN_UDP -> handleConnection(true)
                    VpnProtocolSelectionDialog.VpnProtocol.SOFTEther_TCP -> startSoftEtherConnection(true)
                    VpnProtocolSelectionDialog.VpnProtocol.SOFTEther_UDP -> startSoftEtherConnection(false)
                    VpnProtocolSelectionDialog.VpnProtocol.MS_SSTP -> handleSSTPBtn()
                }
            }
        })
        dialog.show(supportFragmentManager, VpnProtocolSelectionDialog.TAG)
    }

    private fun disconnectSoftEther() {
        isConnecting = false
        isSoftEtherConnecting = false
        lastDisconnectTime = System.currentTimeMillis()
        try {
            startService(Intent(this, SoftEtherVpnService::class.java).apply {
                action = SoftEtherVpnService.ACTION_DISCONNECT
            })
        } catch (e: Exception) {
            Log.e(TAG, "Error disconnecting SoftEther", e)
        }
    }

    private fun startSoftEtherConnection(useTcp: Boolean = true) {
        if (mVpnGateConnection == null) return
        pendingSoftEtherUseTcp = useTcp

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATION_PERMISSION
            )
            return
        }
        continueSoftEtherConnection(useTcp)
    }

    private fun continueSoftEtherConnection(useTcp: Boolean) {
        val vpnIntent = VpnService.prepare(this)
        if (vpnIntent != null) {
            startActivityIntentSoftEther.launch(vpnIntent)
            return
        }
        if (isSoftEtherConnected || isSoftEtherConnecting) disconnectSoftEther()

        val wait = disconnectCooldownMS - (System.currentTimeMillis() - lastDisconnectTime)
        if (wait > 0) {
            Handler(mainLooper).postDelayed({
                if (!isFinishing && !isDestroyed) continueSoftEtherConnection(useTcp)
            }, wait)
            return
        }

        if (isConnecting || isSoftEtherConnecting) return
        if (isSSTPConnected) startVpnSSTPService(ACTION_VPN_DISCONNECT)
        if (checkStatus()) stopVpn()

        val conn = mVpnGateConnection!!
        setButtonState(R.drawable.selector_apply_button, R.string.cancel)
        binding.txtStatus.setText(R.string.softether_connecting)
        isConnecting = true
        isSoftEtherConnecting = true
        dataUtil.lastVPNConnection = conn

        lifecycleScope.launch {
            val rules = withContext(Dispatchers.IO) {
                TunnelConfigApplicator.resolveRules(
                    context = applicationContext,
                    serverIp = conn.ip.orEmpty(),
                    countryCode = conn.countryShort.orEmpty(),
                    dataUtil = dataUtil
                )
            }
            if (isFinishing || isDestroyed) return@launch

            val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
            val serverHost = if (useDomain) conn.calculateHostName else conn.ip.orEmpty().ifBlank { conn.calculateHostName }
            val effectiveSeTcp = if (conn.seTcpPort > 0) conn.seTcpPort else 443
            val effectiveSeUdp = if (conn.seUdpPort > 0) conn.seUdpPort else 443
            val serverPort = when {
                conn.isUdpOnly -> effectiveSeUdp
                useTcp -> effectiveSeTcp
                else -> effectiveSeUdp
            }

            AppLogger.info("SoftEther", "Memulai koneksi (${if (useTcp) "TCP" else "UDP"}) ke $serverHost:$serverPort")

            val config = vn.unlimit.softether.model.ConnectionConfig(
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
                excludedApps = TunnelConfigApplicator.buildSoftEtherExcludedApps(this@DetailActivity, rules),
                isMetered = false,
                useTcp = useTcp,
                udpPort = effectiveSeUdp,
                udpOnly = conn.isUdpOnly,
                clientProductName = "VPNGATEr",
                clientVersion = BuildConfig.VERSION_NAME,
                clientBuild = BuildConfig.VERSION_CODE
            )

            SoftEtherVpnService.notificationTargetActivity = DetailActivity::class.java
            val intent = Intent(this@DetailActivity, SoftEtherVpnService::class.java).apply {
                action = SoftEtherVpnService.ACTION_CONNECT
                putExtra(SoftEtherVpnService.EXTRA_CONFIG, config)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)

            dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, !useTcp)
            dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_SOFTETHER_USE_UDP, !useTcp)
            dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "softether")
            sendConnectVPN()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATION_PERMISSION) {
            continueSoftEtherConnection(pendingSoftEtherUseTcp)
        }
    }

    @androidx.annotation.Keep
    companion object {
        const val TYPE_FROM_NOTIFY: Int = 1001
        const val TYPE_NORMAL: Int = 1000
        const val TYPE_START: String = "com.vpngater.app.TYPE_START"
        const val START_VPN_PROFILE: Int = 70
        const val START_VPN_SSTP: Int = 80
        const val REQUEST_NOTIFICATION_PERMISSION: Int = 90
        const val ACTION_VPN_CONNECT: String = "kittoku.osc.connect"
        const val ACTION_VPN_DISCONNECT: String = "kittoku.osc.disconnect"
        private const val TAG = "DetailActivity"
        private var mVPNService: IOpenVPNServiceInternal? = null
    }
}