package com.loadbalancer.app.engine

import com.loadbalancer.app.engine.AutoPauser.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class RateLimiterTest {
    private var nanos = 0L
    private var slept = 0L
    private val limiter = RateLimiter(100_000, clock = { nanos }, sleep = { slept += it })

    @Test
    fun take_withinBurst_doesNotWait() {
        limiter.take(10_000)

        assertEquals(0L, slept)
    }

    @Test
    fun take_beyondBurst_waitsForTheRate() {
        limiter.take(16 * 1024)

        limiter.take(50_000)

        assertEquals(500L, slept)
    }

    @Test
    fun tryTake_emptyBucket_refusesUntilRefilled() {
        assertTrue(limiter.tryTake(16 * 1024))
        assertFalse(limiter.tryTake(1_000))

        nanos += 1_000_000_000

        assertTrue(limiter.tryTake(1_000))
    }
}

class AutoPauserTest {
    private var now = 0L
    private val pauser = AutoPauser { now }.apply { enabled = true }

    /** Ticks once a second and returns the first action, with the second it happened at. */
    private fun run(seconds: Int, merging: Boolean, usable: Int, busy: Boolean = false): Pair<Action, Int> {
        for (second in 0..seconds) {
            val action = pauser.tick(merging, usable, busy)
            if (action != Action.NONE) return action to second
            now += 1_000
        }
        return Action.NONE to seconds
    }

    @Test
    fun tick_oneNetworkAndQuiet_pausesAfterTenSeconds() {
        assertEquals(Action.PAUSE to 10, run(60, merging = true, usable = 1))
    }

    @Test
    fun tick_oneNetworkButBusy_waitsLonger() {
        assertEquals(Action.NONE, run(60, merging = true, usable = 1, busy = true).first)
    }

    @Test
    fun tick_secondNetworkReturns_resumes() {
        run(60, merging = true, usable = 1)
        now += 60_000

        assertEquals(Action.RESUME to 3, run(10, merging = false, usable = 2))
    }

    @Test
    fun tick_switchedOnByHandWithOneNetwork_staysOn() {
        pauser.userStarted(usable = 1)

        assertEquals(Action.NONE, run(300, merging = true, usable = 1).first)
    }

    @Test
    fun tick_disabledWhilePaused_resumesAtOnce() {
        run(60, merging = true, usable = 1)
        pauser.enabled = false

        assertEquals(Action.RESUME, pauser.tick(merging = false, usable = 1, busy = false))
    }
}

class UsageDataTest {
    private val data = UsageData()
    private val today = LocalDate.of(2026, 12, 25)

    @Test
    fun summary_addsTotalsAndSortsSites() {
        data.add(today, 1, "a.com", 10, LinkKind.WIFI)
        data.add(today, 2, "b.com", 30, LinkKind.CELLULAR)
        data.add(today.minusDays(10), 2, "a.com", 500, LinkKind.WIFI)

        val week = data.summary(today, 7)

        assertEquals(mapOf(LinkKind.WIFI to 10L, LinkKind.CELLULAR to 30L), week.totals)
        assertEquals(listOf("b.com" to 30L, "a.com" to 10L), week.sites)
    }

    @Test
    fun series_oneDayIsHourly_longerIsDaily() {
        data.add(today, 5, "a.com", 10, LinkKind.ETHERNET)
        data.add(today.minusDays(1), 5, "a.com", 20, LinkKind.ETHERNET)

        assertEquals(10L, data.series(today, 1).getValue(LinkKind.ETHERNET)[5])
        assertEquals(listOf(20L, 10L), data.series(today, 2).getValue(LinkKind.ETHERNET).toList())
    }

    @Test
    fun prune_dropsOldDays() {
        data.add(today.minusDays(40), 0, "a.com", 1, LinkKind.WIFI)
        data.add(today, 0, "a.com", 1, LinkKind.WIFI)

        data.prune(today, 35)

        assertEquals(setOf(today), data.days.keys.toSet())
    }
}

class DnsRouteTest {
    private val public = listOf(ip(1, 1, 1, 1), ip(8, 8, 8, 8))
    private val wifi = link("wifi").also { it.dnsServers = listOf(ip(192, 168, 1, 1)) }

    @Test
    fun serverFor_publicDns_alternates() {
        val route = DnsRoute(ip(10, 111, 222, 1), public) { false }

        assertEquals(listOf(public[0], public[1]), listOf(route.serverFor(wifi, 40_000), route.serverFor(wifi, 40_001)))
    }

    @Test
    fun serverFor_networkDns_usesTheNetworksOwnServer() {
        val route = DnsRoute(ip(10, 111, 222, 1), public) { true }

        assertEquals(ip(192, 168, 1, 1), route.serverFor(wifi, 40_000))
        assertEquals(public[0], route.serverFor(link("bare"), 40_000))
    }
}
