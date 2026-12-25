package com.loadbalancer.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.text.format.Formatter
import android.widget.Toast
import com.loadbalancer.app.engine.AutoPauser
import com.loadbalancer.app.engine.DnsRoute
import com.loadbalancer.app.engine.DomainMap
import com.loadbalancer.app.engine.FlowKey
import com.loadbalancer.app.engine.Forwarder
import com.loadbalancer.app.engine.Health
import com.loadbalancer.app.engine.HealthProbe
import com.loadbalancer.app.engine.Link
import com.loadbalancer.app.engine.LinkKind
import com.loadbalancer.app.engine.LinkLimiter
import com.loadbalancer.app.engine.Prober
import com.loadbalancer.app.engine.Scheduler
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Captures all traffic with a TUN and re-dials every flow over one of the networks. The app
 * itself stays outside the VPN, so its own sockets leave the phone directly.
 */
class BalancerVpnService : VpnService() {
    private val handler = Handler(Looper.getMainLooper())
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val settings by lazy { Settings(this) }
    private var scheduler: Scheduler? = null
    private var tracker: NetworkTracker? = null
    private var prober: Prober? = null
    private var probeExecutor: ExecutorService? = null
    private var pauser = AutoPauser()
    private var tunnel: Tunnel? = null
    private var lastTick = 0L
    private var ticks = 0

    private val tick = object : Runnable {
        override fun run() {
            onTick()
            // onTick can shut everything down, and then nothing must be scheduled again.
            if (scheduler != null) handler.postDelayed(this, TICK_MILLIS)
        }
    }
    private val establishAnyway = Runnable { establish() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        showForeground()
        if (BalancerState.phase == BalancerState.Phase.OFF) begin(byUser = intent?.action == ACTION_START)
        return START_STICKY
    }

    private fun begin(byUser: Boolean) {
        UsageStore.init(this)
        BalancerState.phase = BalancerState.Phase.STARTING
        val created = Scheduler()
        val executor = Executors.newCachedThreadPool()
        scheduler = created
        probeExecutor = executor
        prober = Prober(created, executor, HealthProbe()::check)
        pauser = AutoPauser().apply { enabled = settings.autoPause }
        // Switching on by hand wins over pausing until two networks have been seen.
        if (byUser) pauser.userStarted(usable = 0)
        tracker = NetworkTracker(this, created, ::configure) { handler.post(::onNetworksChanged) }.also { it.start() }
        // Waiting for the first network keeps apps' first connections from being refused.
        handler.postDelayed(establishAnyway, NETWORK_WAIT_MILLIS)
        lastTick = SystemClock.elapsedRealtime()
        handler.post(tick)
        refreshTile()
    }

    private fun establish() {
        handler.removeCallbacks(establishAnyway)
        val current = scheduler ?: return
        if (tunnel != null) return
        val descriptor = openTunnel()
        if (descriptor == null) {
            // The permission was revoked, or another VPN took over.
            Toast.makeText(this, R.string.start_failed, Toast.LENGTH_LONG).show()
            shutdown()
            return
        }
        val output = FileOutputStream(descriptor.fileDescriptor)
        val forwarder = Forwarder(
            scheduler = current,
            sink = { output.write(it) },
            dns = DnsRoute(InetAddress.getByName(VIRTUAL_DNS), PUBLIC_DNS.map { InetAddress.getByName(it) }) { settings.useNetworkDns },
            usage = { remote, bytes, kind -> UsageStore.add(DomainMap.name(remote), bytes.toLong(), kind) },
            owner = ::ownerOf,
            onConnectTimeout = { link -> prober?.suspect(link) },
        )
        tunnel = Tunnel(descriptor, forwarder).also { it.start() }
        BalancerState.phase = BalancerState.Phase.ON
        updateUnderlyingNetworks()
        updateNotification()
        refreshTile()
    }

    // Some systems reject the IPv6 settings; the tunnel then still carries IPv4.
    private fun openTunnel(): ParcelFileDescriptor? =
        runCatching { builder(ipv6 = true).establish() }.getOrNull()
            ?: runCatching { builder(ipv6 = false).establish() }.getOrNull()

    private fun builder(ipv6: Boolean): Builder {
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(MTU)
            .addAddress(TUN_ADDRESS, 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(VIRTUAL_DNS)
            .addDisallowedApplication(packageName)
            .setConfigureIntent(openApp())
        // Not metered by itself: it inherits that from the networks underneath.
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)
        // Device discovery has to reach the Wi-Fi itself; only unicast is relayed.
        if (Build.VERSION.SDK_INT >= 33) builder.excludeRoute(IpPrefix(InetAddress.getByName("224.0.0.0"), 4))
        if (ipv6) {
            // A unique local source address makes Android prefer IPv4 for sites that have both,
            // so IPv6 is used mainly where there is no other way.
            builder.addAddress(TUN_ADDRESS_IPV6, 128).addRoute("::", 0)
            if (Build.VERSION.SDK_INT >= 33) builder.excludeRoute(IpPrefix(InetAddress.getByName("ff00::"), 8))
        }
        return builder
    }

    /** Stops capturing but keeps watching, so a second network can bring merging back. */
    private fun pause() {
        tunnel?.close()
        tunnel = null
        BalancerState.phase = BalancerState.Phase.PAUSED
        BalancerState.history = emptyList()
        UsageStore.save()
        updateNotification()
        refreshTile()
    }

    private fun onNetworksChanged() {
        when (BalancerState.phase) {
            BalancerState.Phase.STARTING -> if (tracker?.networks()?.isNotEmpty() == true) establish()
            BalancerState.Phase.ON -> updateUnderlyingNetworks()
            else -> Unit
        }
    }

    private fun updateUnderlyingNetworks() {
        val networks = tracker?.networks() ?: return
        // An empty array would mean "no connectivity"; null follows the default network.
        setUnderlyingNetworks(networks.ifEmpty { null })
    }

    private fun configure(link: Link) {
        link.enabled = settings.isEnabled(link.kind)
        val mbps = settings.limitMbps(link.kind)
        if ((link.limiter?.mbps ?: 0) != mbps) link.limiter = if (mbps > 0) LinkLimiter(mbps) else null
    }

    private fun onTick() {
        val current = scheduler ?: return
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastTick
        lastTick = now

        val links = current.links()
        applySettings(current, links)
        current.tick(elapsed)
        prober?.tick()

        pauser.enabled = settings.autoPause
        val usable = links.count { it.enabled && it.health == Health.ONLINE }
        val busy = links.sumOf { it.downRate + it.upRate } >= BUSY_BYTES
        when (pauser.tick(BalancerState.phase == BalancerState.Phase.ON, usable, busy)) {
            AutoPauser.Action.PAUSE -> pause()
            AutoPauser.Action.RESUME -> establish()
            AutoPauser.Action.NONE -> Unit
        }
        if (scheduler !== current) return

        publish(links)
        ticks++
        if (ticks % 2 == 0) updateNotification()
        if (ticks % SAVE_EVERY_TICKS == 0) UsageStore.save()
    }

    private fun applySettings(current: Scheduler, links: List<Link>) {
        current.speedBased = settings.speedBased
        current.ipv6OnlyIfEverywhere = settings.ipv6OnlyIfEverywhere
        val capBytes = settings.mobileCapMb * 1_000_000L
        val overCap = capBytes > 0 && UsageStore.todayTotal(LinkKind.CELLULAR) >= capBytes
        val hasOtherNetwork = links.any { it.kind != LinkKind.CELLULAR && it.enabled && it.health == Health.ONLINE }
        for (link in links) {
            val wasEnabled = link.enabled
            val wasCapped = link.capped
            configure(link)
            link.capped = overCap && link.kind == LinkKind.CELLULAR
            // Open connections move over too, otherwise a long download would keep using the network.
            if ((wasEnabled && !link.enabled) || (!wasCapped && link.capped && hasOtherNetwork)) current.evict(link)
        }
    }

    private fun publish(links: List<Link>) {
        BalancerState.networks = links.groupBy { it.kind }.map { (kind, group) ->
            val health = when {
                group.any { it.health == Health.ONLINE } -> Health.ONLINE
                group.any { it.health == Health.CHECKING } -> Health.CHECKING
                else -> Health.OFFLINE
            }
            BalancerState.NetworkStatus(
                kind, health, group.sumOf { it.downRate }, group.sumOf { it.upRate },
                group.sumOf { it.connections }, group.any { it.capped },
                ipv6 = group.any { it.hasIpv6 && it.ipv6Health == Health.ONLINE },
            )
        }
        if (BalancerState.phase == BalancerState.Phase.ON) {
            val sample = BalancerState.networks.associate { it.kind to it.down + it.up }
            BalancerState.history = (BalancerState.history + sample).takeLast(BalancerState.HISTORY_SECONDS)
        }
    }

    /** Android tells the active VPN which app owns a connection; used to spread one app's connections. */
    private fun ownerOf(protocol: Int, flow: FlowKey): String? {
        if (Build.VERSION.SDK_INT < 29) return null
        return runCatching {
            val uid = connectivity.getConnectionOwnerUid(
                protocol,
                InetSocketAddress(flow.sourceIp, flow.sourcePort),
                InetSocketAddress(flow.destinationIp, flow.destinationPort),
            )
            if (uid >= 0) "app:$uid" else null
        }.getOrNull()
    }

    private fun shutdown() {
        handler.removeCallbacksAndMessages(null)
        val wasRunning = BalancerState.phase != BalancerState.Phase.OFF
        tunnel?.close()
        tunnel = null
        tracker?.stop()
        tracker = null
        probeExecutor?.shutdownNow()
        probeExecutor = null
        prober = null
        scheduler = null
        if (wasRunning) UsageStore.save()
        BalancerState.phase = BalancerState.Phase.OFF
        BalancerState.networks = emptyList()
        BalancerState.history = emptyList()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        refreshTile()
    }

    override fun onRevoke() {
        shutdown()
    }

    override fun onDestroy() {
        if (BalancerState.phase != BalancerState.Phase.OFF) shutdown()
        super.onDestroy()
    }

    private fun refreshTile() {
        TileService.requestListeningState(this, ComponentName(this, BalancerTileService::class.java))
    }

    private fun openApp(): PendingIntent =
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun buildNotification(): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, BalancerVpnService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val paused = BalancerState.phase == BalancerState.Phase.PAUSED
        val speeds = BalancerState.networks.joinToString("   ") {
            getString(R.string.notification_network, getString(it.kind.label), Formatter.formatFileSize(this, it.down))
        }
        val text = when {
            paused -> getString(R.string.status_paused)
            speeds.isEmpty() -> getString(R.string.status_waiting)
            else -> speeds
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(getString(if (paused) R.string.paused_title else R.string.status_running_short))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun showForeground() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW),
        )
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
    }

    companion object {
        const val ACTION_START = "com.loadbalancer.app.START"
        const val ACTION_STOP = "com.loadbalancer.app.STOP"
        const val ACTION_BOOT = "com.loadbalancer.app.BOOT"
        private const val CHANNEL_ID = "balancer"
        private const val NOTIFICATION_ID = 1
        private const val MTU = 1500
        private const val TUN_ADDRESS = "10.111.222.2"
        private const val TUN_ADDRESS_IPV6 = "fd00:6c62::2"
        private const val VIRTUAL_DNS = "10.111.222.1"
        private val PUBLIC_DNS = listOf("1.1.1.1", "8.8.8.8")
        private const val TICK_MILLIS = 1_000L
        private const val NETWORK_WAIT_MILLIS = 3_000L
        private const val SAVE_EVERY_TICKS = 30
        private const val BUSY_BYTES = 50_000L

        fun start(context: Context) {
            context.startForegroundService(Intent(context, BalancerVpnService::class.java).setAction(ACTION_START))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, BalancerVpnService::class.java).setAction(ACTION_STOP))
        }
    }
}
