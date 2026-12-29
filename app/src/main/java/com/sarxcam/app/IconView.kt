package com.sarxcam.app

import android.content.Context
import android.graphics.*
import android.view.View

/** Small line icons drawn in code, in the style of a stock camera app. */
class IconView(ctx: Context, val kind: Kind) : View(ctx) {
    enum class Kind { FLASH, GUIDES, MENU, FLIP }

    /** 0 = off, 1 = auto, 2 = on (flash only). */
    var state = 0
        set(v) { field = v; invalidate() }
    private val dp = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.WHITE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        strokeWidth = 2f * dp
    }

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height) * 0.5f
        val cx = width / 2f; val cy = height / 2f
        when (kind) {
            Kind.MENU -> for (i in -1..1) c.drawLine(cx - s * 0.6f, cy + i * s * 0.4f, cx + s * 0.6f, cy + i * s * 0.4f, p)
            Kind.GUIDES -> {
                val r = s * 0.32f
                c.drawCircle(cx, cy - r * 0.9f, r, p)
                c.drawCircle(cx - r * 0.95f, cy + r * 0.7f, r, p)
                c.drawCircle(cx + r * 0.95f, cy + r * 0.7f, r, p)
            }
            Kind.FLASH -> {
                val path = Path().apply {
                    moveTo(cx + s * 0.1f, cy - s * 0.7f); lineTo(cx - s * 0.35f, cy + s * 0.1f)
                    lineTo(cx + s * 0.05f, cy + s * 0.1f); lineTo(cx - s * 0.15f, cy + s * 0.7f)
                }
                p.color = if (state == 2) Color.rgb(255, 214, 0) else Color.WHITE
                c.drawPath(path, p)
                if (state == 0) c.drawLine(cx - s * 0.6f, cy - s * 0.6f, cx + s * 0.6f, cy + s * 0.6f, p)
                if (state == 1) {
                    val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 11 * dp; typeface = Typeface.DEFAULT_BOLD }
                    c.drawText("A", cx + s * 0.35f, cy - s * 0.2f, t)
                }
                p.color = Color.WHITE
            }
            Kind.FLIP -> {
                val r = s * 0.55f
                val oval = RectF(cx - r, cy - r, cx + r, cy + r)
                c.drawArc(oval, 200f, 130f, false, p)
                c.drawArc(oval, 20f, 130f, false, p)
                val a = Path().apply { moveTo(cx + r * 0.5f, cy - r * 1.1f); lineTo(cx + r * 0.95f, cy - r * 0.75f); lineTo(cx + r * 0.35f, cy - r * 0.55f) }
                val b = Path().apply { moveTo(cx - r * 0.5f, cy + r * 1.1f); lineTo(cx - r * 0.95f, cy + r * 0.75f); lineTo(cx - r * 0.35f, cy + r * 0.55f) }
                c.drawPath(a, p); c.drawPath(b, p)
            }
        }
    }
}
