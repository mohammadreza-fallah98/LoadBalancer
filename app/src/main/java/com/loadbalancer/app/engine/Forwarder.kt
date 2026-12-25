package com.loadbalancer.app.engine

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

fun interface PacketSink {
    fun write(packet: ByteArray)
}

fun interface UsageRecorder {
    fun record(remoteIp: Int, bytes: Int, kind: LinkKind)
}

/** Names the app that owns a connection, or null when unknown. */
fun interface OwnerResolver {
    fun owner(protocol: Int, sourceIp: Int, sourcePort: Int, destinationIp: Int, destinationPort: Int): String?
}

/** The VPN announces [virtualServer] as its resolver; queries to it go to a real one over the chosen network. */
class DnsRoute(val virtualServer: Int, private val publicServers: List<Int>, private val useNetworkDns: () -> Boolean) {
    fun serverFor(link: Link, choice: Int): Int {
        val own = if (useNetworkDns()) link.dnsServers else emptyList()
        val servers = own.ifEmpty { publicServers }
        return servers[Math.floorMod(choice, servers.size)]
    }
}

data class FlowKey(val sourceIp: Int, val sourcePort: Int, val destinationIp: Int, val destinationPort: Int)

/** Userspace TCP/UDP relay: reads raw IPv4 packets from the TUN and forwards each flow over a chosen network. */
class Forwarder(
    internal val scheduler: Scheduler,
    private val sink: PacketSink,
    internal val dns: DnsRoute,
    private val usage: UsageRecorder,
    internal val owner: OwnerResolver = OwnerResolver { _, _, _, _, _ -> null },
    internal val onConnectTimeout: (Link) -> Unit = {},
) {
    internal val executor = Executors.newCachedThreadPool()
    private val timer = Executors.newSingleThreadScheduledExecutor()
    internal val tcp = ConcurrentHashMap<FlowKey, TcpSession>()
    internal val udp = ConcurrentHashMap<FlowKey, UdpFlow>()
    @Volatile private var closed = false

    init {
        timer.scheduleWithFixedDelay({ sweep() }, TIMER_MILLIS, TIMER_MILLIS, TimeUnit.MILLISECONDS)
    }

    internal fun write(packet: ByteArray) {
        try {
            synchronized(sink) { sink.write(packet) }
        } catch (_: IOException) {
        }
    }

    internal fun account(lease: Lease, remoteIp: Int, bytes: Int, down: Boolean) {
        lease.lastActive = System.currentTimeMillis()
        (if (down) lease.link.downBytes else lease.link.upBytes).addAndGet(bytes.toLong())
        usage.record(remoteIp, bytes, lease.link.kind)
    }

    fun shutdown() {
        closed = true
        timer.shutdownNow()
        tcp.values.forEach { it.close(false) }
        udp.values.forEach { it.close() }
        executor.shutdownNow()
    }

    fun onPacket(b: ByteArray, len: Int) {
        if (closed || len < 20 || (b[0].toInt() shr 4) != 4) return
        val ihl = (b[0].toInt() and 0x0f) * 4
        val total = minOf(Packets.get16(b, 2), len)
        if (ihl < 20 || total < ihl + 8) return
        if (Packets.get16(b, 6) and 0x3fff != 0) return
        when (b[9].toInt()) {
            PROTOCOL_TCP -> onTcp(b, ihl, total)
            PROTOCOL_UDP -> onUdp(b, ihl, total)
        }
    }

    private fun keyOf(b: ByteArray, ihl: Int) =
        FlowKey(Packets.get32(b, 12), Packets.get16(b, ihl), Packets.get32(b, 16), Packets.get16(b, ihl + 2))

    private fun onTcp(b: ByteArray, ihl: Int, total: Int) {
        if (total < ihl + 20) return
        val key = keyOf(b, ihl)
        val flags = b[ihl + 13].toInt() and 0xff
        val isSyn = flags and Packets.SYN != 0 && flags and Packets.ACK == 0
        val existing = tcp[key]
        if (existing != null) {
            // A SYN with another sequence number means the app reused the port for a new connection.
            if (!isSyn || existing.clientIsn == Packets.get32(b, ihl + 4)) {
                existing.onSegment(b, ihl, total, flags)
                return
            }
            existing.close(false)
        }
        if (isSyn && tcp.size < MAX_TCP) {
            val session = TcpSession(this, key, Packets.get32(b, ihl + 4))
            tcp[key] = session
            executor.execute { session.run() }
        } else if (flags and Packets.RST == 0) {
            val seq = if (flags and Packets.ACK != 0) Packets.get32(b, ihl + 8) else 0
            val ack = Packets.get32(b, ihl + 4) + if (isSyn) 1 else 0
            write(Packets.tcp(key.destinationIp, key.sourceIp, key.destinationPort, key.sourcePort, seq, ack, Packets.RST or Packets.ACK))
        }
    }

    private fun onUdp(b: ByteArray, ihl: Int, total: Int) {
        val length = total - ihl - 8
        // Multicast and broadcast discovery cannot be relayed through a unicast socket.
        if (length < 0 || (b[16].toInt() and 0xff) >= 224) return
        val key = keyOf(b, ihl)
        val flow = udp[key] ?: openUdp(key) ?: return
        flow.send(b, ihl + 8, length)
    }

    private fun openUdp(key: FlowKey): UdpFlow? {
        if (udp.size >= MAX_UDP) return null
        // DNS lookups are short and frequent, so they are not worth asking the system who sent them.
        val group = if (key.destinationPort == DNS_PORT) {
            null
        } else {
            owner.owner(PROTOCOL_UDP, key.sourceIp, key.sourcePort, key.destinationIp, key.destinationPort)
        }
        val flow = UdpFlow(this, key)
        if (!flow.open(group)) return null
        udp[key] = flow
        executor.execute { flow.receiveLoop() }
        return flow
    }

    private fun sweep() {
        // An exception would silently stop the timer for good.
        runCatching {
            val now = System.currentTimeMillis()
            tcp.values.forEach { it.onTimer(now) }
        }
    }

    internal companion object {
        const val DNS_PORT = 53
        const val PROTOCOL_TCP = 6
        const val PROTOCOL_UDP = 17
        private const val TIMER_MILLIS = 100L
        private const val MAX_TCP = 1024
        private const val MAX_UDP = 512
    }
}
