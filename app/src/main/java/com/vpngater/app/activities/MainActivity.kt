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
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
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
import com.vpngater.app.dialog.FilterBottomSheetDialog
import com.vpngater.app.dialog.SortBottomSheetDialog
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
    private var mMenu: Menu? = null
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

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(false)
        supportActionBar?.setHomeButtonEnabled(false)
        binding.incError.lnError.setOnClickListener(this)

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

    private fun observeViewModel() {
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
        val initToolbarTop = binding.toolbar.paddingTop
        val initToolbarLeft = binding.toolbar.paddingLeft
        val initToolbarRight = binding.toolbar.paddingRight
        val initFrameLeft = binding.frameContent.paddingLeft
        val initFrameRight = binding.frameContent.paddingRight
        val initBottomNavBottom = binding.bottomNav.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.activityMainRoot) { _, windowInsets ->
            val insets = InsetUtils.getSystemBarsInsets(windowInsets)
            binding.toolbar.updatePadding(
                left = initToolbarLeft + insets.left,
                top = initToolbarTop + insets.top,
                right = initToolbarRight + insets.right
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
                    binding.toolbar.collapseActionView()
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
                    binding.toolbar.collapseActionView()
                    true
                }

                R.id.nav_log -> {
                    disallowLoadHome = true
                    replaceFragment("log")
                    stopRequest()
                    binding.toolbar.collapseActionView()
                    true
                }

                R.id.nav_setting -> {
                    disallowLoadHome = true
                    replaceFragment("setting")
                    stopRequest()
                    binding.toolbar.collapseActionView()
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
                    setTitleActionbar(currentTitle)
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

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        mMenu = menu
        toggleAction(currentUrl == "home")

        val menuSearch = menu.findItem(R.id.action_search)
        menuSearch.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem): Boolean {
                (supportFragmentManager.findFragmentByTag(HomeFragment::class.java.name) as? HomeFragment)?.filter("")
                return true
            }

            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                (supportFragmentManager.findFragmentByTag(HomeFragment::class.java.name) as? HomeFragment)?.closeSearch()
                return true
            }
        })

        val searchView = menuSearch.actionView as? SearchView ?: return super.onCreateOptionsMenu(menu)
        searchView.maxWidth = Int.MAX_VALUE
        searchView.findViewById<EditText>(androidx.appcompat.R.id.search_src_text)?.apply {
            imeOptions = EditorInfo.IME_ACTION_DONE
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
        }
        searchView.queryHint = getString(R.string.search_hint)
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String): Boolean = false
            override fun onQueryTextChange(newText: String): Boolean {
                searchView.findViewById<View>(androidx.appcompat.R.id.search_close_btn)?.visibility = View.GONE
                val home = supportFragmentManager.findFragmentByTag(HomeFragment::class.java.name) as? HomeFragment
                home?.filter(newText)
                return home != null
            }
        })

        if (vpnGateConnectionList?.filter != null) {
            menu.findItem(R.id.action_filter).setIcon(R.drawable.ic_filter_active_white)
        }
        return super.onCreateOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (isLoading) {
            Toast.makeText(this, R.string.feature_not_available, Toast.LENGTH_LONG).show()
            return true
        }
        when (item.itemId) {
            R.id.action_sort -> {
                val dialog = SortBottomSheetDialog.newInstance(sortProperty, sortType)
                dialog.setOnApplyClickListener(object : SortBottomSheetDialog.OnApplyClickListener {
                    override fun onApplyClick(sortProperty: String?, sortType: Int) {
                        this@MainActivity.sortProperty = sortProperty
                        this@MainActivity.sortType = sortType
                        dataUtil!!.setStringSetting(SORT_PROPERTY_KEY, sortProperty)
                        dataUtil!!.setIntSetting(SORT_TYPE_KEY, sortType)
                        AppLogger.info("Sort", "Urutkan: ${sortProperty.orEmpty()} (${if (sortType == VPNGateConnectionList.ORDER.ASC) "ASC" else "DESC"})")
                        (supportFragmentManager.findFragmentByTag(HomeFragment::class.java.name) as? HomeFragment)
                            ?.sort(sortProperty, sortType)
                    }
                })
                if (!isFinishing && !isDestroyed) dialog.show(supportFragmentManager, SortBottomSheetDialog.TAG)
                return true
            }

            R.id.action_filter -> {
                val list = vpnGateConnectionList ?: return true
                val dialog = FilterBottomSheetDialog.newInstance(list.filter)
                dialog.onButtonClickListener = object : FilterBottomSheetDialog.OnButtonClickListener {
                    override fun onButtonClick(filter: VPNGateConnectionList.Filter?) {
                        mMenu?.findItem(R.id.action_filter)?.setIcon(
                            if (filter == null) R.drawable.ic_filter_white else R.drawable.ic_filter_active_white
                        )
                        AppLogger.info("Filter", if (filter == null) "Filter di-reset" else "Filter diterapkan (negara=${filter.country ?: "Semua"})")
                        list.filter = filter
                        (supportFragmentManager.findFragmentByTag(HomeFragment::class.java.name) as? HomeFragment)
                            ?.advanceFilter(filter)
                    }
                }
                if (!isFinishing && !isDestroyed) dialog.show(supportFragmentManager, FilterBottomSheetDialog.TAG)
                return true
            }
        }
        return super.onOptionsItemSelected(item)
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
            toggleAction(url == "home" && vpnGateConnectionList != null)
            if (url != "home") stopRequest()
            currentUrl = url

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
                    getString(R.string.app_name)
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
            setTitleActionbar(title)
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

    private fun toggleAction(visible: Boolean) {
        mMenu?.apply {
            findItem(R.id.action_search).isVisible = visible
            findItem(R.id.action_sort).isVisible = visible
            findItem(R.id.action_filter).isVisible = visible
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

    private fun setTitleActionbar(title: String?) {
        currentTitle = title
        supportActionBar?.title = title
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
                withContext(Dispatchers.Main) {
                    mMenu?.findItem(R.id.action_filter)?.setIcon(
                        if (value?.filter != null) R.drawable.ic_filter_active_white else R.drawable.ic_filter_white
                    )
                }
            }
        }

    companion object {
        const val TARGET_FRAGMENT: String = "TARGET_FRAGMENT"
        private const val TAG = "MainActivity"
        private const val SORT_PROPERTY_KEY = "SORT_PROPERTY_KEY"
        private const val SORT_TYPE_KEY = "SORT_TYPE_KEY"
    }
}