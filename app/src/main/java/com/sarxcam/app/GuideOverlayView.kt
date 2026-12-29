package com.sarxcam.app

import android.content.Context
import android.graphics.*
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Transparent layer above the camera preview. It has exactly the preview's bounds, draws every selected guide in
 * normalised coordinates, and never touches the camera pipeline, so nothing here is burned into photos or video.
 */
class GuideOverlayView(ctx: Context) : View(ctx) {
    var activeIds: Set<String> = emptySet()
    var guidesVisible = true
    var flipH = false
    var flipV = false
    var lineColor = Color.WHITE
    var opacity = 80
    var crop = CropGuide.NONE
    /** Show the drag handles for perspective guides (live preview only, not in the menu thumbnails). */
    var showHandles = false
    /** Vanishing points, normalised: x1,y1, x2,y2, x3,y3. */
    val vp = floatArrayOf(0.15f, 0.42f, 0.85f, 0.42f, 0.5f, 0.08f)
    /** Menu thumbnails of sensor guides: draws that guide's static picture instead of the live overlay. */
    var thumbOnly: GuideDef? = null

    private var focus: PointF? = null
    private val dp = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dim = Paint().apply { color = 0xB3000000.toInt() }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.rgb(255, 214, 0); strokeWidth = 2.5f * dp
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * dp; color = Color.WHITE }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0x66000000 }
    private val handleText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 10 * dp; textAlign = Paint.Align.CENTER }

    fun showFocus(x: Float, y: Float) {
        focus = PointF(x, y); invalidate()
        postDelayed({ focus = null; invalidate() }, 1200)
    }

    /** Which vanishing points the current selection uses (0, 1, 2 = how many handles). */
    private fun handleCount(): Int {
        var n = 0
        for (id in activeIds) {
            val d = Catalog.byId[id] ?: continue
            if (!d.perspective) continue
            n = max(n, when (id) { "twoPoint" -> 2; "threePoint" -> 3; else -> 1 })
        }
        return n
    }

    fun hitVp(px: Float, py: Float): Int {
        if (!showHandles || !guidesVisible) return -1
        val n = handleCount(); var best = -1; var bd = 44 * dp
        for (i in 0 until n) {
            val d = hypot(px - vp[i * 2] * width, py - vp[i * 2 + 1] * height)
            if (d < bd) { bd = d; best = i }
        }
        return best
    }

    /** Drag a vanishing point. The first two share one horizon, so moving either one moves the horizon. */
    fun moveVp(i: Int, px: Float, py: Float) {
        val nx = (px / width).coerceIn(0.02f, 0.98f); val ny = (py / height).coerceIn(0.02f, 0.98f)
        vp[i * 2] = nx
        if (i == 0 || i == 1) { vp[1] = ny; vp[3] = ny } else vp[i * 2 + 1] = ny
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w == 0f || h == 0f) return
        if (guidesVisible) {
            if (crop != CropGuide.NONE) {
                val r = cropRect(w, h)
                c.drawRect(0f, 0f, w, r.top, dim); c.drawRect(0f, r.bottom, w, h, dim)
                c.drawRect(0f, r.top, r.left, r.bottom, dim); c.drawRect(r.right, r.top, w, r.bottom, dim)
                line.strokeWidth = 1.5f * dp; line.color = Color.WHITE; line.alpha = 200; line.pathEffect = null
                c.drawRect(r, line)
            }
            line.strokeWidth = 1.4f * dp
            line.color = lineColor
            line.alpha = (opacity * 255 / 100).coerceIn(10, 255)
            line.pathEffect = null
            fill.color = lineColor; fill.alpha = line.alpha

            val ctx = GuideCtx(c, w, h, line, fill, dp, vp)
            for (id in activeIds) {
                val d = Catalog.byId[id] ?: continue
                if (d.sensor) continue
                line.pathEffect = null
                if (d.flippable && (flipH || flipV)) {
                    c.save(); c.scale(if (flipH) -1f else 1f, if (flipV) -1f else 1f, w / 2, h / 2); d.draw(ctx); c.restore()
                } else d.draw(ctx)
            }
            line.pathEffect = null
            thumbOnly?.thumb?.invoke(ctx)

            val n = handleCount()
            if (showHandles && n > 0) for (i in 0 until n) {
                val hx = vp[i * 2] * w; val hy = vp[i * 2 + 1] * h
                c.drawCircle(hx, hy, 16 * dp, handleFill); c.drawCircle(hx, hy, 16 * dp, handlePaint)
                c.drawText("VP${i + 1}", hx, hy + 3.5f * dp, handleText)
            }
        }
        focus?.let { c.drawCircle(it.x, it.y, 34 * dp, focusPaint) }
    }

    fun cropRect(w: Float, h: Float): RectF {
        val ar = crop.w / crop.h
        var cw = w; var ch = w / ar
        if (ch > h) { ch = h; cw = h * ar }
        val l = (w - cw) / 2; val t = (h - ch) / 2
        return RectF(l, t, l + cw, t + ch)
    }
}

/** Sensor-driven guides: horizontal level, vertical level and artificial horizon, drawn in the middle of the preview. */
class LevelView(ctx: Context) : View(ctx) {
    var rollDeg = 0f
    var pitchDeg = 0f
    var showHorizontal = false
    var showVertical = false
    var showHorizon = false

    fun update(roll: Float, pitch: Float) {
        rollDeg = roll; pitchDeg = pitch
        if (showHorizontal || showVertical || showHorizon) invalidate()
    }

    private val dp = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val f = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val green = Color.rgb(80, 255, 120)
    private val yellow = Color.rgb(255, 214, 0)

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        if (showHorizon) {
            val ok = abs(rollDeg) < 1f && abs(pitchDeg) < 1.5f
            val off = (pitchDeg * 6f * dp).coerceIn(-height / 2.2f, height / 2.2f)
            c.save(); c.rotate(-rollDeg, cx, cy)
            f.color = 0x2E000000; c.drawRect(-width.toFloat(), cy + off, width * 2f, height * 2f, f)
            p.strokeWidth = 2.5f * dp; p.color = if (ok) green else yellow
            c.drawLine(-width.toFloat(), cy + off, width * 2f, cy + off, p)
            c.restore()
            f.color = p.color; c.drawCircle(cx, cy, 3 * dp, f)
        }
        if (showHorizontal && abs(rollDeg) <= 45f) {
            p.strokeWidth = 2.5f * dp; p.color = if (abs(rollDeg) < 1f) green else yellow
            val half = 70 * dp
            c.drawLine(cx - half - 30 * dp, cy, cx - half - 6 * dp, cy, p); c.drawLine(cx + half + 6 * dp, cy, cx + half + 30 * dp, cy, p)
            c.save(); c.rotate(-rollDeg, cx, cy); c.drawLine(cx - half, cy, cx + half, cy, p); c.restore()
        }
        if (showVertical && abs(pitchDeg) <= 45f) {
            val ok = abs(pitchDeg) < 1.2f
            p.strokeWidth = 2.5f * dp; p.color = if (ok) green else yellow
            val x = width - 26 * dp; val half = height * 0.22f
            c.drawLine(x, cy - half, x, cy + half, p)
            c.drawLine(x - 10 * dp, cy, x + 10 * dp, cy, p)
            f.color = p.color
            c.drawCircle(x, cy + (pitchDeg / 45f * half).coerceIn(-half, half), 7 * dp, f)
        }
    }
}
