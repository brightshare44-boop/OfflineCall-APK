package com.offlinecall.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class UiHelper(private val ctx: Context) {

    fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    fun bg(hex: String, radiusDp: Int, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(hex))
            if (strokeHex != null) {
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
        }
    }

    fun txt(t: String, sp: Float, hex: String = "#FFFFFF", bold: Boolean = false): TextView {
        return TextView(ctx).apply {
            text = t
            textSize = sp
            setTextColor(Color.parseColor(hex))
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
    }

    fun btn(
        label: String,
        hex: String,
        radiusDp: Int = 12,
        sp: Float = 13f,
        onClick: () -> Unit
    ): Button {
        return Button(ctx).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = sp
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            typeface = Typeface.DEFAULT_BOLD
            background = bg(hex, radiusDp)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setOnClickListener { onClick() }
        }
    }

    fun input(hintText: String): EditText {
        return EditText(ctx).apply {
            hint = hintText
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 14f
            isSingleLine = true
            background = bg("#0F172A", 10, "#334155")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
    }

    fun emptyCard(msg: String): TextView {
        return txt(msg, 14f, "#94A3B8").apply {
            background = bg("#1E293B", 14, "#334155")
            setPadding(dp(16), dp(18), dp(16), dp(18))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
    }

    fun deviceCard(
        name: String,
        sub: String,
        primaryLabel: String = "কল",
        primaryHex: String = "#22C55E",
        onChat: (() -> Unit)? = null,
        onPrimary: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg("#1E293B", 14, "#334155")
            setPadding(dp(14), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        val info = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        info.addView(txt(name, 15f, "#FFFFFF", true))
        info.addView(txt(sub, 12f, "#94A3B8"))
        row.addView(info)

        if (onChat != null) {
            row.addView(btn("চ্যাট", "#334155", 10, 12f, onChat).apply {
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) }
            })
        }
        row.addView(btn(primaryLabel, primaryHex, 10, 12f, onPrimary))
        return row
    }

    fun chatBubble(msg: ChatMsg): LinearLayout {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (msg.incoming) Gravity.START else Gravity.END
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        val bubble = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = bg(if (msg.incoming) "#1E293B" else "#0284C7", 14)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(-2, -2)
        }
        val header = if (msg.incoming) {
            msg.peerName + " • " + msg.mode
        } else {
            "আপনি → " + msg.peerName + " • " + msg.mode
        }
        bubble.addView(txt(header, 11f, if (msg.incoming) "#38BDF8" else "#E0F2FE", true))
        bubble.addView(txt(msg.text, 14f, "#FFFFFF").apply {
            setPadding(0, dp(3), 0, dp(3))
        })
        bubble.addView(txt(AppStore.formatTime(msg.time), 10f, if (msg.incoming) "#94A3B8" else "#BAE6FD"))
        wrap.addView(bubble)
        return wrap
    }

    fun logCard(entry: CallLogEntry, onRecall: (() -> Unit)?): LinearLayout {
        val colorHex = when (entry.type) {
            "মিসড কল" -> "#F87171"
            "উত্তর নেই" -> "#FBBF24"
            "আউটগোয়িং" -> "#38BDF8"
            else -> "#4ADE80"
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg("#1E293B", 14, "#334155")
            setPadding(dp(14), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        col.addView(txt(entry.peerName, 15f, "#FFFFFF", true))
        val durText = if (entry.durationSec > 0) " • " + AppStore.formatDuration(entry.durationSec) else ""
        col.addView(txt(entry.type + " (" + entry.mode + ")" + durText, 12f, colorHex, true))
        col.addView(txt(AppStore.formatTime(entry.time), 11f, "#94A3B8"))
        row.addView(col)

        if (onRecall != null) {
            row.addView(btn("কল", "#22C55E", 10, 12f, onRecall))
        }
        return row
    }
}
// END_OF_FILE
