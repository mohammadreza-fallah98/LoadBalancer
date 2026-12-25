package com.loadbalancer.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.loadbalancer.app.engine.Health
import com.loadbalancer.app.engine.LinkKind
import java.time.LocalDate

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val settings by lazy { Settings(this) }

    private lateinit var power: TextView
    private lateinit var status: TextView
    private lateinit var totalValue: TextView
    private lateinit var liveChart: LiveChart
    private lateinit var usageChart: UsageChart
    private lateinit var usageTotal: TextView
    private lateinit var sitesBox: LinearLayout
    private lateinit var moreButton: TextView
    private lateinit var capButton: TextView
    private val cards = LinkedHashMap<LinkKind, NetworkCard>()
    private val chips = ArrayList<TextView>()
    private var period = 0
    private var visibleSites = INITIAL_SITES
    private var totalSites = 0
    private var ticks = 0
    private var shownPhase: BalancerState.Phase? = null

    private val tick = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UsageStore.init(this)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(40), dp(20), dp(24))
        }
        addHeader(content)
        for (kind in LinkKind.entries) {
            val card = NetworkCard(this, kind, settings)
            cards[kind] = card
            content.addView(card.view, Ui.fill(this))
        }
        addLive(content)
        addUsage(content)
        addSettings(content)
        addNotes(content)

        setContentView(ScrollView(this).apply {
            isFillViewport = true
            // Android 15 draws apps behind the system bars; this keeps the content clear of them.
            fitsSystemWindows = true
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Ui.BACKGROUND_TOP, Ui.BACKGROUND_BOTTOM),
            )
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        ticks = 0
        tick.run()
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }

    private fun dp(value: Int) = Ui.dp(this, value)

    private fun addHeader(content: LinearLayout) {
        content.addView(Ui.label(this, getString(R.string.app_name), 26f, bold = true))
        power = Ui.label(this, "", 22f, bold = true).apply {
            gravity = Gravity.CENTER
            isFocusable = true
            setOnClickListener { toggle() }
        }
        content.addView(power, LinearLayout.LayoutParams(dp(160), dp(160)).apply { setMargins(0, dp(24), 0, dp(16)) })
        status = Ui.label(this, "", 14f, Ui.TEXT_DIM).apply { gravity = Gravity.CENTER }
        content.addView(status)
        content.addView(Ui.label(this, getString(R.string.total_title), 13f, Ui.TEXT_DIM), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(16) })
        totalValue = Ui.label(this, "", 32f, bold = true)
        content.addView(totalValue)
    }

    private fun section(content: LinearLayout, title: Int) {
        content.addView(Ui.label(this, getString(title), 18f, bold = true), Ui.fill(this, top = 24))
    }

    private fun addLive(content: LinearLayout) {
        section(content, R.string.live_title)
        liveChart = LiveChart(this)
        val box = Ui.card(this)
        box.addView(liveChart, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120)))
        content.addView(box, Ui.fill(this, top = 8))
    }

    private fun addUsage(content: LinearLayout) {
        section(content, R.string.usage_title)
        val chipRow = LinearLayout(this)
        intArrayOf(R.string.today, R.string.week, R.string.month).forEachIndexed { i, title ->
            val chip = Ui.label(this, getString(title), 14f, bold = true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setOnClickListener {
                    period = i
                    visibleSites = INITIAL_SITES
                    renderUsage()
                }
            }
            chips.add(chip)
            chipRow.addView(chip, Ui.weight().apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        content.addView(chipRow, Ui.fill(this, top = 8))
        usageChart = UsageChart(this)
        content.addView(usageChart, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(170)).apply { topMargin = dp(12) })
        usageTotal = Ui.label(this, "", 13f, Ui.TEXT_DIM)
        content.addView(usageTotal, Ui.fill(this))
        content.addView(Ui.label(this, getString(R.string.sites_title), 14f, bold = true), Ui.fill(this))
        sitesBox = Ui.card(this)
        content.addView(sitesBox, Ui.fill(this, top = 8))
        moreButton = Ui.label(this, "", 14f, bold = true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = Ui.shape(this@MainActivity, Ui.ACCENT, 18)
            setOnClickListener {
                visibleSites = if (visibleSites >= totalSites) INITIAL_SITES else visibleSites + SITES_STEP
                renderUsage()
            }
        }
        content.addView(moreButton, Ui.fill(this))
    }

    private fun addSettings(content: LinearLayout) {
        section(content, R.string.settings_title)
        val box = Ui.card(this)
        option(box, R.string.speed_based, R.string.speed_based_help, settings.speedBased) { settings.speedBased = it }
        option(box, R.string.network_dns, R.string.network_dns_help, settings.useNetworkDns) { settings.useNetworkDns = it }
        option(box, R.string.ipv6_everywhere, R.string.ipv6_everywhere_help, settings.ipv6OnlyIfEverywhere) {
            settings.ipv6OnlyIfEverywhere = it
        }
        option(box, R.string.auto_pause, R.string.auto_pause_help, settings.autoPause) { settings.autoPause = it }
        option(box, R.string.start_on_boot, R.string.start_on_boot_help, settings.startOnBoot) { settings.startOnBoot = it }
        box.addView(Ui.label(this, getString(R.string.cap_title), 15f), Ui.fill(this))
        box.addView(Ui.label(this, getString(R.string.cap_help), 12f, Ui.TEXT_DIM))
        capButton = Ui.label(this, "", 14f, bold = true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = Ui.shape(this@MainActivity, Ui.BORDER, 12)
            setOnClickListener { chooseCap() }
        }
        box.addView(capButton, Ui.fill(this, top = 8))
        showCap()
        content.addView(box, Ui.fill(this, top = 8))
    }

    private fun option(box: LinearLayout, title: Int, help: Int, checked: Boolean, save: (Boolean) -> Unit) {
        val toggle = Switch(this).apply {
            text = getString(title)
            textSize = 15f
            setTextColor(Ui.TEXT)
            minHeight = dp(48)
            isChecked = checked
            setOnCheckedChangeListener { _, value -> save(value) }
        }
        box.addView(toggle, Ui.fill(this, top = 4))
        box.addView(Ui.label(this, getString(help), 12f, Ui.TEXT_DIM))
    }

    private fun addNotes(content: LinearLayout) {
        section(content, R.string.notes_title)
        content.addView(Ui.label(this, getString(R.string.notes), 13f, Ui.TEXT_DIM).apply { setLineSpacing(0f, 1.2f) }, Ui.fill(this, top = 8))
    }

    private fun capText(megabytes: Int) =
        if (megabytes == 0) getString(R.string.cap_none) else Ui.size(this, megabytes * 1_000_000L)

    private fun showCap() {
        capButton.text = capText(settings.mobileCapMb)
    }

    private fun chooseCap() {
        AlertDialog.Builder(this)
            .setTitle(R.string.cap_title)
            .setSingleChoiceItems(CAPS.map(::capText).toTypedArray(), CAPS.indexOf(settings.mobileCapMb)) { dialog, which ->
                settings.mobileCapMb = CAPS[which]
                showCap()
                dialog.dismiss()
            }
            .show()
    }

    private fun toggle() {
        if (BalancerState.phase != BalancerState.Phase.OFF) {
            BalancerVpnService.stop(this)
            return
        }
        val permission = VpnService.prepare(this)
        if (permission != null) startActivityForResult(permission, REQUEST_VPN) else BalancerVpnService.start(this)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN && resultCode == RESULT_OK) BalancerVpnService.start(this)
    }

    private fun render() {
        val phase = BalancerState.phase
        val networks = BalancerState.networks
        val running = phase != BalancerState.Phase.OFF
        val total = networks.sumOf { it.down + it.up }

        if (phase != shownPhase) {
            shownPhase = phase
            showPower(phase)
        }
        status.text = when (phase) {
            BalancerState.Phase.OFF -> getString(R.string.status_stopped)
            BalancerState.Phase.STARTING -> getString(R.string.status_waiting)
            BalancerState.Phase.PAUSED -> getString(R.string.status_paused)
            BalancerState.Phase.ON -> runningText(networks.count { it.health == Health.ONLINE && settings.isEnabled(it.kind) })
        }
        totalValue.text = Ui.speed(this, total)
        for ((kind, card) in cards) {
            val network = networks.firstOrNull { it.kind == kind }
            // Wired and Bluetooth networks are rare, so their cards appear only when present.
            val always = kind == LinkKind.WIFI || kind == LinkKind.CELLULAR
            card.view.visibility = if (always || network != null) View.VISIBLE else View.GONE
            val share = if (network == null || total <= 0) 0f else (network.down + network.up).toFloat() / total
            card.show(network, share, running)
        }
        liveChart.setData(BalancerState.history)
        // Usage changes slowly and rebuilding the list every second would make it flicker.
        if (ticks++ % USAGE_REFRESH_TICKS == 0) renderUsage()
    }

    private fun runningText(count: Int) =
        if (count == 0) getString(R.string.status_waiting) else resources.getQuantityString(R.plurals.status_running, count, count)

    private fun showPower(phase: BalancerState.Phase) {
        val (text, color) = when (phase) {
            BalancerState.Phase.OFF -> R.string.start to Ui.ACCENT
            BalancerState.Phase.PAUSED -> R.string.stop to Ui.WARNING
            else -> R.string.stop to Ui.SUCCESS
        }
        power.setText(text)
        power.setTextColor(if (phase == BalancerState.Phase.PAUSED) Color.BLACK else Ui.TEXT)
        power.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(dp(8), Color.argb(0x55, Color.red(color), Color.green(color), Color.blue(color)))
        }
    }

    private fun renderUsage() {
        val days = PERIODS[period]
        val summary = UsageStore.summary(days)
        chips.forEachIndexed { i, chip ->
            chip.background = Ui.shape(this, if (i == period) Ui.ACCENT else Ui.CARD, 18)
            chip.isSelected = i == period
        }
        usageTotal.text = usageText(summary.totals)
        val today = LocalDate.now()
        val first = today.minusDays(days - 1L)
        val labels = if (days == 1) {
            listOf("00:00", "24:00")
        } else {
            listOf("${first.monthValue}/${first.dayOfMonth}", "${today.monthValue}/${today.dayOfMonth}")
        }
        usageChart.setData(UsageStore.series(days), labels)

        sitesBox.removeAllViews()
        totalSites = summary.sites.size
        moreButton.visibility = if (totalSites > INITIAL_SITES) View.VISIBLE else View.GONE
        moreButton.setText(if (visibleSites >= totalSites) R.string.collapse else R.string.details)
        if (summary.sites.isEmpty()) {
            sitesBox.addView(Ui.label(this, getString(R.string.no_usage), 13f, Ui.TEXT_DIM))
            return
        }
        val max = summary.sites.first().second.coerceAtLeast(1L).toFloat()
        for ((name, bytes) in summary.sites.take(visibleSites)) sitesBox.addView(siteRow(name, bytes, bytes / max), Ui.fill(this, top = 6))
    }

    /** Total and per-network usage; the coloured dots are the legend of the chart above. */
    private fun usageText(totals: Map<LinkKind, Long>): CharSequence {
        val text = SpannableStringBuilder(getString(R.string.usage_total, Ui.size(this, totals.values.sum())))
        for ((kind, bytes) in totals) {
            text.append('\n')
            val start = text.length
            text.append("● ")
            text.setSpan(ForegroundColorSpan(kind.color), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.append(getString(R.string.usage_part, getString(kind.label), Ui.size(this, bytes)))
        }
        return text
    }

    private fun siteRow(name: String, bytes: Long, share: Float): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val line = LinearLayout(this)
        line.addView(Ui.label(this, name, 14f), Ui.weight())
        line.addView(Ui.label(this, Ui.size(this, bytes), 14f, LinkKind.WIFI.color, bold = true))
        row.addView(line)
        val track = FrameLayout(this).apply { background = Ui.shape(this@MainActivity, Ui.BORDER, 3) }
        val fill = View(this).apply { background = Ui.shape(this@MainActivity, Ui.ACCENT, 3) }
        track.addView(fill, FrameLayout.LayoutParams(0, dp(4)))
        track.post { fill.layoutParams = fill.layoutParams.apply { width = (track.width * share).toInt() } }
        row.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)).apply { topMargin = dp(4) })
        return row
    }

    companion object {
        private const val REQUEST_VPN = 1
        private const val REQUEST_NOTIFICATIONS = 2
        private const val INITIAL_SITES = 10
        private const val SITES_STEP = 10
        private const val USAGE_REFRESH_TICKS = 5
        private val PERIODS = intArrayOf(1, 7, 30)
        private val CAPS = intArrayOf(0, 100, 500, 1000, 2000, 5000)
    }
}
