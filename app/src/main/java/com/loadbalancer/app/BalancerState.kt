package com.loadbalancer.app

import com.loadbalancer.app.engine.Health
import com.loadbalancer.app.engine.LinkKind

/** What the service is doing right now, read by the screen and the Quick Settings tile. */
object BalancerState {
    enum class Phase { OFF, STARTING, ON, PAUSED }

    data class NetworkStatus(
        val kind: LinkKind, val health: Health, val down: Long, val up: Long, val connections: Int, val capped: Boolean,
        val ipv6: Boolean,
    )

    @Volatile var phase = Phase.OFF

    @Volatile var networks: List<NetworkStatus> = emptyList()

    /** Bytes per second of each network over the last minute, oldest first. */
    @Volatile var history: List<Map<LinkKind, Long>> = emptyList()

    const val HISTORY_SECONDS = 60
}
