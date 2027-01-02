package com.vpngater.app

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.google.android.gms.security.ProviderInstaller
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.vpngater.app.activities.DetailActivity
import com.vpngater.app.activities.MainActivity
import com.vpngater.app.db.AppDatabase
import com.vpngater.app.db.ExcludedAppDao
import com.vpngater.app.db.VPNGateItemDao
import com.vpngater.app.engine.UnifiedVpnNotificationManager
import com.vpngater.app.models.ExcludedApp
import com.vpngater.app.utils.DataUtil
import de.blinkt.openvpn.core.OpenVPNService
import kittoku.osc.service.SstpVpnService
// Sesuaikan import ini dengan package SoftEtherVpnService di proyek Anda (cek di HomeFragment.kt)
import com.vpngater.softether.SoftEtherVpnService

class App : Application() {
    var dataUtil: DataUtil? = null
        private set

    private lateinit var appDatabase: AppDatabase
    lateinit var vpnGateItemDao: VPNGateItemDao
    lateinit var excludedAppDao: ExcludedAppDao

    override fun onCreate() {
        super.onCreate()
        initDummyFirebaseIfNeeded()
        initDatabase()

        instance = this
        dataUtil = DataUtil(this)

        val startUpDetail = dataUtil!!.getIntSetting(DataUtil.SETTING_STARTUP_SCREEN, 0) == 0
        OpenVPNService.setNotificationActivityClass(
            if (startUpDetail) DetailActivity::class.java else MainActivity::class.java
        )

        // 1. Hook global OpenVPN: semua startForeground / notify memakai notifikasi custom (ID 9402)
        OpenVPNService.setCustomNotificationProvider(
            OpenVPNService.CustomNotificationProvider { ctx ->
                UnifiedVpnNotificationManager.buildNotification(ctx)
            }
        )

        // 2. Hook global MS-SSTP: cegah notifikasi lama kittoku.osc muncul saat connecting/connected
        SstpVpnService.setCustomNotificationProvider { ctx ->
            UnifiedVpnNotificationManager.buildNotification(ctx)
        }

        // 3. Hook global SoftEther: cegah notifikasi lama "Establishing SoftEther session..." muncul
        SoftEtherVpnService.setCustomNotificationProvider { ctx ->
            UnifiedVpnNotificationManager.buildNotification(ctx)
        }

        installSecurityProvider()
    }

    private fun initDummyFirebaseIfNeeded() {
        try {
            if (FirebaseApp.getApps(this).isEmpty()) {
                val options = FirebaseOptions.Builder()
                    .setApplicationId("1:100000000000:android:0000000000000000")
                    .setApiKey("AIzaSyVPNGATErLocalBuildKey")
                    .setProjectId("vpngater-app")
                    .build()
                FirebaseApp.initializeApp(this, options)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Firebase fallback init skipped", t)
        }
    }

    private fun initDatabase() {
        appDatabase = Room.databaseBuilder(
            applicationContext,
            AppDatabase::class.java,
            "vpn_gate_connector"
        )
            .addMigrations(object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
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
    }

    private fun initializeDefaultExcludedApps() {
        val defaults = listOf(
            ExcludedApp(packageName = packageName, appName = "VPNGATEr"),
            ExcludedApp(
                packageName = "com.google.android.projection.gearhead",
                appName = "Android Auto"
            )
        )
        defaults.forEach { app ->
            try {
                if (excludedAppDao.isAppExcluded(app.packageName) == 0) {
                    excludedAppDao.insertExcludedApp(app)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error adding default excluded app: ${app.packageName}", e)
            }
        }
    }

    private fun installSecurityProvider() {
        try {
            ProviderInstaller.installIfNeededAsync(
                applicationContext,
                object : ProviderInstaller.ProviderInstallListener {
                    override fun onProviderInstalled() {
                        Log.d(TAG, "Security provider installed")
                    }

                    override fun onProviderInstallFailed(errorCode: Int, recoveryIntent: Intent?) {
                        Log.w(TAG, "Security provider install failed: $errorCode")
                    }
                }
            )
        } catch (ex: Throwable) {
            Log.w(TAG, "Security provider error", ex)
        }
    }

    companion object {
        private const val TAG = "VPNGATErApp"

        @JvmStatic
        var instance: App? = null
            private set

        const val isImportToOpenVPN: Boolean = false
        const val isMobileAdsInitialized: Boolean = false
        const val VPN_PROFILE_COMPAT_MODE_24X = 20400

        @JvmStatic
        fun ensureMobileAdsInitialized() = Unit

        fun runWhenInitialized(runnable: Runnable) = Unit

        fun cancelPendingCallbacks(runnable: Runnable) = Unit

        fun getResourceString(resId: Int): String = instance!!.getString(resId)
    }
}