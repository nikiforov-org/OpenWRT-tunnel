package org.nikiforov.xtunnel

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Small helpers for the pages, built in code with the platform's widgets
object Ui {
    fun dp(c: Context, v: Float) = (v * c.resources.displayMetrics.density + 0.5f).toInt()

    fun color(c: Context, id: Int) = c.getColor(id)

    fun text(c: Context, s: CharSequence = "", size: Float = 15f, colorId: Int = R.color.text, bold: Boolean = false): TextView =
        TextView(c).apply {
            text = s
            textSize = size
            setTextColor(color(c, colorId))
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    fun rounded(c: Context, colorId: Int, radius: Float = 16f, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(c, radius).toFloat()
            setColor(color(c, colorId))
            if (stroke != 0) setStroke(dp(c, 1f), color(c, stroke))
        }

    // a section of the page: a title and a rounded panel
    fun card(c: Context, title: String, parent: LinearLayout): LinearLayout {
        parent.addView(text(c, title.uppercase(Locale.ROOT), 12f, R.color.text2, true).apply {
            letterSpacing = 0.08f
            setPadding(dp(c, 4f), dp(c, 20f), 0, dp(c, 6f))
        })
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(c, R.color.surface)
            setPadding(dp(c, 16f), dp(c, 10f), dp(c, 16f), dp(c, 10f))
        }
        parent.addView(box, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return box
    }

    fun button(c: Context, label: String, onClick: (View) -> Unit): Button =
        Button(c, null, android.R.attr.borderlessButtonStyle).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTextColor(color(c, R.color.accent))
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 0)
            minHeight = dp(c, 44f)
            minimumHeight = dp(c, 44f)
            setOnClickListener(onClick)
        }

    fun divider(c: Context): View = View(c).apply {
        setBackgroundColor(color(c, R.color.divider))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(c, 1f) / 2 + 1)
    }

    private val day = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)

    fun time(ms: Long): String = if (ms <= 0) "" else day.format(Date(ms))
}
