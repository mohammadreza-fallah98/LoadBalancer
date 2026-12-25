package com.loadbalancer.app

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.loadbalancer.app.engine.Forwarder
import java.io.FileInputStream
import java.io.IOException

/** The TUN and the relay behind it; closed and built again when merging pauses and resumes. */
class Tunnel(private val descriptor: ParcelFileDescriptor, private val forwarder: Forwarder) {
    @Volatile private var open = true
    private val reader = Thread(::readLoop, "tun-reader")

    fun start() = reader.start()

    fun close() {
        open = false
        reader.join(JOIN_MILLIS)
        forwarder.shutdown()
        runCatching { descriptor.close() }
    }

    private fun readLoop() {
        val input = FileInputStream(descriptor.fileDescriptor)
        val buffer = ByteArray(32768)
        val watch = StructPollfd().apply {
            fd = descriptor.fileDescriptor
            events = OsConstants.POLLIN.toShort()
        }
        val broken = OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL
        try {
            while (open) {
                // The descriptor does not block, so waiting here is what lets an idle phone sleep.
                if (Os.poll(arrayOf(watch), POLL_MILLIS) <= 0) continue
                if (watch.revents.toInt() and broken != 0) break
                while (open) {
                    val length = input.read(buffer)
                    if (length <= 0) break
                    forwarder.onPacket(buffer, length)
                }
            }
        } catch (_: IOException) {
        } catch (_: ErrnoException) {
        }
    }

    private companion object {
        const val POLL_MILLIS = 500
        const val JOIN_MILLIS = 1_000L
    }
}
