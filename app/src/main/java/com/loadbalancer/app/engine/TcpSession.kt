package com.loadbalancer.app.engine

import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Bytes sent to the app and not yet acknowledged, kept for retransmission. */
internal class SendBuffer(private val capacity: Int, firstSeq: Int) {
    private val data by lazy { ByteArray(capacity) }
    private var head = 0
    var size = 0
        private set
    var startSeq = firstSeq
        private set

    fun append(source: ByteArray, offset: Int, length: Int) {
        require(length <= capacity - size) { "send buffer overflow" }
        val tail = (head + size) % capacity
        val first = minOf(length, capacity - tail)
        System.arraycopy(source, offset, data, tail, first)
        System.arraycopy(source, offset + first, data, 0, length - first)
        size += length
    }

    fun copy(offset: Int, length: Int): ByteArray {
        val out = ByteArray(length)
        val from = (head + offset) % capacity
        val first = minOf(length, capacity - from)
        System.arraycopy(data, from, out, 0, first)
        System.arraycopy(data, 0, out, first, length - first)
        return out
    }

    fun discardBefore(seq: Int) {
        val count = (seq - startSeq).coerceIn(0, size)
        head = (head + count) % capacity
        size -= count
        startSeq += count
    }
}

/** One TCP connection of an app: ended here and dialed again over a chosen network. */
internal class TcpSession(private val core: Forwarder, private val key: FlowKey, val clientIsn: Int) {
    private val lock = Object()
    private val toServer = LinkedBlockingQueue<ByteArray>()
    private val finMarker = ByteArray(0)
    private val queued = AtomicInteger()
    private val isn = Random.nextInt()
    private val unacked = SendBuffer(SEND_BUFFER, isn + 1)
    private var sndUna = isn
    private var sndNxt = isn
    private var rcvNxt = clientIsn + 1
    private var window = 65535
    @Volatile private var advertised = 65535
    private var established = false
    @Volatile private var closed = false
    private var finSent = false
    private var appFin = false
    private var outputShut = false
    private var sniChecked = false
    private var duplicateAcks = 0
    private var retryAfter = FIRST_RETRY
    private var lastProgress = 0L
    private var lastHeard = 0L
    private var remoteIp = key.destinationIp
    @Volatile private var socket: Socket? = null
    @Volatile private var lease: Lease? = null

    fun run() {
        if (!connect()) {
            synchronized(lock) { if (!closed) send(Packets.RST or Packets.ACK, 0) }
            close(false)
            return
        }
        synchronized(lock) {
            if (closed) return
            sndNxt = isn + 1
            established = true
            lastProgress = System.currentTimeMillis()
            lastHeard = lastProgress
            sendSynAck()
        }
        runCatching { core.executor.execute { writeToServer() } }.onFailure { close(true) }
        readFromServer()
    }

    private fun connect(): Boolean {
        val virtual = key.destinationIp == core.dns.virtualServer
        // The VPN's resolver only speaks plain DNS; refusing the rest makes Android fall back at once.
        if (virtual && key.destinationPort != Forwarder.DNS_PORT) return false
        val group = core.owner.owner(Forwarder.PROTOCOL_TCP, key.sourceIp, key.sourcePort, key.destinationIp, key.destinationPort)
            ?: "ip:${key.destinationIp}"
        val tried = HashSet<Link>()
        while (!closed) {
            val claim = core.scheduler.acquire(key.destinationIp, group, tried) ?: return false
            tried.add(claim.link)
            val attempt = Socket()
            lease = claim
            socket = attempt
            try {
                claim.link.binder.bind(attempt)
                attempt.tcpNoDelay = true
                remoteIp = if (virtual) core.dns.serverFor(claim.link, key.sourcePort) else key.destinationIp
                val address = InetAddress.getByAddress(Packets.ipBytes(remoteIp))
                attempt.connect(InetSocketAddress(address, key.destinationPort), CONNECT_TIMEOUT)
                claim.connected()
                // Closed while the link was being claimed: close() did not see it, so free it here.
                if (closed) {
                    attempt.close()
                    core.scheduler.release(claim)
                    return false
                }
                claim.onEvict { close(true) }
                return !closed
            } catch (e: IOException) {
                runCatching { attempt.close() }
                core.scheduler.release(claim)
                lease = null
                // The server said no, and it would say the same over another network.
                if (e is ConnectException && e.message?.contains("refused", ignoreCase = true) == true) return false
                if (e is SocketTimeoutException) core.onConnectTimeout(claim.link)
            }
        }
        return false
    }

    fun onSegment(b: ByteArray, ihl: Int, total: Int, flags: Int) {
        if (flags and Packets.RST != 0) {
            close(false)
            return
        }
        val done = synchronized(lock) {
            if (!established || closed) return
            lastHeard = System.currentTimeMillis()
            if (flags and Packets.SYN != 0) {
                if (sndUna == isn) sendSynAck()
                return
            }
            val dataOffset = ihl + ((b[ihl + 12].toInt() and 0xf0) shr 2)
            val length = (total - dataOffset).coerceAtLeast(0)
            val pureAck = length == 0 && flags and Packets.FIN == 0
            if (flags and Packets.ACK != 0) onAck(Packets.get32(b, ihl + 8), Packets.get16(b, ihl + 14), pureAck)
            val seq = Packets.get32(b, ihl + 4)
            if (length > 0) receive(b, dataOffset, length, seq)
            if (flags and Packets.FIN != 0) {
                if (!appFin && seq + length == rcvNxt) {
                    appFin = true
                    rcvNxt += 1
                    toServer.add(finMarker)
                }
                sendAck()
            }
            isDone()
        }
        if (done) close(false)
    }

    private fun onAck(ack: Int, peerWindow: Int, pureAck: Boolean) {
        val advanced = ack - sndUna
        if (advanced > 0 && sndNxt - ack >= 0) {
            sndUna = ack
            unacked.discardBefore(ack)
            duplicateAcks = 0
            retryAfter = FIRST_RETRY
            lastProgress = System.currentTimeMillis()
        } else if (advanced == 0 && pureAck && peerWindow == window && sndNxt != sndUna) {
            if (++duplicateAcks == 3) retransmit()
        }
        window = peerWindow
        lock.notifyAll()
    }

    private fun receive(b: ByteArray, offset: Int, length: Int, seq: Int) {
        val seen = rcvNxt - seq
        // Anything after a gap is dropped; the duplicate ACK makes the app send it again.
        if (seen >= 0 && seen < length && queued.get() < UPLOAD_BUFFER) {
            val chunk = b.copyOfRange(offset + seen, offset + length)
            if (!sniChecked) {
                sniChecked = true
                DomainMap.parseSni(chunk)?.let { DomainMap.learn(remoteIp, it) }
            }
            rcvNxt += chunk.size
            queued.addAndGet(chunk.size)
            toServer.add(chunk)
        }
        sendAck()
    }

    fun onTimer(now: Long) {
        var done = false
        val expired = synchronized(lock) {
            if (closed || !established) return
            if (sndNxt != sndUna && now - lastProgress >= retryAfter) {
                retransmit()
                retryAfter = minOf(retryAfter * 2, LAST_RETRY)
                lastProgress = now
            } else if (window == 0 && now - lastProgress >= WINDOW_PROBE) {
                // An old sequence number makes the app answer with its current window.
                send(Packets.ACK, sndNxt - 1)
                lastProgress = now
            }
            done = isDone() || (finSent && appFin && outputShut && now - lastHeard >= LINGER)
            val dead = sndNxt != sndUna && now - lastHeard >= UNRESPONSIVE
            done || dead || (finSent && !appFin && now - lastHeard >= HALF_CLOSED)
        }
        if (expired) close(!done)
    }

    private fun isDone() = finSent && appFin && outputShut && sndUna == sndNxt

    private fun retransmit() {
        if (sndUna == isn) {
            sendSynAck()
            return
        }
        var offset = 0
        while (offset < unacked.size && offset < RETRANSMIT_BYTES) {
            val chunk = minOf(Packets.MSS, unacked.size - offset)
            send(Packets.PSH or Packets.ACK, unacked.startSeq + offset, unacked.copy(offset, chunk), 0, chunk)
            offset += chunk
        }
        if (finSent && unacked.size == 0) send(Packets.FIN or Packets.ACK, sndNxt - 1)
    }

    private fun room() = minOf(window, SEND_BUFFER) - (sndNxt - sndUna)

    private fun readFromServer() {
        val claim = lease ?: return
        val buffer = ByteArray(Packets.MSS * 8)
        try {
            val input = socket?.getInputStream() ?: return
            while (!closed) {
                val read = input.read(buffer)
                if (read < 0) break
                claim.link.limiter?.down?.take(read)
                core.account(claim, remoteIp, read, true)
                var offset = 0
                while (offset < read) {
                    synchronized(lock) {
                        var room = room()
                        while (!closed && room <= 0) {
                            lock.wait(WAIT_MILLIS)
                            room = room()
                        }
                        if (closed) return
                        val chunk = minOf(Packets.MSS, read - offset, room)
                        if (sndNxt == sndUna) lastProgress = System.currentTimeMillis()
                        unacked.append(buffer, offset, chunk)
                        send(Packets.PSH or Packets.ACK, sndNxt, buffer, offset, chunk)
                        sndNxt += chunk
                        offset += chunk
                    }
                }
            }
            val done = synchronized(lock) {
                if (closed) return
                if (sndNxt == sndUna) lastProgress = System.currentTimeMillis()
                send(Packets.FIN or Packets.ACK, sndNxt)
                sndNxt += 1
                finSent = true
                isDone()
            }
            if (done) close(false)
        } catch (_: IOException) {
            close(true)
        } catch (_: InterruptedException) {
            close(true)
        }
    }

    private fun writeToServer() {
        val claim = lease ?: return
        try {
            val output = socket?.getOutputStream() ?: return
            while (true) {
                val data = toServer.take()
                if (data === finMarker) break
                claim.link.limiter?.up?.take(data.size)
                output.write(data)
                core.account(claim, remoteIp, data.size, false)
                queued.addAndGet(-data.size)
                // The app waits for a larger window before sending more, so announce that it grew.
                if (receiveWindow() - advertised >= 2 * Packets.MSS) synchronized(lock) { if (!closed) sendAck() }
            }
            if (closed) return
            runCatching { socket?.shutdownOutput() }
            val done = synchronized(lock) {
                outputShut = true
                isDone()
            }
            if (done) close(false)
        } catch (_: IOException) {
            close(true)
        } catch (_: InterruptedException) {
            close(true)
        }
    }

    private fun receiveWindow() = (UPLOAD_BUFFER - queued.get()).coerceIn(0, 65535)

    private fun send(flags: Int, seq: Int, payload: ByteArray? = null, offset: Int = 0, length: Int = 0, mss: Boolean = false) {
        val window = receiveWindow()
        advertised = window
        core.write(
            Packets.tcp(
                key.destinationIp, key.sourceIp, key.destinationPort, key.sourcePort,
                seq, rcvNxt, flags, payload, offset, length, mss, window,
            ),
        )
    }

    private fun sendSynAck() = send(Packets.SYN or Packets.ACK, isn, mss = true)

    private fun sendAck() = send(Packets.ACK, sndNxt)

    fun close(sendReset: Boolean) {
        synchronized(lock) {
            if (closed) return
            closed = true
            if (sendReset && established) send(Packets.RST or Packets.ACK, sndNxt)
            lock.notifyAll()
        }
        core.tcp.remove(key, this)
        runCatching { socket?.close() }
        lease?.let(core.scheduler::release)
        toServer.add(finMarker)
    }

    private companion object {
        const val SEND_BUFFER = 65536
        const val UPLOAD_BUFFER = 256 * 1024
        const val CONNECT_TIMEOUT = 8_000
        const val FIRST_RETRY = 300L
        const val LAST_RETRY = 5_000L
        const val RETRANSMIT_BYTES = 8 * Packets.MSS
        const val WINDOW_PROBE = 1_000L
        const val WAIT_MILLIS = 200L
        const val LINGER = 10_000L
        const val UNRESPONSIVE = 60_000L
        const val HALF_CLOSED = 5 * 60_000L
    }
}
