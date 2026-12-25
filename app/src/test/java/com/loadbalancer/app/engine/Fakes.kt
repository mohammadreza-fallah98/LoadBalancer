package com.loadbalancer.app.engine

import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

/** Loopback stands in for every network in tests, so there is nothing to pin. */
object NoBinding : LinkBinder {
    override fun bind(socket: Socket) = Unit

    override fun bind(socket: DatagramSocket) = Unit
}

fun link(id: String, kind: LinkKind = LinkKind.WIFI, health: Health = Health.ONLINE) =
    Link(id, kind, NoBinding).also { it.ipv4Health = health }

fun Link.withIpv6(health: Health = Health.ONLINE) = also {
    it.hasIpv6 = true
    it.ipv6Health = health
}

fun ip(a: Int, b: Int, c: Int, d: Int): InetAddress =
    InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()))

/** An address literal, so nothing is looked up. */
fun ip6(literal: String): InetAddress = InetAddress.getByName(literal)

val LOOPBACK = ip(127, 0, 0, 1)
val LOOPBACK6 = ip6("::1")
