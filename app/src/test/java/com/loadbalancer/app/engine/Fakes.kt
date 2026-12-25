package com.loadbalancer.app.engine

import java.net.DatagramSocket
import java.net.Socket

/** Loopback stands in for every network in tests, so there is nothing to pin. */
object NoBinding : LinkBinder {
    override fun bind(socket: Socket) = Unit

    override fun bind(socket: DatagramSocket) = Unit
}

fun link(id: String, kind: LinkKind = LinkKind.WIFI, health: Health = Health.ONLINE) =
    Link(id, kind, NoBinding).also { it.health = health }

fun ip(a: Int, b: Int, c: Int, d: Int) = (a shl 24) or (b shl 16) or (c shl 8) or d

val LOOPBACK = ip(127, 0, 0, 1)
