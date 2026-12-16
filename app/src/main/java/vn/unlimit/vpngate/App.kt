package vn.unlimit.vpngate

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.room.Room
import com.google.android.gms.security.ProviderInstaller
import com.google.android.gms.tasks.Task
import com.google.android.libraries.ads.mobile.sdk.MobileAds
import com.google.android.libraries.ads.mobile.sdk.initialization.InitializationConfig
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import de.blinkt.openvpn.core.OpenVPNService
import vn.unlimit.vpngate.activities.DetailActivity
import vn.unlimit.vpngate.activities.MainActivity
import vn.unlimit.vpngate.db.AppDatabase
import vn.unlimit.vpngate.db.ExcludedAppDao
import vn.unlimit.vpngate.db.VPNGateItemDao
import vn.unlimit.vpngate.models.ExcludedApp
import vn.unlimit.vpngate.utils.AppOpenManager
import vn.unlimit.vpngate.utils.DataUtil
import vn.unlimit.vpngate.utils.PaidServerUtil
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

class App : Application() {
    var dataUtil: DataUtil? = null
        private set
    @JvmField
    var paidServerUtil: PaidServerUtil? = null
    private lateinit var appDatabase: AppDatabase
    lateinit var vpnGateItemDao: VPNGateItemDao
    lateinit var excludedAppDao: ExcludedAppDao

    private fun copyCrashToClipboard(trace: String) {
        try {
            if (Looper.myLooper() == null) {
                Looper.prepare()
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("VPNGateCrash", trace))
        } catch (_: Throwable) {
        }
    }

    override fun onCreate() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stackTrace = sw.toString()
                Log.e(TAG, "FATAL CRASH: $stackTrace")
                copyCrashToClipboard(stackTrace)

                val intent = Intent(this, CrashActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    putExtra("error_trace", stackTrace)
                }
                startActivity(intent)
                Thread.sleep(400)
                exitProcess(1)
            } catch (e: Throwable) {
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }

        super.onCreate()

        // Inisialisasi FirebaseApp dummy agar DataUtil, RemoteConfig, dan Analytics tidak crash
        try {
            if (FirebaseApp.getApps(this).isEmpty()) {
                val options = FirebaseOptions.Builder()
                    .setApplicationId("1:100000000000:android:0000000000000000")
                    .setApiKey("AIzaSyDummyApiKeyForBuildWithoutGoogleServices")
                    .setProjectId("vpngate-local-build")
                    .build()
                FirebaseApp.initializeApp(this, options)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Dummy FirebaseApp init warning", t)
        }

        try {
            appDatabase = Room.databaseBuilder(applicationContext, AppDatabase::class.java, "vpn_gate_connector")
                .addMigrations(object : androidx.room.migration.Migration(1, 2) {
                    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `excluded_apps` (" +
                                    "`packageName` TEXT NOT NULL, " +
                                    "`appName` TEXT NOT NULL, " +
                                    "PRIMARY KEY(`packageName`))"
                        )
                    }
                })
                .addMigrations(AppDatabase.MIGRATION_2_3)
                .allowMainThreadQueries()
                .build()
            vpnGateItemDao = appDatabase.vpnGateItemDao()
            excludedAppDao = appDatabase.excludedAppDao()
            Thread { initializeDefaultExcludedApps() }.start()
        } catch (t: Throwable) {
            copyCrashToClipboard("DB Init Error:\n${Log.getStackTraceString(t)}")
            throw t
        }

        try {
            if (!BuildConfig.DEBUG) {
                FirebaseCrashlytics.getInstance().setCrashlyticsCollectionEnabled(true)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "FirebaseCrashlytics skipped", t)
        }

        instance = this
        dataUtil = DataUtil(this)
        if (dataUtil!!.hasAds()) {
            ensureMobileAdsInitialized()
            if (dataUtil!!.isAcceptedPrivacyPolicy) {
                try {
                    appOpenManager = AppOpenManager(this)
                } catch (t: Throwable) {
                    Log.w(TAG, "AppOpenManager init skipped", t)
                }
            }
        }
        OpenVPNService.setNotificationActivityClass(
            if (dataUtil!!.getIntSetting(
                    DataUtil.SETTING_STARTUP_SCREEN,
                    0
                ) == 0
            ) DetailActivity::class.java else MainActivity::class.java
        )
        paidServerUtil = PaidServerUtil(this)
        try {
            FirebaseRemoteConfig.getInstance().fetchAndActivate()
                .addOnCompleteListener { task: Task<Boolean> ->
                    if (task.isSuccessful) {
                        val updated = task.result
                        Log.e(TAG, "RemoteConfigUpdated:$updated")
                        isImportToOpenVPN =
                            FirebaseRemoteConfig.getInstance().getBoolean("vpn_import_open_vpn")
                    }
                }
        } catch (t: Throwable) {
            Log.w(TAG, "FirebaseRemoteConfig skipped", t)
        }
        try {
            ProviderInstaller.installIfNeededAsync(applicationContext,
                object : ProviderInstaller.ProviderInstallListener {
                    override fun onProviderInstalled() {
                        Log.d(TAG, "Security provider installed")
                    }

                    override fun onProviderInstallFailed(errorCode: Int, recoveryIntent: Intent?) {
                        Log.e(TAG, "Security provider install failed: $errorCode")
                    }
                })
        } catch (ex: Throwable) {
            ex.printStackTrace()
        }
    }

    private fun initializeDefaultExcludedApps() {
        val selfPackage = ExcludedApp(
            packageName = packageName,
            appName = "Self"
        )
        try {
            val existingSelf = excludedAppDao.isAppExcluded(selfPackage.packageName)
            if (existingSelf == 0) {
                excludedAppDao.insertExcludedApp(selfPackage)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing self excluded app", e)
        }

        val androidAuto = ExcludedApp(
            packageName = "com.google.android.projection.gearhead",
            appName = "Android Auto"
        )

        try {
            val existing = excludedAppDao.isAppExcluded(androidAuto.packageName)
            if (existing == 0) {
                excludedAppDao.insertExcludedApp(androidAuto)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing default excluded apps", e)
        }
    }

    companion object {
        private const val TAG = "VpnGateApp"

        @SuppressLint("StaticFieldLeak")
        var appOpenManager: AppOpenManager? = null
        @JvmStatic
        var instance: App? = null
            private set
        var isImportToOpenVPN: Boolean = false
            private set
        @Volatile
        var isMobileAdsInitialized: Boolean = false
            private set

        private val adsInitStarted = AtomicBoolean(false)

        private val mainHandler = Handler(Looper.getMainLooper())
        private val pendingCallbacks = mutableListOf<Runnable>()

        @Synchronized
        private fun drainPendingCallbacks() {
            val callbacks = ArrayList(pendingCallbacks)
            pendingCallbacks.clear()
            callbacks.forEach { it.run() }
        }

        @Synchronized
        fun runWhenInitialized(runnable: Runnable) {
            if (isMobileAdsInitialized) {
                runnable.run()
            } else {
                pendingCallbacks.add(runnable)
                ensureMobileAdsInitialized()
            }
        }

        @JvmStatic
        @Synchronized
        fun ensureMobileAdsInitialized() {
            val app = instance ?: return
            if (isMobileAdsInitialized) return
            if (app.dataUtil?.hasAds() != true) return
            if (!adsInitStarted.compareAndSet(false, true)) return
            Thread {
                try {
                    MobileAds.initialize(app, InitializationConfig.Builder(app.getString(R.string.admob_app_id)).build()) {
                        mainHandler.post {
                            isMobileAdsInitialized = true
                            drainPendingCallbacks()
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "MobileAds initialization skipped", t)
                }
            }.start()
        }

        @Synchronized
        fun cancelPendingCallbacks(runnable: Runnable) {
            pendingCallbacks.remove(runnable)
        }

        fun getResourceString(resId: Int): String {
            return instance!!.getString(resId)
        }
        const val VPN_PROFILE_COMPAT_MODE_24X = 20400
    }
}

class CrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val trace = intent.getStringExtra("error_trace") ?: "Unknown Error"

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(36, 72, 36, 36)
        }

        val title = TextView(this).apply {
            text = "Terjadi Error (Otomatis tersalin ke Clipboard):"
            setTextColor(Color.WHITE)
            textSize = 18f
        }

        val copyBtn = Button(this).apply {
            text = "Salin Ulang Pesan Error"
            setOnClickListener {
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("CrashLog", trace))
                Toast.makeText(this@CrashActivity, "Tersalin!", Toast.LENGTH_SHORT).show()
            }
        }

        val scroll = ScrollView(this)
        val errorText = TextView(this).apply {
            text = trace
            setTextColor(Color.parseColor("#F87171"))
            textSize = 12f
            setTextIsSelectable(true)
        }

        scroll.addView(errorText)
        layout.addView(title)
        layout.addView(copyBtn)
        layout.addView(scroll)
        setContentView(layout)
    }
}