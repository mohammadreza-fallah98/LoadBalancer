package com.loadbalancer.app.engine

import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

fun interface PacketSink {
    fun write(packet: ByteArray)
}

fun interface UsageRecorder {
    fun record(remoteIp: InetAddress, bytes: Int, kind: LinkKind)
}

/** Names the app that owns a connection, or null when unknown. */
fun interface OwnerResolver {
    fun owner(protocol: Int, flow: FlowKey): String?
}

/** The VPN announces [virtualServer] as its resolver; queries to it go to a real one over the chosen network. */
class DnsRoute(val virtualServer: InetAddress, private val publicServers: List<InetAddress>, private val useNetworkDns: () -> Boolean) {
    fun serverFor(link: Link, choice: Int): InetAddress {
        // A network's IPv6 resolver may be link-local, so its IPv4 ones come first.
        val all = if (useNetworkDns()) link.dnsServers else emptyList()
        val own = all.filterIsInstance<Inet4Address>().ifEmpty { all }
        val servers = own.ifEmpty { publicServers }
        return servers[Math.floorMod(choice, servers.size)]
    }
}

data class FlowKey(val sourceIp: InetAddress, val sourcePort: Int, val destinationIp: InetAddress, val destinationPort: Int)

/** Userspace TCP/UDP relay: reads raw IPv4 and IPv6 packets from the TUN and forwards each flow over a chosen network. */
class Forwarder(
    internal val scheduler: Scheduler,
    private val sink: PacketSink,
    internal val dns: DnsRoute,
    private val usage: UsageRecorder,
    internal val owner: OwnerResolver = OwnerResolver { _, _ -> null },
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

    internal fun account(lease: Lease, remoteIp: InetAddress, bytes: Int, down: Boolean) {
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
        if (closed) return
        val header = Packets.parse(b, len) ?: return
        if (header.total < header.offset + 8) return
        // Multicast and broadcast discovery cannot be relayed through a unicast socket.
        val destination = header.destination
        if (destination.isMulticastAddress || (destination is Inet4Address && destination.address[0] == (-1).toByte())) return
        when (header.protocol) {
            Packets.PROTOCOL_TCP -> onTcp(b, header)
            Packets.PROTOCOL_UDP -> onUdp(b, header)
        }
    }

    private fun keyOf(b: ByteArray, header: Packets.IpHeader) =
        FlowKey(header.source, Packets.get16(b, header.offset), header.destination, Packets.get16(b, header.offset + 2))

    private fun onTcp(b: ByteArray, header: Packets.IpHeader) {
        val ihl = header.offset
        if (header.total < ihl + 20) return
        val key = keyOf(b, header)
        val flags = b[ihl + 13].toInt() and 0xff
        val isSyn = flags and Packets.SYN != 0 && flags and Packets.ACK == 0
        val existing = tcp[key]
        if (existing != null) {
            // A SYN with another sequence number means the app reused the port for a new connection.
            if (!isSyn || existing.clientIsn == Packets.get32(b, ihl + 4)) {
                existing.onSegment(b, ihl, header.total, flags)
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

    private fun onUdp(b: ByteArray, header: Packets.IpHeader) {
        val length = header.total - header.offset - 8
        val key = keyOf(b, header)
        val flow = udp[key] ?: openUdp(key)
        if (flow != null) {
            flow.send(b, header.offset + 8, length)
        } else if (key.destinationIp is Inet6Address) {
            // QUIC would otherwise wait for a timeout before trying IPv4.
            write(Packets.unreachable6(b, header.total, key.destinationIp, key.sourceIp))
        }
    }

    private fun openUdp(key: FlowKey): UdpFlow? {
        if (udp.size >= MAX_UDP) return null
        // DNS lookups are short and frequent, so they are not worth asking the system who sent them.
        val group = if (key.destinationPort == DNS_PORT) null else owner.owner(Packets.PROTOCOL_UDP, key)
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
        private const val TIMER_MILLIS = 100L
        private const val MAX_TCP = 1024
        private const val MAX_UDP = 512
    }
}
