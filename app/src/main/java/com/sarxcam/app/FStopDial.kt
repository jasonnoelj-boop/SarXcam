package com.sarxcam.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

/** Horizontal ruler dial: drag left/right, ticks scroll under a fixed gold marker, and it snaps to the nearest f-stop. */
class FStopDial(ctx: Context) : View(ctx) {
    var onChange: ((Int) -> Unit)? = null
    private val dp = resources.displayMetrics.density
    private val spacing = 64 * dp            // distance between two f-stops
    private val minor = 4                    // sub-ticks per stop (3 minor ticks between stops)
    private var pos = 2f                     // position in stop units (0 .. last index)
    private var lastIdx = -1
    private var anim: ValueAnimator? = null
    private var vt: VelocityTracker? = null
    private var downX = 0f
    private var downPos = 0f

    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = 12 * dp }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = 24 * dp; typeface = Typeface.DEFAULT_BOLD; color = Color.rgb(255, 214, 0)
    }
    init {
        val sh = 4 * resources.displayMetrics.density
        tick.setShadowLayer(sh, 0f, 0f, 0xCC000000.toInt()); label.setShadowLayer(sh, 0f, 0f, 0xCC000000.toInt()); big.setShadowLayer(sh, 0f, 0f, 0xCC000000.toInt())
    }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 214, 0); strokeWidth = 2.5f * dp; strokeCap = Paint.Cap.ROUND; setShadowLayer(4 * dp, 0f, 0f, 0xCC000000.toInt()) }

    fun setIndex(i: Int, notify: Boolean = false) {
        pos = i.toFloat().coerceIn(0f, (F_STOPS.size - 1).toFloat()); lastIdx = i
        invalidate(); if (notify) onChange?.invoke(i)
    }

    private fun update(newPos: Float) {
        pos = newPos.coerceIn(0f, (F_STOPS.size - 1).toFloat())
        val idx = pos.roundToInt()
        if (idx != lastIdx) {
            lastIdx = idx
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onChange?.invoke(idx)
        }
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val top = 40 * dp
        c.drawText(fLabel(F_STOPS[pos.roundToInt().coerceIn(0, F_STOPS.size - 1)]), cx, 28 * dp, big)

        val n = F_STOPS.size - 1
        val totalMinor = n * minor
        for (k in 0..totalMinor) {
            val x = cx + (k / minor.toFloat() - pos) * spacing
            if (x < -spacing || x > width + spacing) continue
            val isMajor = k % minor == 0
            val dist = abs(x - cx) / (width / 2f)
            val a = ((1f - dist * dist) * 255).toInt().coerceIn(0, 255)
            tick.color = Color.WHITE; tick.alpha = if (isMajor) a else (a * 0.55f).toInt()
            tick.strokeWidth = if (isMajor) 2f * dp else 1.3f * dp
            val h = if (isMajor) 16 * dp else 9 * dp
            c.drawLine(x, top, x, top + h, tick)
            if (isMajor) {
                val f = F_STOPS[k / minor]
                label.color = Color.WHITE; label.alpha = a
                c.drawText(if (f == f.toInt().toFloat()) f.toInt().toString() else f.toString(), x, top + 32 * dp, label)
            }
        }
        c.drawLine(cx, top - 4 * dp, cx, top + 22 * dp, marker)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                anim?.cancel(); parent?.requestDisallowInterceptTouchEvent(true)
                downX = e.x; downPos = pos
                vt = VelocityTracker.obtain().also { it.addMovement(e) }
            }
            MotionEvent.ACTION_MOVE -> {
                vt?.addMovement(e)
                update(downPos - (e.x - downX) / spacing)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                vt?.addMovement(e); vt?.computeCurrentVelocity(1000)
                val vx = vt?.xVelocity ?: 0f
                vt?.recycle(); vt = null
                // a little momentum, then snap to the nearest stop
                val target = (pos - vx / spacing * 0.18f).roundToInt().coerceIn(0, F_STOPS.size - 1)
                anim = ValueAnimator.ofFloat(pos, target.toFloat()).apply {
                    duration = 220; interpolator = DecelerateInterpolator()
                    addUpdateListener { update(it.animatedValue as Float) }
                    start()
                }
            }
        }
        return true
    }
}
