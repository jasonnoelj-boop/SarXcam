package com.sarxcam.app

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

enum class GuideCat(val title: String) {
    GRIDS("Grids"), GEOMETRIC("Geometric"), PERSPECTIVE("Perspective"), SUBJECT("Subject"),
    ALIGNMENT("Alignment"), RATIOS("Ratios"), SAFE("Safe areas"), ADVANCED("Advanced")
}

/** Drawing helper: every guide is written in normalised coordinates (0..1 across the frame), so it scales to any preview. */
class GuideCtx(
    val c: Canvas, val w: Float, val h: Float, val paint: Paint, val fill: Paint, val dp: Float,
    /** Vanishing points, normalised: x1,y1, x2,y2, x3,y3. */
    val vp: FloatArray
) {
    private val reuse = RectF()
    fun x(v: Float) = v * w
    fun y(v: Float) = v * h
    fun line(x1: Float, y1: Float, x2: Float, y2: Float) = c.drawLine(x(x1), y(y1), x(x2), y(y2), paint)
    fun rect(l: Float, t: Float, r: Float, b: Float) = c.drawRect(x(l), y(t), x(r), y(b), paint)
    fun oval(l: Float, t: Float, r: Float, b: Float) { reuse.set(x(l), y(t), x(r), y(b)); c.drawOval(reuse, paint) }
    fun circle(cx: Float, cy: Float, r: Float) = c.drawCircle(x(cx), y(cy), r * min(w, h), paint)
    fun dot(cx: Float, cy: Float, rDp: Float = 3f) = c.drawCircle(x(cx), y(cy), rDp * dp, fill)
    fun shade(l: Float, t: Float, r: Float, b: Float, alpha: Int = 60) {
        val old = fill.alpha; fill.alpha = alpha; c.drawRect(x(l), y(t), x(r), y(b), fill); fill.alpha = old
    }
    fun dashed(block: () -> Unit) {
        val old = paint.pathEffect; paint.pathEffect = DashPathEffect(floatArrayOf(8 * dp, 6 * dp), 0f); block(); paint.pathEffect = old
    }
    fun path(block: Path.() -> Unit) { val p = Path(); p.block(); c.drawPath(p, paint) }
    fun label(text: String, cx: Float, cy: Float, sizeDp: Float = 11f) {
        val old = fill.alpha; fill.alpha = (old * 0.9f).toInt(); fill.textSize = sizeDp * dp; fill.textAlign = Paint.Align.CENTER
        c.drawText(text, x(cx), y(cy), fill); fill.alpha = old
    }
    /** A line from a normalised point going out along [deg] (0 = right, 90 = down), long enough to leave the frame. */
    fun ray(px: Float, py: Float, deg: Float) {
        val r = Math.toRadians(deg.toDouble()); val len = hypot(w, h) * 2
        c.drawLine(x(px), y(py), x(px) + (cos(r) * len).toFloat(), y(py) + (sin(r) * len).toFloat(), paint)
    }
    fun mirrorX(block: () -> Unit) { c.save(); c.scale(-1f, 1f, w / 2, h / 2); block(); c.restore() }
    fun mirrorY(block: () -> Unit) { c.save(); c.scale(1f, -1f, w / 2, h / 2); block(); c.restore() }
    fun arrow(x1: Float, y1: Float, x2: Float, y2: Float) {
        line(x1, y1, x2, y2)
        val a = atan2(y(y2) - y(y1), x(x2) - x(x1)); val s = 9 * dp
        for (d in listOf(0.5, -0.5)) c.drawLine(x(x2), y(y2), x(x2) - (cos(a + d) * s).toFloat(), y(y2) - (sin(a + d) * s).toFloat(), paint)
    }
}

class GuideDef(
    val id: String, val name: String, val cat: GuideCat,
    /** Asymmetric guides that the Mirror / Flip options act on. */
    val flippable: Boolean = false,
    /** Drawn by the live level indicator (needs the sensors), not by the overlay. */
    val sensor: Boolean = false,
    /** Uses the draggable vanishing points. */
    val perspective: Boolean = false,
    /** Static picture for the menu card (used by sensor guides, which draw nothing in the overlay). */
    val thumb: (GuideCtx.() -> Unit)? = null,
    val draw: GuideCtx.() -> Unit
)

object Catalog {
    private const val PHI = 1.618034f
    private const val I = 1f / PHI          // 0.618
    private const val I2 = 1f / (PHI * PHI) // 0.382
    private const val I3 = I2 * I           // 0.236

    val all: List<GuideDef> = buildList {
        fun g(id: String, name: String, cat: GuideCat, flip: Boolean = false, sensor: Boolean = false, persp: Boolean = false,
              thumb: (GuideCtx.() -> Unit)? = null, draw: GuideCtx.() -> Unit) = add(GuideDef(id, name, cat, flip, sensor, persp, thumb, draw))
        val G = GuideCat.GRIDS; val T = GuideCat.GEOMETRIC; val P = GuideCat.PERSPECTIVE
        val S = GuideCat.SUBJECT; val A = GuideCat.ALIGNMENT; val F = GuideCat.SAFE; val V = GuideCat.ADVANCED

        fun GuideCtx.grid(n: Int) { for (i in 1 until n) { line(i / n.toFloat(), 0f, i / n.toFloat(), 1f); line(0f, i / n.toFloat(), 1f, i / n.toFloat()) } }
        fun GuideCtx.vlines(vararg xs: Float) { for (v in xs) line(v, 0f, v, 1f) }
        fun GuideCtx.hlines(vararg ys: Float) { for (v in ys) line(0f, v, 1f, v) }
        fun GuideCtx.diagonals() { line(0f, 0f, 1f, 1f); line(1f, 0f, 0f, 1f) }
        fun GuideCtx.centre() { val s = 14 * dp; c.drawLine(x(.5f) - s, y(.5f), x(.5f) + s, y(.5f), paint); c.drawLine(x(.5f), y(.5f) - s, x(.5f), y(.5f) + s, paint); c.drawCircle(x(.5f), y(.5f), s * .35f, paint) }
        fun foot(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Pair<Float, Float> {
            val dx = bx - ax; val dy = by - ay; val t = ((px - ax) * dx + (py - ay) * dy) / (dx * dx + dy * dy); return (ax + t * dx) to (ay + t * dy)
        }
        /** Golden-rectangle spiral stretched onto the frame (clockwise as drawn). */
        fun GuideCtx.spiral() {
            val ux = w / PHI; val uy = h
            var x0 = 0f; var y0 = 0f; var rw = PHI; var rh = 1f
            val p = Path()
            for (n in 0 until 11) {
                val s: Float; val cx: Float; val cy: Float; val start: Float
                when (n % 4) {
                    0 -> { s = rh; cx = x0 + s; cy = y0 + s; start = 180f; x0 += s; rw -= s }
                    1 -> { s = rw; cx = x0; cy = y0 + s; start = 270f; y0 += s; rh -= s }
                    2 -> { s = rh; cx = x0 + rw - s; cy = y0; start = 0f; rw -= s }
                    else -> { s = rw; cx = x0 + rw; cy = y0 + rh - s; start = 90f; rh -= s }
                }
                val ox = cx * ux; val oy = cy * uy; val rx = s * ux; val ry = s * uy
                p.arcTo(RectF(ox - rx, oy - ry, ox + rx, oy + ry), start, 90f, n == 0)
            }
            c.drawPath(p, paint)
        }
        fun GuideCtx.goldenRects() {
            var x0 = 0f; var y0 = 0f; var rw = PHI; var rh = 1f
            val ux = w / PHI; val uy = h
            for (n in 0 until 7) {
                when (n % 4) {
                    0 -> { val s = rh; c.drawLine((x0 + s) * ux, y0 * uy, (x0 + s) * ux, (y0 + rh) * uy, paint); x0 += s; rw -= s }
                    1 -> { val s = rw; c.drawLine(x0 * ux, (y0 + s) * uy, (x0 + rw) * ux, (y0 + s) * uy, paint); y0 += s; rh -= s }
                    2 -> { val s = rh; c.drawLine((x0 + rw - s) * ux, y0 * uy, (x0 + rw - s) * ux, (y0 + rh) * uy, paint); rw -= s }
                    else -> { val s = rw; c.drawLine(x0 * ux, (y0 + rh - s) * uy, (x0 + rw) * ux, (y0 + rh - s) * uy, paint); rh -= s }
                }
            }
        }
        fun GuideCtx.armature() {
            diagonals(); line(.5f, 0f, .5f, 1f); line(0f, .5f, 1f, .5f)
            val aspect = w / h
            for ((cx, cy, ax, ay, bx, by) in listOf(
                Six(0f, 0f, 1f, 0f, 0f, 1f), Six(1f, 1f, 1f, 0f, 0f, 1f), Six(1f, 0f, 0f, 0f, 1f, 1f), Six(0f, 1f, 0f, 0f, 1f, 1f))) {
                // perpendicular is measured in pixel space so it is truly 90 degrees on screen
                val (fx, fy) = footPx(cx * w, cy * h, ax * w, ay * h, bx * w, by * h)
                line(cx, cy, fx / w, fy / h)
            }
            if (aspect < 0) return
        }
        fun GuideCtx.mainDiagonalWithPerps(rising: Boolean) {
            val ax = if (rising) 0f else 0f; val ay = if (rising) 1f else 0f
            val bx = 1f; val by = if (rising) 0f else 1f
            line(ax, ay, bx, by)
            val corners = if (rising) listOf(0f to 0f, 1f to 1f) else listOf(1f to 0f, 0f to 1f)
            for ((px, py) in corners) { val (fx, fy) = footPx(px * w, py * h, ax * w, ay * h, bx * w, by * h); line(px, py, fx / w, fy / h) }
        }
        fun GuideCtx.fan(px: Float, py: Float, centerDeg: Float, spread: Float, step: Float) {
            var a = -spread; while (a <= spread + 0.01f) { ray(px, py, centerDeg + a); a += step }
        }
        fun GuideCtx.degTo(ax: Float, ay: Float, bx: Float, by: Float) = Math.toDegrees(atan2((by - ay) * h, (bx - ax) * w).toDouble()).toFloat()

        // =============================== GRIDS
        g("thirds", "Rule of thirds (3×3)", G) { vlines(1 / 3f, 2 / 3f); hlines(1 / 3f, 2 / 3f) }
        g("grid4", "4×4 grid", G) { grid(4) }
        g("grid5", "5×5 grid", G) { grid(5) }
        g("grid6", "6×6 grid", G) { grid(6) }
        g("grid8", "8×8 grid", G) { grid(8) }
        g("centerCross", "Center crosshair", G) { centre() }
        g("hCenter", "Horizontal center line", G) { line(0f, .5f, 1f, .5f) }
        g("vCenter", "Vertical center line", G) { line(.5f, 0f, .5f, 1f) }
        g("goldenGrid", "Golden ratio grid", G) { vlines(I2, I); hlines(I2, I) }
        g("phiGrid", "Phi grid", G) { vlines(I3, I2, I, 1 - I3); hlines(I3, I2, I, 1 - I3) }
        g("fibCW", "Fibonacci spiral ↻", G) { spiral() }
        g("fibCCW", "Fibonacci spiral ↺", G) { mirrorX { spiral() } }
        g("dynSym", "Dynamic symmetry grid", G) { armature() }

        // =============================== GEOMETRIC
        g("diagonals", "Diagonal composition", T) { diagonals() }
        g("dynDiagonals", "Dynamic diagonals", T) {
            diagonals(); line(0f, 0f, .5f, 1f); line(.5f, 0f, 1f, 1f); line(1f, 0f, .5f, 1f); line(.5f, 0f, 0f, 1f)
        }
        g("goldenTriangle", "Golden triangle", T, flip = true) { mainDiagonalWithPerps(rising = true) }
        g("triangle", "Triangle composition", T) {
            path { moveTo(x(.08f), y(.92f)); lineTo(x(.5f), y(.08f)); lineTo(x(.92f), y(.92f)); close() }
            dashed { line(.5f, .08f, .5f, .92f) }; dot(.5f, .64f)
        }
        g("goldenSpiral", "Golden spiral", T, flip = true) { mirrorY { spiral() } }
        g("fibRects", "Fibonacci rectangles", T) { goldenRects() }
        g("baroque", "Baroque diagonal", T) { mainDiagonalWithPerps(rising = true) }
        g("sinister", "Sinister diagonal", T) { mainDiagonalWithPerps(rising = false) }
        g("symmetry", "Symmetrical composition", T) {
            line(.5f, 0f, .5f, 1f); dashed { line(0f, .5f, 1f, .5f) }
            for (i in 1..3) { line(.47f, i / 4f, .53f, i / 4f) }
        }
        g("radial", "Radial composition", T) { for (i in 0 until 12) ray(.5f, .5f, i * 30f); circle(.5f, .5f, .06f) }
        g("circular", "Circular composition", T) { circle(.5f, .5f, .14f); circle(.5f, .5f, .28f); circle(.5f, .5f, .44f); dot(.5f, .5f) }
        g("sCurve", "S-curve guide", T, flip = true) { path { moveTo(x(.15f), y(.95f)); cubicTo(x(1f), y(.75f), x(-.1f), y(.3f), x(.85f), y(.05f)) } }
        g("zPattern", "Z-pattern guide", T, flip = true) {
            path { moveTo(x(.1f), y(.14f)); lineTo(x(.9f), y(.14f)); lineTo(x(.1f), y(.86f)); lineTo(x(.9f), y(.86f)) }
            dot(.1f, .14f); dot(.9f, .86f)
        }
        g("lShape", "L-shape composition", T, flip = true) {
            path { moveTo(x(.16f), y(.1f)); lineTo(x(.16f), y(.84f)); lineTo(x(.92f), y(.84f)) }; dot(.16f, .84f)
        }

        // =============================== PERSPECTIVE (vp = x1,y1,x2,y2,x3,y3; drag the handles on screen)
        g("onePoint", "One-point perspective", P, persp = true) {
            dashed { line(0f, vp[1], 1f, vp[1]) }; for (i in 0 until 24) ray(vp[0], vp[1], i * 15f); dot(vp[0], vp[1], 4f)
        }
        g("twoPoint", "Two-point perspective", P, persp = true) {
            dashed { line(0f, vp[1], 1f, vp[1]) }
            fan(vp[0], vp[1], degTo(vp[0], vp[1], vp[2], vp[3]), 55f, 11f); fan(vp[2], vp[3], degTo(vp[2], vp[3], vp[0], vp[1]), 55f, 11f)
            vlines(.25f, .5f, .75f); dot(vp[0], vp[1], 4f); dot(vp[2], vp[3], 4f)
        }
        g("threePoint", "Three-point perspective", P, persp = true) {
            dashed { line(0f, vp[1], 1f, vp[1]) }
            fan(vp[0], vp[1], degTo(vp[0], vp[1], vp[2], vp[3]), 40f, 13f); fan(vp[2], vp[3], degTo(vp[2], vp[3], vp[0], vp[1]), 40f, 13f)
            fan(vp[4], vp[5], degTo(vp[4], vp[5], .5f, .5f), 30f, 10f)
            dot(vp[0], vp[1], 4f); dot(vp[2], vp[3], 4f); dot(vp[4], vp[5], 4f)
        }
        g("vpMarker", "Vanishing point marker", P, persp = true) {
            val s = 18 * dp; c.drawLine(x(vp[0]) - s, y(vp[1]), x(vp[0]) + s, y(vp[1]), paint); c.drawLine(x(vp[0]), y(vp[1]) - s, x(vp[0]), y(vp[1]) + s, paint)
            c.drawCircle(x(vp[0]), y(vp[1]), s * .6f, paint); label("VP", vp[0], vp[1] - .045f)
        }
        g("converging", "Converging lines", P, persp = true) {
            for (xx in listOf(0f, .2f, .4f, .6f, .8f, 1f)) line(vp[0], vp[1], xx, 1f)
            line(vp[0], vp[1], 0f, 0f); line(vp[0], vp[1], 1f, 0f)
        }
        g("leading", "Leading lines guide", P, persp = true) {
            line(vp[0], vp[1], 0f, 1f); line(vp[0], vp[1], 1f, 1f); line(vp[0], vp[1], .33f, 1f); line(vp[0], vp[1], .67f, 1f)
            dashed { line(0f, vp[1], 1f, vp[1]) }; dot(vp[0], vp[1], 4f)
        }
        g("architectural", "Architectural perspective", P, persp = true) {
            vlines(1 / 6f, 2 / 6f, 3 / 6f, 4 / 6f, 5 / 6f)
            dashed { line(0f, vp[1], 1f, vp[1]) }
            line(vp[0], vp[1], 0f, 0f); line(vp[0], vp[1], 1f, 0f); line(vp[0], vp[1], 0f, 1f); line(vp[0], vp[1], 1f, 1f)
        }
        g("symAxis", "Symmetry axis", P) {
            line(.5f, 0f, .5f, 1f); arrow(.5f, .5f, .3f, .5f); arrow(.5f, .5f, .7f, .5f); dot(.5f, .5f)
        }

        // =============================== SUBJECT
        g("centered", "Centered composition", S) { rect(.25f, .25f, .75f, .75f); centre() }
        g("negativeSpace", "Negative space", S, flip = true) {
            rect(.08f, .2f, .4f, .8f); dashed { rect(.46f, .12f, .94f, .88f) }; label("space", .7f, .5f)
        }
        g("balance", "Visual balance", S) {
            line(.12f, .5f, .88f, .5f); circle(1 / 3f, .5f, .08f); circle(2 / 3f, .5f, .08f)
            path { moveTo(x(.5f), y(.5f)); lineTo(x(.46f), y(.58f)); lineTo(x(.54f), y(.58f)); close() }
        }
        g("headroom", "Headroom", S) {
            shade(0f, 0f, 1f, .13f, 40); line(0f, .13f, 1f, .13f); dashed { line(0f, .06f, 1f, .06f) }; label("headroom", .5f, .09f)
        }
        g("leadRoom", "Lead room", S, flip = true) {
            rect(.12f, .25f, .38f, .85f); arrow(.4f, .55f, .62f, .55f); dashed { rect(.4f, .2f, .92f, .88f) }; label("lead room", .66f, .74f)
        }
        g("lookRoom", "Look room", S, flip = true) {
            oval(.12f, .2f, .38f, .62f); arrow(.4f, .4f, .64f, .4f); dashed { rect(.4f, .15f, .92f, .7f) }; label("look room", .66f, .6f)
        }
        g("depthBands", "Foreground / midground / background", S) {
            line(0f, .66f, 1f, .66f); line(0f, .34f, 1f, .34f)
            label("BACKGROUND", .5f, .18f); label("MIDGROUND", .5f, .52f); label("FOREGROUND", .5f, .84f)
        }
        g("frameInFrame", "Frame within a frame", S) { rect(.14f, .14f, .86f, .86f); dashed { rect(.26f, .26f, .74f, .74f) } }
        g("subjectPlacement", "Subject placement", S) {
            for (px in listOf(1 / 3f, 2 / 3f)) for (py in listOf(1 / 3f, 2 / 3f)) { circle(px, py, .035f); dot(px, py, 2f) }
            dashed { rect(.2f, .2f, .8f, .8f) }
        }
        g("eyeLine", "Portrait eye-line", S) {
            line(0f, .38f, 1f, .38f); dashed { oval(.28f, .12f, .72f, .72f); line(.5f, .1f, .5f, .75f) }; label("eyes", .09f, .36f)
        }
        g("horizonPlacement", "Horizon placement", S) {
            line(0f, 1 / 3f, 1f, 1 / 3f); dashed { line(0f, 2 / 3f, 1f, 2 / 3f) }
            label("big sky", .5f, .3f); label("big land", .5f, .64f)
        }

        // =============================== ALIGNMENT
        g("hLevel", "Horizontal level", A, sensor = true, thumb = {
            line(.1f, .5f, .35f, .5f); line(.65f, .5f, .9f, .5f); c.save(); c.rotate(-7f, w / 2, h / 2); line(.3f, .5f, .7f, .5f); c.restore()
        }) {}
        g("vLevel", "Vertical level", A, sensor = true, thumb = {
            line(.86f, .15f, .86f, .85f); dot(.86f, .42f, 6f); line(.8f, .5f, .92f, .5f)
        }) {}
        g("artHorizon", "Artificial horizon", A, sensor = true, thumb = {
            c.save(); c.rotate(-8f, w / 2, h / 2); shade(-.2f, .55f, 1.2f, 1.4f, 45); line(-.2f, .55f, 1.2f, .55f); c.restore(); dot(.5f, .5f, 3f)
        }) {}
        g("horizonLine", "Horizon line", A) { line(0f, .5f, 1f, .5f); line(.04f, .46f, .04f, .54f); line(.96f, .46f, .96f, .54f) }
        g("hThirds", "Horizontal thirds", A) { hlines(1 / 3f, 2 / 3f) }
        g("vThirds", "Vertical thirds", A) { vlines(1 / 3f, 2 / 3f) }
        g("symAlign", "Symmetry alignment", A) {
            line(.5f, 0f, .5f, 1f); line(0f, .5f, 1f, .5f)
            for (i in 1..7) { val t = i / 8f; line(.485f, t, .515f, t); line(t, .485f, t, .515f) }
        }
        g("archAlign", "Architectural alignment", A) { vlines(.125f, .5f, .875f); dashed { hlines(.3f, .7f) } }
        g("centerAlign", "Center alignment", A) {
            rect(.4f, .4f, .6f, .6f); line(.5f, .3f, .5f, .7f); line(.3f, .5f, .7f, .5f)
            for ((cx, cy) in listOf(.06f to .06f, .94f to .06f, .06f to .94f, .94f to .94f)) { val dx = if (cx < .5f) 1 else -1; val dy = if (cy < .5f) 1 else -1
                line(cx, cy, cx + dx * .06f, cy); line(cx, cy, cx, cy + dy * .06f) }
        }

        // =============================== SAFE AREAS
        g("actionSafe", "Action safe (93%)", F) { rect(.035f, .035f, .965f, .965f); label("ACTION SAFE", .5f, .075f, 10f) }
        g("titleSafe", "Title safe (90%)", F) { dashed { rect(.05f, .05f, .95f, .95f) }; label("TITLE SAFE", .5f, .115f, 10f) }
        g("centerSafe", "Center safe (14:9)", F) { rect(.0625f, 0f, .9375f, 1f); label("14:9", .5f, .06f, 10f) }
        g("subtitleSafe", "Subtitle safe", F) { dashed { rect(.1f, .72f, .9f, .9f) }; label("SUBTITLES", .5f, .81f, 10f) }
        g("socialSafe", "Social media safe", F) {
            shade(0f, 0f, 1f, .13f, 55); shade(0f, .78f, 1f, 1f, 55); shade(.86f, .13f, 1f, .78f, 55)
            line(0f, .13f, 1f, .13f); line(0f, .78f, 1f, .78f); line(.86f, .13f, .86f, .78f)
            label("profile · title", .43f, .075f, 10f); label("caption · buttons", .43f, .9f, 10f)
        }

        // =============================== ADVANCED (Gestalt and balance aids)
        g("closure", "Gestalt closure", V) {
            for (k in 0 until 4) { val oval = RectF(x(.2f), y(.2f), x(.8f), y(.8f)); c.drawArc(oval, k * 90f + 12f, 66f, false, paint) }
            dashed { rect(.1f, .1f, .9f, .9f) }
        }
        g("continuity", "Gestalt continuity", V) {
            path { moveTo(x(0f), y(.7f)); cubicTo(x(.35f), y(.2f), x(.65f), y(.9f), x(1f), y(.3f)) }; arrow(.93f, .34f, 1f, .3f)
        }
        g("proximity", "Gestalt proximity", V) {
            for ((cx, cy) in listOf(.28f to .32f, .68f to .5f, .38f to .74f)) { dashed { oval(cx - .17f, cy - .1f, cx + .17f, cy + .1f) }; dot(cx - .06f, cy, 3f); dot(cx + .02f, cy - .03f, 3f); dot(cx + .07f, cy + .03f, 3f) }
        }
        g("similarity", "Gestalt similarity", V) {
            for (i in 0..2) for (j in 0..2) { val cx = .25f + i * .25f; val cy = .25f + j * .25f; circle(cx, cy, .045f); if (i == 1 && j == 1) dot(cx, cy, 8f) }
        }
        g("visualWeight", "Visual weight balance", V) {
            line(.5f, 0f, .5f, 1f); line(0f, .5f, 1f, .5f)
            shade(.5f, .5f, 1f, 1f, 22); shade(0f, 0f, .5f, .5f, 22); dot(.5f, .5f, 5f)
        }
        g("layering", "Layering guide", V) {
            line(0f, .34f, 1f, .34f); line(0f, .67f, 1f, .67f); shade(0f, .67f, 1f, 1f, 30)
            label("BACK", .1f, .3f, 10f); label("MID", .08f, .63f, 10f); label("FRONT", .1f, .96f, 10f)
        }
        g("depthComp", "Depth composition", V) {
            for (k in 0..4) { val s = 1f - k * .2f; val cx = .5f; val cy = .42f; rect(cx - s / 2, cy - s * .45f, cx + s / 2, cy + s * .55f) }
            line(0f, 0f, .4f, .2f); line(1f, 0f, .6f, .2f); line(0f, 1f, .4f, .73f); line(1f, 1f, .6f, .73f)
        }
        g("fgFraming", "Foreground framing", V) {
            rect(.0f, .0f, 1f, 1f); rect(.14f, .14f, .86f, .86f)
            shade(0f, 0f, 1f, .14f, 40); shade(0f, .86f, 1f, 1f, 40); shade(0f, .14f, .14f, .86f, 40); shade(.86f, .14f, 1f, .86f, 40)
        }
        g("symBalance", "Symmetrical balance", V) {
            line(.5f, 0f, .5f, 1f); rect(.14f, .3f, .36f, .7f); rect(.64f, .3f, .86f, .7f); arrow(.38f, .5f, .46f, .5f); arrow(.62f, .5f, .54f, .5f)
        }
        g("asymBalance", "Asymmetrical balance", V, flip = true) {
            rect(.08f, .25f, .46f, .8f); rect(.6f, .3f, .78f, .46f); rect(.7f, .6f, .9f, .76f)
            path { moveTo(x(.3f), y(.9f)); lineTo(x(.26f), y(.96f)); lineTo(x(.34f), y(.96f)); close() }; line(.1f, .9f, .9f, .9f)
        }
    }

    val byId: Map<String, GuideDef> = all.associateBy { it.id }
    fun inCategory(cat: GuideCat) = all.filter { it.cat == cat }

    /** One-tap starting points. */
    class Preset(val name: String, val ids: Set<String>, val cropLabel: String?)
    val presets = listOf(
        Preset("Photography", setOf("thirds", "hLevel"), null),
        Preset("Portrait", setOf("thirds", "eyeLine", "headroom", "hLevel"), "4:5"),
        Preset("Landscape", setOf("thirds", "horizonPlacement", "hLevel"), "3:2"),
        Preset("Architecture", setOf("grid4", "vLevel", "archAlign", "onePoint"), null),
        Preset("Cinematic", setOf("thirds", "centerCross", "actionSafe", "titleSafe"), "2.39:1"),
        Preset("Social media", setOf("centerCross", "socialSafe"), "9:16")
    )
}

private data class Six(val a: Float, val b: Float, val c: Float, val d: Float, val e: Float, val f: Float)

/** Foot of the perpendicular from P to line AB, in pixel space. */
private fun footPx(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Pair<Float, Float> {
    val dx = bx - ax; val dy = by - ay; val t = ((px - ax) * dx + (py - ay) * dy) / (dx * dx + dy * dy)
    return (ax + t * dx) to (ay + t * dy)
}
