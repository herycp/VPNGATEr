package com.vpngater.app.activities

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.util.Log
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.commit
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.vpngater.app.App
import com.vpngater.app.R
import com.vpngater.app.databinding.ActivityMainBinding
import com.vpngater.app.fragment.HomeFragment
import com.vpngater.app.fragment.LogFragment
import com.vpngater.app.fragment.PrivacyPolicyFragment
import com.vpngater.app.fragment.SettingFragment
import com.vpngater.app.fragment.StatusFragment
import com.vpngater.app.models.VPNGateConnectionList
import com.vpngater.app.provider.BaseProvider
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.DataUtil
import com.vpngater.app.utils.DataUtil.Companion.isOnline
import com.vpngater.app.utils.InsetUtils
import com.vpngater.app.viewmodels.ConnectionListViewModel
import kittoku.osc.preference.OscPrefKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity(), View.OnClickListener {
    var connectionListViewModel: ConnectionListViewModel? = null
    var isLoading: Boolean = false
    var doubleBackToExitPressedOnce: Boolean = false
    var sortProperty: String? = ""
        private set
    var sortType: Int = VPNGateConnectionList.ORDER.ASC
        private set

    private var dataUtil: DataUtil? = null
    private var currentUrl: String? = ""
    private var currentFragmentTag: String? = null
    private var currentTitle: String? = ""
    private var disallowLoadHome = false
    private var isInFront = false
    private lateinit var binding: ActivityMainBinding

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BaseProvider.ACTION.ACTION_CHANGE_NETWORK_STATE -> if (isInFront) initState()
                BaseProvider.ACTION.ACTION_CLEAR_CACHE -> {
                    AppLogger.info("Cache", "Cache server dibersihkan")
                    connectionListViewModel?.vpnGateConnectionList?.postValue(null)
                }
            }
        }
    }

    public override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("currentUrl", currentUrl)
        outState.putString("currentTitle", currentTitle)
        outState.putString("currentFragmentTag", currentFragmentTag)
        super.onSaveInstanceState(outState)
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)

        dataUtil = (application as App).dataUtil
        connectionListViewModel = ViewModelProvider(this)[ConnectionListViewModel::class.java]
        observeViewModel()

        if (savedInstanceState != null) {
            currentUrl = savedInstanceState.getString("currentUrl")
            currentTitle = savedInstanceState.getString("currentTitle")
            currentFragmentTag = savedInstanceState.getString("currentFragmentTag")
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()

        binding.incError.lnError.setOnClickListener(this)
        setupDashboardHeader()
        setupBottomNavigation()

        sortProperty = dataUtil!!.getStringSetting(SORT_PROPERTY_KEY, "")
        sortType = dataUtil!!.getIntSetting(SORT_TYPE_KEY, VPNGateConnectionList.ORDER.ASC)

        val filter = IntentFilter().apply {
            addAction(BaseProvider.ACTION.ACTION_CHANGE_NETWORK_STATE)
            addAction(BaseProvider.ACTION.ACTION_CLEAR_CACHE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(broadcastReceiver, filter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(broadcastReceiver, filter)
        }

        addBackPressedHandler()
        AppLogger.info("App", "MainActivity dimulai (baseUrl: ${dataUtil?.baseUrl})")
        lifecycleScope.launch(Dispatchers.IO) {
            disallowLoadHome = vpnGateConnectionList != null && vpnGateConnectionList!!.size() > 0
            withContext(Dispatchers.Main) { initState() }
        }
    }

    private fun setupDashboardHeader() {
        binding.btnOrangeServerTrigger.setOnClickListener {
            val home = supportFragmentManager.findFragmentByTag(HomeFragment::class.java.name) as? HomeFragment
            if (home != null) {
                home.openServerListFromHeader()
            } else {
                replaceFragment("home")
                binding.bottomNav.selectedItemId = R.id.nav_home
            }
        }

        binding.btnQuickMenu.setOnClickListener { anchor ->
            val popup = PopupMenu(this, anchor)
            popup.menu.add(0, 1, 0, "Buka Detail Server")
            popup.menu.add(0, 2, 1, "Refresh Daftar Server")
            popup.menu.add(0, 3, 2, "Log Aplikasi (Diagnostik)")
            popup.menu.add(0, 4, 3, "Pengaturan Lengkap")
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> {
                        val home = supportFragmentManager.findFragmentByTag(HomeFragment::class.java.name) as? HomeFragment
                        home?.openDetailFromHeader()
                    }
                    2 -> callDataServer()
                    3 -> {
                        binding.bottomNav.selectedItemId = R.id.nav_log
                        replaceFragment("log")
                    }
                    4 -> {
                        binding.bottomNav.selectedItemId = R.id.nav_setting
                        replaceFragment("setting")
                    }
                }
                true
            }
            popup.show()
        }
    }

    private fun observeViewModel() {
        connectionListViewModel!!.vpnGateConnectionList.observe(this) { list ->
            val count = list?.size() ?: 0
            binding.txtOrangeTriggerLabel.text = if (count > 0) "Servers ($count)" else "Servers"
        }
        connectionListViewModel!!.isLoading.observe(this) { loading ->
            isLoading = loading
            if (loading) {
                if (vpnGateConnectionList == null || vpnGateConnectionList!!.size() == 0) {
                    binding.incLoading.lnLoading.visibility = View.VISIBLE
                }
            } else if (intent.getStringExtra(TARGET_FRAGMENT) == null) {
                postVPNGateAPI()
            }
        }
        connectionListViewModel!!.isError.observe(this) { isError ->
            if (isError) onError("Gagal mengambil data server dari API")
            else binding.incError.lnError.visibility = View.GONE
        }
    }

    private fun applyInsets() {
        val initHeaderTop = binding.headerDashboard.paddingTop
        val initHeaderLeft = binding.headerDashboard.paddingLeft
        val initHeaderRight = binding.headerDashboard.paddingRight
        val initFrameLeft = binding.frameContent.paddingLeft
        val initFrameRight = binding.frameContent.paddingRight
        val initBottomNavBottom = binding.bottomNav.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.activityMainRoot) { _, windowInsets ->
            val insets = InsetUtils.getSystemBarsInsets(windowInsets)
            binding.headerDashboard.updatePadding(
                left = initHeaderLeft + insets.left,
                top = initHeaderTop + insets.top,
                right = initHeaderRight + insets.right
            )
            binding.frameContent.updatePadding(
                left = initFrameLeft + insets.left,
                right = initFrameRight + insets.right
            )
            binding.bottomNav.updatePadding(bottom = initBottomNavBottom + insets.bottom)
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.activityMainRoot)
    }

    private fun setupBottomNavigation() {
        binding.bottomNav.setOnItemSelectedListener { menuItem ->
            if (!dataUtil!!.isAcceptedPrivacyPolicy) {
                Toast.makeText(this, getText(R.string.must_accept_privacy_policy), Toast.LENGTH_LONG).show()
                return@setOnItemSelectedListener false
            }
            when (menuItem.itemId) {
                R.id.nav_home -> {
                    disallowLoadHome = false
                    replaceFragment("home")
                    if ((vpnGateConnectionList == null || vpnGateConnectionList!!.size() == 0) &&
                        !isLoading &&
                        connectionListViewModel?.isLoading?.value != true
                    ) {
                        callDataServer()
                    }
                    true
                }

                R.id.nav_status -> {
                    disallowLoadHome = true
                    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
                    val sstpHostName = prefs.getString(OscPrefKey.HOME_HOSTNAME.toString(), "")
                    val hasActiveSession = dataUtil!!.lastVPNConnection != null || !sstpHostName.isNullOrEmpty()
                    if (!hasActiveSession) {
                        Toast.makeText(this, getString(R.string.connect_one_warning), Toast.LENGTH_LONG).show()
                        return@setOnItemSelectedListener false
                    }
                    replaceFragment("status")
                    true
                }

                R.id.nav_log -> {
                    disallowLoadHome = true
                    replaceFragment("log")
                    stopRequest()
                    true
                }

                R.id.nav_setting -> {
                    disallowLoadHome = true
                    replaceFragment("setting")
                    stopRequest()
                    true
                }

                else -> false
            }
        }
    }

    private fun initState() {
        if (!dataUtil!!.isAcceptedPrivacyPolicy) {
            binding.bottomNav.visibility = View.GONE
            binding.dividerBottomNav.visibility = View.GONE
            replaceFragment("privacy-policy")
            return
        }
        binding.bottomNav.visibility = View.VISIBLE
        binding.dividerBottomNav.visibility = View.VISIBLE

        if (dataUtil!!.getIntSetting(DataUtil.SETTING_STARTUP_SCREEN, 0) == 1 &&
            dataUtil!!.lastVPNConnection != null
        ) {
            replaceFragment("status")
            binding.bottomNav.selectedItemId = R.id.nav_status
            return
        }

        val targetFragment = intent.getStringExtra(TARGET_FRAGMENT)
        if (targetFragment != null) {
            intent.removeExtra(TARGET_FRAGMENT)
            replaceFragment(targetFragment)
            binding.bottomNav.selectedItemId = when (targetFragment) {
                "status" -> R.id.nav_status
                "log" -> R.id.nav_log
                "setting" -> R.id.nav_setting
                else -> R.id.nav_home
            }
            return
        }
        loadData()
    }

    private fun loadData() {
        lifecycleScope.launch(Dispatchers.IO) {
            if (disallowLoadHome) {
                withContext(Dispatchers.Main) {
                    setHeaderTitle(currentTitle)
                    binding.incError.lnError.visibility = View.GONE
                    binding.incLoading.lnLoading.visibility = View.GONE
                }
                return@launch
            }
            if (isOnline(applicationContext)) {
                withContext(Dispatchers.Main) {
                    binding.incNoNetwork.lnNoNetwork.visibility = View.GONE
                    if (dataUtil?.connectionsCache == null) {
                        if (!supportFragmentManager.isStateSaved &&
                            !isLoading &&
                            connectionListViewModel?.isLoading?.value != true
                        ) {
                            callDataServer()
                        }
                    } else {
                        AppLogger.info("Cache", "Memuat daftar server dari cache lokal")
                        displayHome()
                    }
                }
            } else {
                AppLogger.warn("Network", "Tidak ada koneksi internet")
                withContext(Dispatchers.Main) {
                    binding.incNoNetwork.lnNoNetwork.visibility = View.VISIBLE
                    binding.incError.lnError.visibility = View.GONE
                    binding.incLoading.lnLoading.visibility = View.GONE
                    binding.frameContent.visibility = View.GONE
                }
            }
        }
    }

    override fun onClick(view: View) {
        if (view == binding.incError.lnError) {
            binding.incError.lnError.visibility = View.GONE
            callDataServer()
        }
    }

    override fun onResume() {
        super.onResume()
        isInFront = true
    }

    override fun onPause() {
        super.onPause()
        isInFront = false
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(broadcastReceiver)
    }

    fun callDataServer() {
        if (isLoading || connectionListViewModel?.isLoading?.value == true) return
        isLoading = true
        AppLogger.info("API", "Meminta daftar server dari ${dataUtil?.baseUrl}")
        binding.incError.lnError.visibility = View.GONE
        binding.frameContent.visibility = View.GONE
        supportFragmentManager.findFragmentByTag(HomeFragment::class.java.name)?.let {
            supportFragmentManager.commit { hide(it) }
        }
        binding.incNoNetwork.lnNoNetwork.visibility = View.GONE
        connectionListViewModel!!.getAPIData()
    }

    private fun postVPNGateAPI() {
        val list = connectionListViewModel!!.vpnGateConnectionList.value
        isLoading = false
        binding.frameContent.visibility = View.VISIBLE
        if (list != null) {
            AppLogger.success("API", "Berhasil memuat ${list.size()} server")
        }
        lifecycleScope.launch(Dispatchers.IO) {
            if (list != null && !sortProperty.isNullOrEmpty()) {
                list.sort(sortProperty, sortType, true)
            }
            if (dataUtil!!.isAcceptedPrivacyPolicy) {
                withContext(Dispatchers.Main) { displayHome() }
            }
        }
    }

    private fun displayHome() {
        isLoading = false
        binding.incLoading.lnLoading.visibility = View.GONE
        if (vpnGateConnectionList != null && (currentUrl.isNullOrEmpty() || currentUrl == "home")) {
            replaceFragment("home")
        }
    }

    private fun stopRequest() {
        binding.incError.lnError.visibility = View.GONE
        binding.incLoading.lnLoading.visibility = View.GONE
        binding.incNoNetwork.lnNoNetwork.visibility = View.GONE
    }

    private fun replaceFragment(url: String?) {
        try {
            if (url == null || (url == currentUrl && url != "home")) return
            currentUrl = url

            if (url != "home") stopRequest()

            val (tag, fragment: Fragment, title) = when (url) {
                "privacy-policy" -> Triple(
                    PrivacyPolicyFragment::class.java.name,
                    supportFragmentManager.findFragmentByTag(PrivacyPolicyFragment::class.java.name)
                        ?: PrivacyPolicyFragment(),
                    getString(R.string.privacy_policy_title)
                )

                "home" -> Triple(
                    HomeFragment::class.java.name,
                    supportFragmentManager.findFragmentByTag(HomeFragment::class.java.name)
                        ?: HomeFragment(),
                    "Dashboard"
                )

                "status" -> Triple(
                    StatusFragment::class.java.name,
                    supportFragmentManager.findFragmentByTag(StatusFragment::class.java.name)
                        ?: StatusFragment(),
                    getString(R.string.status)
                )

                "log" -> Triple(
                    LogFragment::class.java.name,
                    supportFragmentManager.findFragmentByTag(LogFragment::class.java.name)
                        ?: LogFragment(),
                    "Log Aplikasi"
                )

                "setting" -> Triple(
                    SettingFragment::class.java.name,
                    supportFragmentManager.findFragmentByTag(SettingFragment::class.java.name)
                        ?: SettingFragment(),
                    getString(R.string.setting)
                )

                else -> return
            }

            binding.frameContent.visibility = View.VISIBLE
            setHeaderTitle(title)
            val tx = supportFragmentManager.beginTransaction()
            if (!fragment.isAdded) tx.add(binding.frameContent.id, fragment, tag)
            if (currentFragmentTag != null && currentFragmentTag != tag) {
                supportFragmentManager.findFragmentByTag(currentFragmentTag)?.let { tx.hide(it) }
            }
            tx.show(fragment).commitNow()
            currentFragmentTag = tag
        } catch (e: Exception) {
            Log.e(TAG, "replaceFragment error", e)
            AppLogger.error("UI", "Gagal membuka tab $url: ${e.message}")
        }
    }

    fun restartApp() {
        try {
            val intent = checkNotNull(baseContext.packageManager.getLaunchIntentForPackage(baseContext.packageName))
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            startActivity(intent)
            finishAffinity()
        } catch (_: Exception) {
            loadData()
            replaceFragment("home")
        }
    }

    private fun addBackPressedHandler() {
        onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val startUpUrl = if (dataUtil!!.getIntSetting(DataUtil.SETTING_STARTUP_SCREEN, 0) == 0) "home" else "status"
                if (startUpUrl == currentUrl) {
                    if (doubleBackToExitPressedOnce) {
                        finish()
                        return
                    }
                    doubleBackToExitPressedOnce = true
                    Toast.makeText(this@MainActivity, R.string.press_back_again_to_exit, Toast.LENGTH_SHORT).show()
                    Handler(mainLooper).postDelayed({ doubleBackToExitPressedOnce = false }, 2000)
                } else {
                    if (vpnGateConnectionList == null) callDataServer()
                    binding.bottomNav.selectedItemId =
                        if (startUpUrl == "status") R.id.nav_status else R.id.nav_home
                    replaceFragment(startUpUrl)
                }
            }
        })
    }

    private fun setHeaderTitle(title: String?) {
        currentTitle = title
        binding.txtHeaderTitle.text = if (title.isNullOrBlank()) "Dashboard" else title
    }

    fun onError(error: String?) {
        AppLogger.error("API", error ?: "Gagal memuat daftar server")
        binding.frameContent.visibility = View.GONE
        binding.incLoading.lnLoading.visibility = View.GONE
        binding.incError.lnError.visibility = View.VISIBLE
        binding.incNoNetwork.lnNoNetwork.visibility = View.GONE
        Log.w(TAG, "MainActivity.onError: $error")
    }

    var vpnGateConnectionList: VPNGateConnectionList?
        get() = connectionListViewModel!!.vpnGateConnectionList.value
        set(value) {
            lifecycleScope.launch {
                connectionListViewModel!!.vpnGateConnectionList.value = value
            }
        }

    companion object {
        const val TARGET_FRAGMENT: String = "TARGET_FRAGMENT"
        private const val TAG = "MainActivity"
        private const val SORT_PROPERTY_KEY = "SORT_PROPERTY_KEY"
        private const val SORT_TYPE_KEY = "SORT_TYPE_KEY"
    }
}