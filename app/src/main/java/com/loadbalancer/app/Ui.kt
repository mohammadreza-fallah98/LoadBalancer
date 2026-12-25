package com.loadbalancer.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.format.Formatter
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.loadbalancer.app.engine.LinkKind

/** Colours, shapes and small view builders shared by the screen. */
object Ui {
    val BACKGROUND_TOP = Color.parseColor("#141C4F")
    val BACKGROUND_BOTTOM = Color.parseColor("#070B22")
    val CARD = Color.parseColor("#1A2260")
    val BORDER = Color.parseColor("#22FFFFFF")
    val TEXT = Color.WHITE
    val TEXT_DIM = Color.parseColor("#9AA5D6")
    val ACCENT = Color.parseColor("#4C6FFF")
    val SUCCESS = Color.parseColor("#22C55E")
    val WARNING = Color.parseColor("#FBBF24")

    fun dp(context: Context, value: Int) = (value * context.resources.displayMetrics.density).toInt()

    /** A text size for a Paint, following the user's font scale. */
    fun sp(context: Context, value: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, context.resources.displayMetrics)

    fun shape(context: Context, color: Int, radius: Int, border: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(context, radius).toFloat()
        if (border != null) setStroke(dp(context, 1), border)
    }

    fun label(context: Context, text: String, size: Float, color: Int = TEXT, bold: Boolean = false) =
        TextView(context).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    fun card(context: Context) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = shape(context, CARD, 20, BORDER)
        val padding = dp(context, 16)
        setPadding(padding, padding, padding, padding)
    }

    fun fill(context: Context, top: Int = 12) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(context, top) }

    fun weight() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    fun speed(context: Context, bytesPerSecond: Long): String =
        context.getString(R.string.per_second, Formatter.formatFileSize(context, maxOf(0L, bytesPerSecond)))

    fun size(context: Context, bytes: Long): String = Formatter.formatFileSize(context, bytes)
}

val LinkKind.label: Int
    get() = when (this) {
        LinkKind.WIFI -> R.string.wifi
        LinkKind.CELLULAR -> R.string.mobile
        LinkKind.ETHERNET -> R.string.ethernet
        LinkKind.BLUETOOTH -> R.string.bluetooth
    }

val LinkKind.color: Int
    get() = when (this) {
        LinkKind.WIFI -> Color.parseColor("#2EE6D6")
        LinkKind.CELLULAR -> Color.parseColor("#FFB02E")
        LinkKind.ETHERNET -> Color.parseColor("#A78BFA")
        LinkKind.BLUETOOTH -> Color.parseColor("#38BDF8")
    }
