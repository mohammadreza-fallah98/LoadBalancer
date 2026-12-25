package com.loadbalancer.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService

/** Starts merging with the phone, if the user chose that and the VPN permission is still granted. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Settings(context).startOnBoot || VpnService.prepare(context) != null) return
        context.startForegroundService(
            Intent(context, BalancerVpnService::class.java).setAction(BalancerVpnService.ACTION_BOOT),
        )
    }
}
