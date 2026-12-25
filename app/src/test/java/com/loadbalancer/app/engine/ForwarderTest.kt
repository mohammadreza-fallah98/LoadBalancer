package com.loadbalancer.app.engine

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

private val APP_IP = ip(10, 111, 222, 2)
private val RESOLVER = ip(10, 111, 222, 1)
private val localhost: InetAddress = InetAddress.getByName("127.0.0.1")

private class Segment(packet: ByteArray) {
    val flags = packet[33].toInt() and 0xff
    val seq = Packets.get32(packet, 24)
    val ack = Packets.get32(packet, 28)
    val window = Packets.get16(packet, 34)
    val payload = packet.copyOfRange(20 + ((packet[32].toInt() and 0xf0) shr 2), packet.size)

    fun has(flag: Int) = flags and flag != 0
}

/** Drives the relay with raw packets, the way the kernel does for an app behind the TUN. */
class ForwarderTest {
    private val scheduler = Scheduler()
    private val wifi = link("wifi")
    private val received = LinkedBlockingQueue<ByteArray>()
    private val used = mutableListOf<Int>()
    private val forwarder = Forwarder(
        scheduler = scheduler,
        sink = { received.add(it) },
        dns = DnsRoute(RESOLVER, listOf(LOOPBACK)) { false },
        usage = { _, bytes, _ -> synchronized(used) { used.add(bytes) } },
    )
    private var server: ServerSocket? = null

    init {
        scheduler.add(wifi)
    }

    @After
    fun tearDown() {
        forwarder.shutdown()
        server?.close()
    }

    private fun serve(handle: (Socket) -> Unit): Int {
        val listening = ServerSocket(0, 8, localhost)
        server = listening
        thread(isDaemon = true) { runCatching { listening.accept().use(handle) } }
        return listening.localPort
    }

    private fun send(port: Int, flags: Int, seq: Int, ack: Int = 0, data: ByteArray = ByteArray(0), destination: Int = LOOPBACK) {
        val packet = Packets.tcp(APP_IP, destination, APP_PORT, port, seq, ack, flags, data, 0, data.size)
        forwarder.onPacket(packet, packet.size)
    }

    private fun next(): Segment = Segment(requireNotNull(received.poll(5, TimeUnit.SECONDS)) { "no packet from the relay" })

    private fun nextMatching(match: (Segment) -> Boolean): Segment {
        while (true) {
            val segment = next()
            if (match(segment)) return segment
        }
    }

    /** Handshake; returns the relay's first data sequence number. */
    private fun connect(port: Int): Int {
        send(port, Packets.SYN, CLIENT_ISN)
        val synAck = nextMatching { it.has(Packets.SYN) }
        assertEquals(CLIENT_ISN + 1, synAck.ack)
        send(port, Packets.ACK, CLIENT_ISN + 1, synAck.seq + 1)
        return synAck.seq + 1
    }

    private fun waitUntil(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue(condition())
    }

    @Test
    fun tcp_requestAndReply_passThroughAndClose() {
        val port = serve { it.getInputStream().copyTo(it.getOutputStream()) }
        val start = connect(port)

        send(port, Packets.PSH or Packets.ACK, CLIENT_ISN + 1, start, "hello".toByteArray())
        val reply = nextMatching { it.payload.isNotEmpty() }
        assertEquals("hello", String(reply.payload))
        send(port, Packets.FIN or Packets.ACK, CLIENT_ISN + 6, start + 5)
        val fin = nextMatching { it.has(Packets.FIN) }
        send(port, Packets.ACK, CLIENT_ISN + 7, fin.seq + 1)

        waitUntil { forwarder.tcp.isEmpty() && wifi.connections == 0 }
        assertEquals(5L, wifi.downBytes.get())
        assertEquals(5L, wifi.upBytes.get())
        assertEquals(10, synchronized(used) { used.sum() })
    }

    @Test
    fun tcp_repeatedSyn_getsTheSynAckAgain() {
        val port = serve { it.getInputStream().read() }
        send(port, Packets.SYN, CLIENT_ISN)
        val first = nextMatching { it.has(Packets.SYN) }

        send(port, Packets.SYN, CLIENT_ISN)

        assertEquals(first.seq, nextMatching { it.has(Packets.SYN) }.seq)
    }

    @Test
    fun tcp_unacknowledgedData_isSentAgain() {
        val port = serve {
            it.getOutputStream().write("data".toByteArray())
            it.getInputStream().read()
        }
        connect(port)
        val first = nextMatching { it.payload.isNotEmpty() }

        val again = nextMatching { it.payload.isNotEmpty() }

        assertEquals(first.seq, again.seq)
        assertArrayEquals(first.payload, again.payload)
    }

    @Test
    fun tcp_largeDownloadWithLostSegments_arrivesComplete() {
        val body = Random(5).nextBytes(400_000)
        val port = serve {
            it.getOutputStream().write(body)
            it.getOutputStream().flush()
        }
        var expected = connect(port)
        val out = ByteArrayOutputStream()
        var count = 0

        while (true) {
            val segment = next()
            val isData = segment.payload.isNotEmpty()
            // Every 40th data segment is lost on the way to the app.
            if (isData && ++count % 40 == 0) continue
            if (isData && segment.seq == expected) {
                out.write(segment.payload)
                expected += segment.payload.size
            }
            val finished = segment.has(Packets.FIN) && segment.seq + segment.payload.size == expected
            if (isData || finished) send(port, Packets.ACK, CLIENT_ISN + 1, expected + if (finished) 1 else 0)
            if (finished) break
        }

        assertArrayEquals(body, out.toByteArray())
    }

    @Test
    fun tcp_largeUploadToSlowServer_respectsTheWindowAndArrivesComplete() {
        val body = Random(6).nextBytes(1_000_000)
        val arrived = ByteArrayOutputStream()
        val port = serve {
            Thread.sleep(500)
            it.getInputStream().copyTo(arrived)
        }
        val start = connect(port)
        var sent = 0
        var acked = 0
        var window = 65535
        var largestBacklog = 0

        while (acked < body.size) {
            while (sent < body.size && sent - acked < window) {
                val length = minOf(Packets.MSS, body.size - sent, window - (sent - acked))
                send(port, Packets.ACK, CLIENT_ISN + 1 + sent, start, body.copyOfRange(sent, sent + length))
                sent += length
            }
            val segment = next()
            acked = segment.ack - (CLIENT_ISN + 1)
            window = segment.window
            largestBacklog = maxOf(largestBacklog, sent - wifi.upBytes.get().toInt())
        }
        send(port, Packets.FIN or Packets.ACK, CLIENT_ISN + 1 + body.size, start)

        waitUntil { arrived.size() == body.size }
        assertArrayEquals(body, arrived.toByteArray())
        assertTrue("backlog $largestBacklog", largestBacklog <= 400_000)
    }

    @Test
    fun tcp_serverRefuses_resetsTheApp() {
        val port = ServerSocket(0, 1, localhost).use { it.localPort }

        send(port, Packets.SYN, CLIENT_ISN)

        assertTrue(next().has(Packets.RST))
    }

    @Test
    fun tcp_networkRemoved_resetsItsConnections() {
        val port = serve { it.getInputStream().read() }
        connect(port)
        waitUntil { wifi.connections == 1 }

        scheduler.remove("wifi")

        assertTrue(nextMatching { it.has(Packets.RST) }.has(Packets.RST))
    }

    @Test
    fun tcp_dnsOverTlsToTheResolver_isRefusedAtOnce() {
        send(853, Packets.SYN, CLIENT_ISN, destination = RESOLVER)

        assertTrue(next().has(Packets.RST))
    }

    @Test
    fun tcp_segmentOfUnknownConnection_isReset() {
        send(80, Packets.ACK, CLIENT_ISN, 1234)

        val segment = next()

        assertTrue(segment.has(Packets.RST))
        assertEquals(1234, segment.seq)
    }

    @Test
    fun udp_datagramAndReply_passThrough() {
        DatagramSocket(InetSocketAddress(localhost, 0)).use { echo ->
            thread(isDaemon = true) {
                runCatching {
                    val query = DatagramPacket(ByteArray(512), 512)
                    echo.receive(query)
                    echo.send(DatagramPacket(query.data, query.length, query.socketAddress))
                }
            }
            val packet = Packets.udp(APP_IP, LOOPBACK, APP_PORT, echo.localPort, "ping".toByteArray(), 4)

            forwarder.onPacket(packet, packet.size)
            val reply = received.poll(5, TimeUnit.SECONDS)

            assertNotNull(reply)
            assertEquals("ping", String(reply!!.copyOfRange(28, reply.size)))
            assertEquals(LOOPBACK, Packets.get32(reply, 12))
            assertEquals(APP_IP, Packets.get32(reply, 16))
            assertEquals(APP_PORT, Packets.get16(reply, 22))
        }
    }

    @Test
    fun onPacket_shortOrIpv6_isIgnored() {
        forwarder.onPacket(ByteArray(10), 10)
        forwarder.onPacket(ByteArray(60).also { it[0] = 0x60 }, 60)

        assertTrue(received.isEmpty())
    }

    private companion object {
        const val APP_PORT = 40_000
        const val CLIENT_ISN = 1_000
    }
}
