package com.sarxcam.app

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Portrait effect: ML Kit selfie segmentation + background blur.
 * Halo avoidance: the blurred background is computed with normalised convolution, so the person's
 * pixels never bleed into it; the mask is also eroded slightly (tight smoothstep) before compositing.
 */
object PortraitProcessor {
    private val segmenter by lazy {
        Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .enableRawSizeMask()
                .build()
        )
    }

    private class Mask(val w: Int, val h: Int, val data: FloatArray)

    private fun segment(bmp: Bitmap): Mask {
        val scale = min(1f, 1024f / max(bmp.width, bmp.height))
        val small = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        val res = Tasks.await(segmenter.process(InputImage.fromBitmap(small, 0)))
        val buf = res.buffer
        val data = FloatArray(res.width * res.height)
        buf.rewind()
        for (i in data.indices) data[i] = buf.float
        return Mask(res.width, res.height, data)
    }

    class Result(val bitmap: Bitmap, val person: Boolean)

    /**
     * Depth-based portrait. Blur grows with distance from the focus plane (the person, the tapped point, or the centre);
     * the ML Kit person mask keeps the subject crisp. Must be called off the main thread.
     */
    fun process(ctx: android.content.Context, src: Bitmap, fNumber: Float, tapX: Float, tapY: Float, stereo: StereoDepth.Raw? = null, debugDir: java.io.File? = null): Result {
        val t0 = System.currentTimeMillis()
        val mask = segment(src)
        var cnt = 0
        for (v in mask.data) if (v > 0.5f) cnt++
        val person = cnt >= mask.data.size * 0.015f
        val depth0 = DepthEstimator.run(ctx, src)
        // two-lens depth when available (real near/far), the single-image model fills the gaps; otherwise the model alone
        val depth = if (stereo != null) try { StereoDepth.fuse(src, depth0, stereo, debugDir) } catch (e: Throwable) { android.util.Log.e("SarXcamStereo", "fuse failed", e); depth0 } else depth0

        // focus depth: tap > person (median under the mask) > centre of the frame
        val focusD: Float = when {
            tapX >= 0f -> sampleDepthAvg(depth, tapX, tapY, 0.04f)
            person -> {
                val vals = ArrayList<Float>()
                for (y in 0 until depth.h step 2) for (x in 0 until depth.w step 2) {
                    if (sampleMask(mask, (x + 0.5f) / depth.w, (y + 0.5f) / depth.h) > 0.6f) vals.add(depth.d[y * depth.w + x])
                }
                if (vals.isEmpty()) 0.5f else { vals.sort(); vals[vals.size / 2] }
            }
            else -> sampleDepthAvg(depth, 0.5f, 0.5f, 0.08f)
        }

        // the object being focused: the person, or the connected area around the tap / centre whose depth matches the focus depth
        val subjectRaw: Mask = if (person) mask else Mask(depth.w, depth.h, Subject.flood(depth.d, depth.w, depth.h, focusD, if (tapX >= 0f) tapX else 0.5f, if (tapX >= 0f) tapY else 0.5f, 0.16f))

        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val subjectMask = refineMask(px, w, h, subjectRaw)
        val ds = max(2, (max(w, h) + 639) / 640)
        val lw = (w + ds - 1) / ds; val lh = (h + ds - 1) / ds
        val n = lw * lh

        // low-res colour, subject mask, blur amount
        val r0 = FloatArray(n); val g0 = FloatArray(n); val b0 = FloatArray(n)
        val lowMask = FloatArray(n)
        for (ly in 0 until lh) for (lx in 0 until lw) {
            var sr = 0f; var sg = 0f; var sb = 0f; var c = 0
            val x0 = lx * ds; val y0 = ly * ds
            for (yy in y0 until min(h, y0 + ds)) for (xx in x0 until min(w, x0 + ds)) {
                val p = px[yy * w + xx]; sr += (p shr 16) and 255; sg += (p shr 8) and 255; sb += p and 255; c++
            }
            val i = ly * lw + lx
            r0[i] = sr / c; g0[i] = sg / c; b0[i] = sb / c
            lowMask[i] = sampleMask(subjectMask, (x0 + ds / 2f) / w, (y0 + ds / 2f) / h)
        }
        val protect = dilate(lowMask, lw, lh, 2)
        val amount = FloatArray(n)      // how much each pixel is blended toward the blur (not zeroed beside the subject, so no sharp rim)
        val feedW = FloatArray(n)       // how much each pixel may feed the blur (the subject and a margin around it are excluded, so it never bleeds in)
        val bgFloor = 0.7f * min(1f, 2.8f / fNumber)
        for (ly in 0 until lh) for (lx in 0 until lw) {
            val i = ly * lw + lx
            val dv = sampleDepth(depth, (lx + 0.5f) / lw, (ly + 0.5f) / lh)
            val delta = abs(dv - focusD)
            var a = smooth(0.10f, 0.50f, delta * (2.8f / fNumber))
            if (person) a = max(a, bgFloor * (1f - smooth(0.2f, 0.5f, lowMask[i])))   // with a person, everything behind them gets at least a baseline blur
            feedW[i] = a * (1f - smooth(0.2f, 0.5f, protect[i]))
            amount[i] = a * (1f - smooth(0.2f, 0.5f, lowMask[i]))
        }
        boxBlur(amount, lw, lh, 1)
        boxBlur(feedW, lw, lh, 2)

        // blur strength from the f-number: wider aperture -> larger blur radius
        val t = (ln(16f / fNumber) / ln(16f / 1.4f)).coerceIn(0f, 1f)
        val rmax = 28f
        val fracs = floatArrayOf(0.15f, 0.4f, 0.7f, 1f)
        val levels = fracs.size
        // blur in (approximately) linear light, and let bright highlights bloom a little, like a real lens
        val l0r = FloatArray(n); val l0g = FloatArray(n); val l0b = FloatArray(n)
        for (i in 0 until n) {
            val lum = (0.299f * r0[i] + 0.587f * g0[i] + 0.114f * b0[i]) / 255f
            val boost = 1f + 1.5f * smooth(0.60f, 1.0f, lum)
            l0r[i] = toLin(r0[i]) * boost; l0g[i] = toLin(g0[i]) * boost; l0b[i] = toLin(b0[i]) * boost
        }
        val lr = Array(levels) { FloatArray(n) }; val lg = Array(levels) { FloatArray(n) }; val lb = Array(levels) { FloatArray(n) }
        for (k in 0 until levels) {
            val ww = FloatArray(n); val rr = FloatArray(n); val gg = FloatArray(n); val bb = FloatArray(n)
            for (i in 0 until n) {
                val wgt = smooth(0.03f, 0.30f, feedW[i])
                ww[i] = wgt; rr[i] = l0r[i] * wgt; gg[i] = l0g[i] * wgt; bb[i] = l0b[i] * wgt
            }
            val pass = max(1, (rmax * fracs[k] * 0.6f).toInt())
            for (arr in listOf(rr, gg, bb, ww)) repeat(3) { boxBlur(arr, lw, lh, pass) }
            for (i in 0 until n) {
                val wgt = ww[i]
                if (wgt > 0.004f) { lr[k][i] = toGamma(rr[i] / wgt); lg[k][i] = toGamma(gg[i] / wgt); lb[k][i] = toGamma(bb[i] / wgt) }
                else { lr[k][i] = r0[i]; lg[k][i] = g0[i]; lb[k][i] = b0[i] }
            }
        }

        val out = IntArray(w * h)
        for (y in 0 until h) {
            val fy = (y + 0.5f) / ds - 0.5f
            val y0 = fy.toInt().coerceIn(0, lh - 1); val y1 = min(lh - 1, y0 + 1); val ty = (fy - y0).coerceIn(0f, 1f)
            for (x in 0 until w) {
                val fx = (x + 0.5f) / ds - 0.5f
                val x0 = fx.toInt().coerceIn(0, lw - 1); val x1 = min(lw - 1, x0 + 1); val tx = (fx - x0).coerceIn(0f, 1f)
                var b = bil(amount, lw, x0, x1, y0, y1, tx, ty)
                b *= 1f - smooth(0.38f, 0.78f, sampleMask(subjectMask, (x + 0.5f) / w, (y + 0.5f) / h))
                val p = px[y * w + x]
                if (b < 0.002f) { out[y * w + x] = p; continue }
                val pos = b * levels
                val k1 = min(levels, pos.toInt() + 1)       // level index 1..levels (0 = sharp)
                val k0 = k1 - 1
                val f = (pos - k0).coerceIn(0f, 1f)
                fun at(k: Int, ch: Int): Float = when {
                    k == 0 -> ((p shr (16 - 8 * ch)) and 255).toFloat()
                    else -> bil(when (ch) { 0 -> lr[k - 1]; 1 -> lg[k - 1]; else -> lb[k - 1] }, lw, x0, x1, y0, y1, tx, ty)
                }
                var o = 0
                for (ch in 0..2) {
                    val v = (at(k0, ch) * (1 - f) + at(k1, ch) * f).toInt().coerceIn(0, 255)
                    o = (o shl 8) or v
                }
                out[y * w + x] = (255 shl 24) or o
            }
        }
        val rt = Runtime.getRuntime()
        android.util.Log.i("SarXcamPortrait", "still ${w}x${h} person=$person f=$fNumber took ${System.currentTimeMillis() - t0} ms, heap ${(rt.totalMemory() - rt.freeMemory()) / 1048576} MB, thermal ${ThermalGovernor.statusName}")
        return Result(Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888), person)
    }

    private fun toLin(c: Float): Float = Math.pow((c / 255f).toDouble(), 2.2).toFloat()
    private fun toGamma(v: Float): Float {
        val s = if (v <= 0.8f) v else 0.8f + 0.2f * (1f - Math.exp((-(v - 0.8f) / 0.2f).toDouble()).toFloat())
        return Math.pow(s.coerceIn(0f, 1f).toDouble(), 1.0 / 2.2).toFloat() * 255f
    }

    /**
     * Edge-aware mask refinement (guided filter, He et al.): the photo's own brightness edges snap the soft AI mask
     * to hair, ears, shoulders and clothing. Works at ~1024 px on the long side; the result is steepened so edges are crisp.
     */
    private fun refineMask(px: IntArray, w: Int, h: Int, m: Mask): Mask {
        val ds2 = max(1, (max(w, h) + 1023) / 1024)
        val rw = (w + ds2 - 1) / ds2; val rh = (h + ds2 - 1) / ds2
        val n = rw * rh
        val guide = FloatArray(n); val p = FloatArray(n)
        for (y in 0 until rh) for (x in 0 until rw) {
            var s = 0f; var c = 0
            for (yy in y * ds2 until min(h, y * ds2 + ds2)) for (xx in x * ds2 until min(w, x * ds2 + ds2)) {
                val q = px[yy * w + xx]
                s += (0.299f * ((q shr 16) and 255) + 0.587f * ((q shr 8) and 255) + 0.114f * (q and 255)) / 255f; c++
            }
            val i = y * rw + x
            guide[i] = s / c
            p[i] = sampleMask(m, (x + 0.5f) / rw, (y + 0.5f) / rh)
        }
        boxBlur(p, rw, rh, 1)                                   // pre-feather
        val r = max(2, max(rw, rh) / 128); val eps = 1e-3f
        val meanI = guide.copyOf().also { boxBlur(it, rw, rh, r) }
        val meanP = p.copyOf().also { boxBlur(it, rw, rh, r) }
        val corrIp = FloatArray(n) { guide[it] * p[it] }.also { boxBlur(it, rw, rh, r) }
        val corrI = FloatArray(n) { guide[it] * guide[it] }.also { boxBlur(it, rw, rh, r) }
        val a = FloatArray(n); val b = FloatArray(n)
        for (i in 0 until n) {
            val varI = corrI[i] - meanI[i] * meanI[i]
            val cov = corrIp[i] - meanI[i] * meanP[i]
            a[i] = cov / (varI + eps); b[i] = meanP[i] - a[i] * meanI[i]
        }
        boxBlur(a, rw, rh, r); boxBlur(b, rw, rh, r)
        val q = FloatArray(n) { smooth(0.15f, 0.85f, (a[it] * guide[it] + b[it]).coerceIn(0f, 1f)) }
        return Mask(rw, rh, q)
    }

    private fun sampleDepth(d: DepthEstimator.Depth, u: Float, v: Float): Float {
        val fx = (u * d.w - 0.5f).coerceIn(0f, d.w - 1f); val fy = (v * d.h - 0.5f).coerceIn(0f, d.h - 1f)
        val x0 = fx.toInt(); val y0 = fy.toInt(); val x1 = min(d.w - 1, x0 + 1); val y1 = min(d.h - 1, y0 + 1)
        return bil(d.d, d.w, x0, x1, y0, y1, fx - x0, fy - y0)
    }

    private fun sampleDepthAvg(d: DepthEstimator.Depth, u: Float, v: Float, rad: Float): Float {
        var s = 0f; var c = 0
        for (dy in -2..2) for (dx in -2..2) { s += sampleDepth(d, (u + dx * rad / 2).coerceIn(0f, 1f), (v + dy * rad / 2).coerceIn(0f, 1f)); c++ }
        return s / c
    }
    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    private fun bil(a: FloatArray, w: Int, x0: Int, x1: Int, y0: Int, y1: Int, tx: Float, ty: Float): Float {
        val top = a[y0 * w + x0] * (1 - tx) + a[y0 * w + x1] * tx
        val bot = a[y1 * w + x0] * (1 - tx) + a[y1 * w + x1] * tx
        return top * (1 - ty) + bot * ty
    }

    /** u,v in 0..1 over the whole image. */
    private fun sampleMask(m: Mask, u: Float, v: Float): Float {
        val fx = (u * m.w - 0.5f).coerceIn(0f, m.w - 1f)
        val fy = (v * m.h - 0.5f).coerceIn(0f, m.h - 1f)
        val x0 = fx.toInt(); val y0 = fy.toInt()
        val x1 = min(m.w - 1, x0 + 1); val y1 = min(m.h - 1, y0 + 1)
        return bil(m.data, m.w, x0, x1, y0, y1, fx - x0, fy - y0)
    }

    private fun dilate(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size); val out = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var m = 0f
            for (k in max(0, x - r)..min(w - 1, x + r)) m = max(m, src[y * w + k])
            tmp[y * w + x] = m
        }
        for (y in 0 until h) for (x in 0 until w) {
            var m = 0f
            for (k in max(0, y - r)..min(h - 1, y + r)) m = max(m, tmp[k * w + x])
            out[y * w + x] = m
        }
        return out
    }

    /** Separable box blur with edge clamping, running sums. */
    private fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int) {
        val tmp = FloatArray(max(w, h))
        val k = 2 * r + 1
        for (y in 0 until h) {
            val o = y * w
            var sum = 0f
            for (i in -r..r) sum += a[o + i.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[x] = sum / k
                sum += a[o + (x + r + 1).coerceAtMost(w - 1)] - a[o + (x - r).coerceAtLeast(0)]
            }
            System.arraycopy(tmp, 0, a, o, w)
        }
        for (x in 0 until w) {
            var sum = 0f
            for (i in -r..r) sum += a[i.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                tmp[y] = sum / k
                sum += a[(y + r + 1).coerceAtMost(h - 1) * w + x] - a[(y - r).coerceAtLeast(0) * w + x]
            }
            for (y in 0 until h) a[y * w + x] = tmp[y]
        }
    }
}
