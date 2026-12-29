package com.vpngater.app

import android.app.Application
import com.vpngater.app.activities.DetailActivity
import com.vpngater.app.activities.MainActivity
import com.vpngater.app.db.AppDatabase
import com.vpngater.app.db.ExcludedAppDao
import com.vpngater.app.db.VPNGateItemDao
import com.vpngater.app.engine.DualEnginePresetManager
import com.vpngater.app.engine.EnginePrefs
import com.vpngater.app.engine.VpnEngineRouter
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.DataUtil
import de.blinkt.openvpn.core.OpenVPNService

class App : Application() {

    var dataUtil: DataUtil? = null
    lateinit var vpnGateItemDao: VPNGateItemDao
    lateinit var excludedAppDao: ExcludedAppDao

    override fun onCreate() {
        super.onCreate()
        instance = this
        dataUtil = DataUtil(applicationContext)

        val db = AppDatabase.getDatabase(applicationContext)
        vpnGateItemDao = db.vpnGateItemDao()
        excludedAppDao = db.excludedAppDao()

        val lastConn = dataUtil?.lastVPNConnection
        if (lastConn != null) {
            OpenVPNService.setNotificationActivityClass(DetailActivity::class.java)
        } else {
            OpenVPNService.setNotificationActivityClass(MainActivity::class.java)
        }

        // Inisialisasi log status Dual Engine saat aplikasi mulai
        AppLogger.info("Engine", "Dual Engine siap: ${DualEnginePresetManager.summary(this)}")
        AppLogger.info(
            "Engine",
            "Active -> OVPN=${VpnEngineRouter.activeOpenVpnChoice(this)}, " +
                "SSTP=${VpnEngineRouter.activeSstpChoice(this)}, " +
                "L2TP=${VpnEngineRouter.activeL2tpChoice(this)}, " +
                "BG=${EnginePrefs.isRunOnBackground(this)}, " +
                "AutoRetry=${EnginePrefs.isAutoRetryEnabled(this)}"
        )
    }

    companion object {
        const val VPN_PROFILE_COMPAT_MODE_24X = 20400

        @JvmStatic
        var instance: App? = null
            private set

        @JvmStatic
        var isMobileAdsInitialized: Boolean = false

        @JvmStatic
        fun runWhenInitialized(runnable: Runnable) {
            // No-op: AdMob sudah dihapus
        }

        @JvmStatic
        fun cancelPendingCallbacks(runnable: Runnable) {
            // No-op: AdMob sudah dihapus
        }
    }
}
