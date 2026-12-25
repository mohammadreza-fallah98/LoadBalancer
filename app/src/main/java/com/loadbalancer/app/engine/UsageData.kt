package com.loadbalancer.app.engine

import java.time.LocalDate
import java.util.EnumMap

/** Per-day traffic totals, per network kind and per site. Not thread safe. */
class UsageData {
    class Day {
        val totals = EnumMap<LinkKind, Long>(LinkKind::class.java)
        val hours = EnumMap<LinkKind, LongArray>(LinkKind::class.java)
        val sites = HashMap<String, Long>()
    }

    class Summary(val totals: Map<LinkKind, Long>, val sites: List<Pair<String, Long>>)

    val days = HashMap<LocalDate, Day>()

    fun add(date: LocalDate, hour: Int, site: String, bytes: Long, kind: LinkKind) {
        val day = days.getOrPut(date) { Day() }
        day.totals[kind] = (day.totals[kind] ?: 0L) + bytes
        day.hours.getOrPut(kind) { LongArray(24) }[hour] += bytes
        day.sites[site] = (day.sites[site] ?: 0L) + bytes
    }

    fun total(date: LocalDate, kind: LinkKind): Long = days[date]?.totals?.get(kind) ?: 0L

    fun summary(today: LocalDate, periodDays: Int): Summary {
        val start = today.minusDays(periodDays - 1L)
        val totals = EnumMap<LinkKind, Long>(LinkKind::class.java)
        val sites = HashMap<String, Long>()
        for ((date, day) in days) {
            if (date < start || date > today) continue
            for ((kind, bytes) in day.totals) totals[kind] = (totals[kind] ?: 0L) + bytes
            for ((site, bytes) in day.sites) sites[site] = (sites[site] ?: 0L) + bytes
        }
        return Summary(totals, sites.entries.sortedByDescending { it.value }.map { it.key to it.value })
    }

    /** Chart buckets: 24 hours for one day, otherwise one per day with the oldest first. */
    fun series(today: LocalDate, periodDays: Int): Map<LinkKind, LongArray> {
        if (periodDays == 1) return days[today]?.hours?.mapValues { it.value.copyOf() } ?: emptyMap()
        val series = EnumMap<LinkKind, LongArray>(LinkKind::class.java)
        for (i in 0 until periodDays) {
            val day = days[today.minusDays(periodDays - 1L - i)] ?: continue
            for ((kind, bytes) in day.totals) series.getOrPut(kind) { LongArray(periodDays) }[i] = bytes
        }
        return series
    }

    fun prune(today: LocalDate, keepDays: Long) {
        val limit = today.minusDays(keepDays)
        days.keys.removeAll { it.isBefore(limit) }
    }
}
