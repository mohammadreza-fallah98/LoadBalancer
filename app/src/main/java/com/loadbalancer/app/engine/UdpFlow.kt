package com.loadbalancer.app.engine

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/** One UDP exchange of an app (a DNS lookup, a QUIC connection, a call) over a chosen network. */
internal class UdpFlow(private val core: Forwarder, private val key: FlowKey) {
    private var socket: DatagramSocket? = null
    private var lease: Lease? = null
    private var target: InetSocketAddress? = null
    private var remoteIp = key.destinationIp
    @Volatile private var closed = false
    @Volatile private var lastActive = System.currentTimeMillis()

    fun open(group: String?): Boolean {
        val virtual = key.destinationIp == core.dns.virtualServer
        if (virtual && key.destinationPort != Forwarder.DNS_PORT) return false
        val tried = HashSet<Link>()
        while (true) {
            val claim = core.scheduler.acquire(key.destinationIp, group, tried) ?: return false
            tried.add(claim.link)
            var attempt: DatagramSocket? = null
            try {
                attempt = DatagramSocket()
                claim.link.binder.bind(attempt)
                attempt.soTimeout = POLL_MILLIS
                remoteIp = if (virtual) core.dns.serverFor(claim.link, key.sourcePort) else key.destinationIp
                target = InetSocketAddress(InetAddress.getByAddress(Packets.ipBytes(remoteIp)), key.destinationPort)
                socket = attempt
                lease = claim
                claim.connected()
                claim.onEvict { close() }
                return !closed
            } catch (_: IOException) {
                attempt?.close()
                core.scheduler.release(claim)
            }
        }
    }

    fun send(b: ByteArray, offset: Int, length: Int) {
        val out = socket ?: return
        val claim = lease ?: return
        val address = target ?: return
        // Waiting here would stall every flow, so an over-limit datagram is dropped, as a full link would.
        val limiter = claim.link.limiter
        if (length > SMALL_DATAGRAM && limiter != null && !limiter.up.tryTake(length)) return
        try {
            out.send(DatagramPacket(b, offset, length, address))
            lastActive = System.currentTimeMillis()
            core.account(claim, remoteIp, length, false)
        } catch (_: IOException) {
            close()
        }
    }

    fun receiveLoop() {
        val input = socket ?: return
        val claim = lease ?: return
        val buffer = ByteArray(MAX_DATAGRAM)
        val isDns = key.destinationPort == Forwarder.DNS_PORT
        val idleLimit = if (isDns) DNS_IDLE else IDLE
        try {
            while (!closed) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    input.receive(packet)
                } catch (_: SocketTimeoutException) {
                    if (System.currentTimeMillis() - lastActive >= idleLimit) break
                    continue
                }
                val length = packet.length
                lastActive = System.currentTimeMillis()
                if (length > SMALL_DATAGRAM) claim.link.limiter?.down?.take(length)
                core.account(claim, remoteIp, length, true)
                if (isDns) DomainMap.learnFromDns(buffer, length)
                core.write(Packets.udp(key.destinationIp, key.sourceIp, key.destinationPort, key.sourcePort, buffer, length))
            }
        } catch (_: IOException) {
        } catch (_: InterruptedException) {
        } finally {
            close()
        }
    }

    fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        core.udp.remove(key, this)
        runCatching { socket?.close() }
        lease?.let(core.scheduler::release)
    }

    private companion object {
        const val POLL_MILLIS = 1_000
        const val IDLE = 60_000L
        const val DNS_IDLE = 5_000L
        const val SMALL_DATAGRAM = 512
        const val MAX_DATAGRAM = 16 * 1024
    }
}
