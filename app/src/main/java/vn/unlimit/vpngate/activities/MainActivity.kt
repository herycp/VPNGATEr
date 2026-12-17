package vn.unlimit.vpngate.activities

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
import android.widget.RelativeLayout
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
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.gson.Gson
import kittoku.osc.preference.OscPrefKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.App.Companion.instance
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.databinding.ActivityMainBinding
import vn.unlimit.vpngate.dialog.FilterBottomSheetDialog
import vn.unlimit.vpngate.dialog.FilterBottomSheetDialog.Companion.newInstance
import vn.unlimit.vpngate.dialog.FilterBottomSheetDialog.OnButtonClickListener
import vn.unlimit.vpngate.dialog.SortBottomSheetDialog
import vn.unlimit.vpngate.fragment.HomeFragment
import vn.unlimit.vpngate.fragment.PrivacyPolicyFragment
import vn.unlimit.vpngate.fragment.SettingFragment
import vn.unlimit.vpngate.fragment.StatusFragment
import vn.unlimit.vpngate.models.VPNGateConnectionList
import vn.unlimit.vpngate.provider.BaseProvider
import vn.unlimit.vpngate.utils.DataUtil
import vn.unlimit.vpngate.utils.DataUtil.Companion.isOnline
import vn.unlimit.vpngate.utils.InsetUtils
import vn.unlimit.vpngate.utils.PaidServerUtil
import vn.unlimit.vpngate.viewmodels.ConnectionListViewModel

class MainActivity : AppCompatActivity(), View.OnClickListener {
    var connectionListViewModel: ConnectionListViewModel? = null
    var isLoading: Boolean = false
    var doubleBackToExitPressedOnce: Boolean = false
    private var dataUtil: DataUtil? = null
    private var currentUrl: String? = ""
    private var currentFragmentTag: String? = null
    var sortProperty: String? = ""
        private set
    private var currentTitle: String? = ""
    private var mMenu: Menu? = null
    var sortType: Int = VPNGateConnectionList.ORDER.ASC
        private set
    private var disallowLoadHome = false
    private var isInFront = false
    private lateinit var binding: ActivityMainBinding
    private var paidServerUtil: PaidServerUtil? = null

    private val broadcastReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            when (action) {
                BaseProvider.ACTION.ACTION_CHANGE_NETWORK_STATE -> {
                    if (isInFront) {
                        initState()
                    }
                }

                BaseProvider.ACTION.ACTION_CLEAR_CACHE -> connectionListViewModel?.vpnGateConnectionList?.postValue(
                    null
                )

                BaseProvider.ACTION.ACTION_CONNECT_VPN -> {
                    try {
                        checkStatusMenu()
                    } catch (e: Exception) {
                        Log.e(TAG, "Got exception when handle broadcast receive", e)
                    }
                }

                else -> {}
            }
        }
    }

    private fun logAnalyticsEvent(eventName: String, params: Bundle) {
        try {
            FirebaseAnalytics.getInstance(applicationContext).logEvent(eventName, params)
        } catch (e: Exception) {
            Log.w(TAG, "FirebaseAnalytics skipped: $eventName")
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
        connectionListViewModel!!.isLoading.observe(this) { aBoolean: Boolean ->
            if (aBoolean) {
                if (vpnGateConnectionList == null || vpnGateConnectionList!!.size() == 0) {
                    binding.incLoading.lnLoading.visibility = View.VISIBLE
                }
            } else if (intent.getStringExtra(TARGET_FRAGMENT) == null) {
                postVPNGateAPI()
            }
        }
        connectionListViewModel!!.isError.observe(this) { isError: Boolean ->
            if (isError) {
                onError("")
            } else {
                binding.incError.lnError.visibility = View.GONE
            }
        }
        if (savedInstanceState != null) {
            isLoading = false
            currentUrl = savedInstanceState.getString("currentUrl")
            currentTitle = savedInstanceState.getString("currentTitle")
            currentFragmentTag = savedInstanceState.getString("currentFragmentTag")
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val initialToolbarTop = binding.toolbar.paddingTop
        val initialToolbarLeft = binding.toolbar.paddingLeft
        val initialToolbarRight = binding.toolbar.paddingRight
        val initialFrameLeft = binding.frameContent.paddingLeft
        val initialFrameRight = binding.frameContent.paddingRight
        val initialBottomNavBottom = binding.bottomNav.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.activityMainRoot) { _, windowInsets ->
            val insets = InsetUtils.getSystemBarsInsets(windowInsets)
            binding.toolbar.updatePadding(
                left = initialToolbarLeft + insets.left,
                top = initialToolbarTop + insets.top,
                right = initialToolbarRight + insets.right
            )
            binding.frameContent.updatePadding(
                left = initialFrameLeft + insets.left,
                right = initialFrameRight + insets.right
            )
            binding.bottomNav.updatePadding(bottom = initialBottomNavBottom + insets.bottom)
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.activityMainRoot)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(false)
        supportActionBar?.setHomeButtonEnabled(false)

        binding.incError.lnError.setOnClickListener(this)
        binding.adContainerHome.visibility = View.GONE

        setupBottomNavigation()

        sortProperty = dataUtil!!.getStringSetting(SORT_PROPERTY_KEY, "")
        sortType = dataUtil!!.getIntSetting(SORT_TYPE_KEY, VPNGateConnectionList.ORDER.ASC)
        paidServerUtil = instance!!.paidServerUtil!!
        checkNotNull(paidServerUtil)
        paidServerUtil!!.setStartupScreen(PaidServerUtil.StartUpScreen.FREE_SERVER)

        val filter = IntentFilter()
        filter.addAction(BaseProvider.ACTION.ACTION_CHANGE_NETWORK_STATE)
        filter.addAction(BaseProvider.ACTION.ACTION_CLEAR_CACHE)
        filter.addAction(BaseProvider.ACTION.ACTION_CONNECT_VPN)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(broadcastReceiver, filter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(broadcastReceiver, filter)
        }

        addBackPressedHandler()
        lifecycleScope.launch(Dispatchers.IO) {
            disallowLoadHome =
                vpnGateConnectionList != null && vpnGateConnectionList!!.size() > 0
            withContext(Dispatchers.Main) {
                initState()
            }
        }
    }

    private fun setupBottomNavigation() {
        val menu = binding.bottomNav.menu
        // Sembunyikan menu yang tidak diperlukan (Paid Server, Help, About, Get Pro)
        menu.findItem(R.id.nav_paid_server)?.isVisible = false
        menu.findItem(R.id.nav_help)?.isVisible = false
        menu.findItem(R.id.nav_about)?.isVisible = false
        menu.findItem(R.id.nav_get_pro)?.isVisible = false
        menu.setGroupVisible(R.id.menu_top, false)

        binding.bottomNav.setOnItemSelectedListener { menuItem ->
            if (!dataUtil!!.isAcceptedPrivacyPolicy) {
                Toast.makeText(this, getText(R.string.must_accept_privacy_policy), Toast.LENGTH_LONG)
                    .show()
                return@setOnItemSelectedListener false
            }
            disallowLoadHome = true
            when (menuItem.itemId) {
                R.id.nav_home -> {
                    if (vpnGateConnectionList == null || vpnGateConnectionList!!.size() == 0) {
                        callDataServer()
                    }
                    replaceFragment("home")
                    disallowLoadHome = false
                    binding.toolbar.collapseActionView()
                    true
                }

                R.id.nav_status -> {
                    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
                    val sstpHostName = prefs.getString(OscPrefKey.HOME_HOSTNAME.toString(), "")
                    val isOpenVPNFreeConnected = dataUtil!!.lastVPNConnection != null
                    val isSSTPFreeConnected = !sstpHostName.isNullOrEmpty() &&
                            !dataUtil!!.getBooleanSetting(DataUtil.IS_LAST_CONNECTED_PAID, false)
                    if (!isOpenVPNFreeConnected && !isSSTPFreeConnected) {
                        Toast.makeText(
                            applicationContext,
                            getString(R.string.connect_one_warning),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnItemSelectedListener false
                    }
                    replaceFragment("status")
                    binding.toolbar.collapseActionView()
                    true
                }

                R.id.nav_setting -> {
                    replaceFragment("setting")
                    stopRequest()
                    binding.toolbar.collapseActionView()
                    true
                }

                else -> false
            }
        }
    }

    private fun checkStatusMenu() {
        // Tab Status selalu ditampilkan agar 3 menu bawah tetap simetris (Home, Status, Setting)
        binding.bottomNav.menu.findItem(R.id.nav_status)?.isVisible = true
    }

    private fun initState() {
        checkStatusMenu()
        if (!dataUtil!!.isAcceptedPrivacyPolicy) {
            binding.bottomNav.visibility = View.GONE
            binding.dividerBottomNav.visibility = View.GONE
            replaceFragment("privacy-policy")
            return
        }
        binding.bottomNav.visibility = View.VISIBLE
        binding.dividerBottomNav.visibility = View.VISIBLE

        if (dataUtil!!.getIntSetting(
                DataUtil.SETTING_STARTUP_SCREEN,
                0
            ) == 1 && dataUtil!!.lastVPNConnection != null
        ) {
            replaceFragment("status")
            binding.bottomNav.selectedItemId = R.id.nav_status
            return
        }
        val targetFragment = intent.getStringExtra(TARGET_FRAGMENT)
        if (targetFragment != null) {
            intent.removeExtra(TARGET_FRAGMENT)
            replaceFragment(targetFragment)
            when (targetFragment) {
                "status" -> binding.bottomNav.selectedItemId = R.id.nav_status
                "setting" -> binding.bottomNav.selectedItemId = R.id.nav_setting
                else -> binding.bottomNav.selectedItemId = R.id.nav_home
            }
            return
        }
        this.loadData()
    }

    private fun loadData() {
        lifecycleScope.launch(Dispatchers.IO) {
            if (!disallowLoadHome) {
                if (isOnline(applicationContext)) {
                    runOnUiThread {
                        binding.incNoNetwork.lnNoNetwork.visibility = View.GONE
                    }
                    if (dataUtil?.connectionsCache == null) {
                        withContext(Dispatchers.Main) {
                            if (supportFragmentManager.isStateSaved.not()) {
                                callDataServer()
                            }
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            displayHome()
                        }
                    }
                } else {
                    runOnUiThread {
                        binding.incNoNetwork.lnNoNetwork.visibility = View.VISIBLE
                        binding.incError.lnError.visibility = View.GONE
                        binding.incLoading.lnLoading.visibility = View.GONE
                        binding.frameContent.visibility = View.GONE
                    }
                }
            } else {
                runOnUiThread {
                    setTitleActionbar(currentTitle)
                    binding.incError.lnError.visibility = View.GONE
                    binding.incLoading.lnLoading.visibility = View.GONE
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
        isLoading = true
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
                val currentFragment = supportFragmentManager.findFragmentByTag(
                    HomeFragment::class.java.name
                ) as HomeFragment?
                currentFragment?.filter("")
                return true
            }

            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                val currentFragment = supportFragmentManager.findFragmentByTag(
                    HomeFragment::class.java.name
                ) as HomeFragment?
                currentFragment?.closeSearch()
                return true
            }
        })
        try {
            val searchView =
                menuSearch.actionView as SearchView? ?: return super.onCreateOptionsMenu(menu)
            searchView.maxWidth = Int.MAX_VALUE
            val editText =
                searchView.findViewById<EditText>(androidx.appcompat.R.id.search_src_text)
            editText.imeOptions = EditorInfo.IME_ACTION_DONE
            editText.setTextColor(resources.getColor(R.color.colorWhite, theme))
            editText.setHintTextColor(resources.getColor(R.color.colorWhiteTransparent, theme))
            searchView.queryHint = getString(R.string.search_hint)
            searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
                override fun onQueryTextSubmit(query: String): Boolean {
                    return false
                }

                override fun onQueryTextChange(newText: String): Boolean {
                    val closeBtn =
                        searchView.findViewById<View>(androidx.appcompat.R.id.search_close_btn)
                    if (closeBtn != null) {
                        closeBtn.visibility = View.GONE
                    }
                    val currentFragment = supportFragmentManager.findFragmentByTag(
                        HomeFragment::class.java.name
                    ) as HomeFragment?
                    if (currentFragment != null) {
                        val params = Bundle()
                        params.putString(FirebaseAnalytics.Param.SEARCH_TERM, newText)
                        logAnalyticsEvent(FirebaseAnalytics.Event.SEARCH, params)
                        currentFragment.filter(newText)
                        return true
                    }
                    return false
                }
            })
            if (vpnGateConnectionList != null && vpnGateConnectionList!!.filter != null) {
                menu.findItem(R.id.action_filter).setIcon(R.drawable.ic_filter_active_white)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Got exception when handle search view", e)
        }
        return super.onCreateOptionsMenu(menu)
    }

    private fun postVPNGateAPI() {
        val vpnGateConnectionList = connectionListViewModel!!.vpnGateConnectionList.value
        isLoading = false
        binding.frameContent.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            if (vpnGateConnectionList != null && "" != sortProperty) {
                vpnGateConnectionList.sort(sortProperty, sortType, true)
            }
            if (dataUtil!!.isAcceptedPrivacyPolicy) {
                withContext(Dispatchers.Main) {
                    displayHome()
                }
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (isLoading) {
            Toast.makeText(
                this,
                resources.getText(R.string.feature_not_available),
                Toast.LENGTH_LONG
            ).show()
            return true
        }
        val itemId = item.itemId
        if (itemId == R.id.action_sort) {
            val sortBottomSheetDialog = SortBottomSheetDialog.newInstance(
                sortProperty, sortType
            )
            sortBottomSheetDialog.setOnApplyClickListener(object :
                SortBottomSheetDialog.OnApplyClickListener {
                override fun onApplyClick(sortProperty: String?, sortType: Int) {
                    this@MainActivity.sortProperty = sortProperty
                    this@MainActivity.sortType = sortType
                    dataUtil!!.setStringSetting(SORT_PROPERTY_KEY, this@MainActivity.sortProperty)
                    dataUtil!!.setIntSetting(SORT_TYPE_KEY, this@MainActivity.sortType)
                    val currentFragment = supportFragmentManager.findFragmentByTag(
                        HomeFragment::class.java.name
                    ) as HomeFragment?
                    if (currentFragment != null) {
                        val params = Bundle()
                        params.putString("property", this@MainActivity.sortProperty)
                        params.putString(
                            "type",
                            if (this@MainActivity.sortType == VPNGateConnectionList.ORDER.ASC) "ASC" else "DESC"
                        )
                        logAnalyticsEvent("Sort", params)
                        currentFragment.sort(
                            this@MainActivity.sortProperty,
                            this@MainActivity.sortType
                        )
                    }
                }
            })
            if (!isFinishing && !isDestroyed) {
                sortBottomSheetDialog.show(supportFragmentManager, SortBottomSheetDialog.TAG)
            }
            return true
        }

        if (itemId == R.id.action_filter && vpnGateConnectionList != null) {
            val filterBottomSheetDialog = newInstance(
                vpnGateConnectionList!!.filter
            )
            filterBottomSheetDialog.onButtonClickListener =
                object : OnButtonClickListener {
                    override fun onButtonClick(filter: VPNGateConnectionList.Filter?) {
                        mMenu!!.findItem(R.id.action_filter)
                            .setIcon(if (filter == null) R.drawable.ic_filter_white else R.drawable.ic_filter_active_white)
                        val homeFragment = supportFragmentManager.findFragmentByTag(
                            HomeFragment::class.java.name
                        ) as HomeFragment?
                        if (homeFragment != null && vpnGateConnectionList != null) {
                            val params = Bundle()
                            params.putString("filterObj", Gson().toJson(filter))
                            logAnalyticsEvent("Filter", params)
                            vpnGateConnectionList!!.filter = filter
                            homeFragment.advanceFilter(filter)
                        }
                    }
                }
            if (!isFinishing && !isDestroyed) {
                filterBottomSheetDialog.show(supportFragmentManager, FilterBottomSheetDialog.TAG)
            }
        }

        return super.onOptionsItemSelected(item)
    }

    private fun displayHome() {
        isLoading = false
        binding.incLoading.lnLoading.visibility = View.GONE
        if (vpnGateConnectionList != null && (currentUrl.isNullOrEmpty() || currentUrl == "home")) {
            replaceFragment("home")
        }
    }

    private fun stopRequest() {
        try {
            binding.incError.lnError.visibility = View.GONE
            binding.incLoading.lnLoading.visibility = View.GONE
            binding.incNoNetwork.lnNoNetwork.visibility = View.GONE
        } catch (e: Exception) {
            Log.e(TAG, "Got exception when handle stopRequest", e)
        }
    }

    private fun replaceFragment(url: String?) {
        try {
            Log.d(TAG, "replaceFragment: $url")
            if (url != null && (url != currentUrl || url == "home")) {
                toggleAction(url == "home" && vpnGateConnectionList != null)
                if (url != "home") {
                    binding.incLoading.lnLoading.visibility = View.GONE
                    binding.incNoNetwork.lnNoNetwork.visibility = View.GONE
                    binding.incError.lnError.visibility = View.GONE
                }
                currentUrl = url
                var fragment: Fragment? = null
                var tag: String? = ""
                var title = resources.getString(R.string.app_name)
                when (url) {
                    "privacy-policy" -> {
                        tag = PrivacyPolicyFragment::class.java.name
                        fragment = supportFragmentManager.findFragmentByTag(tag)
                            ?: PrivacyPolicyFragment()
                        title = getString(R.string.privacy_policy_title)
                    }

                    "home" -> {
                        tag = HomeFragment::class.java.name
                        fragment = supportFragmentManager.findFragmentByTag(tag) ?: HomeFragment()
                    }

                    "status" -> {
                        tag = StatusFragment::class.java.name
                        fragment = supportFragmentManager.findFragmentByTag(tag) ?: StatusFragment()
                        title = resources.getString(R.string.status)
                    }

                    "setting" -> {
                        tag = SettingFragment::class.java.name
                        fragment = supportFragmentManager.findFragmentByTag(tag) ?: SettingFragment()
                        title = resources.getString(R.string.setting)
                    }

                    else -> {}
                }
                if (fragment != null) {
                    binding.frameContent.visibility = View.VISIBLE
                    setTitleActionbar(title)
                    val transaction = supportFragmentManager.beginTransaction()
                    if (!fragment.isAdded) {
                        transaction.add(binding.frameContent.id, fragment, tag)
                    }
                    if (currentFragmentTag != null && currentFragmentTag != tag) {
                        supportFragmentManager.findFragmentByTag(currentFragmentTag)?.let {
                            transaction.hide(it)
                        }
                    }
                    transaction.show(fragment)
                    transaction.commitNow()
                    currentFragmentTag = tag
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Got exception when handle replaceFragment", e)
        }
    }

    private fun startHome() {
        this.loadData()
        replaceFragment("home")
    }

    fun restartApp() {
        try {
            val i = checkNotNull(
                baseContext.packageManager
                    .getLaunchIntentForPackage(baseContext.packageName)
            )
            i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            startActivity(i)
            this.finishAffinity()
        } catch (e: Exception) {
            Log.e(TAG, "Got exception when handle restartApp", e)
            this.startHome()
        }
    }

    private fun toggleAction(visible: Boolean) {
        if (mMenu != null) {
            mMenu!!.findItem(R.id.action_search).setVisible(visible)
            mMenu!!.findItem(R.id.action_sort).setVisible(visible)
            mMenu!!.findItem(R.id.action_filter).setVisible(visible)
        }
    }

    private fun addBackPressedHandler() {
        onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val startUpUrl = if (dataUtil!!.getIntSetting(
                        DataUtil.SETTING_STARTUP_SCREEN,
                        0
                    ) == 0
                ) "home" else "status"
                if (startUpUrl == currentUrl) {
                    if (doubleBackToExitPressedOnce) {
                        this@MainActivity.finish()
                        return
                    }
                    doubleBackToExitPressedOnce = true
                    Toast.makeText(
                        this@MainActivity,
                        resources.getString(R.string.press_back_again_to_exit),
                        Toast.LENGTH_SHORT
                    ).show()
                    Handler(mainLooper).postDelayed({ doubleBackToExitPressedOnce = false }, 2000)
                } else {
                    if (vpnGateConnectionList == null) {
                        callDataServer()
                    }
                    binding.bottomNav.selectedItemId =
                        if (startUpUrl == "status") R.id.nav_status else R.id.nav_home
                    replaceFragment(startUpUrl)
                }
            }
        })
    }

    private fun setTitleActionbar(title: String?) {
        currentTitle = title
        if (supportActionBar != null) {
            supportActionBar!!.title = title
        }
    }

    fun onError(error: String?) {
        val params = Bundle()
        params.putString("screen", "home")
        logAnalyticsEvent("Error", params)
        binding.frameContent.visibility = View.GONE
        binding.incLoading.lnLoading.visibility = View.GONE
        binding.incError.lnError.visibility = View.VISIBLE
        binding.incNoNetwork.lnNoNetwork.visibility = View.GONE
        Log.w(TAG, "Error on MainActivity.onError %s".format(error))
    }

    var vpnGateConnectionList: VPNGateConnectionList?
        get() = connectionListViewModel!!.vpnGateConnectionList.value
        set(inVpnGateConnectionList) {
            lifecycleScope.launch {
                connectionListViewModel!!.vpnGateConnectionList.value = inVpnGateConnectionList
                withContext(Dispatchers.Main) {
                    if (mMenu != null) {
                        mMenu!!.findItem(R.id.action_filter)
                            .setIcon(if (inVpnGateConnectionList?.filter != null) R.drawable.ic_filter_active_white else R.drawable.ic_filter_white)
                    }
                }
            }
        }

    companion object {
        const val TARGET_FRAGMENT: String = "TARGET_FRAGMENT"
        private const val TAG = "MainActivity"
        private const val SORT_PROPERTY_KEY = "SORT_PROPERTY_KEY"
        private const val SORT_TYPE_KEY = "SORT_TYPE_KEY"
    }
}nit var binding: ActivityMainBinding
    private var paidServerUtil: PaidServerUtil? = null

    private val broadcastReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            when (action) {
                BaseProvider.ACTION.ACTION_CHANGE_NETWORK_STATE -> {
                    if (isInFront) {
                        initState()
                    }
                }

                BaseProvider.ACTION.ACTION_CLEAR_CACHE -> connectionListViewModel?.vpnGateConnectionList?.postValue(
                    null
                )

                BaseProvider.ACTION.ACTION_CONNECT_VPN -> {
                    try {
                        checkStatusMenu()
                    } catch (e: Exception) {
                        Log.e(TAG, "Got exception when handle broadcast receive", e)
                    }
                }

                else -> {}
            }
        }
    }

    private fun logAnalyticsEvent(eventName: String, params: Bundle) {
        try {
            FirebaseAnalytics.getInstance(applicationContext).logEvent(eventName, params)
        } catch (e: Exception) {
            Log.w(TAG, "FirebaseAnalytics skipped: $eventName")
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
        connectionListViewModel!!.isLoading.observe(this) { aBoolean: Boolean ->
            if (aBoolean) {
                if (vpnGateConnectionList == null || vpnGateConnectionList!!.size() == 0) {
                    binding.incLoading.lnLoading.visibility = View.VISIBLE
                }
            } else if (intent.getStringExtra(TARGET_FRAGMENT) == null) {
                postVPNGateAPI()
            }
        }
        connectionListViewModel!!.isError.observe(this) { isError: Boolean ->
            if (isError) {
                onError("")
            } else {
                binding.incError.lnError.visibility = View.GONE
            }
        }
        if (savedInstanceState != null) {
            isLoading = false
            currentUrl = savedInstanceState.getString("currentUrl")
            currentTitle = savedInstanceState.getString("currentTitle")
            currentFragmentTag = savedInstanceState.getString("currentFragmentTag")
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val initialToolbarTop = binding.toolbar.paddingTop
        val initialToolbarLeft = binding.toolbar.paddingLeft
        val initialToolbarRight = binding.toolbar.paddingRight
        val initialFrameLeft = binding.frameContent.paddingLeft
        val initialFrameRight = binding.frameContent.paddingRight
        val initialBottomNavBottom = binding.bottomNav.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.activityMainRoot) { _, windowInsets ->
            val insets = InsetUtils.getSystemBarsInsets(windowInsets)
            binding.toolbar.updatePadding(
                left = initialToolbarLeft + insets.left,
                top = initialToolbarTop + insets.top,
                right = initialToolbarRight + insets.right
            )
            binding.frameContent.updatePadding(
                left = initialFrameLeft + insets.left,
                right = initialFrameRight + insets.right
            )
            binding.bottomNav.updatePadding(bottom = initialBottomNavBottom + insets.bottom)
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.activityMainRoot)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(false)
        supportActionBar?.setHomeButtonEnabled(false)

        binding.incError.lnError.setOnClickListener(this)
        binding.adContainerHome.visibility = View.GONE

        setupBottomNavigation()

        sortProperty = dataUtil!!.getStringSetting(SORT_PROPERTY_KEY, "")
        sortType = dataUtil!!.getIntSetting(SORT_TYPE_KEY, VPNGateConnectionList.ORDER.ASC)
        paidServerUtil = instance!!.paidServerUtil!!
        checkNotNull(paidServerUtil)
        paidServerUtil!!.setStartupScreen(PaidServerUtil.StartUpScreen.FREE_SERVER)

        val filter = IntentFilter()
        filter.addAction(BaseProvider.ACTION.ACTION_CHANGE_NETWORK_STATE)
        filter.addAction(BaseProvider.ACTION.ACTION_CLEAR_CACHE)
        filter.addAction(BaseProvider.ACTION.ACTION_CONNECT_VPN)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(broadcastReceiver, filter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(broadcastReceiver, filter)
        }

        addBackPressedHandler()
        lifecycleScope.launch(Dispatchers.IO) {
            disallowLoadHome =
                vpnGateConnectionList != null && vpnGateConnectionList!!.size() > 0
            withContext(Dispatchers.Main) {
                initState()
            }
        }
    }

    private fun setupBottomNavigation() {
        val menu = binding.bottomNav.menu
        // Sembunyikan menu yang tidak diperlukan (Paid Server, Help, About, Get Pro)
        menu.findItem(R.id.nav_paid_server)?.isVisible = false
        menu.findItem(R.id.nav_help)?.isVisible = false
        menu.findItem(R.id.nav_about)?.isVisible = false
        menu.findItem(R.id.nav_get_pro)?.isVisible = false
        menu.setGroupVisible(R.id.menu_top, false)

        binding.bottomNav.setOnItemSelectedListener { menuItem ->
            if (!dataUtil!!.isAcceptedPrivacyPolicy) {
                Toast.makeText(this, getText(R.string.must_accept_privacy_policy), Toast.LENGTH_LONG)
                    .show()
                return@setOnItemSelectedListener false
            }
            disallowLoadHome = true
            when (menuItem.itemId) {
                R.id.nav_home -> {
                    if (vpnGateConnectionList == null || vpnGateConnectionList!!.size() == 0) {
                        callDataServer()
                    }
                    replaceFragment("home")
                    disallowLoadHome = false
                    binding.toolbar.collapseActionView()
                    true
                }

                R.id.nav_status -> {
                    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
                    val sstpHostName = prefs.getString(OscPrefKey.HOME_HOSTNAME.toString(), "")
                    val isOpenVPNFreeConnected = dataUtil!!.lastVPNConnection != null
                    val isSSTPFreeConnected = !sstpHostName.isNullOrEmpty() &&
                            !dataUtil!!.getBooleanSetting(DataUtil.IS_LAST_CONNECTED_PAID, false)
                    if (!isOpenVPNFreeConnected && !isSSTPFreeConnected) {
                        Toast.makeText(
                            applicationContext,
                            getString(R.string.connect_one_warning),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnItemSelectedListener false
                    }
                    replaceFragment("status")
                    binding.toolbar.collapseActionView()
                    true
                }

                R.id.nav_setting -> {
                    replaceFragment("setting")
                    stopRequest()
                    binding.toolbar.collapseActionView()
                    true
                }

                else -> false
            }
        }
    }

    private fun checkStatusMenu() {
        // Tab Status selalu ditampilkan agar 3 menu bawah tetap simetris (Home, Status, Setting)
        binding.bottomNav.menu.findItem(R.id.nav_status)?.isVisible = true
    }

    private fun initState() {
        checkStatusMenu()
        if (!dataUtil!!.isAcceptedPrivacyPolicy) {
            binding.bottomNav.visibility = View.GONE
            binding.dividerBottomNav.visibility = View.GONE
            replaceFragment("privacy-policy")
            return
        }
        binding.bottomNav.visibility = View.VISIBLE
        binding.dividerBottomNav.visibility = View.VISIBLE

        if (dataUtil!!.getIntSetting(
                DataUtil.SETTING_STARTUP_SCREEN,
                0
            ) == 1 && dataUtil!!.lastVPNConnection != null
        ) {
            replaceFragment("status")
            binding.bottomNav.selectedItemId = R.id.nav_status
            return
        }
        val targetFragment = intent.getStringExtra(TARGET_FRAGMENT)
        if (targetFragment != null) {
            intent.removeExtra(TARGET_FRAGMENT)
            replaceFragment(targetFragment)
            when (targetFragment) {
                "status" -> binding.bottomNav.selectedItemId = R.id.nav_status
                "setting" -> binding.bottomNav.selectedItemId = R.id.nav_setting
                else -> binding.bottomNav.selectedItemId = R.id.nav_home
            }
            return
        }
        this.loadData()
    }

    private fun loadData() {
        lifecycleScope.launch(Dispatchers.IO) {
            if (!disallowLoadHome) {
                if (isOnline(applicationContext)) {
                    runOnUiThread {
                        binding.incNoNetwork.lnNoNetwork.visibility = View.GONE
                    }
                    if (dataUtil?.connectionsCache == null) {
                        withContext(Dispatchers.Main) {
                            if (supportFragmentManager.isStateSaved.not()) {
                                callDataServer()
                            }
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            displayHome()
                        }
                    }
                } else {
                    runOnUiThread {
                        binding.incNoNetwork.lnNoNetwork.visibility = View.VISIBLE
                        binding.incError.lnError.visibility = View.GONE
                        binding.incLoading.lnLoading.visibility = View.GONE
                        binding.frameContent.visibility = View.GONE
                    }
                }
            } else {
                runOnUiThread {
                    setTitleActionbar(currentTitle)
                    binding.incError.lnError.visibility = View.GONE
                    binding.incLoading.lnLoading.visibility = View.GONE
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
        isLoading = true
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
                val currentFragment = supportFragmentManager.findFragmentByTag(
                    HomeFragment::class.java.name
                ) as HomeFragment?
                currentFragment?.filter("")
                return true
            }

            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                val currentFragment = supportFragmentManager.findFragmentByTag(
                    HomeFragment::class.java.name
                ) as HomeFragment?
                currentFragment?.closeSearch()
                return true
            }
        })
        try {
            val searchView =
                menuSearch.actionView as SearchView? ?: return super.onCreateOptionsMenu(menu)
            searchView.maxWidth = Int.MAX_VALUE
            val editText =
                searchView.findViewById<EditText>(androidx.appcompat.R.id.search_src_text)
            editText.imeOptions = EditorInfo.IME_ACTION_DONE
            editText.setTextColor(resources.getColor(R.color.colorWhite, theme))
            editText.setHintTextColor(resources.getColor(R.color.colorWhiteTransparent, theme))
            searchView.queryHint = getString(R.string.search_hint)
            searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
                override fun onQueryTextSubmit(query: String): Boolean {
                    return false
                }

                override fun onQueryTextChange(newText: String): Boolean {
                    val closeBtn =
                        searchView.findViewById<View>(androidx.appcompat.R.id.search_close_btn)
                    if (closeBtn != null) {
                        closeBtn.visibility = View.GONE
                    }
                    val currentFragment = supportFragmentManager.findFragmentByTag(
                        HomeFragment::class.java.name
                    ) as HomeFragment?
                    if (currentFragment != null) {
                        val params = Bundle()
                        params.putString(FirebaseAnalytics.Param.SEARCH_TERM, newText)
                        logAnalyticsEvent(FirebaseAnalytics.Event.SEARCH, params)
                        currentFragment.filter(newText)
                        return true
                    }
                    return false
                }
            })
            if (vpnGateConnectionList != null && vpnGateConnectionList!!.filter != null) {
                menu.findItem(R.id.action_filter).setIcon(R.drawable.ic_filter_active_white)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Got exception when handle search view", e)
        }
        return super.onCreateOptionsMenu(menu)
    }

    private fun postVPNGateAPI() {
        val vpnGateConnectionList = connectionListViewModel!!.vpnGateConnectionList.value
        isLoading = false
        binding.frameContent.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            if (vpnGateConnectionList != null && "" != sortProperty) {
                vpnGateConnectionList.sort(sortProperty, sortType, true)
            }
            if (dataUtil!!.isAcceptedPrivacyPolicy) {
                withContext(Dispatchers.Main) {
                    displayHome()
                }
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (isLoading) {
            Toast.makeText(
                this,
                resources.getText(R.string.feature_not_available),
                Toast.LENGTH_LONG
            ).show()
            return true
        }
        val itemId = item.itemId
        if (itemId == R.id.action_sort) {
            val sortBottomSheetDialog = SortBottomSheetDialog.newInstance(
                sortProperty, sortType
            )
            sortBottomSheetDialog.setOnApplyClickListener(object :
                SortBottomSheetDialog.OnApplyClickListener {
                override fun onApplyClick(sortProperty: String?, sortType: Int) {
                    this@MainActivity.sortProperty = sortProperty
                    this@MainActivity.sortType = sortType
                    dataUtil!!.setStringSetting(SORT_PROPERTY_KEY, this@MainActivity.sortProperty)
                    dataUtil!!.setIntSetting(SORT_TYPE_KEY, this@MainActivity.sortType)
                    val currentFragment = supportFragmentManager.findFragmentByTag(
                        HomeFragment::class.java.name
                    ) as HomeFragment?
                    if (currentFragment != null) {
                        val params = Bundle()
                        params.putString("property", this@MainActivity.sortProperty)
                        params.putString(
                            "type",
                            if (this@MainActivity.sortType == VPNGateConnectionList.ORDER.ASC) "ASC" else "DESC"
                        )
                        logAnalyticsEvent("Sort", params)
                        currentFragment.sort(
                            this@MainActivity.sortProperty,
                            this@MainActivity.sortType
                        )
                    }
                }
            })
            if (!isFinishing && !isDestroyed) {
                sortBottomSheetDialog.show(supportFragmentManager, SortBottomSheetDialog.TAG)
            }
            return true
        }

        if (itemId == R.id.action_filter && vpnGateConnectionList != null) {
            val filterBottomSheetDialog = newInstance(
                vpnGateConnectionList!!.filter
            )
            filterBottomSheetDialog.onButtonClickListener =
                object : OnButtonClickListener {
                    override fun onButtonClick(filter: VPNGateConnectionList.Filter?) {
                        mMenu!!.findItem(R.id.action_filter)
                            .setIcon(if (filter == null) R.drawable.ic_filter_white else R.drawable.ic_filter_active_white)
                        val homeFragment = supportFragmentManager.findFragmentByTag(
                            HomeFragment::class.java.name
                        ) as HomeFragment?
                        if (homeFragment != null && vpnGateConnectionList != null) {
                            val params = Bundle()
                            params.putString("filterObj", Gson().toJson(filter))
                            logAnalyticsEvent("Filter", params)
                            vpnGateConnectionList!!.filter = filter
                            homeFragment.advanceFilter(filter)
                        }
                    }
                }
            if (!isFinishing && !isDestroyed) {
                filterBottomSheetDialog.show(supportFragmentManager, FilterBottomSheetDialog.TAG)
            }
        }

        return super.onOptionsItemSelected(item)
    }

    private fun displayHome() {
        isLoading = false
        binding.incLoading.lnLoading.visibility = View.GONE
        if (vpnGateConnectionList != null && (currentUrl.isNullOrEmpty() || currentUrl == "home")) {
            replaceFragment("home")
        }
    }

    private fun stopRequest() {
        try {
            binding.incError.lnError.visibility = View.GONE
            binding.incLoading.lnLoading.visibility = View.GONE
            binding.incNoNetwork.lnNoNetwork.visibility = View.GONE
        } catch (e: Exception) {
            Log.e(TAG, "Got exception when handle stopRequest", e)
        }
    }

    private fun replaceFragment(url: String?) {
        try {
            Log.d(TAG, "replaceFragment: $url")
            if (url != null && (url != currentUrl || url == "home")) {
                toggleAction(url == "home" && vpnGateConnectionList != null)
                if (url != "home") {
                    binding.incLoading.lnLoading.visibility = View.GONE
                    binding.incNoNetwork.lnNoNetwork.visibility = View.GONE
                    binding.incError.lnError.visibility = View.GONE
                }
                currentUrl = url
                var fragment: Fragment? = null
                var tag: String? = ""
                var title = resources.getString(R.string.app_name)
                when (url) {
                    "privacy-policy" -> {
                        tag = PrivacyPolicyFragment::class.java.name
                        fragment = supportFragmentManager.findFragmentByTag(tag)
                            ?: PrivacyPolicyFragment()
                        title = getString(R.string.privacy_policy_title)
                    }

                    "home" -> {
                        tag = HomeFragment::class.java.name
                        fragment = supportFragmentManager.findFragmentByTag(tag) ?: HomeFragment()
                    }

                    "status" -> {
                        tag = StatusFragment::class.java.name
                        fragment = supportFragmentManager.findFragmentByTag(tag) ?: StatusFragment()
                        title = resources.getString(R.string.status)
                    }

                    "setting" -> {
                        tag = SettingFragment::class.java.name
                        fragment = supportFragmentManager.findFragmentByTag(tag) ?: SettingFragment()
                        title = resources.getString(R.string.setting)
                    }

                    else -> {}
                }
                if (fragment != null) {
                    binding.frameContent.visibility = View.VISIBLE
                    setTitleActionbar(title)
                    val transaction = supportFragmentManager.beginTransaction()
                    if (!fragment.isAdded) {
                        transaction.add(binding.frameContent.id, fragment, tag)
                    }
                    if (currentFragmentTag != null && currentFragmentTag != tag) {
                        supportFragmentManager.findFragmentByTag(currentFragmentTag)?.let {
                            transaction.hide(it)
                        }
                    }
                    transaction.show(fragment)
                    transaction.commitNow()
                    currentFragmentTag = tag
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Got exception when handle replaceFragment", e)
        }
    }

    private fun startHome() {
        this.loadData()
        replaceFragment("home")
    }

    fun restartApp() {
        try {
            val i = checkNotNull(
                baseContext.packageManager
                    .getLaunchIntentForPackage(baseContext.packageName)
            )
            i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            startActivity(i)
            this.finishAffinity()
        } catch (e: Exception) {
            Log.e(TAG, "Got exception when handle restartApp", e)
            this.startHome()
        }
    }

    private fun toggleAction(visible: Boolean) {
        if (mMenu != null) {
            mMenu!!.findItem(R.id.action_search).setVisible(visible)
            mMenu!!.findItem(R.id.action_sort).setVisible(visible)
            mMenu!!.findItem(R.id.action_filter).setVisible(visible)
        }
    }

    private fun addBackPressedHandler() {
        onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val startUpUrl = if (dataUtil!!.getIntSetting(
                        DataUtil.SETTING_STARTUP_SCREEN,
                        0
                    ) == 0
                ) "home" else "status"
                if (startUpUrl == currentUrl) {
                    if (doubleBackToExitPressedOnce) {
                        this@MainActivity.finish()
                        return
                    }
                    doubleBackToExitPressedOnce = true
                    Toast.makeText(
                        this@MainActivity,
                        resources.getString(R.string.press_back_again_to_exit),
                        Toast.LENGTH_SHORT
                    ).show()
                    Handler(mainLooper).postDelayed({ doubleBackToExitPressedOnce = false }, 2000)
                } else {
                    if (vpnGateConnectionList == null) {
                        callDataServer()
                    }
                    binding.bottomNav.selectedItemId =
                        if (startUpUrl == "status") R.id.nav_status else R.id.nav_home
                    replaceFragment(startUpUrl)
                }
            }
        })
    }

    private fun setTitleActionbar(title: String?) {
        currentTitle = title
        if (supportActionBar != null) {
            supportActionBar!!.title = title
        }
    }

    fun onError(error: String?) {
        val params = Bundle()
        params.putString("screen", "home")
        logAnalyticsEvent("Error", params)
        binding.frameContent.visibility = View.GONE
        binding.incLoading.lnLoading.visibility = View.GONE
        binding.incError.lnError.visibility = View.VISIBLE
        binding.incNoNetwork.lnNoNetwork.visibility = View.GONE
        Log.w(TAG, "Error on MainActivity.onError %s".format(error))
    }

    var vpnGateConnectionList: VPNGateConnectionList?
        get() = connectionListViewModel!!.vpnGateConnectionList.value
        set(inVpnGateConnectionList) {
            lifecycleScope.launch {
                connectionListViewModel!!.vpnGateConnectionList.value = inVpnGateConnectionList
                withContext(Dispatchers.Main) {
                    if (mMenu != null) {
                        mMenu!!.findItem(R.id.action_filter)
                            .setIcon(if (inVpnGateConnectionList?.filter != null) R.drawable.ic_filter_active_white else R.drawable.ic_filter_white)
                    }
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