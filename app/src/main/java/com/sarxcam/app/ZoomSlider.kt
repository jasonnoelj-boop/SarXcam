package com.sarxcam.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.exp

/**
 * Horizontal zoom slider like the stock camera's: a glass ruler on a logarithmic scale (so 1x to 2x gets as much room as 3x to 6x),
 * with marks at the preset levels. Drag or tap anywhere on it; it follows pinch and the preset buttons too.
 */
class ZoomSliderView(ctx: Context) : View(ctx) {
    var onZoom: ((Float) -> Unit)? = null
    var onTouched: (() -> Unit)? = null
    var minZoom = 1f
    var maxZoom = 6f
    /** Levels that get a labelled mark. */
    var marks: List<Float> = listOf(1f, 2f, 3f, 4f, 6f)

    private val dp = resources.displayMetrics.density
    private var zoom = 1f
    private var dragging = false
    private val gold = Color.rgb(255, 214, 0)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val f = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    init { background = Glass.make(ctx, 22f) }

    private fun padX() = 22 * dp
    private fun frac(z: Float) = (ln(z.coerceIn(minZoom, maxZoom) / minZoom) / ln(maxZoom / minZoom)).coerceIn(0f, 1f)
    private fun xFor(z: Float) = padX() + frac(z) * (width - 2 * padX())
    private fun zoomAt(x: Float): Float {
        val fr = ((x - padX()) / (width - 2 * padX())).coerceIn(0f, 1f)
        return (minZoom * exp(fr * ln(maxZoom / minZoom))).coerceIn(minZoom, maxZoom)
    }

    /** Follow the camera (pinch, presets, animation). Ignored while the finger is on the slider. */
    fun setZoom(z: Float) { if (!dragging) { zoom = z; invalidate() } }

    override fun onDraw(c: Canvas) {
        val cy = height * 0.42f
        // ticks: a small tick every 0.25x on the log scale, bigger labelled ones at the presets
        p.strokeWidth = 1.2f * dp; p.color = 0x66FFFFFF
        var z = minZoom
        while (z <= maxZoom + 0.001f) { val x = xFor(z); c.drawLine(x, cy - 4 * dp, x, cy + 4 * dp, p); z += 0.25f }
        t.textSize = 11 * dp
        for (m in marks) {
            if (m < minZoom - 0.001f || m > maxZoom + 0.001f) continue
            val x = xFor(m); val near = abs(zoom - m) < 0.04f * m
            p.strokeWidth = 2f * dp; p.color = if (near) gold else 0xCCFFFFFF.toInt()
            c.drawLine(x, cy - 9 * dp, x, cy + 9 * dp, p)
            t.color = if (near) gold else 0xCCFFFFFF.toInt(); t.typeface = if (near) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
            c.drawText(if (m == 1f) "1x" else if (m < 1f) String.format(java.util.Locale.US, "%.1f", m) else m.toInt().toString(), x, height - 7 * dp, t)
        }
        // handle
        val hx = xFor(zoom)
        f.color = 0xAA000000.toInt(); c.drawCircle(hx, cy, 11 * dp, f)
        p.strokeWidth = 2.2f * dp; p.color = gold; c.drawCircle(hx, cy, 11 * dp, p)
        t.color = gold; t.textSize = 9.5f * dp; t.typeface = android.graphics.Typeface.DEFAULT_BOLD
        c.drawText(if (zoom < 10f) String.format(java.util.Locale.US, "%.1f", zoom) else zoom.toInt().toString(), hx, cy + 3.4f * dp, t)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        onTouched?.invoke()
        parent?.requestDisallowInterceptTouchEvent(true)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                dragging = true
                var z = zoomAt(e.x)
                // gentle magnet to the preset levels, so landing on exactly 1x / 2x / 3x is easy
                for (m in marks) if (abs(z - m) < 0.035f * m) z = m
                zoom = z; onZoom?.invoke(z); invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return true
    }
}
