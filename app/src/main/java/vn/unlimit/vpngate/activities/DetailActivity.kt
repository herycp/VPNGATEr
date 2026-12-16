package vn.unlimit.vpngate.activities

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
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.util.Log
import android.view.View
import android.view.ViewGroup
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
import com.google.android.libraries.ads.mobile.sdk.banner.AdView
import com.google.android.libraries.ads.mobile.sdk.common.AdRequest
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError
import com.google.android.libraries.ads.mobile.sdk.interstitial.InterstitialAd
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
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
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.BuildConfig
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.databinding.ActivityDetailBinding
import vn.unlimit.vpngate.dialog.ConnectionUseProtocol
import vn.unlimit.vpngate.dialog.MessageDialog
import vn.unlimit.vpngate.dialog.VpnProtocolSelectionDialog
import vn.unlimit.vpngate.models.VPNGateConnection
import vn.unlimit.vpngate.provider.BaseProvider
import vn.unlimit.vpngate.utils.DataUtil
import vn.unlimit.vpngate.utils.InsetUtils
import vn.unlimit.vpngate.utils.Ipv6Ula
import vn.unlimit.vpngate.utils.NotificationUtil
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader

class DetailActivity : AppCompatActivity(), View.OnClickListener, VpnStatus.StateListener,
    ByteCountListener {
    private val mConnection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(
            className: ComponentName,
            service: IBinder
        ) {
            mVPNService = IOpenVPNServiceInternal.Stub.asInterface(service)
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            mVPNService = null
        }
    }
    private lateinit var dataUtil: DataUtil
    private var mVpnGateConnection: VPNGateConnection? = null
    private lateinit var vpnProfile: VpnProfile
    private var mInterstitialAd: InterstitialAd? = null
    private var adViewBellow: AdView? = null
    private lateinit var prefs: SharedPreferences
    private lateinit var listener: OnSharedPreferenceChangeListener
    private var isConnecting = false
    private var isAuthFailed = false
    private var isShowAds = false
    private var isSSTPConnectOrDisconnecting = false
    private var isSSTPConnected = false
    private var isFullScreenAdLoaded = false
    private lateinit var binding: ActivityDetailBinding
    private lateinit var excludeAppsManager: vn.unlimit.vpngate.utils.ExcludeAppsManager
    private var isSoftEtherConnected = false
    @Volatile
    private var isSoftEtherConnecting = false
    private var lastDisconnectTime: Long = 0
    private val disconnectCooldownMS = 1000L
    private var pendingSoftEtherUseTcp: Boolean = true
    private var notificationPermissionRequested = false
    private var adMobInitRunnable: Runnable? = null
    private var interstitialInitRunnable: Runnable? = null

    private fun logEventSafe(name: String, params: Bundle) {
        try {
            FirebaseAnalytics.getInstance(applicationContext).logEvent(name, params)
        } catch (_: Throwable) {
        }
    }

    private val softEtherStateListener = object : SoftEtherVpnService.StateListener {
        override fun onSoftEtherStateChanged(state: String, assignedIp: String) {
            Log.d(TAG, if (assignedIp.isNotEmpty()) "SoftEther state: $state ip=$assignedIp" else "SoftEther state: $state")

            if ((state == SoftEtherVpnService.STATE_DISCONNECTED || state == SoftEtherVpnService.STATE_ERROR)
                && !isSoftEtherConnected && !isSoftEtherConnecting) {
                return
            }

            when (state) {
                SoftEtherVpnService.STATE_CONNECTING -> {
                    isSoftEtherConnected = false
                    isConnecting = true
                    isSoftEtherConnecting = true
                    binding.btnConnect.background = ResourcesCompat.getDrawable(
                        resources, R.drawable.selector_apply_button, null
                    )
                    binding.btnConnect.text = getString(R.string.cancel)
                    binding.txtStatus.text = getString(R.string.softether_connecting)
                    binding.txtNetStats.visibility = View.GONE
                    binding.txtCheckIp.visibility = View.GONE
                }
                SoftEtherVpnService.STATE_TLS_HANDSHAKE -> {
                    isSoftEtherConnected = false
                    isConnecting = true
                    isSoftEtherConnecting = true
                    binding.btnConnect.background = ResourcesCompat.getDrawable(
                        resources, R.drawable.selector_apply_button, null
                    )
                    binding.btnConnect.text = getString(R.string.cancel)
                    binding.txtStatus.text = getString(R.string.softether_tls_handshake)
                    binding.txtNetStats.visibility = View.GONE
                    binding.txtCheckIp.visibility = View.GONE
                }
                SoftEtherVpnService.STATE_PROTOCOL_HANDSHAKE -> {
                    isSoftEtherConnected = false
                    isConnecting = true
                    isSoftEtherConnecting = true
                    binding.btnConnect.background = ResourcesCompat.getDrawable(
                        resources, R.drawable.selector_apply_button, null
                    )
                    binding.btnConnect.text = getString(R.string.cancel)
                    binding.txtStatus.text = getString(R.string.softether_protocol_handshake)
                    binding.txtNetStats.visibility = View.GONE
                    binding.txtCheckIp.visibility = View.GONE
                }
                SoftEtherVpnService.STATE_AUTHENTICATING -> {
                    isSoftEtherConnected = false
                    isConnecting = true
                    isSoftEtherConnecting = true
                    binding.btnConnect.background = ResourcesCompat.getDrawable(
                        resources, R.drawable.selector_apply_button, null
                    )
                    binding.btnConnect.text = getString(R.string.cancel)
                    binding.txtStatus.text = getString(R.string.softether_authenticating)
                    binding.txtNetStats.visibility = View.GONE
                    binding.txtCheckIp.visibility = View.GONE
                }
                SoftEtherVpnService.STATE_SESSION_SETUP -> {
                    isSoftEtherConnected = false
                    isConnecting = true
                    isSoftEtherConnecting = true
                    binding.btnConnect.background = ResourcesCompat.getDrawable(
                        resources, R.drawable.selector_apply_button, null
                    )
                    binding.btnConnect.text = getString(R.string.cancel)
                    binding.txtStatus.text = getString(R.string.softether_session_setup)
                    binding.txtNetStats.visibility = View.GONE
                    binding.txtCheckIp.visibility = View.GONE
                }
                SoftEtherVpnService.STATE_CONNECTED -> {
                    isSoftEtherConnected = true
                    isConnecting = false
                    isSoftEtherConnecting = false
                    if (isCurrent) {
                        binding.btnConnect.background = ResourcesCompat.getDrawable(
                            resources, R.drawable.selector_red_button, null
                        )
                        binding.btnConnect.text = getString(R.string.disconnect)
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
                    binding.btnConnect.background = ResourcesCompat.getDrawable(
                        resources, R.drawable.selector_primary_button, null
                    )
                    binding.btnConnect.text = getString(R.string.connect_to_this_server)
                    binding.txtStatus.text = getString(R.string.softether_disconnecting)
                    binding.txtNetStats.visibility = View.GONE
                    binding.txtCheckIp.visibility = View.GONE
                }
                SoftEtherVpnService.STATE_DISCONNECTED -> {
                    isSoftEtherConnected = false
                    isConnecting = false
                    isSoftEtherConnecting = false
                    binding.btnConnect.background = ResourcesCompat.getDrawable(
                        resources, R.drawable.selector_primary_button, null
                    )
                    binding.btnConnect.text = getString(R.string.connect_to_this_server)
                    binding.txtStatus.text = getString(R.string.softether_disconnected)
                    binding.txtNetStats.visibility = View.GONE
                    binding.txtCheckIp.visibility = View.GONE
                }
                SoftEtherVpnService.STATE_ERROR -> {
                    isSoftEtherConnected = false
                    isConnecting = false
                    isSoftEtherConnecting = false
                    binding.btnConnect.background = ResourcesCompat.getDrawable(
                        resources, R.drawable.selector_primary_button, null
                    )
                    binding.btnConnect.text = getString(R.string.retry_connect)
                    binding.txtStatus.text = getString(R.string.softether_disconnected_by_error)
                    binding.txtNetStats.visibility = View.GONE
                    binding.txtCheckIp.visibility = View.GONE
                }
                else -> Log.w(TAG, "Unknown SoftEther state: $state")
            }
        }
    }

    private val softEtherTrafficListener = object : SoftEtherVpnService.TrafficListener {
        override fun onSoftEtherTrafficUpdated(snapshot: SoftEtherTrafficSnapshot) {
            if (!isSoftEtherConnected || !isCurrent) return
            renderSoftEtherTraffic(snapshot)
        }
    }

    private val sstpTrafficListener = object : SstpVpnService.TrafficListener {
        override fun onSstpTrafficUpdated(snapshot: SstpTrafficSnapshot) {
            if (!isSSTPConnected || !isCurrent) return
            renderSstpTraffic(snapshot)
        }
    }

    private fun renderSoftEtherTraffic(snapshot: SoftEtherTrafficSnapshot) {
        binding.txtNetStats.visibility = View.VISIBLE
        binding.txtNetStats.text = String.format(
            getString(de.blinkt.openvpn.R.string.statusline_bytecount),
            OpenVPNService.humanReadableByteCount(snapshot.inBytes, false, resources),
            OpenVPNService.humanReadableByteCount(snapshot.inBytesPerSecond(), true, resources),
            OpenVPNService.humanReadableByteCount(snapshot.outBytes, false, resources),
            OpenVPNService.humanReadableByteCount(snapshot.outBytesPerSecond(), true, resources)
        )
    }

    private fun renderSstpTraffic(snapshot: SstpTrafficSnapshot) {
        binding.txtNetStats.visibility = View.VISIBLE
        binding.txtNetStats.text = String.format(
            getString(de.blinkt.openvpn.R.string.statusline_bytecount),
            OpenVPNService.humanReadableByteCount(snapshot.inBytes, false, resources),
            OpenVPNService.humanReadableByteCount(snapshot.inBytesPerSecond(), true, resources),
            OpenVPNService.humanReadableByteCount(snapshot.outBytes, false, resources),
            OpenVPNService.humanReadableByteCount(snapshot.outBytesPerSecond(), true, resources)
        )
    }

    private fun startVpnSSTPService(action: String) {
        if (action == ACTION_VPN_CONNECT) {
            val isStartUpDetail = dataUtil.getIntSetting(DataUtil.SETTING_STARTUP_SCREEN, 0) == 0
            val targetClass = if (isStartUpDetail) DetailActivity::class.java else MainActivity::class.java
            SstpVpnService.notificationTargetActivity = targetClass
            SstpVpnService.mDisplaySpeed =
                dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, true)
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
        listener =
            OnSharedPreferenceChangeListener { _: SharedPreferences?, key: String? ->
                if (OscPrefKey.ROOT_STATE.toString() == key) {
                    val newState = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
                    if (!newState) {
                        if (isSSTPConnectOrDisconnecting) {
                            if (isSSTPConnected) {
                                binding.txtStatus.setText(R.string.sstp_disconnected)
                            } else {
                                binding.txtStatus.setText(R.string.canceled)
                            }
                        } else {
                            binding.txtStatus.setText(R.string.sstp_disconnected_by_error)
                        }
                        isSSTPConnected = false
                        isConnecting = false
                        isSSTPConnectOrDisconnecting = false
                        binding.txtCheckIp.visibility = View.GONE
                        binding.txtNetStats.visibility = View.GONE
                        binding.btnConnect.background = ResourcesCompat.getDrawable(
                            resources, R.drawable.selector_primary_button, null
                        )
                        binding.btnConnect.setText(R.string.connect_to_this_server)
                    }
                }
                if (OscPrefKey.HOME_CONNECTED_IP.toString() == key) {
                    val connectedIp = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "")
                    if (connectedIp!!.isNotEmpty()) {
                        isSSTPConnected = true
                        isConnecting = false
                        isSSTPConnectOrDisconnecting = false
                        dataUtil.setBooleanSetting(DataUtil.IS_LAST_CONNECTED_PAID, false)
                        val sstpHostName = prefs.getString(OscPrefKey.HOME_HOSTNAME.toString(), "")
                        if (mVpnGateConnection != null && sstpHostName == mVpnGateConnection!!.calculateHostName) {
                            binding.txtStatus.text = getString(R.string.sstp_connected, connectedIp)
                            binding.txtCheckIp.visibility = View.VISIBLE
                            renderSstpTraffic(SstpVpnService.currentTrafficSnapshot)
                            binding.btnConnect.background = ResourcesCompat.getDrawable(
                                resources, R.drawable.selector_red_button, null
                            )
                            binding.btnConnect.setText(R.string.disconnect)
                        }
                        val intent = Intent(BaseProvider.ACTION.ACTION_CONNECT_VPN)
                        sendBroadcast(intent)
                    }
                }
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        isSSTPConnected = prefs.getBoolean(OscPrefKey.ROOT_STATE.toString(), false)
        val sstpHostName = prefs.getString(OscPrefKey.HOME_HOSTNAME.toString(), "")
        if (isSSTPConnected && mVpnGateConnection != null && sstpHostName == mVpnGateConnection!!.calculateHostName) {
            binding.txtCheckIp.visibility = View.VISIBLE
            renderSstpTraffic(SstpVpnService.currentTrafficSnapshot)
            binding.btnConnect.background = ResourcesCompat.getDrawable(
                resources, R.drawable.selector_red_button, null
            )
            binding.btnConnect.setText(R.string.disconnect)
        }
    }

    @SuppressLint("SetTextI18n")
    public override fun onCreate(savedInstanceState: Bundle?) {
        @Suppress("DEPRECATION")
        window.decorView
        super.onCreate(savedInstanceState)
        dataUtil = (application as App).dataUtil!!
        excludeAppsManager = vn.unlimit.vpngate.utils.ExcludeAppsManager(this)

        if (intent.action == SoftEtherVpnService.ACTION_DISCONNECT) {
            Log.d(TAG, "Disconnect action from notification")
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
            val params = Bundle()
            params.putString("from", "Notification")
            params.putString("ip", mVpnGateConnection?.ip)
            params.putString("hostname", mVpnGateConnection?.calculateHostName)
            params.putString("country", mVpnGateConnection?.countryLong)
            logEventSafe("Open_Detail", params)
        } else {
            mVpnGateConnection = IntentCompat.getParcelableExtra(
                intent, BaseProvider.PASS_DETAIL_VPN_CONNECTION,
                VPNGateConnection::class.java
            )
        }
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT))
        binding = ActivityDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        val initialRootLeft = binding.root.paddingLeft
        val initialRootRight = binding.root.paddingRight
        val initialNavHeight = binding.navDetail.layoutParams.height
        val initialNavTop = binding.navDetail.paddingTop
        val initialNavLeft = binding.navDetail.paddingLeft
        val initialNavRight = binding.navDetail.paddingRight
        val initialNavBottom = binding.navDetail.paddingBottom
        val initialBackTopMargin = (binding.btnBack.layoutParams as RelativeLayout.LayoutParams).topMargin
        val initialScrollBottom = binding.scrollView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val insets = InsetUtils.getSystemBarsInsets(windowInsets)
            binding.root.updatePadding(
                left = initialRootLeft + insets.left,
                right = initialRootRight + insets.right
            )
            binding.navDetail.updateLayoutParams {
                height = initialNavHeight + insets.top
            }
            binding.navDetail.updatePadding(
                top = initialNavTop,
                left = initialNavLeft + insets.left,
                right = initialNavRight + insets.right,
                bottom = initialNavBottom
            )
            binding.btnBack.updateLayoutParams<RelativeLayout.LayoutParams> {
                addRule(RelativeLayout.CENTER_VERTICAL, 0)
                addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE)
                topMargin = initialBackTopMargin + initialNavTop + insets.top
            }
            binding.scrollView.updatePadding(bottom = initialScrollBottom + insets.bottom)
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.root)
        excludeAppsManager.setCallback(object : vn.unlimit.vpngate.utils.ExcludeAppsManager.ExcludeAppsCallback {
            override fun updateButtonText(count: Int) {
                binding.btnExcludeApps.text = getString(R.string.exclude_apps_text, count)
            }

            override fun restartVpnIfRunning() {
                var vpnRestarted = false
                val useUdp = dataUtil.getBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, false)
                if (isCurrent && checkStatus()) {
                    stopVpn()
                    Handler(mainLooper).postDelayed({
                        handleConnection(useUdp)
                    }, 500)
                    vpnRestarted = true
                } else if (isSSTPConnected) {
                    startVpnSSTPService(ACTION_VPN_DISCONNECT)
                    Handler(mainLooper).postDelayed({
                        connectSSTPVPN()
                    }, 500)
                    vpnRestarted = true
                } else if (isSoftEtherConnected || isSoftEtherConnecting) {
                    disconnectSoftEther()
                    Handler(mainLooper).postDelayed({
                        startSoftEtherConnection(!useUdp)
                    }, 500)
                    vpnRestarted = true
                }

                if (vpnRestarted) {
                    Toast.makeText(this@DetailActivity, getString(R.string.vpn_restarted_for_settings), Toast.LENGTH_LONG).show()
                }
            }
        })

        binding.btnSaveConfigFile.setOnClickListener(this)
        binding.btnInstallOpenvpn.setOnClickListener(this)
        binding.btnBack.setOnClickListener(this)
        binding.btnConnect.setOnClickListener(this)
        binding.txtCheckIp.setOnClickListener(this)
        binding.btnL2tpConnect.setOnClickListener(this)
        binding.btnExcludeApps.setOnClickListener(this)
        excludeAppsManager.updateExcludeAppsButtonText { text ->
            binding.btnExcludeApps.text = text
        }
        initAdMob()
        initInterstitialAd()
        initSSTP()
        bindData()
        VpnStatus.addStateListener(this)
        VpnStatus.addByteCountListener(this)
        binding.txtStatus.text = ""
        binding.scrollView.viewTreeObserver.addOnGlobalLayoutListener(
            object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    binding.scrollView.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    adjustAdPosition()
                }
            }
        )
    }

    private fun initAdMob() {
        if (!dataUtil.hasAds()) return
        val runnable = Runnable {
            if (isFinishing || isDestroyed) return@Runnable
            try {
                adViewBellow = AdView(applicationContext)
                binding.adContainerFixed.addView(adViewBellow)
                val bannerAdRequest = com.google.android.libraries.ads.mobile.sdk.banner.BannerAdRequest.Builder(
                    getString(R.string.admob_banner_bellow_detail),
                    com.google.android.libraries.ads.mobile.sdk.banner.AdSize.LARGE_BANNER
                ).build()
                adViewBellow!!.loadAd(bannerAdRequest, object : com.google.android.libraries.ads.mobile.sdk.common.AdLoadCallback<com.google.android.libraries.ads.mobile.sdk.banner.BannerAd> {
                    override fun onAdLoaded(ad: com.google.android.libraries.ads.mobile.sdk.banner.BannerAd) {
                        Log.d(TAG, "Banner ad loaded")
                        runOnUiThread { adjustAdPosition() }
                    }

                    override fun onAdFailedToLoad(adError: LoadAdError) {
                        runOnUiThread {
                            adViewBellow?.visibility = View.GONE
                            binding.adContainerFixed.visibility = View.GONE
                            binding.adContainerInline.visibility = View.GONE
                        }
                    }
                })
            } catch (e: Exception) {
                Log.e(TAG, "initAdMob error", e)
            }
        }
        adMobInitRunnable = runnable
        App.runWhenInitialized(runnable)
    }

    private fun adjustAdPosition() {
        if (!dataUtil.hasAds() || adViewBellow == null) return
        val scrollViewHeight = binding.scrollView.height
        val contentHeight = binding.lnContentDetail.height
        if (scrollViewHeight == 0 || contentHeight == 0) return
        if (contentHeight <= scrollViewHeight) {
            binding.adContainerFixed.visibility = View.GONE
            binding.adContainerInline.visibility = View.VISIBLE
            if (adViewBellow?.parent !== binding.adContainerInline) {
                (adViewBellow?.parent as? ViewGroup)?.removeView(adViewBellow)
                binding.adContainerInline.addView(adViewBellow)
            }
        } else {
            binding.adContainerInline.visibility = View.GONE
            binding.adContainerFixed.visibility = View.VISIBLE
            if (adViewBellow?.parent !== binding.adContainerFixed) {
                (adViewBellow?.parent as? ViewGroup)?.removeView(adViewBellow)
                binding.adContainerFixed.addView(adViewBellow)
            }
            val adHeight = binding.adContainerFixed.height
            binding.lnContentDetail.setPadding(0, 0, 0, adHeight)
        }
    }

    public override fun onDestroy() {
        super.onDestroy()
        adMobInitRunnable?.let { App.cancelPendingCallbacks(it) }
        interstitialInitRunnable?.let { App.cancelPendingCallbacks(it) }
        VpnStatus.removeStateListener(this)
        VpnStatus.removeByteCountListener(this)
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    override fun setConnectedVPN(uuid: String) {
        // Do nothing
    }

    override fun updateState(
        state: String,
        logmessage: String,
        localizedResId: Int,
        status: ConnectionStatus,
        intent: Intent?
    ) {
        runOnUiThread {
            try {
                if (isSoftEtherConnected || isSoftEtherConnecting || isSSTPConnected || isSSTPConnectOrDisconnecting) return@runOnUiThread

                binding.txtStatus.text = VpnStatus.getLastCleanLogMessage(this)
                when (status) {
                    ConnectionStatus.LEVEL_CONNECTED -> {
                        if (isCurrent) {
                            binding.btnConnect.background = ResourcesCompat.getDrawable(
                                resources, R.drawable.selector_red_button, null
                            )
                            binding.btnConnect.text = getString(R.string.disconnect)
                            binding.txtNetStats.visibility = View.VISIBLE
                            if (isConnecting && mVpnGateConnection!!.message!!.isNotEmpty() && dataUtil.getIntSetting(
                                    DataUtil.SETTING_HIDE_OPERATOR_MESSAGE_COUNT,
                                    0
                                ) == 0
                            ) {
                                val messageDialog = MessageDialog.newInstance(
                                    mVpnGateConnection!!.message, dataUtil
                                )
                                if (!isFinishing && !isDestroyed) {
                                    messageDialog.show(
                                        supportFragmentManager,
                                        MessageDialog::class.java.name
                                    )
                                } else if (!isFinishing) {
                                    messageDialog.show(
                                        supportFragmentManager,
                                        MessageDialog::class.java.name
                                    )
                                }
                            }
                            val isStartUpDetail =
                                dataUtil.getIntSetting(DataUtil.SETTING_STARTUP_SCREEN, 0) == 0
                            OpenVPNService.setNotificationActivityClass(if (isStartUpDetail) DetailActivity::class.java else MainActivity::class.java)
                            dataUtil.setBooleanSetting(DataUtil.IS_LAST_CONNECTED_PAID, false)
                        }
                        isConnecting = false
                        isAuthFailed = false
                        binding.txtCheckIp.visibility = View.VISIBLE
                    }

                    ConnectionStatus.LEVEL_NOTCONNECTED -> if (!isConnecting && !isAuthFailed) {
                        if (!isSSTPConnected) {
                            binding.txtCheckIp.visibility = View.GONE
                        }
                        binding.btnConnect.setText(R.string.connect_to_this_server)
                        binding.btnConnect.background = ResourcesCompat.getDrawable(
                            resources, R.drawable.selector_primary_button, null
                        )
                        binding.txtStatus.setText(R.string.disconnected)
                        binding.txtNetStats.visibility = View.GONE
                    }

                    ConnectionStatus.LEVEL_AUTH_FAILED -> {
                        isAuthFailed = true
                        binding.btnConnect.text = getString(R.string.retry_connect)
                        val params = Bundle()
                        params.putString("ip", mVpnGateConnection!!.ip)
                        params.putString("hostname", mVpnGateConnection!!.calculateHostName)
                        params.putString("country", mVpnGateConnection!!.countryLong)
                        logEventSafe("Connect_Error", params)
                        binding.btnConnect.background = ResourcesCompat.getDrawable(
                            resources, R.drawable.selector_primary_button, null
                        )
                        binding.txtStatus.text = resources.getString(R.string.vpn_auth_failure)
                        binding.txtCheckIp.visibility = View.GONE
                        isConnecting = false
                    }

                    else -> binding.txtCheckIp.visibility = View.GONE
                }
                if (dataUtil.getBooleanSetting(DataUtil.USER_ALLOWED_VPN, false) && !isShowAds) {
                    loadAds()
                }
            } catch (e: Exception) {
                Log.e(TAG, "UpdateState error", e)
            }
        }
    }

    @SuppressLint("UseCompatLoadingForDrawables", "SetTextI18n")
    private fun bindData() {
        if (mVpnGateConnection != null) {
            try {
                val conn = mVpnGateConnection!!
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

                val supportedBadges = mutableListOf<String>()

                // 1. SoftEther TCP & UDP
                if (conn.seTcpPort > 0) {
                    binding.lnSoftetherTcp.visibility = View.VISIBLE
                    binding.txtSoftetherTcpPort.text = "Port ${conn.seTcpPort}"
                    supportedBadges.add("SoftEther TCP")
                } else {
                    binding.lnSoftetherTcp.visibility = View.GONE
                }

                if (conn.seUdpPort > 0) {
                    binding.lnSoftetherUdp.visibility = View.VISIBLE
                    binding.txtSoftetherUdpPort.text = "Port ${conn.seUdpPort}"
                    supportedBadges.add("SoftEther UDP")
                } else {
                    binding.lnSoftetherUdp.visibility = View.GONE
                }

                // 2. OpenVPN TCP & UDP
                val hasOpenVpnTcp = conn.tcpPort > 0 && conn.openVpnConfigData != null
                val hasOpenVpnConfigOnly = conn.openVpnConfigData != null && conn.tcpPort == 0 && conn.udpPort == 0
                if (hasOpenVpnTcp) {
                    binding.lnTcp.visibility = View.VISIBLE
                    binding.txtTcpPort.text = "Port ${conn.tcpPort}"
                    supportedBadges.add("OpenVPN TCP")
                } else if (hasOpenVpnConfigOnly) {
                    binding.lnTcp.visibility = View.VISIBLE
                    binding.txtTcpPort.text = "Tersedia (Auto)"
                    supportedBadges.add("OpenVPN")
                } else {
                    binding.lnTcp.visibility = View.GONE
                }

                if (conn.udpPort > 0) {
                    binding.lnUdp.visibility = View.VISIBLE
                    binding.txtUdpPort.text = "Port ${conn.udpPort}"
                    supportedBadges.add("OpenVPN UDP")
                } else {
                    binding.lnUdp.visibility = View.GONE
                }

                // 3. MS-SSTP
                if (conn.isSSTPSupport()) {
                    binding.lnSstp.visibility = View.VISIBLE
                    binding.txtSstpSupport.text = if (conn.tcpPort > 0) "Aktif (Port ${conn.tcpPort})" else "Aktif"
                    supportedBadges.add("MS-SSTP")
                } else {
                    binding.lnSstp.visibility = View.GONE
                }

                // 4. L2TP/IPsec (Sembunyikan otomatis di Android 13 / API 33 ke atas)
                val isAndroid13Plus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                if (conn.isL2TPSupport() && !isAndroid13Plus) {
                    binding.lnL2tp.visibility = View.VISIBLE
                    binding.txtL2tpSupport.text = getString(R.string.l2tp_supported)
                    binding.lnL2tpBtn.visibility = View.VISIBLE
                    supportedBadges.add("L2TP")
                } else {
                    binding.lnL2tp.visibility = View.GONE
                    binding.lnL2tpBtn.visibility = View.GONE
                }

                binding.txtSupportedProtocolsBadge.text = if (supportedBadges.isNotEmpty()) {
                    supportedBadges.joinToString("  •  ")
                } else {
                    "Standar VPN"
                }
                binding.txtSupportedProtocolsBadge.setOnClickListener {
                    if (!isConnecting && !isSoftEtherConnected && !isSSTPConnected && !checkStatus()) {
                        showVpnProtocolSelectionDialog()
                    }
                }

                if (isCurrent && (checkStatus() || isSSTPConnected || isSoftEtherConnected)) {
                    binding.btnConnect.text = resources.getString(R.string.disconnect)
                    binding.btnConnect.background =
                        resources.getDrawable(R.drawable.selector_red_button, resources.newTheme())

                    if (isSSTPConnected) {
                        val connectedIp = prefs.getString(OscPrefKey.HOME_CONNECTED_IP.toString(), "")
                        if (!connectedIp.isNullOrEmpty()) {
                            binding.txtStatus.text = getString(R.string.sstp_connected, connectedIp)
                        } else {
                            binding.txtStatus.text = getString(R.string.sstp_connecting)
                        }
                        binding.txtNetStats.visibility = View.VISIBLE
                        renderSstpTraffic(SstpVpnService.currentTrafficSnapshot)
                    } else {
                        binding.txtStatus.text = VpnStatus.getLastCleanLogMessage(this)
                        binding.txtNetStats.visibility = View.VISIBLE
                        if (isSoftEtherConnected) {
                            renderSoftEtherTraffic(SoftEtherVpnService.currentTrafficSnapshot)
                        }
                    }
                    binding.txtCheckIp.visibility = View.VISIBLE
                } else {
                    binding.txtNetStats.visibility = View.GONE
                }
            } catch (e: Exception) {
                Log.e(TAG, "bindData error", e)
            }
        }
    }

    private val isCurrent: Boolean
        get() {
            val vpnGateConnection = dataUtil.lastVPNConnection
            return vpnGateConnection != null && mVpnGateConnection != null && vpnGateConnection.name == mVpnGateConnection!!.name
        }

    public override fun onResume() {
        super.onResume()

        SoftEtherVpnService.addStateListener(softEtherStateListener)
        SoftEtherVpnService.addTrafficListener(softEtherTrafficListener)
        SstpVpnService.addTrafficListener(sstpTrafficListener)

        try {
            Handler(Looper.getMainLooper()).postDelayed({
                val intent = Intent(this, OpenVPNService::class.java)
                OpenVPNService.mDisplaySpeed =
                    dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, true)
                SoftEtherVpnService.mDisplaySpeed =
                    dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, true)
                SstpVpnService.mDisplaySpeed =
                    dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, true)
                intent.action = OpenVPNService.START_SERVICE
                bindService(intent, mConnection, BIND_AUTO_CREATE)
            }, 300)
            if (!App.isImportToOpenVPN) {
                binding.btnInstallOpenvpn.visibility = View.GONE
                binding.btnSaveConfigFile.visibility = View.GONE
                binding.btnConnect.visibility = View.VISIBLE
            } else {
                binding.btnConnect.visibility = View.GONE
                if (dataUtil.hasOpenVPNInstalled()) {
                    binding.btnSaveConfigFile.visibility = View.VISIBLE
                    binding.btnInstallOpenvpn.visibility = View.GONE
                } else {
                    binding.btnSaveConfigFile.visibility = View.GONE
                    binding.btnInstallOpenvpn.visibility = View.VISIBLE
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "onResume error", e)
        }
    }

    public override fun onPause() {
        try {
            super.onPause()
            SoftEtherVpnService.removeStateListener(softEtherStateListener)
            SoftEtherVpnService.removeTrafficListener(softEtherTrafficListener)
            SstpVpnService.removeTrafficListener(sstpTrafficListener)
            TotalTraffic.saveTotal(this)
            unbindService(mConnection)
        } catch (e: Exception) {
            Log.e(TAG, "onPause error", e)
        }
    }

    private fun handleImport(useUdp: Boolean) {
        loadAds()
        val data = if (useUdp) {
            mVpnGateConnection!!.openVpnConfigDataUdp
        } else {
            mVpnGateConnection!!.getOpenVpnConfigDataString()
        }
        try {
            while (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    100
                )
            }
            val fileName = mVpnGateConnection!!.getName(useUdp) + ".ovpn"
            val writeFile = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                fileName
            )
            val fileOutputStream = FileOutputStream(writeFile)
            fileOutputStream.write(data!!.toByteArray())
            Toast.makeText(
                applicationContext,
                getString(R.string.saved_ovpn_file_in, "Download/$fileName"),
                Toast.LENGTH_LONG
            ).show()
            val handler = Handler(Looper.getMainLooper())
            handler.postDelayed({
                val packageManager = packageManager
                val intent = packageManager.getLaunchIntentForPackage("net.openvpn.openvpn")
                if (intent != null) {
                    intent.action = Intent.ACTION_VIEW
                    startActivity(intent)
                }
            }, 500)
        } catch (e: Exception) {
            Log.e(TAG, "handleImport error", e)
        }
    }

    private fun handleConnection(useUdp: Boolean) {
        loadAds()
        if (isSSTPConnected) {
            startVpnSSTPService(ACTION_VPN_DISCONNECT)
        }
        val needToStopSoftEther = isSoftEtherConnected || isSoftEtherConnecting
        if (needToStopSoftEther) {
            disconnectSoftEther()
        }
        if (checkStatus()) {
            stopVpn()
            val params = Bundle()
            params.putString("type", "replace current")
            params.putString("hostname", mVpnGateConnection!!.calculateHostName)
            params.putString("ip", mVpnGateConnection!!.ip)
            params.putString("country", mVpnGateConnection!!.countryLong)
            logEventSafe("Connect_VPN", params)
            binding.txtCheckIp.visibility = View.GONE
            Handler(Looper.getMainLooper()).postDelayed(
                { prepareVpn(useUdp) },
                if (needToStopSoftEther) 1000L else 500L
            )
        } else {
            val params = Bundle()
            params.putString("type", "connect new")
            params.putString("hostname", mVpnGateConnection!!.calculateHostName)
            params.putString("ip", mVpnGateConnection!!.ip)
            params.putString("country", mVpnGateConnection!!.countryLong)
            logEventSafe("Connect_VPN", params)
            if (needToStopSoftEther) {
                binding.txtCheckIp.visibility = View.GONE
                Handler(Looper.getMainLooper()).postDelayed({ prepareVpn(useUdp) }, 1000L)
            } else {
                prepareVpn(useUdp)
            }
        }
        binding.btnConnect.background = ResourcesCompat.getDrawable(
            resources,
            R.drawable.selector_apply_button,
            null
        )
        binding.txtStatus.text = getString(R.string.connecting)
        isConnecting = true
        binding.btnConnect.setText(R.string.cancel)
        dataUtil.lastVPNConnection = mVpnGateConnection
        sendConnectVPN()
    }

    @SuppressLint("UseCompatLoadingForDrawables")
    override fun onClick(view: View) {
        try {
            if (view == binding.btnBack) {
                finish()
                return
            }
            if (view == binding.btnConnect) {
                if (!isConnecting) {
                    if (isSoftEtherConnected && isCurrent) {
                        disconnectSoftEther()
                        binding.btnConnect.background = ResourcesCompat.getDrawable(
                            resources, R.drawable.selector_primary_button, null
                        )
                        binding.btnConnect.text = getString(R.string.connect_to_this_server)
                        binding.txtStatus.text = getString(R.string.softether_disconnecting)
                        binding.txtNetStats.visibility = View.GONE
                        binding.txtCheckIp.visibility = View.GONE
                    } else if (isSSTPConnected) {
                        handleSSTPBtn()
                    } else if (checkStatus() && isCurrent) {
                        val params = Bundle()
                        params.putString("type", "disconnect current")
                        params.putString("hostname", mVpnGateConnection!!.calculateHostName)
                        params.putString("ip", mVpnGateConnection!!.ip)
                        params.putString("country", mVpnGateConnection!!.countryLong)
                        logEventSafe("Disconnect_VPN", params)
                        stopVpn()
                        binding.btnConnect.background =
                            resources.getDrawable(R.drawable.selector_primary_button, resources.newTheme())
                        binding.btnConnect.setText(R.string.connect_to_this_server)
                        binding.txtStatus.setText(R.string.disconnecting)
                    } else {
                        showVpnProtocolSelectionDialog()
                    }
                } else {
                    val params = Bundle()
                    params.putString("type", "cancel connect to vpn")
                    params.putString("hostname", mVpnGateConnection!!.calculateHostName)
                    params.putString("ip", mVpnGateConnection!!.ip)
                    params.putString("country", mVpnGateConnection!!.countryLong)
                    logEventSafe("Cancel_VPN", params)
                    if (isSoftEtherConnecting) {
                        disconnectSoftEther()
                    } else if (isSSTPConnectOrDisconnecting) {
                        startVpnSSTPService(ACTION_VPN_DISCONNECT)
                    } else {
                        stopVpn()
                    }
                    binding.btnConnect.background =
                        resources.getDrawable(R.drawable.selector_primary_button, resources.newTheme())
                    binding.btnConnect.setText(R.string.connect_to_this_server)
                    binding.txtStatus.text = getString(R.string.canceled)
                    isConnecting = false
                    isSoftEtherConnecting = false
                }
            } else if (view == binding.txtCheckIp) {
                val params = Bundle()
                params.putString("type", "check ip click")
                params.putString("hostname", mVpnGateConnection!!.calculateHostName)
                params.putString("ip", mVpnGateConnection!!.ip)
                params.putString("country", mVpnGateConnection!!.countryLong)
                logEventSafe("Click_Check_IP", params)
                val checkIpUrl = try {
                    FirebaseRemoteConfig.getInstance().getString("vpn_check_ip_url").ifEmpty { "https://whatismyipaddress.com/" }
                } catch (_: Throwable) {
                    "https://whatismyipaddress.com/"
                }
                val browserIntent = Intent(Intent.ACTION_VIEW, checkIpUrl.toUri())
                startActivity(browserIntent)
            } else if (view == binding.btnL2tpConnect) {
                val params = Bundle()
                params.putString("type", "connect via L2TP")
                params.putString("hostname", mVpnGateConnection!!.calculateHostName)
                params.putString("ip", mVpnGateConnection!!.ip)
                params.putString("country", mVpnGateConnection!!.countryLong)
                logEventSafe("Connect_Via_L2TP", params)
                loadAds()
                val l2tpIntent = Intent(this, L2TPConnectActivity::class.java)
                l2tpIntent.putExtra(BaseProvider.PASS_DETAIL_VPN_CONNECTION, mVpnGateConnection)
                startActivity(l2tpIntent)
            }
            if (view == binding.btnInstallOpenvpn) {
                try {
                    startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            "market://details?id=net.openvpn.openvpn".toUri()
                        )
                    )
                } catch (_: ActivityNotFoundException) {
                    startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            "https://play.google.com/store/apps/details?id=net.openvpn.openvpn".toUri()
                        )
                    )
                }
            }
            if (view == binding.btnSaveConfigFile) {
                if (mVpnGateConnection!!.tcpPort > 0 && mVpnGateConnection!!.udpPort > 0) {
                    val connectionUseProtocol =
                        ConnectionUseProtocol.newInstance(mVpnGateConnection, object: ConnectionUseProtocol.ClickResult {
                            override fun onResult(useUdp: Boolean) {
                                handleImport(useUdp)
                            }
                        })
                    if (!isFinishing && !isDestroyed) {
                        connectionUseProtocol.show(
                            supportFragmentManager,
                            ConnectionUseProtocol::class.java.name
                        )
                    } else if (!isFinishing) {
                        connectionUseProtocol.show(
                            supportFragmentManager,
                            ConnectionUseProtocol::class.java.name
                        )
                    }
                } else {
                    handleImport(false)
                }
            }
            if (view == binding.btnExcludeApps) {
                excludeAppsManager.openExcludeAppsManager(supportFragmentManager)
            }
        } catch (e: Exception) {
            Log.e(TAG, "onClick error", e)
        }
    }

    private fun connectSSTPVPN() {
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "sstp")
        val needToStopSoftEther = isSoftEtherConnected || isSoftEtherConnecting
        if (needToStopSoftEther) {
            disconnectSoftEther()
        }
        val excludedApps = App.instance?.excludedAppDao?.getAllExcludedApps() ?: emptyList()
        val excludedPackageNames = excludedApps.map { it.packageName }.toSet()

        prefs.edit {
            putString(
                OscPrefKey.HOME_HOSTNAME.toString(),
                mVpnGateConnection!!.calculateHostName
            )
            putString(
                OscPrefKey.HOME_COUNTRY.toString(),
                mVpnGateConnection!!.countryShort!!.uppercase()
            )
            putString(
                OscPrefKey.HOME_SERVER_NAME.toString(),
                mVpnGateConnection!!.getName(false)
            )
            putString(OscPrefKey.HOME_USERNAME.toString(), "vpn")
            putString(OscPrefKey.HOME_PASSWORD.toString(), "vpn")
            putString(OscPrefKey.SSL_PORT.toString(), mVpnGateConnection!!.tcpPort.toString())
            putStringSet(OscPrefKey.ROUTE_EXCLUDED_APPS.toString(), excludedPackageNames)
            putBoolean(OscPrefKey.PPP_IPv6_ENABLED.toString(), true)
            putString(OscPrefKey.HOME_ULA_V6.toString(), Ipv6Ula.getOrDerive(this@DetailActivity))
        }
        isConnecting = true
        binding.btnConnect.background = ResourcesCompat.getDrawable(
            resources, R.drawable.selector_apply_button, null
        )
        binding.btnConnect.setText(R.string.cancel)
        binding.txtStatus.setText(R.string.sstp_connecting)
        loadAds()
        if (needToStopSoftEther) {
            Handler(mainLooper).postDelayed({
                if (!isFinishing && !isDestroyed) {
                    startVpnSSTPService(ACTION_VPN_CONNECT)
                }
            }, 1000L)
        } else {
            startVpnSSTPService(ACTION_VPN_CONNECT)
        }
    }

    private val startActivityIntentSSTPVPN: ActivityResultLauncher<Intent> = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        handleActivityResult(START_VPN_SSTP, it.resultCode)
    }

    private val startActivityIntentSoftEther: ActivityResultLauncher<Intent> = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (it.resultCode == RESULT_OK) {
            startSoftEtherConnection()
        }
    }

    private fun startSSTPVPN() {
        if (checkStatus()) {
            stopVpn()
        }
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
        isSSTPConnectOrDisconnecting = true
        val params = Bundle()
        params.putString("hostname", mVpnGateConnection!!.calculateHostName)
        params.putString("ip", mVpnGateConnection!!.ip)
        params.putString("country", mVpnGateConnection!!.countryLong)
        val sstpHostName = prefs.getString(OscPrefKey.HOME_HOSTNAME.toString(), "")
        if (isSSTPConnected && sstpHostName != mVpnGateConnection!!.calculateHostName) {
            startVpnSSTPService(ACTION_VPN_DISCONNECT)
            params.putString("type", "replace connect via MS-SSTP")
            binding.txtCheckIp.visibility = View.GONE
            Handler(mainLooper).postDelayed({ this.connectSSTPVPN() }, 100)
        } else if (!isSSTPConnected && !isConnecting) {
            params.putString("type", "connect via MS-SSTP")
            logEventSafe("Connect_Via_SSTP", params)
            dataUtil.lastVPNConnection = mVpnGateConnection
            startSSTPVPN()
        } else {
            params.putString("type", "cancel MS-SSTP")
            logEventSafe("Cancel_Via_SSTP", params)
            startVpnSSTPService(ACTION_VPN_DISCONNECT)
            isConnecting = false
            binding.btnConnect.background = ResourcesCompat.getDrawable(
                resources, R.drawable.selector_primary_button, null
            )
            binding.btnConnect.setText(R.string.connect_to_this_server)
            binding.txtStatus.setText(R.string.sstp_disconnecting)
        }
    }

    private fun initInterstitialAd() {
        if (!dataUtil.hasAds()) return
        val runnable = Runnable {
            if (isFinishing || isDestroyed) return@Runnable
            try {
                val adRequest = AdRequest.Builder(getString(R.string.admob_full_screen_detail)).build()
                InterstitialAd.load(
                    adRequest,
                    object : com.google.android.libraries.ads.mobile.sdk.common.AdLoadCallback<InterstitialAd> {
                        override fun onAdLoaded(interstitialAd: InterstitialAd) {
                            isFullScreenAdLoaded = true
                            mInterstitialAd = interstitialAd
                            Log.e(TAG, "Full screen ads loaded")
                        }

                        override fun onAdFailedToLoad(adError: LoadAdError) {
                            isFullScreenAdLoaded = false
                            mInterstitialAd = null
                            Log.e(TAG, String.format("Full screen ads failed to load %s", adError))
                        }
                    })
            } catch (e: Exception) {
                Log.e(TAG, "initInterstitialAd error", e)
            }
        }
        interstitialInitRunnable = runnable
        App.runWhenInitialized(runnable)
    }

    private fun loadAds() {
        try {
            if (dataUtil.hasAds() && App.isMobileAdsInitialized && dataUtil.getBooleanSetting(
                    DataUtil.USER_ALLOWED_VPN,
                    false
                ) && isFullScreenAdLoaded && mInterstitialAd != null
            ) {
                isShowAds = true
                isFullScreenAdLoaded = false
                mInterstitialAd!!.adEventCallback = object : com.google.android.libraries.ads.mobile.sdk.interstitial.InterstitialAdEventCallback {
                    override fun onAdDismissedFullScreenContent() {
                        mInterstitialAd = null
                        isShowAds = false
                    }
                    override fun onAdFailedToShowFullScreenContent(error: com.google.android.libraries.ads.mobile.sdk.common.FullScreenContentError) {
                        mInterstitialAd = null
                        isShowAds = false
                    }
                }
                mInterstitialAd!!.show(this)
            }
        } catch (e: Exception) {
            Log.e(TAG, "loadAds error", e)
        }
    }

    private fun sendConnectVPN() {
        val intent = Intent(BaseProvider.ACTION.ACTION_CONNECT_VPN)
        sendBroadcast(intent)
    }

    private fun resolvePrimaryDns(): String {
        return when {
            dataUtil.getBooleanSetting(DataUtil.SETTING_BLOCK_ADS, false) ->
                try {
                    FirebaseRemoteConfig.getInstance()
                        .getString(getString(R.string.dns_block_ads_primary_cfg_key))
                        .ifEmpty { "94.140.14.14" }
                } catch (_: Throwable) {
                    "94.140.14.14"
                }
            dataUtil.getBooleanSetting(DataUtil.USE_CUSTOM_DNS, false) ->
                dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_1, "8.8.8.8") ?: "8.8.8.8"
            else -> "8.8.8.8"
        }
    }

    private fun resolveSecondaryDns(): String {
        return when {
            dataUtil.getBooleanSetting(DataUtil.SETTING_BLOCK_ADS, false) ->
                try {
                    FirebaseRemoteConfig.getInstance()
                        .getString(getString(R.string.dns_block_ads_alternative_cfg_key))
                        .ifEmpty { "94.140.15.15" }
                } catch (_: Throwable) {
                    "94.140.15.15"
                }
            dataUtil.getBooleanSetting(DataUtil.USE_CUSTOM_DNS, false) ->
                dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_2, "8.8.4.4")
                    ?.takeIf { it.isNotEmpty() } ?: "8.8.4.4"
            else -> "8.8.4.4"
        }
    }

    private fun prepareVpn(useUdp: Boolean) {
        if (loadVpnProfile(useUdp)) {
            startOpenVpn()
        } else {
            Toast.makeText(this, getString(R.string.error_load_profile), Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadVpnProfile(useUDP: Boolean): Boolean {
        val data = if (useUDP) {
            mVpnGateConnection!!.openVpnConfigDataUdp!!.toByteArray()
        } else {
            mVpnGateConnection!!.getOpenVpnConfigDataString()!!.toByteArray()
        }
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, useUDP)
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn")
        val cp = ConfigParser()
        val isr = InputStreamReader(ByteArrayInputStream(data))
        try {
            cp.parseConfig(isr)
            vpnProfile = cp.convertProfile()
            vpnProfile.mName = mVpnGateConnection!!.getName(useUDP)
            val ulaV6 = Ipv6Ula.getOrDerive(this)
            vpnProfile.mUseIPv6 = true
            vpnProfile.mIPv6Address = "$ulaV6/64"
            vpnProfile.mUseDefaultRoutev6 = true
            vpnProfile.mCompatMode = App.VPN_PROFILE_COMPAT_MODE_24X
            if (dataUtil.getBooleanSetting(DataUtil.SETTING_BLOCK_ADS, false) ||
                dataUtil.getBooleanSetting(DataUtil.USE_CUSTOM_DNS, false)
            ) {
                vpnProfile.mOverrideDNS = true
                vpnProfile.mDNS1 = resolvePrimaryDns()
                vpnProfile.mDNS2 = resolveSecondaryDns()
            }
            excludeAppsManager.configureSplitTunneling(vpnProfile)
            ProfileManager.setTemporaryProfile(applicationContext, vpnProfile)
        } catch (e: IOException) {
            Log.e(TAG, "loadVpnProfile error", e)
            return false
        } catch (e: ConfigParseError) {
            Log.e(TAG, "loadVpnProfile error", e)
            return false
        }

        return true
    }

    private fun checkStatus(): Boolean {
        try {
            return VpnStatus.isVPNActive()
        } catch (e: Exception) {
            Log.e(TAG, "checkStatus error", e)
        }

        return false
    }

    private fun stopVpn() {
        ProfileManager.setConnectedVpnProfileDisconnected(this)
        if (mVPNService != null) {
            try {
                mVPNService!!.stopVPN(false)
            } catch (e: RemoteException) {
                VpnStatus.logException(e)
            }
        }
    }

    private val startActivityIntentOpenVPN: ActivityResultLauncher<Intent> = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        handleActivityResult(START_VPN_PROFILE, it.resultCode)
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
        try {
            if (resultCode == RESULT_OK) {
                if (requestCode == START_VPN_PROFILE) {
                    VPNLaunchHelper.startOpenVpn(vpnProfile, baseContext, null, true)
                }
                if (requestCode == START_VPN_SSTP) {
                    connectSSTPVPN()
                }
                NotificationUtil(this).requestPermission()
                dataUtil.setBooleanSetting(DataUtil.USER_ALLOWED_VPN, true)
            } else {
                dataUtil.setBooleanSetting(DataUtil.USER_ALLOWED_VPN, false)
            }
        } catch (e: Exception) {
            Log.e(TAG, "handleActivityResult error", e)
        }
    }

    override fun updateByteCount(`in`: Long, out: Long, diffIn: Long, diffOut: Long) {
        if (!isCurrent || isSSTPConnected || isSoftEtherConnected) {
            return
        }
        runOnUiThread {
            val netstat = String.format(
                getString(de.blinkt.openvpn.R.string.statusline_bytecount),
                OpenVPNService.humanReadableByteCount(`in`, false, resources),
                OpenVPNService.humanReadableByteCount(
                    diffIn / OpenVPNManagement.mBytecountInterval,
                    true,
                    resources
                ),
                OpenVPNService.humanReadableByteCount(out, false, resources),
                OpenVPNService.humanReadableByteCount(
                    diffOut / OpenVPNManagement.mBytecountInterval,
                    true,
                    resources
                )
            )
            binding.txtNetStats.text = netstat
        }
    }

    private fun showVpnProtocolSelectionDialog() {
        if (isFinishing || isDestroyed) {
            Log.w(TAG, "Cannot show dialog, activity is finishing or destroyed")
            return
        }

        if (mVpnGateConnection == null) {
            Log.e(TAG, "Cannot show dialog, VPN connection is null")
            Toast.makeText(this, R.string.error_load_profile, Toast.LENGTH_SHORT).show()
            return
        }

        val conn = mVpnGateConnection!!
        val hasOpenVpnTcp = conn.tcpPort > 0 && conn.openVpnConfigData != null
        val hasOpenVpnUdp = conn.udpPort > 0
        val hasSoftEtherTcp = conn.seTcpPort > 0
        val hasSoftEtherUdp = conn.seUdpPort > 0
        val hasSstp = conn.isSSTPSupport() && conn.tcpPort > 0
        val hasOpenVpnConfigOnly = conn.openVpnConfigData != null && !hasOpenVpnTcp && !hasOpenVpnUdp

        val availableCount = listOf(hasOpenVpnTcp, hasOpenVpnUdp, hasSoftEtherTcp, hasSoftEtherUdp, hasSstp, hasOpenVpnConfigOnly).count { it }

        if (availableCount == 1) {
            Log.d(TAG, "Only one protocol available, connecting directly")
            when {
                hasOpenVpnConfigOnly -> handleConnection(false)
                hasOpenVpnTcp -> handleConnection(false)
                hasOpenVpnUdp -> handleConnection(true)
                hasSoftEtherTcp -> startSoftEtherConnection(true)
                hasSoftEtherUdp -> startSoftEtherConnection(false)
                hasSstp -> handleSSTPBtn()
            }
            return
        }

        try {
            val dialog = VpnProtocolSelectionDialog.newInstance(mVpnGateConnection, true)
            dialog.setProtocolSelectionListener(object : VpnProtocolSelectionDialog.ProtocolSelectionListener {
                override fun onProtocolSelected(protocol: VpnProtocolSelectionDialog.VpnProtocol) {
                    if (isFinishing || isDestroyed) {
                        Log.w(TAG, "Activity no longer valid when protocol selected")
                        return
                    }

                    when (protocol) {
                        VpnProtocolSelectionDialog.VpnProtocol.OPENVPN_TCP -> {
                            handleConnection(false)
                        }
                        VpnProtocolSelectionDialog.VpnProtocol.OPENVPN_UDP -> {
                            handleConnection(true)
                        }
                        VpnProtocolSelectionDialog.VpnProtocol.SOFTEther_TCP -> {
                            startSoftEtherConnection(true)
                        }
                        VpnProtocolSelectionDialog.VpnProtocol.SOFTEther_UDP -> {
                            startSoftEtherConnection(false)
                        }
                        VpnProtocolSelectionDialog.VpnProtocol.MS_SSTP -> {
                            handleSSTPBtn()
                        }
                    }
                }
            })
            dialog.show(supportFragmentManager, VpnProtocolSelectionDialog.TAG)
        } catch (e: Exception) {
            Log.e(TAG, "Error showing protocol selection dialog", e)
            Toast.makeText(this, R.string.error_unknown, Toast.LENGTH_SHORT).show()
        }
    }

    private fun disconnectSoftEther() {
        Log.d(TAG, "Disconnecting SoftEther")

        isConnecting = false
        isSoftEtherConnecting = false
        lastDisconnectTime = System.currentTimeMillis()

        try {
            val intent = Intent(this, SoftEtherVpnService::class.java).apply {
                action = SoftEtherVpnService.ACTION_DISCONNECT
            }
            startService(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Error sending disconnect intent", e)
        }

        val params = Bundle()
        params.putString("type", "disconnect")
        params.putString("protocol", if (dataUtil.getBooleanSetting(DataUtil.LAST_CONNECT_SOFTETHER_USE_UDP, false)) "UDP" else "TCP")
        params.putString("hostname", mVpnGateConnection?.calculateHostName ?: "")
        params.putString("ip", mVpnGateConnection?.ip ?: "")
        logEventSafe("Disconnect_Via_SoftEther", params)
    }

    private fun startSoftEtherConnection(useTcp: Boolean = true) {
        if (mVpnGateConnection == null) {
            Log.e(TAG, "Cannot start SoftEther connection: VPN connection is null")
            Toast.makeText(this, R.string.error_load_profile, Toast.LENGTH_SHORT).show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                Log.d(TAG, "Requesting POST_NOTIFICATIONS permission before VPN permission")
                pendingSoftEtherUseTcp = useTcp
                notificationPermissionRequested = true
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_NOTIFICATION_PERMISSION
                )
                return
            }
        }

        continueSoftEtherConnection(useTcp)
    }

    private fun continueSoftEtherConnection(useTcp: Boolean) {
        val vpnIntent = VpnService.prepare(this)
        if (vpnIntent != null) {
            Log.d(TAG, "VPN permission required, launching VPN permission dialog")
            try {
                startActivityIntentSoftEther.launch(vpnIntent)
            } catch (_: ActivityNotFoundException) {
                Log.e(TAG, "OS does not support VPN")
                Toast.makeText(this, R.string.error_unknown, Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (isSoftEtherConnected || isSoftEtherConnecting) {
            disconnectSoftEther()
        }

        val timeSinceDisconnect = System.currentTimeMillis() - lastDisconnectTime
        if (timeSinceDisconnect < disconnectCooldownMS) {
            Log.d(TAG, "Waiting for cooldown period: ${disconnectCooldownMS - timeSinceDisconnect}ms remaining")
            Handler(mainLooper).postDelayed({
                if (!isFinishing && !isDestroyed) {
                    continueSoftEtherConnection(useTcp)
                }
            }, disconnectCooldownMS - timeSinceDisconnect)
            return
        }

        if (isConnecting || isSoftEtherConnecting) {
            Log.w(TAG, "Connection already in progress, ignoring request")
            return
        }

        try {
            if (isSSTPConnected) {
                startVpnSSTPService(ACTION_VPN_DISCONNECT)
            }
            if (checkStatus()) {
                stopVpn()
            }

            val params = Bundle()
            params.putString("type", "connect via SoftEther")
            params.putString("protocol", if (useTcp) "TCP" else "UDP")
            params.putString("hostname", mVpnGateConnection!!.calculateHostName)
            params.putString("ip", mVpnGateConnection!!.ip)
            params.putString("country", mVpnGateConnection!!.countryLong)
            logEventSafe("Connect_Via_SoftEther", params)

            val serverName = mVpnGateConnection!!.getName(!useTcp, true)
            val useDomainToConnect = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
            val serverHost = if (useDomainToConnect) {
                mVpnGateConnection!!.calculateHostName
            } else {
                mVpnGateConnection!!.ip!!
            }

            val isUdpOnly = mVpnGateConnection!!.isUdpOnly
            if (isUdpOnly) {
                Log.i(TAG, "UDP-only server (no SoftEther TCP port): NAT-T path implied")
            }
            val serverPort = when {
                isUdpOnly -> mVpnGateConnection!!.seUdpPort
                useTcp -> mVpnGateConnection!!.seTcpPort
                else -> mVpnGateConnection!!.seUdpPort
            }

            val config = vn.unlimit.softether.model.ConnectionConfig(
                serverHost = serverHost,
                serverPort = serverPort,
                username = "vpn",
                password = "vpn",
                virtualHub = "vpngate",
                sessionName = serverName,
                localAddress = "10.21.0.2",
                prefixLength = 19,
                dnsServer = resolvePrimaryDns(),
                secondaryDnsServer = resolveSecondaryDns(),
                routes = listOf(vn.unlimit.softether.model.Route("0.0.0.0", 0)),
                mtu = 1500,
                excludedApps = (App.instance?.excludedAppDao?.getAllExcludedApps() ?: emptyList())
                    .map { it.packageName },
                isMetered = false,
                useTcp = useTcp,
                udpPort = mVpnGateConnection!!.seUdpPort,
                udpOnly = isUdpOnly,
                clientProductName = if (BuildConfig.FLAVOR == "pro") "VPN Gate Connector Pro" else "VPN Gate Connector",
                clientVersion = BuildConfig.VERSION_NAME,
                clientBuild = BuildConfig.VERSION_CODE
            )

            val isStartUpDetail = dataUtil.getIntSetting(DataUtil.SETTING_STARTUP_SCREEN, 0) == 0
            val targetClass = if (isStartUpDetail) DetailActivity::class.java else MainActivity::class.java
            SoftEtherVpnService.notificationTargetActivity = targetClass

            val intent = Intent(this, SoftEtherVpnService::class.java).apply {
                action = SoftEtherVpnService.ACTION_CONNECT
                putExtra(SoftEtherVpnService.EXTRA_CONFIG, config)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }

            binding.btnConnect.background = ResourcesCompat.getDrawable(
                resources,
                R.drawable.selector_apply_button,
                null
            )
            binding.txtStatus.text = getString(R.string.softether_connecting)
            isConnecting = true
            isSoftEtherConnecting = true
            binding.btnConnect.setText(R.string.cancel)
            dataUtil.lastVPNConnection = mVpnGateConnection
            dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, !useTcp)
            dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_SOFTETHER_USE_UDP, !useTcp)
            dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "softether")
            sendConnectVPN()

            Toast.makeText(this, R.string.softether_connecting, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Log.e(TAG, "Error starting SoftEther connection", e)
            isConnecting = false
            isSoftEtherConnecting = false
            Toast.makeText(this, R.string.error_unknown, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        when (requestCode) {
            REQUEST_NOTIFICATION_PERMISSION -> {
                if ((grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED)) {
                    Log.d(TAG, "POST_NOTIFICATIONS permission granted")
                } else {
                    Log.d(TAG, "POST_NOTIFICATIONS permission denied, but continuing with connection")
                }
                notificationPermissionRequested = false
                continueSoftEtherConnection(pendingSoftEtherUseTcp)
                return
            }
        }
    }

    @androidx.annotation.Keep
    companion object {
        const val TYPE_FROM_NOTIFY: Int = 1001
        const val TYPE_NORMAL: Int = 1000
        const val TYPE_START: String = "vn.unlimit.vpngate.TYPE_START"
        const val START_VPN_PROFILE: Int = 70
        const val START_VPN_SSTP: Int = 80
        const val REQUEST_NOTIFICATION_PERMISSION: Int = 90
        const val ACTION_VPN_CONNECT: String = "kittoku.osc.connect"
        const val ACTION_VPN_DISCONNECT: String = "kittoku.osc.disconnect"
        private const val TAG = "DetailActivity"
        private var mVPNService: IOpenVPNServiceInternal? = null
    }
}