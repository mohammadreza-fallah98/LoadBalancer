package com.loadbalancer.app

import android.app.AlertDialog
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import com.loadbalancer.app.engine.Health
import com.loadbalancer.app.engine.LinkKind

/** One network on the screen: its state, live speed, share of the traffic and its two controls. */
class NetworkCard(private val context: Context, private val kind: LinkKind, private val settings: Settings) {
    val view = Ui.card(context)
    private val state = Ui.label(context, "", 12f, Ui.TEXT_DIM)
    private val down = Ui.label(context, "", 18f, kind.color, bold = true)
    private val up = Ui.label(context, "", 18f, bold = true)
    private val connections = Ui.label(context, "", 12f, Ui.TEXT_DIM)
    private val track = FrameLayout(context).apply { background = Ui.shape(context, Ui.BORDER, 4) }
    private val bar = View(context).apply { background = Ui.shape(context, kind.color, 4) }
    private val limit = Ui.label(context, "", 13f, Ui.TEXT)

    init {
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val dot = View(context).apply { background = Ui.shape(context, kind.color, 6) }
        header.addView(dot, LinearLayout.LayoutParams(Ui.dp(context, 12), Ui.dp(context, 12)).apply { marginEnd = Ui.dp(context, 10) })
        header.addView(Ui.label(context, context.getString(kind.label), 17f, bold = true), Ui.weight())
        header.addView(state)
        view.addView(header)

        val speeds = LinearLayout(context)
        speeds.addView(down, Ui.weight())
        speeds.addView(up, Ui.weight())
        view.addView(speeds, Ui.fill(context))

        track.addView(bar, FrameLayout.LayoutParams(0, Ui.dp(context, 6)))
        view.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(context, 6)).apply { topMargin = Ui.dp(context, 8) })
        view.addView(connections, Ui.fill(context, top = 8))

        val controls = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val use = Switch(context).apply {
            text = context.getString(R.string.use_network)
            textSize = 13f
            setTextColor(Ui.TEXT)
            isChecked = settings.isEnabled(kind)
            minHeight = Ui.dp(context, 48)
            setOnCheckedChangeListener { _, checked -> settings.setEnabled(kind, checked) }
        }
        controls.addView(use, Ui.weight().apply { marginEnd = Ui.dp(context, 12) })
        limit.apply {
            gravity = Gravity.CENTER
            minHeight = Ui.dp(context, 48)
            setPadding(Ui.dp(context, 14), 0, Ui.dp(context, 14), 0)
            background = Ui.shape(context, Ui.BORDER, 12)
            setOnClickListener { chooseLimit() }
        }
        controls.addView(limit)
        view.addView(controls, Ui.fill(context, top = 8))
        showLimit()
    }

    /** [status] is null when this kind of network is not connected (or the balancer is off). */
    fun show(status: BalancerState.NetworkStatus?, share: Float, running: Boolean) {
        val enabled = settings.isEnabled(kind)
        val (text, color) = when {
            !enabled -> R.string.state_disabled to Ui.TEXT_DIM
            !running -> R.string.state_idle to Ui.TEXT_DIM
            status == null -> R.string.network_missing to Ui.TEXT_DIM
            status.capped -> R.string.state_capped to Ui.WARNING
            status.health == Health.ONLINE -> R.string.state_online to Ui.SUCCESS
            status.health == Health.CHECKING -> R.string.state_checking to Ui.TEXT_DIM
            else -> R.string.state_offline to Ui.WARNING
        }
        state.setText(text)
        state.setTextColor(color)
        down.text = context.getString(R.string.down_value, Ui.speed(context, status?.down ?: 0))
        up.text = context.getString(R.string.up_value, Ui.speed(context, status?.up ?: 0))
        val label = if (status?.ipv6 == true) R.string.connections_ipv6 else R.string.connections
        connections.text = context.getString(label, status?.connections ?: 0)
        bar.layoutParams = bar.layoutParams.apply { width = (track.width * share).toInt() }
        view.alpha = if (enabled && (!running || status != null)) 1f else 0.6f
    }

    private fun showLimit() {
        val mbps = settings.limitMbps(kind)
        limit.text = if (mbps == 0) context.getString(R.string.limit_none) else context.getString(R.string.limit_value, mbps)
    }

    private fun chooseLimit() {
        val names = LIMITS.map {
            if (it == 0) context.getString(R.string.limit_none) else context.getString(R.string.limit_value, it)
        }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.limit_title, context.getString(kind.label)))
            .setSingleChoiceItems(names, LIMITS.indexOf(settings.limitMbps(kind))) { dialog, which ->
                settings.setLimitMbps(kind, LIMITS[which])
                showLimit()
                dialog.dismiss()
            }
            .show()
    }

    private companion object {
        val LIMITS = intArrayOf(0, 1, 2, 5, 10, 20, 50, 100)
    }
}
