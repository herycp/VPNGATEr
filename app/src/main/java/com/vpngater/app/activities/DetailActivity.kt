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
import androidx.core.content.edit
import androidx.core.content.res.ResourcesCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.preference.PreferenceManager
import com.bumptech.glide.Glide
import com.vpngater.app.App
import com.vpngater.app.BuildConfig
import com.vpngater.app.R
import com.vpngater.app.databinding.ActivityDetailBinding
import com.vpngater.app.dialog.MessageDialog
import com.vpngater.app.dialog.VpnProtocolSelectionDialog
import com.vpngater.app.models.VPNGateConnection
import com.vpngater.app.provider.BaseProvider
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.DataUtil
import com.vpngater.app.utils.ExcludeAppsManager
import com.vpngater.app.utils.InsetUtils
import com.vpngater.app.utils.Ipv6Ula
import com.vpngater.app.utils.NotificationUtil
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
import vn.unlimit.softether.SoftEtherTrafficSnapshot
import vn.unlimit.softether.SoftEtherVpnService
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStreamReader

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
                hideStatsAndCheckIp()
                setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
            }
            if (OscPrefKey.HOME_CONNECTED_IP.toString() == key) {
                val connectedIp = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "").orEmpty()
                if (connectedIp.isNotEmpty()) {
                    isSSTPConnected = true
                    isConnecting = false
                    isSSTPConnectOrDisconnecting = false
                    AppLogger.success("MS-SSTP", "Terhubung ($connectedIp)")
                    dataUtil.setBooleanSetting(DataUtil.IS_LAST_CONNECTED_PAID, false)
                    val sstpHostName = prefs.getString(OscPrefKey.HOME_HOSTNAME.toString(), "")
                    val expectedHost = if (dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)) {
                        mVpnGateConnection?.calculateHostName
                    } else {
                        mVpnGateConnection?.ip ?: mVpnGateConnection?.calculateHostName
                    }
                    if (mVpnGateConnection != null && sstpHostName == expectedHost) {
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
        if (isSSTPConnected && mVpnGateConnection != null) {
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
            val lastMethod = dataUtil.getStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn")
            mVpnGateConnection = dataUtil.lastVPNConnection
            if (lastMethod != "softether" && mVpnGateConnection != null) {
                loadVpnProfile(dataUtil.getBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, false))
            }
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

            if (conn.isL2TPSupport() && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                binding.lnL2tp.visibility = View.VISIBLE
                binding.txtL2tpSupport.text = getString(R.string.l2tp_supported)
                binding.lnL2tpBtn.visibility = View.VISIBLE
                badges.add("L2TP")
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

        Handler(Looper.getMainLooper()).postDelayed({
            val displaySpeed = dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, true)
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
            TotalTraffic.saveTotal(this)
            unbindService(mConnection)
        } catch (e: Exception) {
            Log.e(TAG, "onPause error", e)
        }
    }

    private fun handleConnection(useUdp: Boolean) {
        AppLogger.info(
            "OpenVPN",
            "Memulai koneksi (${if (useUdp) "UDP" else "TCP"}) ke ${mVpnGateConnection?.ip}"
        )
        if (isSSTPConnected) startVpnSSTPService(ACTION_VPN_DISCONNECT)
        val needToStopSoftEther = isSoftEtherConnected || isSoftEtherConnecting
        if (needToStopSoftEther) disconnectSoftEther()

        if (checkStatus()) {
            stopVpn()
            binding.txtCheckIp.visibility = View.GONE
            Handler(Looper.getMainLooper()).postDelayed(
                { prepareVpn(useUdp) },
                if (needToStopSoftEther) 1000L else 500L
            )
        } else if (needToStopSoftEther) {
            binding.txtCheckIp.visibility = View.GONE
            Handler(Looper.getMainLooper()).postDelayed({ prepareVpn(useUdp) }, 1000L)
        } else {
            prepareVpn(useUdp)
        }

        setButtonState(R.drawable.selector_apply_button, R.string.cancel)
        binding.txtStatus.setText(R.string.connecting)
        isConnecting = true
        dataUtil.lastVPNConnection = mVpnGateConnection
        sendConnectVPN()
    }

    override fun onClick(view: View) {
        when (view) {
            binding.btnBack -> finish()
            binding.btnExcludeApps -> excludeAppsManager.openExcludeAppsManager(supportFragmentManager)
            binding.txtCheckIp -> startActivity(Intent(Intent.ACTION_VIEW, "https://whatismyipaddress.com/".toUri()))
            binding.btnL2tpConnect -> {
                val intent = Intent(this, L2TPConnectActivity::class.java)
                intent.putExtra(BaseProvider.PASS_DETAIL_VPN_CONNECTION, mVpnGateConnection)
                startActivity(intent)
            }
            binding.btnConnect -> handleMainConnectButtonClick()
        }
    }

    private fun handleMainConnectButtonClick() {
        if (isConnecting) {
            when {
                isSoftEtherConnecting -> disconnectSoftEther()
                isSSTPConnectOrDisconnecting -> startVpnSSTPService(ACTION_VPN_DISCONNECT)
                else -> stopVpn()
            }
            setButtonState(R.drawable.selector_primary_button, R.string.connect_to_this_server)
            binding.txtStatus.setText(R.string.canceled)
            isConnecting = false
            isSoftEtherConnecting = false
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
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "sstp")
        val needToStopSoftEther = isSoftEtherConnected || isSoftEtherConnecting
        if (needToStopSoftEther) disconnectSoftEther()

        val excludedApps = App.instance?.excludedAppDao?.getAllExcludedApps().orEmpty().map { it.packageName }.toSet()
        val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
        val targetHost = if (useDomain) mVpnGateConnection!!.calculateHostName else (mVpnGateConnection!!.ip ?: mVpnGateConnection!!.calculateHostName)
        val sstpPort = if (mVpnGateConnection!!.seTcpPort > 0) mVpnGateConnection!!.seTcpPort else 443
        val trustAll = dataUtil.isTrustAllCerts

        AppLogger.info("MS-SSTP", "Memulai koneksi ke $targetHost:$sstpPort (IPv6=false, trustAllCerts=$trustAll)")

        prefs.edit {
            putString(OscPrefKey.HOME_HOSTNAME.toString(), targetHost)
            putString(OscPrefKey.HOME_COUNTRY.toString(), mVpnGateConnection!!.countryShort!!.uppercase())
            putString(OscPrefKey.HOME_SERVER_NAME.toString(), mVpnGateConnection!!.getName(false))
            putString(OscPrefKey.HOME_USERNAME.toString(), "vpn")
            putString(OscPrefKey.HOME_PASSWORD.toString(), "vpn")
            putString(OscPrefKey.SSL_PORT.toString(), sstpPort.toString())
            putStringSet(OscPrefKey.ROUTE_EXCLUDED_APPS.toString(), excludedApps)
            putBoolean(OscPrefKey.PPP_IPv6_ENABLED.toString(), false)
            putString(OscPrefKey.HOME_ULA_V6.toString(), Ipv6Ula.getOrDerive(this@DetailActivity))

            OscPrefKey.values().firstOrNull {
                it.name.equals("SSL_DO_VERIFY", ignoreCase = true) ||
                    it.name.equals("SSL_VERIFY", ignoreCase = true) ||
                    it.name.equals("SSL_DO_VERIFY_HOSTNAME", ignoreCase = true)
            }?.let { verifyKey ->
                putBoolean(verifyKey.toString(), !trustAll)
                AppLogger.info("MS-SSTP", "Set ${verifyKey.name}=${!trustAll}")
            }
        }

        isConnecting = true
        setButtonState(R.drawable.selector_apply_button, R.string.cancel)
        binding.txtStatus.setText(R.string.sstp_connecting)

        if (needToStopSoftEther) {
            Handler(mainLooper).postDelayed({
                if (!isFinishing && !isDestroyed) startVpnSSTPService(ACTION_VPN_CONNECT)
            }, 1000L)
        } else {
            startVpnSSTPService(ACTION_VPN_CONNECT)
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
        val sstpHostName = prefs.getString(OscPrefKey.HOME_HOSTNAME.toString(), "")
        val expectedHost = if (dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)) {
            mVpnGateConnection!!.calculateHostName
        } else {
            mVpnGateConnection!!.ip ?: mVpnGateConnection!!.calculateHostName
        }
        when {
            isSSTPConnected && sstpHostName != expectedHost -> {
                isSSTPConnectOrDisconnecting = true
                startVpnSSTPService(ACTION_VPN_DISCONNECT)
                binding.txtCheckIp.visibility = View.GONE
                Handler(mainLooper).postDelayed({ connectSSTPVPN() }, 100)
            }
            !isSSTPConnected && !isConnecting -> {
                isSSTPConnectOrDisconnecting = false
                dataUtil.lastVPNConnection = mVpnGateConnection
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

    private fun resolvePrimaryDns(): String = when {
        dataUtil.getBooleanSetting(DataUtil.SETTING_BLOCK_ADS, false) -> "94.140.14.14"
        dataUtil.getBooleanSetting(DataUtil.USE_CUSTOM_DNS, false) ->
            dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_1, "8.8.8.8") ?: "8.8.8.8"
        else -> "8.8.8.8"
    }

    private fun resolveSecondaryDns(): String = when {
        dataUtil.getBooleanSetting(DataUtil.SETTING_BLOCK_ADS, false) -> "94.140.15.15"
        dataUtil.getBooleanSetting(DataUtil.USE_CUSTOM_DNS, false) ->
            dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_2, "8.8.4.4")
                ?.takeIf { it.isNotEmpty() } ?: "8.8.4.4"
        else -> "8.8.4.4"
    }

    private fun prepareVpn(useUdp: Boolean) {
        if (loadVpnProfile(useUdp)) startOpenVpn()
        else {
            AppLogger.error("OpenVPN", "Gagal memuat profil .ovpn")
            Toast.makeText(this, R.string.error_load_profile, Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadVpnProfile(useUDP: Boolean): Boolean {
        val raw = if (useUDP) mVpnGateConnection?.openVpnConfigDataUdp else mVpnGateConnection?.getOpenVpnConfigDataString()
        val data = raw?.toByteArray() ?: return false
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, useUDP)
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn")

        return try {
            val cp = ConfigParser()
            cp.parseConfig(InputStreamReader(ByteArrayInputStream(data)))
            vpnProfile = cp.convertProfile().apply {
                mName = mVpnGateConnection!!.getName(useUDP)
                mUseIPv6 = true
                mIPv6Address = "${Ipv6Ula.getOrDerive(this@DetailActivity)}/64"
                mUseDefaultRoutev6 = true
                mCompatMode = App.VPN_PROFILE_COMPAT_MODE_24X
                if (dataUtil.getBooleanSetting(DataUtil.SETTING_BLOCK_ADS, false) ||
                    dataUtil.getBooleanSetting(DataUtil.USE_CUSTOM_DNS, false)
                ) {
                    mOverrideDNS = true
                    mDNS1 = resolvePrimaryDns()
                    mDNS2 = resolveSecondaryDns()
                }
            }
            excludeAppsManager.configureSplitTunneling(vpnProfile)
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
        val useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
        val serverHost = if (useDomain) conn.calculateHostName else conn.ip!!
        val effectiveSeTcp = if (conn.seTcpPort > 0) conn.seTcpPort else 443
        val effectiveSeUdp = if (conn.seUdpPort > 0) conn.seUdpPort else 443
        val serverPort = when {
            conn.isUdpOnly -> effectiveSeUdp
            useTcp -> effectiveSeTcp
            else -> effectiveSeUdp
        }
        val trustAll = dataUtil.isTrustAllCerts

        AppLogger.info(
            "SoftEther",
            "Memulai koneksi (${if (useTcp) "TCP" else "UDP"}) ke $serverHost:$serverPort (trustAllCerts=$trustAll)"
        )

        val config = vn.unlimit.softether.model.ConnectionConfig(
            serverHost = serverHost,
            serverPort = serverPort,
            username = "vpn",
            password = "vpn",
            virtualHub = "vpngate",
            sessionName = conn.getName(!useTcp, true),
            localAddress = "10.21.0.2",
            prefixLength = 19,
            dnsServer = resolvePrimaryDns(),
            secondaryDnsServer = resolveSecondaryDns(),
            routes = listOf(vn.unlimit.softether.model.Route("0.0.0.0", 0)),
            mtu = 1500,
            excludedApps = App.instance?.excludedAppDao?.getAllExcludedApps().orEmpty().map { it.packageName },
            isMetered = false,
            useTcp = useTcp,
            udpPort = effectiveSeUdp,
            udpOnly = conn.isUdpOnly,
            clientProductName = "VPNGATEr",
            clientVersion = BuildConfig.VERSION_NAME,
            clientBuild = BuildConfig.VERSION_CODE
        )

        SoftEtherVpnService.notificationTargetActivity = DetailActivity::class.java

        val intent = Intent(this, SoftEtherVpnService::class.java).apply {
            action = SoftEtherVpnService.ACTION_CONNECT
            putExtra(SoftEtherVpnService.EXTRA_CONFIG, config)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)

        setButtonState(R.drawable.selector_apply_button, R.string.cancel)
        binding.txtStatus.setText(R.string.softether_connecting)
        isConnecting = true
        isSoftEtherConnecting = true
        dataUtil.lastVPNConnection = conn
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, !useTcp)
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_SOFTETHER_USE_UDP, !useTcp)
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "softether")
        sendConnectVPN()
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