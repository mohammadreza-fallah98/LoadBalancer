package com.loadbalancer.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.loadbalancer.app.engine.Link
import com.loadbalancer.app.engine.LinkBinder
import com.loadbalancer.app.engine.LinkKind
import com.loadbalancer.app.engine.Scheduler
import com.loadbalancer.app.engine.Subnet
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps Wi-Fi, mobile data, Ethernet and Bluetooth tethering up together and hands every usable one
 * to the scheduler. Without a request per kind, Android drops mobile data once Wi-Fi connects.
 */
class NetworkTracker(
    context: Context,
    private val scheduler: Scheduler,
    private val configure: (Link) -> Unit,
    private val onChanged: () -> Unit,
) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val links = ConcurrentHashMap<Network, Link>()
    private val callbacks = ArrayList<ConnectivityManager.NetworkCallback>()

    fun start() {
        for (kind in LinkKind.entries) {
            val callback = callback(kind)
            val request = NetworkRequest.Builder()
                .addTransportType(transport(kind))
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            // Some ROMs refuse a transport they do not support; the other kinds still work.
            runCatching { cm.requestNetwork(request, callback) }.onSuccess { callbacks.add(callback) }
        }
    }

    fun stop() {
        callbacks.forEach { runCatching { cm.unregisterNetworkCallback(it) } }
        callbacks.clear()
        links.values.forEach { scheduler.remove(it.id) }
        links.clear()
    }

    fun networks(): Array<Network> = links.keys.toTypedArray()

    private fun transport(kind: LinkKind) = when (kind) {
        LinkKind.WIFI -> NetworkCapabilities.TRANSPORT_WIFI
        LinkKind.CELLULAR -> NetworkCapabilities.TRANSPORT_CELLULAR
        LinkKind.ETHERNET -> NetworkCapabilities.TRANSPORT_ETHERNET
        LinkKind.BLUETOOTH -> NetworkCapabilities.TRANSPORT_BLUETOOTH
    }

    private fun callback(kind: LinkKind) = object : ConnectivityManager.NetworkCallback() {
        // A request follows one network at a time, and switching may not report the old one as lost.
        private var current: Network? = null

        override fun onAvailable(network: Network) {
            current?.takeIf { it != network }?.let(::drop)
            current = network
            if (links.containsKey(network)) return
            val link = Link("${kind.name}-${network.networkHandle}", kind, binder(network))
            configure(link)
            links[network] = link
            scheduler.add(link)
            onChanged()
        }

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val link = links[network] ?: return
            link.subnets = properties.linkAddresses
                .filterNot { it.address.isLinkLocalAddress }
                .map { Subnet(it.address, it.prefixLength) }
            link.dnsServers = properties.dnsServers
            link.hasIpv6 = properties.linkAddresses.any { isGlobal(it.address) }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            links[network]?.bandwidthHintKbps = capabilities.linkDownstreamBandwidthKbps
        }

        override fun onLost(network: Network) = drop(network)
    }

    private fun drop(network: Network) {
        val link = links.remove(network) ?: return
        scheduler.remove(link.id)
        onChanged()
    }

    /** An IPv6 address that reaches the internet: not link-local and not unique local (fc00::/7). */
    private fun isGlobal(address: InetAddress) = address is Inet6Address && !address.isLinkLocalAddress &&
        !address.isLoopbackAddress && address.address[0].toInt() and 0xfe != 0xfc

    private fun binder(network: Network) = object : LinkBinder {
        override fun bind(socket: Socket) = network.bindSocket(socket)

        override fun bind(socket: DatagramSocket) = network.bindSocket(socket)
    }
}
