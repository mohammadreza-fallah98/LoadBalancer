package com.loadbalancer.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SchedulerTest {
    private var now = 0L
    private val scheduler = Scheduler(clock = { now }, random = Random(1))
    private val server = ip(93, 184, 216, 34)

    private fun countPicks(times: Int, group: String? = null) =
        (1..times).map { scheduler.acquire(server, group)!!.link.id }.groupingBy { it }.eachCount()

    @Test
    fun acquire_noNetworks_returnsNull() {
        assertNull(scheduler.acquire(server))
    }

    @Test
    fun acquire_twoEqualNetworks_splitsEvenly() {
        scheduler.add(link("wifi"))
        scheduler.add(link("cell", LinkKind.CELLULAR))

        assertEquals(mapOf("wifi" to 5, "cell" to 5), countPicks(10))
    }

    @Test
    fun acquire_offlineNetwork_isSkipped() {
        scheduler.add(link("wifi", health = Health.OFFLINE))
        scheduler.add(link("cell", LinkKind.CELLULAR))

        assertEquals(mapOf("cell" to 4), countPicks(4))
    }

    @Test
    fun acquire_everyNetworkOffline_stillPicksOne() {
        scheduler.add(link("wifi", health = Health.OFFLINE))

        assertEquals("wifi", scheduler.acquire(server)!!.link.id)
    }

    @Test
    fun acquire_disabledNetwork_isNeverPicked() {
        scheduler.add(link("wifi").also { it.enabled = false })

        assertNull(scheduler.acquire(server))
    }

    @Test
    fun acquire_cappedNetwork_isUsedOnlyWhenNothingElseWorks() {
        val wifi = link("wifi", health = Health.OFFLINE)
        val cell = link("cell", LinkKind.CELLULAR).also { it.capped = true }
        scheduler.add(wifi)
        scheduler.add(cell)

        assertEquals("cell", scheduler.acquire(server)!!.link.id)
        wifi.ipv4Health = Health.ONLINE
        assertEquals("wifi", scheduler.acquire(server)!!.link.id)
    }

    @Test
    fun acquire_destinationOnOwnSubnet_usesThatNetwork() {
        scheduler.add(link("wifi"))
        scheduler.add(link("lan", LinkKind.ETHERNET).also { it.subnets = listOf(Subnet(ip(192, 168, 5, 10), 24)) })

        val picks = (1..4).map { scheduler.acquire(ip(192, 168, 5, 1))!!.link.id }.toSet()

        assertEquals(setOf("lan"), picks)
    }

    @Test
    fun acquire_privateDestination_avoidsMobileData() {
        scheduler.add(link("cell", LinkKind.CELLULAR))
        scheduler.add(link("wifi"))

        val picks = (1..4).map { scheduler.acquire(ip(10, 0, 0, 7))!!.link.id }.toSet()

        assertEquals(setOf("wifi"), picks)
    }

    @Test
    fun acquire_excludedNetworks_returnsNull() {
        val wifi = link("wifi")
        scheduler.add(wifi)

        assertNull(scheduler.acquire(server, exclude = setOf(wifi)))
    }

    @Test
    fun tick_oneNetworkMuchFaster_getsTwiceTheFlows() {
        val fast = link("fast")
        val slow = link("slow", LinkKind.CELLULAR)
        scheduler.add(fast)
        scheduler.add(slow)
        repeat(20) {
            fast.downBytes.addAndGet(10_000_000)
            slow.downBytes.addAndGet(1_000_000)
            scheduler.tick(1_000)
        }

        assertEquals(mapOf("fast" to 6, "slow" to 3), countPicks(9))
    }

    @Test
    fun tick_speedSplitOff_splitsEvenly() {
        val fast = link("fast")
        val slow = link("slow", LinkKind.CELLULAR)
        scheduler.add(fast)
        scheduler.add(slow)
        scheduler.speedBased = false
        repeat(5) {
            fast.downBytes.addAndGet(10_000_000)
            slow.downBytes.addAndGet(100_000)
            scheduler.tick(1_000)
        }

        assertEquals(mapOf("fast" to 4, "slow" to 4), countPicks(8))
    }

    @Test
    fun tick_countsSpeed_perDirection() {
        val wifi = link("wifi")
        scheduler.add(wifi)
        wifi.downBytes.set(4_000)
        wifi.upBytes.set(1_000)

        scheduler.tick(2_000)

        assertEquals(2_000L, wifi.downRate)
        assertEquals(500L, wifi.upRate)
    }

    @Test
    fun acquire_oneAppOpensSeveralConnections_spreadsThem() {
        val fast = link("fast").also { it.bandwidthHintKbps = 100_000 }
        val slow = link("slow", LinkKind.CELLULAR).also { it.bandwidthHintKbps = 1_000 }
        scheduler.add(fast)
        scheduler.add(slow)

        assertEquals(mapOf("fast" to 4, "slow" to 2), countPicks(6, group = "app:1"))
    }

    @Test
    fun acquire_limitedNetwork_getsFewFlows() {
        val fast = link("fast")
        val limited = link("limited", LinkKind.CELLULAR)
        scheduler.add(fast)
        scheduler.add(limited)
        limited.limiter = LinkLimiter(1)
        repeat(20) {
            fast.downBytes.addAndGet(10_000_000)
            limited.downBytes.addAndGet(125_000)
            scheduler.tick(1_000)
        }

        assertTrue((countPicks(20)["limited"] ?: 0) <= 1)
    }

    @Test
    fun acquire_ipv6Destination_usesOnlyIpv6Networks() {
        scheduler.add(link("wifi"))
        scheduler.add(link("cell", LinkKind.CELLULAR).withIpv6())

        val picks = (1..4).map { scheduler.acquire(ip6("2001:db8::1"))!!.link.id }.toSet()

        assertEquals(setOf("cell"), picks)
    }

    @Test
    fun acquire_ipv6WithoutAnyIpv6Network_returnsNull() {
        scheduler.add(link("wifi"))

        assertNull(scheduler.acquire(ip6("2001:db8::1")))
    }

    @Test
    fun acquire_ipv6OnlyIfEverywhere_refusesWhileANetworkLacksIt() {
        val cell = link("cell", LinkKind.CELLULAR).withIpv6()
        val wifi = link("wifi")
        scheduler.add(cell)
        scheduler.add(wifi)
        scheduler.ipv6OnlyIfEverywhere = true

        assertNull(scheduler.acquire(ip6("2001:db8::1")))
        wifi.ipv4Health = Health.OFFLINE
        assertEquals("cell", scheduler.acquire(ip6("2001:db8::1"))!!.link.id)
    }

    @Test
    fun acquire_ipv6OwnSubnet_usesThatNetwork() {
        scheduler.add(link("cell", LinkKind.CELLULAR).withIpv6())
        scheduler.add(link("wifi").withIpv6().also { it.subnets = listOf(Subnet(ip6("2001:db8:1::5"), 64)) })

        val picks = (1..4).map { scheduler.acquire(ip6("2001:db8:1::99"))!!.link.id }.toSet()

        assertEquals(setOf("wifi"), picks)
    }

    @Test
    fun acquire_noParticularDestination_mayUseMobileData() {
        scheduler.add(link("wifi", health = Health.OFFLINE))
        scheduler.add(link("cell", LinkKind.CELLULAR))

        assertEquals("cell", scheduler.acquire(null)!!.link.id)
    }

    @Test
    fun release_freesTheConnection() {
        val wifi = link("wifi")
        scheduler.add(wifi)
        val lease = scheduler.acquire(server)!!
        assertEquals(1, wifi.connections)

        scheduler.release(lease)

        assertEquals(0, wifi.connections)
    }

    @Test
    fun remove_network_closesItsFlows() {
        scheduler.add(link("wifi"))
        var closed = false
        scheduler.acquire(server)!!.onEvict { closed = true }

        scheduler.remove("wifi")

        assertTrue(closed)
        assertNull(scheduler.acquire(server))
    }
}
