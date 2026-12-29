package com.sarxcam.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Range
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * Vertical brightness (exposure compensation) slider. It appears beside the focus ring after a tap and fades away
 * when idle. Drag up for brighter, down for darker; tap the sun to reset.
 */
class ExposureSliderView(ctx: Context) : View(ctx) {
    var onIndex: ((Int) -> Unit)? = null
    var onTouched: (() -> Unit)? = null

    private val dp = resources.displayMetrics.density
    private var min = 0
    private var max = 0
    private var step = 1f
    private var index = 0
    private val gold = Color.rgb(255, 214, 0)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val f = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD }

    init { background = Glass.make(ctx, 26f) }

    val supported get() = max > min

    fun configure(range: Range<Int>, evStep: Float, current: Int) {
        min = range.lower; max = range.upper; step = evStep; index = current.coerceIn(min, max); invalidate()
    }

    fun currentIndex() = index

    private fun padTop() = 38 * dp
    private fun padBottom() = 16 * dp

    private fun yFor(i: Int): Float {
        val top = padTop(); val bottom = height - padBottom()
        val frac = if (max == min) 0.5f else (i - min).toFloat() / (max - min)
        return bottom - frac * (bottom - top)
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val top = padTop(); val bottom = height - padBottom()
        // track and centre tick
        p.color = 0x66FFFFFF; p.strokeWidth = 2.5f * dp
        c.drawLine(cx, top, cx, bottom, p)
        val zeroY = yFor(0)
        p.color = 0xCCFFFFFF.toInt(); p.strokeWidth = 2f * dp
        c.drawLine(cx - 9 * dp, zeroY, cx + 9 * dp, zeroY, p)
        // handle: a sun
        val hy = yFor(index)
        val on = index != 0
        p.color = if (on) gold else Color.WHITE; p.strokeWidth = 2f * dp
        f.color = 0x88000000.toInt(); c.drawCircle(cx, hy, 15 * dp, f)
        c.drawCircle(cx, hy, 5 * dp, p)
        for (k in 0 until 8) {
            val a = Math.toRadians(k * 45.0)
            c.drawLine(cx + (Math.cos(a) * 8 * dp).toFloat(), hy + (Math.sin(a) * 8 * dp).toFloat(),
                cx + (Math.cos(a) * 11.5f * dp).toFloat(), hy + (Math.sin(a) * 11.5f * dp).toFloat(), p)
        }
        // value
        t.textSize = 12 * dp; t.color = if (on) gold else Color.WHITE
        val ev = index * step
        c.drawText(if (index == 0) "0 EV" else String.format(java.util.Locale.US, "%+.1f", ev), cx, 20 * dp, t)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!supported) return true
        onTouched?.invoke()
        parent?.requestDisallowInterceptTouchEvent(true)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val top = padTop(); val bottom = height - padBottom()
                val frac = ((bottom - e.y) / (bottom - top)).coerceIn(0f, 1f)
                val i = (min + frac * (max - min)).roundToInt().coerceIn(min, max)
                // a gentle stick at 0 so it is easy to land on "no change"
                val snapped = if (kotlin.math.abs(i) <= 0 && true) 0 else i
                if (snapped != index) { index = snapped; onIndex?.invoke(index); performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); invalidate() }
            }
            MotionEvent.ACTION_UP -> if (e.actionMasked == MotionEvent.ACTION_UP && kotlin.math.abs(e.y - yFor(index)) < 20 * dp && e.eventTime - e.downTime < 180) {
                if (index != 0) { index = 0; onIndex?.invoke(0); invalidate() }
            }
        }
        return true
    }
}
