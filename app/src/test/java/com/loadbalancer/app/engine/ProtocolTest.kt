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
    private val prober = Prober(scheduler, Executor { it.run() }, { checked.add(it.id); reachable.getValue(it.id) }) { now }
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
