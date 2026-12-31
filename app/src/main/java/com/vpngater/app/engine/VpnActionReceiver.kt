package com.vpngater.app.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.vpngater.app.utils.AppLogger
import de.blinkt.openvpn.core.OpenVPNService
import kittoku.osc.service.SstpVpnService
import vn.unlimit.softether.SoftEtherVpnService

class VpnActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext

        when (action) {
            UnifiedVpnNotificationManager.ACTION_DISCONNECT -> {
                AppLogger.info("NotifAction", "Disconnect ditekan: menghentikan VPN & auto-reconnect")
                TunnelWatchdogService.stop(appCtx)
                disconnectAllEngines(appCtx)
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

                // Engine baru (AltTunnel: OpenVPN-Alt, SSTP-Alt, L2TP, WireGuard)
                if (AltTunnelVpnService.instance != null) {
                    appCtx.startService(
                        Intent(appCtx, AltTunnelVpnService::class.java).apply {
                            this.action = if (nextPaused) AltTunnelVpnService.ACTION_PAUSE else AltTunnelVpnService.ACTION_RESUME
                        }
                    )
                }

                // Engine lama SoftEther (didukung melalui patches/softether-pause.patch)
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

                // Sinkronisasi state Watchdog & UI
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
                AppLogger.info("NotifAction", "Exit ditekan: keluar penuh & hentikan semua proses background")
                TunnelWatchdogService.stop(appCtx)
                disconnectAllEngines(appCtx)
                UnifiedVpnNotificationManager.cancel(appCtx)
                appCtx.sendBroadcast(
                    Intent(TunnelWatchdogService.ACTION_APP_EXIT).setPackage(appCtx.packageName)
                )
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
}
