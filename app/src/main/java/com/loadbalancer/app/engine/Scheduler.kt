package com.loadbalancer.app.engine

import java.net.Inet6Address
import java.net.InetAddress
import kotlin.math.exp
import kotlin.random.Random

/**
 * Picks a network for every new flow: the one with the lowest (busy flows + 1) / weight among the
 * healthy ones. Weights follow each network's measured speed.
 */
class Scheduler(private val clock: () -> Long = System::currentTimeMillis, private val random: Random = Random.Default) {
    private val links = LinkedHashMap<String, Link>()

    /** false splits new flows evenly instead of following measured speed. */
    @Volatile var speedBased = true

    /** true carries IPv6 only while every working network has it, so nothing is funnelled onto a few. */
    @Volatile var ipv6OnlyIfEverywhere = false

    @Synchronized
    fun add(link: Link) {
        links[link.id] = link
        reweigh()
    }

    /** Forgets a network that went away and closes its flows so that apps reconnect over the others. */
    fun remove(id: String) {
        val link = synchronized(this) { links.remove(id)?.also { reweigh() } } ?: return
        evict(link)
    }

    @Synchronized
    fun links(): List<Link> = links.values.toList()

    fun evict(link: Link) {
        val open = synchronized(this) { link.leases.toList() }
        open.forEach { it.evict() }
    }

    /**
     * Claims a network for a flow to [destination], or returns null when there is none left.
     * A null destination means any network will do (the VPN's own resolver address).
     * Flows of the same [group] (one app) are spread over the networks.
     */
    @Synchronized
    fun acquire(destination: InetAddress?, group: String? = null, exclude: Set<Link> = emptySet()): Lease? {
        val ipv6 = destination is Inet6Address
        if (ipv6 && ipv6OnlyIfEverywhere && !ipv6Everywhere()) return null
        val usable = links.values.filter { it.enabled && it !in exclude && (!ipv6 || it.hasIpv6) }
        if (usable.isEmpty()) return null
        val best = destination?.let { local(it, usable) } ?: choose(preferred(destination, usable), group)
        val lease = Lease(best, group, clock())
        best.leases.add(lease)
        best.connections = best.leases.size
        return lease
    }

    @Synchronized
    fun release(lease: Lease) {
        lease.link.leases.remove(lease)
        lease.link.connections = lease.link.leases.size
    }

    /** Updates speeds and weights; call about once a second. */
    @Synchronized
    fun tick(elapsedMillis: Long) {
        if (elapsedMillis <= 0) return
        val seconds = elapsedMillis / 1000.0
        val now = clock()
        val all = links.values.toList()
        val totalBusy = all.sumOf { busy(it, now) }
        val best = all.maxOfOrNull { it.peak } ?: 0.0
        for (link in all) {
            val down = link.downBytes.get()
            val up = link.upBytes.get()
            link.downRate = ((down - link.lastDown) / seconds).toLong()
            link.upRate = ((up - link.lastUp) / seconds).toLong()
            link.lastDown = down
            link.lastUp = up
            val rate = (link.downRate + link.upRate).toDouble()
            // A network given fewer busy flows than the others only shows what those flows asked
            // for, so a falling sample counts only when it carried at least its share.
            val fairShare = totalBusy == 0 || busy(link, now) * all.size >= totalBusy
            if (rate >= MIN_MEASURED && (rate >= link.peak || fairShare)) {
                val tau = if (rate >= link.peak) RISE_SECONDS else FALL_SECONDS
                link.peak = if (link.peak == 0.0) rate else link.peak + (rate - link.peak) * (1 - exp(-seconds / tau))
            } else if (link.peak > 0) {
                // A quiet network slowly recovers, so a pessimistic estimate gets tested again.
                link.peak = minOf(link.peak * RECOVERY, maxOf(link.peak, best / 2))
            }
            link.limiter?.let { link.peak = minOf(link.peak, it.bytesPerSecond.toDouble()) }
        }
        reweigh()
    }

    private fun reweigh() {
        val all = links.values
        val maxPeak = all.maxOfOrNull { it.peak } ?: 0.0
        val measured = all.size >= 2 && all.all { it.peak >= MIN_MEASURED }
        val maxHint = all.maxOfOrNull { it.bandwidthHintKbps } ?: 0
        for (link in all) {
            var weight = when {
                !speedBased -> 1.0
                measured -> maxOf(MIN_WEIGHT, link.peak / maxPeak)
                maxHint > 0 && link.bandwidthHintKbps > 0 -> maxOf(MIN_WEIGHT, link.bandwidthHintKbps.toDouble() / maxHint)
                else -> 1.0
            }
            val cap = link.limiter?.bytesPerSecond
            if (cap != null && maxPeak > 0) weight = minOf(weight, maxOf(CAPPED_MIN_WEIGHT, cap / maxPeak))
            link.weight = weight
        }
    }

    /** A destination on a network's own subnet (router page, printer) is reachable only through it. */
    private fun local(destination: InetAddress, usable: List<Link>): Link? = usable
        .filter { it.kind != LinkKind.CELLULAR }
        .mapNotNull { link -> link.subnets.filter { destination in it }.maxOfOrNull { it.prefix }?.let { link to it } }
        .maxByOrNull { it.second }?.first

    private fun preferred(destination: InetAddress?, usable: List<Link>): List<Link> {
        val private = destination != null && isPrivate(destination)
        val pool = if (private) usable.filter { it.kind != LinkKind.CELLULAR }.ifEmpty { usable } else usable
        val ipv6 = destination is Inet6Address
        val bestRank = pool.minOf { rank(it, ipv6) }
        return pool.filter { rank(it, ipv6) == bestRank }
    }

    private fun rank(link: Link, ipv6: Boolean): Int {
        val health = if (ipv6) link.ipv6Health else link.ipv4Health
        return when {
            health == Health.OFFLINE -> 4
            link.capped -> if (health == Health.ONLINE) 2 else 3
            health == Health.ONLINE -> 0
            else -> 1
        }
    }

    private fun ipv6Everywhere() = links.values
        .filter { it.enabled && it.health != Health.OFFLINE }
        .all { it.hasIpv6 && it.ipv6Health != Health.OFFLINE }

    private fun choose(pool: List<Link>, group: String?): Link {
        val now = clock()
        val maxWeight = pool.maxOf { it.weight }
        val spread = group != null && pool.any { siblings(it, group, now) > 0 }
        // A random start keeps ties from following the arrival pattern of flows.
        val start = random.nextInt(pool.size)
        var best = pool[start]
        var bestScore = Double.MAX_VALUE
        for (i in pool.indices) {
            val link = pool[(start + i) % pool.size]
            val score = if (spread) {
                (siblings(link, group!!, now) + 1) / maxOf(link.weight / maxWeight, MIN_WEIGHT)
            } else {
                (busy(link, now) + 1) / link.weight
            }
            if (score < bestScore) {
                best = link
                bestScore = score
            }
        }
        return best
    }

    private fun isBusy(lease: Lease, now: Long) = lease.connecting || now - lease.lastActive < IDLE_MILLIS

    private fun busy(link: Link, now: Long) = link.leases.count { isBusy(it, now) }

    private fun siblings(link: Link, group: String, now: Long) = link.leases.count { it.group == group && isBusy(it, now) }

    companion object {
        private const val IDLE_MILLIS = 2_000L
        private const val MIN_MEASURED = 50_000.0
        private const val MIN_WEIGHT = 0.5
        private const val CAPPED_MIN_WEIGHT = 0.05
        private const val RISE_SECONDS = 2.0
        private const val FALL_SECONDS = 30.0
        private const val RECOVERY = 1.03

        fun isPrivate(address: InetAddress): Boolean {
            val bytes = address.address
            val first = bytes[0].toInt() and 0xff
            val second = bytes[1].toInt() and 0xff
            // IPv6: unique local (fc00::/7) and link-local (fe80::/10).
            if (bytes.size == 16) return first and 0xfe == 0xfc || (first == 0xfe && second and 0xc0 == 0x80)
            return first == 10 || (first == 172 && second in 16..31) || (first == 192 && second == 168) || (first == 169 && second == 254)
        }
    }
}
