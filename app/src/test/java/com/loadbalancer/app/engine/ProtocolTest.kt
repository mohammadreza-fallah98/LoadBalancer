package com.loadbalancer.app.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.Executor
import kotlin.concurrent.thread

private val localhost: InetAddress = InetAddress.getByName("127.0.0.1")

private fun closedPort(): Int = ServerSocket(0, 1, localhost).use { it.localPort }

class PacketsTest {
    private fun sum(b: ByteArray, from: Int, length: Int, initial: Long = 0) = Packets.checksum(b, from, length, initial)

    @Test
    fun tcp_hasValidChecksums() {
        val payload = "hello".toByteArray()
        val packet = Packets.tcp(ip(10, 0, 0, 1), ip(10, 0, 0, 2), 1234, 80, 1, 2, Packets.ACK, payload, 0, payload.size)
        val pseudo = (0x0a00 + 0x0001 + 0x0a00 + 0x0002 + 6 + packet.size - 20).toLong()

        assertEquals(0, sum(packet, 0, 20))
        assertEquals(0, sum(packet, 20, packet.size - 20, pseudo))
    }

    @Test
    fun udp_carriesPayloadAndLength() {
        val packet = Packets.udp(ip(1, 2, 3, 4), ip(5, 6, 7, 8), 53, 4000, byteArrayOf(9, 8), 2)

        assertEquals(30, Packets.get16(packet, 2))
        assertEquals(10, Packets.get16(packet, 24))
        assertArrayEquals(byteArrayOf(9, 8), packet.copyOfRange(28, 30))
    }
}

class Ipv6PacketsTest {
    private val app = ip6("fd00:6c62::2")
    private val server = ip6("2001:db8::1")

    /** Sum of the IPv6 pseudo header, written out independently of the code under test. */
    private fun pseudo(protocol: Int, length: Int): Long {
        val addresses = app.address + server.address
        return (protocol + length).toLong() + (0 until 32 step 2).sumOf { Packets.get16(addresses, it).toLong() }
    }

    @Test
    fun tcp_overIpv6_hasAValidChecksumAndParses() {
        val packet = Packets.tcp(app, server, 1234, 443, 1, 2, Packets.ACK, "hi".toByteArray(), 0, 2)

        val header = Packets.parse(packet, packet.size)!!

        assertEquals(listOf(app, server), listOf(header.source, header.destination))
        assertEquals(listOf(Packets.PROTOCOL_TCP, 40, 62), listOf(header.protocol, header.offset, header.total))
        assertEquals(0, Packets.checksum(packet, 40, 22, pseudo(Packets.PROTOCOL_TCP, 22)))
    }

    @Test
    fun parse_optionsHeaderBeforeUdp_findsTheTransport() {
        val plain = Packets.udp(app, server, 5, 6, byteArrayOf(1), 1)
        val options = byteArrayOf(17, 0, 1, 4, 0, 0, 0, 0)
        val packet = plain.copyOfRange(0, 40) + options + plain.copyOfRange(40, plain.size)
        packet[6] = 60
        Packets.put16(packet, 4, packet.size - 40)

        val header = Packets.parse(packet, packet.size)!!

        assertEquals(listOf(Packets.PROTOCOL_UDP, 48), listOf(header.protocol, header.offset))
    }

    @Test
    fun parse_fragmentOrTruncated_returnsNull() {
        val fragment = Packets.udp(app, server, 5, 6, ByteArray(16), 16).also { it[6] = 44 }

        assertNull(Packets.parse(fragment, fragment.size))
        assertNull(Packets.parse(fragment, 30))
    }

    @Test
    fun unreachable6_quotesThePacketWithAValidChecksum() {
        val original = Packets.udp(app, server, 5, 6, ByteArray(2000), 2000)

        val reply = Packets.unreachable6(original, original.size, server, app)

        assertEquals(1280, reply.size)
        assertEquals(listOf(1, 4), listOf(reply[40].toInt(), reply[41].toInt()))
        assertEquals(0, Packets.checksum(reply, 40, reply.size - 40, pseudo(Packets.PROTOCOL_ICMPV6, reply.size - 40)))
        assertTrue(Packets.parse(reply, reply.size)!!.destination is Inet6Address)
    }

    @Test
    fun subnet_matchesByPrefix() {
        val subnet = Subnet(ip6("2001:db8:1::5"), 64)

        assertTrue(ip6("2001:db8:1::ff") in subnet)
        assertFalse(ip6("2001:db8:2::ff") in subnet)
        assertFalse(ip(10, 0, 0, 1) in subnet)
    }
}

class DomainMapTest {
    @Test
    fun baseDomain_keepsTheRegisteredName() {
        assertEquals("google.com", DomainMap.baseDomain("www.mail.Google.com."))
        assertEquals("example.co.ir", DomainMap.baseDomain("a.b.example.co.ir"))
    }

    @Test
    fun parseSni_notAClientHello_returnsNull() {
        assertNull(DomainMap.parseSni(ByteArray(100)))
    }

    @Test
    fun learnFromDns_recordsTheAnswerAddress() {
        val query = HealthProbe.dnsQuery(7, "cdn.site.org")
        val answer = byteArrayOf(0xc0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 203.toByte(), 0, 113, 9)
        val reply = query + answer
        reply[2] = 0x81.toByte()
        reply[7] = 1

        DomainMap.learnFromDns(reply, reply.size)

        assertEquals("site.org", DomainMap.name(ip(203, 0, 113, 9)))
    }

    @Test
    fun learnFromDns_recordsAnIpv6Answer() {
        val address = ip6("2001:db8::77")
        val answer = byteArrayOf(0xc0.toByte(), 12, 0, 28, 0, 1, 0, 0, 0, 60, 0, 16) + address.address
        val reply = HealthProbe.dnsQuery(8, "cdn.six.net") + answer
        reply[2] = 0x81.toByte()
        reply[7] = 1

        DomainMap.learnFromDns(reply, reply.size)

        assertEquals("six.net", DomainMap.name(address))
    }
}

class HealthProbeTest {
    private fun dnsServer(responseCode: Int): DatagramSocket {
        val socket = DatagramSocket(InetSocketAddress(localhost, 0))
        thread(isDaemon = true) {
            runCatching {
                val query = DatagramPacket(ByteArray(512), 512)
                socket.receive(query)
                val reply = query.data.copyOf(query.length)
                reply[2] = 0x81.toByte()
                reply[3] = responseCode.toByte()
                socket.send(DatagramPacket(reply, reply.size, query.socketAddress))
            }
        }
        return socket
    }

    private fun probe(port: Int, dnsPort: Int) =
        HealthProbe(listOf(InetSocketAddress(localhost, port)), dnsPort, timeoutMillis = 1_000)

    @Test
    fun check_targetAccepts_isReachable() {
        ServerSocket(0, 1, localhost).use { server ->
            assertTrue(probe(server.localPort, dnsPort = 9).check(link("wifi")))
        }
    }

    @Test
    fun check_targetsBlockedButDnsAnswers_isReachable() {
        dnsServer(responseCode = 3).use { dns ->
            val wifi = link("wifi").also { it.dnsServers = listOf(LOOPBACK) }

            assertTrue(probe(closedPort(), dns.localPort).check(wifi))
        }
    }

    @Test
    fun check_targetsBlockedAndDnsFails_isNotReachable() {
        dnsServer(responseCode = 2).use { dns ->
            val wifi = link("wifi").also { it.dnsServers = listOf(LOOPBACK) }

            assertFalse(probe(closedPort(), dns.localPort).check(wifi))
        }
    }
}

class ProberTest {
    private var now = 100_000L
    private val scheduler = Scheduler(clock = { now })
    private val reachable = mutableMapOf("wifi" to true, "cell" to true)
    private val checked = mutableListOf<String>()
    private var ipv6Reachable = true
    private val prober = Prober(
        scheduler, Executor { it.run() },
        { link, ipv6 -> if (ipv6) ipv6Reachable else { checked.add(link.id); reachable.getValue(link.id) } },
    ) { now }
    private val wifi = link("wifi", health = Health.CHECKING)
    private val cell = link("cell", LinkKind.CELLULAR, Health.CHECKING)

    @Test
    fun tick_marksNetworksByTheirProbe() {
        scheduler.add(wifi)
        scheduler.add(cell)
        reachable["cell"] = false

        prober.tick()

        assertEquals(Health.ONLINE to Health.OFFLINE, wifi.health to cell.health)
    }

    @Test
    fun tick_brokenIpv6_doesNotMarkTheNetworkDead() {
        scheduler.add(wifi.withIpv6(Health.CHECKING))
        ipv6Reachable = false

        prober.tick()

        assertEquals(listOf(Health.ONLINE, Health.OFFLINE, Health.ONLINE), listOf(wifi.ipv4Health, wifi.ipv6Health, wifi.health))
    }

    @Test
    fun tick_healthyNetwork_isNotProbedAgainTooSoon() {
        scheduler.add(wifi)
        prober.tick()
        now += 5_000

        prober.tick()

        assertEquals(1, checked.size)
    }

    @Test
    fun suspect_probesOnTheNextTick() {
        scheduler.add(wifi)
        prober.tick()

        prober.suspect(wifi)
        prober.tick()

        assertEquals(2, checked.size)
    }

    @Test
    fun tick_networkDies_closesItsFlowsWhenAnotherWorks() {
        scheduler.add(wifi)
        scheduler.add(cell)
        prober.tick()
        var closed = false
        val lease = generateSequence { scheduler.acquire(ip(93, 184, 216, 34)) }.first { it.link === wifi }
        lease.onEvict { closed = true }
        reachable["wifi"] = false
        now += 20_000

        prober.tick()

        assertTrue(closed)
    }
}
