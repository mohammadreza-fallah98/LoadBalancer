package com.loadbalancer.app.engine

import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger

/** Builds and reads raw IPv4 and IPv6 packets; the family follows the addresses. */
object Packets {
    const val MSS = 1400
    const val FIN = 0x01
    const val SYN = 0x02
    const val RST = 0x04
    const val PSH = 0x08
    const val ACK = 0x10

    const val PROTOCOL_TCP = 6
    const val PROTOCOL_UDP = 17
    const val PROTOCOL_ICMPV6 = 58

    private const val IPV4_HEADER = 20
    private const val IPV6_HEADER = 40
    private const val HOP_LIMIT: Byte = 64
    private const val ICMPV6_HEADER = 8
    private const val IPV6_MIN_MTU = 1280
    private const val HOP_BY_HOP = 0
    private const val ROUTING = 43
    private const val FRAGMENT = 44
    private const val DESTINATION_OPTIONS = 60

    private val ipId = AtomicInteger(1)

    /** The addresses of a received packet and where its transport header starts. */
    class IpHeader(val source: InetAddress, val destination: InetAddress, val protocol: Int, val offset: Int, val total: Int)

    fun get16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)

    fun get32(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xff) shl 24) or ((b[o + 1].toInt() and 0xff) shl 16) or
            ((b[o + 2].toInt() and 0xff) shl 8) or (b[o + 3].toInt() and 0xff)

    fun put16(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 8).toByte()
        b[o + 1] = v.toByte()
    }

    fun put32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 24).toByte()
        b[o + 1] = (v ushr 16).toByte()
        b[o + 2] = (v ushr 8).toByte()
        b[o + 3] = v.toByte()
    }

    fun address(b: ByteArray, offset: Int, length: Int): InetAddress =
        InetAddress.getByAddress(b.copyOfRange(offset, offset + length))

    /** Returns null for what the relay cannot carry: truncated packets, fragments, other versions. */
    fun parse(b: ByteArray, len: Int): IpHeader? {
        if (len < IPV4_HEADER) return null
        return when ((b[0].toInt() and 0xff) shr 4) {
            4 -> parse4(b, len)
            6 -> parse6(b, len)
            else -> null
        }
    }

    private fun parse4(b: ByteArray, len: Int): IpHeader? {
        val offset = (b[0].toInt() and 0x0f) * 4
        val total = minOf(get16(b, 2), len)
        if (offset < IPV4_HEADER || total < offset || get16(b, 6) and 0x3fff != 0) return null
        return IpHeader(address(b, 12, 4), address(b, 16, 4), b[9].toInt() and 0xff, offset, total)
    }

    private fun parse6(b: ByteArray, len: Int): IpHeader? {
        if (len < IPV6_HEADER) return null
        val total = minOf(IPV6_HEADER + get16(b, 4), len)
        var protocol = b[6].toInt() and 0xff
        var offset = IPV6_HEADER
        // Option headers may come before the transport header; fragments are not reassembled.
        while (protocol == HOP_BY_HOP || protocol == ROUTING || protocol == DESTINATION_OPTIONS) {
            if (offset + 8 > total) return null
            protocol = b[offset].toInt() and 0xff
            offset += ((b[offset + 1].toInt() and 0xff) + 1) * 8
        }
        if (offset > total || protocol == FRAGMENT) return null
        val source = address(b, 8, 16)
        val destination = address(b, 24, 16)
        // An IPv4-mapped address would be answered with the wrong kind of packet.
        if (source !is Inet6Address || destination !is Inet6Address) return null
        return IpHeader(source, destination, protocol, offset, total)
    }

    fun checksum(b: ByteArray, off: Int, len: Int, initial: Long): Int {
        var sum = initial
        var i = off
        val end = off + len
        while (i + 1 < end) {
            sum += get16(b, i)
            i += 2
        }
        if (i < end) sum += (b[i].toInt() and 0xff) shl 8
        while (sum ushr 16 != 0L) sum = (sum and 0xffff) + (sum ushr 16)
        return sum.inv().toInt() and 0xffff
    }

    private fun pseudoSum(src: InetAddress, dst: InetAddress, protocol: Int, length: Int): Long {
        var sum = (protocol + length).toLong()
        for (bytes in arrayOf(src.address, dst.address)) {
            for (i in bytes.indices step 2) sum += get16(bytes, i)
        }
        return sum
    }

    /** A packet with its IP header filled in and [length] bytes left for the transport layer. */
    private fun ipPacket(src: InetAddress, dst: InetAddress, protocol: Int, length: Int): ByteArray {
        val from = src.address
        val to = dst.address
        if (from.size == 16) {
            val b = ByteArray(IPV6_HEADER + length)
            b[0] = 0x60
            put16(b, 4, length)
            b[6] = protocol.toByte()
            b[7] = HOP_LIMIT
            System.arraycopy(from, 0, b, 8, 16)
            System.arraycopy(to, 0, b, 24, 16)
            return b
        }
        val b = ByteArray(IPV4_HEADER + length)
        b[0] = 0x45
        put16(b, 2, IPV4_HEADER + length)
        put16(b, 4, ipId.getAndIncrement() and 0xffff)
        put16(b, 6, 0x4000)
        b[8] = HOP_LIMIT
        b[9] = protocol.toByte()
        System.arraycopy(from, 0, b, 12, 4)
        System.arraycopy(to, 0, b, 16, 4)
        put16(b, 10, checksum(b, 0, IPV4_HEADER, 0))
        return b
    }

    fun tcp(
        src: InetAddress, dst: InetAddress, srcPort: Int, dstPort: Int, seq: Int, ack: Int, flags: Int,
        payload: ByteArray? = null, pOff: Int = 0, pLen: Int = 0, mssOption: Boolean = false, window: Int = 65535,
    ): ByteArray {
        val hdr = if (mssOption) 24 else 20
        val b = ipPacket(src, dst, PROTOCOL_TCP, hdr + pLen)
        val t = b.size - hdr - pLen
        put16(b, t, srcPort)
        put16(b, t + 2, dstPort)
        put32(b, t + 4, seq)
        put32(b, t + 8, ack)
        b[t + 12] = ((hdr / 4) shl 4).toByte()
        b[t + 13] = flags.toByte()
        put16(b, t + 14, window)
        if (mssOption) {
            b[t + 20] = 2
            b[t + 21] = 4
            put16(b, t + 22, MSS)
        }
        if (payload != null && pLen > 0) System.arraycopy(payload, pOff, b, t + hdr, pLen)
        put16(b, t + 16, checksum(b, t, hdr + pLen, pseudoSum(src, dst, PROTOCOL_TCP, hdr + pLen)))
        return b
    }

    fun udp(src: InetAddress, dst: InetAddress, srcPort: Int, dstPort: Int, payload: ByteArray, pLen: Int): ByteArray {
        val length = 8 + pLen
        val b = ipPacket(src, dst, PROTOCOL_UDP, length)
        val t = b.size - length
        put16(b, t, srcPort)
        put16(b, t + 2, dstPort)
        put16(b, t + 4, length)
        System.arraycopy(payload, 0, b, t + 8, pLen)
        var c = checksum(b, t, length, pseudoSum(src, dst, PROTOCOL_UDP, length))
        if (c == 0) c = 0xffff
        put16(b, t + 6, c)
        return b
    }

    /** ICMPv6 "port unreachable": the app gives up on IPv6 at once instead of waiting for a timeout. */
    fun unreachable6(original: ByteArray, len: Int, src: InetAddress, dst: InetAddress): ByteArray {
        val quoted = minOf(len, IPV6_MIN_MTU - IPV6_HEADER - ICMPV6_HEADER)
        val length = ICMPV6_HEADER + quoted
        val b = ipPacket(src, dst, PROTOCOL_ICMPV6, length)
        b[IPV6_HEADER] = 1
        b[IPV6_HEADER + 1] = 4
        System.arraycopy(original, 0, b, IPV6_HEADER + ICMPV6_HEADER, quoted)
        put16(b, IPV6_HEADER + 2, checksum(b, IPV6_HEADER, length, pseudoSum(src, dst, PROTOCOL_ICMPV6, length)))
        return b
    }
}
