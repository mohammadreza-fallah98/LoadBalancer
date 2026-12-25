package com.loadbalancer.app.engine

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.random.Random

/** Checks that a network really reaches the internet, not just its own router. */
class HealthProbe(private val targets: List<InetSocketAddress> = DEFAULT_TARGETS, private val dnsPort: Int = 53, private val timeoutMillis: Int = 2500) {
    fun check(link: Link): Boolean = targets.any { connects(link, it) } || resolves(link)

    private fun connects(link: Link, target: InetSocketAddress): Boolean = try {
        Socket().use {
            link.binder.bind(it)
            it.connect(target, timeoutMillis)
        }
        true
    } catch (_: IOException) {
        false
    }

    /**
     * Fallback for networks that block the public addresses: asks the network's own DNS server for a
     * name nobody asked before, so only a server with a working upstream can answer.
     */
    private fun resolves(link: Link): Boolean {
        val name = "p" + Random.nextInt(Int.MAX_VALUE) + ".example.com"
        val id = Random.nextInt(0x10000)
        val query = dnsQuery(id, name)
        for (server in link.dnsServers.take(2)) {
            try {
                DatagramSocket().use { socket ->
                    link.binder.bind(socket)
                    socket.soTimeout = timeoutMillis
                    val address = InetAddress.getByAddress(Packets.ipBytes(server))
                    socket.send(DatagramPacket(query, query.size, address, dnsPort))
                    val reply = DatagramPacket(ByteArray(512), 512)
                    socket.receive(reply)
                    if (isAnswer(reply.data, reply.length, id)) return true
                }
            } catch (_: IOException) {
            }
        }
        return false
    }

    companion object {
        val DEFAULT_TARGETS = listOf(InetSocketAddress("1.1.1.1", 443), InetSocketAddress("8.8.8.8", 443))

        fun dnsQuery(id: Int, name: String): ByteArray {
            val header = byteArrayOf((id shr 8).toByte(), id.toByte(), 1, 0, 0, 1, 0, 0, 0, 0, 0, 0)
            val labels = name.split('.').flatMap { listOf(it.length.toByte()) + it.toByteArray(Charsets.US_ASCII).toList() }
            return header + labels.toByteArray() + byteArrayOf(0, 0, 1, 0, 1)
        }

        /** A reply to our query saying the name exists or does not; SERVFAIL and REFUSED do not count. */
        fun isAnswer(reply: ByteArray, length: Int, id: Int): Boolean {
            if (length < 12 || Packets.get16(reply, 0) != id || reply[2].toInt() and 0x80 == 0) return false
            val code = reply[3].toInt() and 0x0f
            return code == 0 || code == 3
        }
    }
}

/** Probes new networks at once, healthy ones now and then, and dead ones often so they rejoin quickly. */
class Prober(
    private val scheduler: Scheduler,
    private val executor: Executor,
    private val check: (Link) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val last = ConcurrentHashMap<String, Long>()
    private val running = ConcurrentHashMap.newKeySet<String>()

    /** Call about once a second. */
    fun tick() {
        for (link in scheduler.links()) {
            val every = when (link.health) {
                Health.CHECKING -> 0L
                Health.ONLINE -> EVERY_ONLINE
                Health.OFFLINE -> EVERY_OFFLINE
            }
            val now = clock()
            if (now - (last[link.id] ?: 0L) < every || !running.add(link.id)) continue
            // Data arriving proves the same thing without waking the radio.
            if (link.health == Health.ONLINE && link.downRate >= BUSY_BYTES) {
                last[link.id] = now
                running.remove(link.id)
                continue
            }
            executor.execute {
                try {
                    record(link, check(link))
                } finally {
                    last[link.id] = clock()
                    running.remove(link.id)
                }
            }
        }
    }

    /** A connection timed out on this network: check it on the next tick. */
    fun suspect(link: Link) {
        last.remove(link.id)
    }

    private fun record(link: Link, reachable: Boolean) {
        if (reachable) {
            link.health = Health.ONLINE
        } else if (link.downRate < BUSY_BYTES && link.health != Health.OFFLINE) {
            // A saturated network answers too late to pass the probe, so it is not marked dead.
            link.health = Health.OFFLINE
            if (scheduler.links().any { it !== link && it.health == Health.ONLINE }) scheduler.evict(link)
        }
    }

    private companion object {
        const val EVERY_ONLINE = 15_000L
        const val EVERY_OFFLINE = 4_000L
        const val BUSY_BYTES = 50_000L
    }
}
