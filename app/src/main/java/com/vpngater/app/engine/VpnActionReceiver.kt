package com.vpngater.app.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.vpngater.app.activities.MainActivity
import com.vpngater.app.utils.AppLogger
import de.blinkt.openvpn.core.OpenVPNService
import kittoku.osc.service.SstpVpnService
import vn.unlimit.softether.SoftEtherVpnService
import kotlin.system.exitProcess

class VpnActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext

        when (action) {
            UnifiedVpnNotificationManager.ACTION_DISCONNECT -> {
                AppLogger.info("NotifAction", "Disconnect ditekan: menghentikan VPN & auto-reconnect")
                UnifiedVpnNotificationManager.userStopped = true
                UnifiedVpnNotificationManager.hasEverConnected = false
                UnifiedVpnNotificationManager.isPaused = false
                UnifiedVpnNotificationManager.reconnectAttempt = 0
                UnifiedVpnNotificationManager.currentState = UnifiedVpnState.DISCONNECTED

                TunnelWatchdogService.stop(appCtx)
                disconnectAllEngines(appCtx)
                UnifiedVpnNotificationManager.cancel(appCtx)
                appCtx.sendBroadcast(
                    Intent(TunnelWatchdogService.ACTION_USER_DISCONNECT).setPackage(appCtx.packageName)
                )
            }

            UnifiedVpnNotificationManager.ACTION_PAUSE_RESUME -> {
                val nextPaused = !UnifiedVpnNotificationManager.isPaused
                UnifiedVpnNotificationManager.isPaused = nextPaused
                UnifiedVpnNotificationManager.currentState =
                    if (nextPaused) UnifiedVpnState.PAUSED else UnifiedVpnState.CONNECTED
                UnifiedVpnNotificationManager.notify(appCtx)

                AppLogger.info(
                    "NotifAction",
                    if (nextPaused) "Pause ditekan: bypass trafik device tanpa memutus sesi"
                    else "Resume ditekan: mengembalikan trafik ke tunnel VPN"
                )

                if (AltTunnelVpnService.instance != null) {
                    appCtx.startService(
                        Intent(appCtx, AltTunnelVpnService::class.java).apply {
                            this.action = if (nextPaused) AltTunnelVpnService.ACTION_PAUSE else AltTunnelVpnService.ACTION_RESUME
                        }
                    )
                }

                if (SoftEtherVpnService.currentState == SoftEtherVpnService.STATE_CONNECTED ||
                    SoftEtherVpnService.currentState == "PAUSED"
                ) {
                    runCatching {
                        appCtx.startService(
                            Intent(appCtx, SoftEtherVpnService::class.java).apply {
                                this.action = if (nextPaused) {
                                    "vn.unlimit.softether.PAUSE"
                                } else {
                                    "vn.unlimit.softether.RESUME"
                                }
                            }
                        )
                    }
                }

                appCtx.startService(
                    Intent(appCtx, TunnelWatchdogService::class.java).apply {
                        this.action = if (nextPaused) {
                            TunnelWatchdogService.ACTION_PAUSE
                        } else {
                            TunnelWatchdogService.ACTION_RESUME
                        }
                    }
                )
            }

            UnifiedVpnNotificationManager.ACTION_EXIT -> {
                AppLogger.info("NotifAction", "Exit ditekan: keluar penuh & tutup aplikasi")
                UnifiedVpnNotificationManager.userStopped = true
                UnifiedVpnNotificationManager.hasEverConnected = false
                UnifiedVpnNotificationManager.isPaused = false
                UnifiedVpnNotificationManager.reconnectAttempt = 0
                UnifiedVpnNotificationManager.currentState = UnifiedVpnState.DISCONNECTED

                TunnelWatchdogService.stop(appCtx)
                disconnectAllEngines(appCtx)
                UnifiedVpnNotificationManager.cancel(appCtx)

                appCtx.sendBroadcast(
                    Intent(TunnelWatchdogService.ACTION_APP_EXIT).setPackage(appCtx.packageName)
                )

                // Tutup task MainActivity meskipun broadcast belum sempat ditangani Fragment
                runCatching {
                    appCtx.startActivity(
                        Intent(appCtx, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                            putExtra(EXTRA_EXIT_APP, true)
                        }
                    )
                }

                // Pastikan seluruh proses background & service benar-benar mati setelah 450ms
                Handler(Looper.getMainLooper()).postDelayed({
                    android.os.Process.killProcess(android.os.Process.myPid())
                    exitProcess(0)
                }, 450L)
            }
        }
    }

    private fun disconnectAllEngines(appCtx: Context) {
        runCatching { WireGuardChainManager.stopActiveNativeRelay() }
        runCatching { AltTunnelStateHub.markDisconnected() }
        runCatching { AltTunnelVpnService.stop(appCtx) }
        runCatching {
            appCtx.startService(
                Intent(appCtx, OpenVPNService::class.java).apply {
                    this.action = OpenVPNService.DISCONNECT_VPN
                }
            )
        }
        runCatching {
            appCtx.startService(
                Intent(appCtx, SoftEtherVpnService::class.java).apply {
                    this.action = SoftEtherVpnService.ACTION_DISCONNECT
                }
            )
        }
        runCatching {
            appCtx.startService(
                Intent(appCtx, SstpVpnService::class.java).apply {
                    this.action = "kittoku.osc.disconnect"
                }
            )
        }
    }

    companion object {
        const val EXTRA_EXIT_APP = "extra_exit_app"
    }
}