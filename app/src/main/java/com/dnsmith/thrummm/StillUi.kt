// SPDX-License-Identifier: GPL-3.0-or-later
package com.dnsmith.thrummm

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal object Tone {
    val ink = rgb("#232039")
    val secondary = rgb("#625C73")
    val violet = rgb("#51408B")
    val background = rgb("#F8F7FC")
    val white = Color.WHITE
    val line = rgb("#E8E4F0")
    val lavender = rgb("#EAE3FA")
    val mint = rgb("#DFF2EA")
    val pink = rgb("#F8E4ED")
    val peach = rgb("#FAE8D8")
    val blue = rgb("#DFEAFB")
    val green = rgb("#28684F")
    val rose = rgb("#993E64")
    val brown = rgb("#86502F")
    val navy = rgb("#3A5686")
    fun rgb(hex: String) = Color.parseColor(hex)
}

internal fun Effect.colors(): Pair<Int, Int> = when (this) {
    Effect.DISMISS -> Tone.pink to Tone.rose
    Effect.COOLDOWN -> Tone.lavender to Tone.violet
    Effect.SNOOZE -> Tone.peach to Tone.brown
    Effect.BATCH -> Tone.blue to Tone.navy
    Effect.REMIND -> Tone.mint to Tone.green
    Effect.VIBRATE -> Tone.lavender to Tone.violet
    Effect.KEEP -> Tone.mint to Tone.green
    Effect.TASK -> Tone.blue to Tone.navy
}

internal class StillUi(private val activity: Activity) {
    private val regular = activity.resources.getFont(R.font.inter_regular)
    private val semibold = activity.resources.getFont(R.font.inter_semibold)

    fun dp(value: Int) = (value * activity.resources.displayMetrics.density).roundToInt()

    fun text(value: String, size: Int, color: Int = Tone.ink, bold: Boolean = false) = TextView(activity).apply {
        text = value
        textSize = size.toFloat()
        typeface = if (bold) semibold else regular
        setTextColor(color)
        includeFontPadding = false
        setLineSpacing(dp(3).toFloat(), 1f)
    }

    fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun padding(view: View, horizontal: Int, vertical: Int) =
        view.setPadding(dp(horizontal), dp(vertical), dp(horizontal), dp(vertical))

    fun shape(fill: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    fun panel(fill: Int = Tone.white, radius: Int = 22) = column().apply {
        background = shape(fill, radius, if (fill == Tone.white) Tone.line else null)
    }

    fun ripple(view: View, radius: Int, click: () -> Unit) {
        view.foreground = RippleDrawable(
            ColorStateList.valueOf(0x2051408B), null, shape(Color.WHITE, radius),
        )
        view.isFocusable = true
        view.setOnClickListener { click() }
    }

    fun button(label: String, icon: String? = null, primary: Boolean = false, click: () -> Unit) = row().apply {
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        padding(this, 17, 10)
        background = shape(if (primary) Tone.violet else Tone.lavender, 16)
        val color = if (primary) Tone.white else Tone.violet
        if (icon != null) {
            addView(glyph(icon, color), LinearLayout.LayoutParams(dp(19), dp(19)))
            gap(8)
        }
        addView(text(label, 14, color, true))
        ripple(this, 16, click)
        contentDescription = label
    }

    fun iconButton(name: String, label: String, click: () -> Unit) = row().apply {
        gravity = Gravity.CENTER
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        addView(glyph(name, Tone.ink), LinearLayout.LayoutParams(dp(22), dp(22)))
        contentDescription = label
        ripple(this, 14, click)
    }

    fun glyph(name: String, tint: Int) = Glyph(activity, name, tint).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun tile(name: String, fill: Int, tint: Int, size: Int = 44) = row().apply {
        gravity = Gravity.CENTER
        background = shape(fill, if (size > 45) 16 else 13)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        addView(glyph(name, tint), LinearLayout.LayoutParams(dp(size / 2), dp(size / 2)))
    }

    fun LinearLayout.gap(value: Int) = addView(View(activity), if (orientation == LinearLayout.VERTICAL) {
        LinearLayout.LayoutParams(1, dp(value))
    } else LinearLayout.LayoutParams(dp(value), 1))

    fun LinearLayout.weight(view: View) = addView(view, LinearLayout.LayoutParams(0, -2, 1f))

    fun divider() = View(activity).apply {
        setBackgroundColor(Tone.line)
        layoutParams = LinearLayout.LayoutParams(-1, dp(1))
    }
}

internal class Glyph(context: android.content.Context, private val name: String, private val tint: Int) : View(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.STROKE
        strokeWidth = 1.75f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = minOf(width, height) / 24f
        canvas.save()
        canvas.translate((width - 24 * scale) / 2, (height - 24 * scale) / 2)
        canvas.scale(scale, scale)
        fun line(vararg points: Float) {
            val path = Path()
            path.moveTo(points[0], points[1])
            for (i in 2 until points.size step 2) path.lineTo(points[i], points[i + 1])
            canvas.drawPath(path, ink)
        }
        fun circle(x: Float, y: Float, r: Float) = canvas.drawCircle(x, y, r, ink)
        when (name) {
            "plus" -> { line(12f, 5f, 12f, 19f); line(5f, 12f, 19f, 12f) }
            "close" -> { line(6f, 6f, 18f, 18f); line(18f, 6f, 6f, 18f) }
            "back" -> { line(13f, 5f, 6f, 12f, 13f, 19f); line(6f, 12f, 20f, 12f) }
            "next" -> line(9f, 5f, 16f, 12f, 9f, 19f)
            "check" -> line(4f, 12f, 9f, 17f, 20f, 6f)
            "wave" -> line(2f, 12f, 6f, 12f, 9f, 5f, 14f, 19f, 17f, 12f, 22f, 12f)
            "clock", "history" -> {
                if (name == "clock") circle(12f, 12f, 8.6f)
                else {
                    canvas.drawArc(RectF(3f, 3f, 21f, 21f), 213f, 300f, false, ink)
                    line(3f, 5f, 3f, 11f, 9f, 11f)
                }
                line(12f, 7f, 12f, 12f, 16f, 14f)
            }
            "stack" -> {
                line(3f, 8f, 12f, 3f, 21f, 8f, 12f, 13f, 3f, 8f)
                line(3f, 12f, 12f, 17f, 21f, 12f)
                line(3f, 16f, 12f, 21f, 21f, 16f)
            }
            "bell" -> {
                val bell = Path().apply {
                    moveTo(5f, 17f)
                    lineTo(7f, 14f)
                    lineTo(7f, 9f)
                    cubicTo(7f, 2f, 17f, 2f, 17f, 9f)
                    lineTo(17f, 14f)
                    lineTo(19f, 17f)
                    close()
                }
                canvas.drawPath(bell, ink)
                canvas.drawArc(RectF(10f, 17f, 14f, 21f), 18f, 144f, false, ink)
            }
            "vibrate" -> {
                canvas.drawRoundRect(8f, 4f, 16f, 20f, 2f, 2f, ink)
                line(5f, 7f, 3f, 10f, 5f, 13f, 3f, 16f)
                line(21f, 7f, 19f, 10f, 21f, 13f, 19f, 16f)
            }
            "rules", "settings" -> {
                val first = if (name == "rules") 8f else 15f
                val second = 24f - first
                line(3f, 7f, first - 2f, 7f)
                line(first + 2f, 7f, 21f, 7f)
                circle(first, 7f, 2f)
                line(3f, 17f, second - 2f, 17f)
                line(second + 2f, 17f, 21f, 17f)
                circle(second, 17f, 2f)
                if (name == "settings") line(9f, 12f, 15f, 12f)
            }
            "apps" -> {
                for (x in listOf(4f, 13f)) for (y in listOf(4f, 13f)) {
                    canvas.drawRoundRect(x, y, x + 7, y + 7, 1.5f, 1.5f, ink)
                }
            }
            "text" -> {
                line(4f, 5f, 20f, 5f)
                line(12f, 5f, 12f, 19f)
                line(8f, 19f, 16f, 19f)
            }
            "search" -> { circle(10f, 10f, 6f); line(15f, 15f, 20f, 20f) }
            "calendar" -> {
                canvas.drawRoundRect(RectF(4f, 5f, 20f, 20f), 2.5f, 2.5f, ink)
                line(4f, 10f, 20f, 10f)
                line(8f, 3f, 8f, 7f)
                line(16f, 3f, 16f, 7f)
            }
            "spark" -> {
                line(12f, 3f, 14f, 10f, 21f, 12f, 14f, 14f, 12f, 21f, 10f, 14f, 3f, 12f, 10f, 10f, 12f, 3f)
                line(19f, 3f, 19f, 7f)
                line(17f, 5f, 21f, 5f)
            }
            "more" -> {
                ink.style = Paint.Style.FILL
                for (x in listOf(5f, 12f, 19f)) circle(x, 12f, 1.4f)
                ink.style = Paint.Style.STROKE
            }
        }
        canvas.restore()
    }
}

internal class BellArtwork(context: android.content.Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bell = Path().apply {
        moveTo(43f, 78f)
        lineTo(50f, 66f)
        lineTo(50f, 54f)
        cubicTo(50f, 28f, 88f, 28f, 88f, 54f)
        lineTo(88f, 66f)
        lineTo(95f, 78f)
        close()
    }

    override fun onDraw(canvas: Canvas) {
        val scale = minOf(width, height) / 132f
        canvas.save()
        canvas.translate((width - 132 * scale) / 2, (height - 132 * scale) / 2)
        canvas.scale(scale, scale)
        paint.style = Paint.Style.FILL
        paint.color = Tone.rgb("#DDD0FA")
        canvas.drawCircle(74f, 65f, 49f, paint)
        paint.color = Tone.rgb("#F5EEFF")
        canvas.drawCircle(67f, 62f, 37f, paint)
        paint.color = Tone.rgb("#C3AFE8")
        canvas.drawCircle(111f, 92f, 3f, paint)
        canvas.drawCircle(31f, 45f, 3f, paint)
        canvas.rotate(-14f, 69f, 63f)
        paint.color = Tone.rgb("#A58BD7")
        canvas.drawPath(bell, paint)
        paint.color = Tone.violet
        canvas.drawCircle(69f, 84f, 5f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = 2.4f
        canvas.drawPath(bell, paint)
        canvas.drawLine(104f, 39f, 104f, 51f, paint)
        canvas.drawLine(98f, 45f, 110f, 45f, paint)
        canvas.restore()
    }
}
