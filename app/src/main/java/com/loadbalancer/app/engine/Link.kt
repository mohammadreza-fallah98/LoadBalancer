package com.loadbalancer.app.engine

import java.net.DatagramSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

enum class LinkKind { WIFI, CELLULAR, ETHERNET, BLUETOOTH }

enum class Health { CHECKING, ONLINE, OFFLINE }

/** Pins a socket to one physical network. */
interface LinkBinder {
    fun bind(socket: Socket)
    fun bind(socket: DatagramSocket)
}

/** An IPv4 subnet the network is directly connected to. */
data class Subnet(val address: Int, val prefix: Int) {
    operator fun contains(ip: Int): Boolean {
        if (prefix !in 1..32) return false
        val mask = -1 shl (32 - prefix)
        return ip and mask == address and mask
    }
}

/** One usable network. Byte counters are lock-free; the fields marked internal belong to [Scheduler]. */
class Link(val id: String, val kind: LinkKind, val binder: LinkBinder) {
    @Volatile var subnets: List<Subnet> = emptyList()
    @Volatile var dnsServers: List<Int> = emptyList()
    @Volatile var bandwidthHintKbps = 0
    @Volatile var health = Health.CHECKING

    /** Switched off by the user. */
    @Volatile var enabled = true

    /** Over its data cap: used only when no other network can carry the flow. */
    @Volatile var capped = false
    @Volatile var limiter: LinkLimiter? = null

    val downBytes = AtomicLong()
    val upBytes = AtomicLong()
    @Volatile var downRate = 0L
        internal set
    @Volatile var upRate = 0L
        internal set
    @Volatile var connections = 0
        internal set

    internal val leases = HashSet<Lease>()
    internal var weight = 1.0
    internal var peak = 0.0
    internal var lastDown = 0L
    internal var lastUp = 0L
}

/** A flow's claim on a link, released when the flow ends. */
class Lease internal constructor(val link: Link, val group: String?, now: Long) {
    @Volatile var lastActive = now
    @Volatile var connecting = true
        private set
    private var evictAction: (() -> Unit)? = null
    private var evicted = false

    fun connected() {
        connecting = false
    }

    /** [action] closes the flow when its link goes away; it runs at once if that already happened. */
    fun onEvict(action: () -> Unit) {
        val runNow = synchronized(this) {
            if (!evicted) evictAction = action
            evicted
        }
        if (runNow) action()
    }

    internal fun evict() {
        val action = synchronized(this) {
            evicted = true
            evictAction
        }
        action?.invoke()
    }
}
