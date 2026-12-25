package com.loadbalancer.app

import android.content.Context
import com.loadbalancer.app.engine.LinkKind

/** The user's choices. The service reads them every second, so changes apply while it runs. */
class Settings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var speedBased: Boolean
        get() = prefs.getBoolean("speed_based", true)
        set(value) = prefs.edit().putBoolean("speed_based", value).apply()

    var useNetworkDns: Boolean
        get() = prefs.getBoolean("network_dns", false)
        set(value) = prefs.edit().putBoolean("network_dns", value).apply()

    var ipv6OnlyIfEverywhere: Boolean
        get() = prefs.getBoolean("ipv6_everywhere", false)
        set(value) = prefs.edit().putBoolean("ipv6_everywhere", value).apply()

    var autoPause: Boolean
        get() = prefs.getBoolean("auto_pause", false)
        set(value) = prefs.edit().putBoolean("auto_pause", value).apply()

    var startOnBoot: Boolean
        get() = prefs.getBoolean("start_on_boot", false)
        set(value) = prefs.edit().putBoolean("start_on_boot", value).apply()

    /** Mobile data per day in megabytes, after which other networks are preferred; 0 = no cap. */
    var mobileCapMb: Int
        get() = prefs.getInt("mobile_cap_mb", 0)
        set(value) = prefs.edit().putInt("mobile_cap_mb", value).apply()

    fun isEnabled(kind: LinkKind) = prefs.getBoolean("enabled_${kind.name}", true)

    fun setEnabled(kind: LinkKind, enabled: Boolean) = prefs.edit().putBoolean("enabled_${kind.name}", enabled).apply()

    /** Speed cap in Mbit/s, 0 = none. */
    fun limitMbps(kind: LinkKind) = prefs.getInt("limit_${kind.name}", 0)

    fun setLimitMbps(kind: LinkKind, mbps: Int) = prefs.edit().putInt("limit_${kind.name}", mbps).apply()
}
