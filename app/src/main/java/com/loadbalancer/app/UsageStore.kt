package com.loadbalancer.app

import android.content.Context
import android.util.AtomicFile
import com.loadbalancer.app.engine.LinkKind
import com.loadbalancer.app.engine.UsageData
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime

/** Keeps [UsageData] on disk. */
object UsageStore {
    private const val FILE = "usage.json"
    private const val KEEP_DAYS = 35L
    private const val SITES_PER_DAY = 300

    private val data = UsageData()
    private var file: AtomicFile? = null
    private var now = LocalDateTime.now()
    private var nowStamp = 0L

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val target = AtomicFile(File(context.filesDir, FILE))
        file = target
        if (!target.baseFile.exists()) return
        runCatching { load(JSONObject(String(target.readFully(), Charsets.UTF_8))) }
    }

    @Synchronized
    fun add(site: String, bytes: Long, kind: LinkKind) {
        // Called for every packet, so the date is not looked up each time.
        val time = System.currentTimeMillis()
        if (time - nowStamp > 1_000) {
            now = LocalDateTime.now()
            nowStamp = time
        }
        data.add(now.toLocalDate(), now.hour, site, bytes, kind)
    }

    @Synchronized
    fun summary(periodDays: Int) = data.summary(LocalDate.now(), periodDays)

    @Synchronized
    fun series(periodDays: Int) = data.series(LocalDate.now(), periodDays)

    @Synchronized
    fun todayTotal(kind: LinkKind) = data.total(LocalDate.now(), kind)

    @Synchronized
    fun save() {
        val target = file ?: return
        data.prune(LocalDate.now(), KEEP_DAYS)
        val root = JSONObject()
        for ((date, day) in data.days) {
            val totals = JSONObject()
            day.totals.forEach { (kind, bytes) -> totals.put(kind.name, bytes) }
            val hours = JSONObject()
            day.hours.forEach { (kind, values) -> hours.put(kind.name, JSONArray(values.toList())) }
            val sites = JSONObject()
            day.sites.entries.sortedByDescending { it.value }.take(SITES_PER_DAY).forEach { sites.put(it.key, it.value) }
            root.put(date.toString(), JSONObject().put("n", totals).put("h", hours).put("s", sites))
        }
        var out: java.io.FileOutputStream? = null
        try {
            out = target.startWrite()
            out.write(root.toString().toByteArray(Charsets.UTF_8))
            target.finishWrite(out)
        } catch (_: IOException) {
            target.failWrite(out)
        }
    }

    private fun load(root: JSONObject) {
        for (key in root.keys()) {
            val date = runCatching { LocalDate.parse(key) }.getOrNull() ?: continue
            val source = root.getJSONObject(key)
            val day = data.days.getOrPut(date) { UsageData.Day() }
            for (kind in LinkKind.entries) {
                // Version 1.0 stored only Wi-Fi ("w", "hw") and mobile data ("c", "hc").
                val legacy = when (kind) {
                    LinkKind.WIFI -> "w" to "hw"
                    LinkKind.CELLULAR -> "c" to "hc"
                    else -> null
                }
                val total = source.optJSONObject("n")?.optLong(kind.name) ?: legacy?.let { source.optLong(it.first) } ?: 0L
                if (total > 0) day.totals[kind] = total
                val hours = source.optJSONObject("h")?.optJSONArray(kind.name) ?: legacy?.let { source.optJSONArray(it.second) }
                if (hours != null && total > 0) {
                    day.hours[kind] = LongArray(24) { if (it < hours.length()) hours.getLong(it) else 0L }
                }
            }
            val sites = source.optJSONObject("s") ?: continue
            for (site in sites.keys()) day.sites[site] = sites.getLong(site)
        }
    }
}
