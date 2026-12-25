package com.loadbalancer.app

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** One-tap switch in the Quick Settings panel. Opens the app while the VPN permission is missing. */
class BalancerTileService : TileService() {
    override fun onStartListening() = show(BalancerState.phase != BalancerState.Phase.OFF)

    override fun onClick() {
        if (BalancerState.phase != BalancerState.Phase.OFF) {
            BalancerVpnService.stop(this)
            show(false)
        } else if (VpnService.prepare(this) == null) {
            BalancerVpnService.start(this)
            show(true)
        } else {
            openApp()
        }
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    private fun show(active: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }
}
