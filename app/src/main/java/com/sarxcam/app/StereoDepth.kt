package com.sarxcam.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Real depth from two lenses. The phone's hidden logical camera "4" delivers the main (0) and ultra-wide (2) cameras at the
 * same moment. The ultra-wide is cropped to the main lens' field of view, both are matched along the line between the lenses,
 * and the shift of each point (disparity) says how near it is. That is fused with the MiDaS depth model: stereo supplies
 * the real near/far structure, MiDaS fills in where the two views cannot be matched (flat walls, hair, glare).
 */
object StereoDepth {
    private const val TAG = "SarXcamStereo"

    @Volatile var debugDir: File? = null
    class Frames(val w: Int, val h: Int, val main: ByteArray, val wide: ByteArray, val zoom: Float)
    /** Disparity and confidence in the main sensor's orientation (before rotation). */
    class Raw(val w: Int, val h: Int, val disp: FloatArray, val conf: FloatArray, val luma: FloatArray)

    // ------------------------------------------------------------------ capture
    @SuppressLint("MissingPermission")
    fun grab(ctx: Context): Frames? {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val chars = try { cm.getCameraCharacteristics("4") } catch (e: Exception) { Log.w(TAG, "no logical camera 4", e); return null }
        if (!chars.physicalCameraIds.containsAll(listOf("0", "2"))) { Log.w(TAG, "logical camera lacks 0 and 2"); return null }
        fun sizes(id: String) = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.YUV_420_888)?.toSet() ?: emptySet()
        val both = sizes("0").intersect(sizes("2")).filter { it.width * 3 == it.height * 4 && it.width * it.height <= 2_800_000 }
        val size = both.maxByOrNull { it.width * it.height } ?: run { Log.w(TAG, "no common 4:3 size"); return null }
        // how much narrower the main lens sees than the ultra-wide (focal length relative to sensor width)
        fun nf(id: String): Float {
            val c = cm.getCameraCharacteristics(id)
            return c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!![0] / c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!.width
        }
        val zoom = nf("0") / nf("2")

        val ht = HandlerThread("stereo-grab").also { it.start() }
        val h = Handler(ht.looper)
        val frames = HashMap<String, Pair<ByteArray, Long>>()
        val readers = listOf("0", "2").associateWith { ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4) }
        val seen = java.util.concurrent.atomic.AtomicInteger(0)
        for ((id, r) in readers) r.setOnImageAvailableListener({ rd ->
            rd.acquireLatestImage()?.let { im ->
                try {
                    val p = im.planes[0]; val buf = p.buffer; val out = ByteArray(size.width * size.height)
                    for (y in 0 until size.height) { buf.position(y * p.rowStride); buf.get(out, y * size.width, size.width) }
                    synchronized(frames) { frames[id] = out to im.timestamp }
                    if (id == "2") seen.incrementAndGet()
                } finally { im.close() }
            }
        }, h)

        var dev: CameraDevice? = null
        for (attempt in 1..8) {   // our own preview may still be closing: "in use" (error 2) clears after a moment
            val opened = CountDownLatch(1)
            try {
                cm.openCamera("4", object : CameraDevice.StateCallback() {
                    override fun onOpened(c: CameraDevice) { dev = c; opened.countDown() }
                    override fun onDisconnected(c: CameraDevice) { c.close(); opened.countDown() }
                    override fun onError(c: CameraDevice, e: Int) { c.close(); opened.countDown() }
                }, h)
            } catch (e: Exception) { Log.w(TAG, "open threw", e); break }
            opened.await(6, TimeUnit.SECONDS)
            if (dev != null) break
            Thread.sleep(600)
        }
        val d = dev
        var result: Frames? = null
        if (d != null) {
            try {
                val outs = listOf("0", "2").map { id -> OutputConfiguration(readers[id]!!.surface).also { it.setPhysicalCameraId(id) } }
                val ready = CountDownLatch(1); var session: CameraCaptureSession? = null
                d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, Executors.newSingleThreadExecutor(), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) { session = s; ready.countDown() }
                    override fun onConfigureFailed(s: CameraCaptureSession) { ready.countDown() }
                }))
                ready.await(6, TimeUnit.SECONDS)
                val s = session
                if (s != null) {
                    val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        for (r in readers.values) addTarget(r.surface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }.build()
                    s.setRepeatingRequest(req, null, h)
                    // let exposure and focus settle, then take the closest-in-time pair
                    val t0 = System.currentTimeMillis()
                    while (System.currentTimeMillis() - t0 < 4000) {
                        Thread.sleep(40)
                        if (seen.get() < 14) continue
                        synchronized(frames) {
                            val a = frames["0"]; val b = frames["2"]
                            if (a != null && b != null && abs(a.second - b.second) < 25_000_000L) result = Frames(size.width, size.height, a.first, b.first, zoom)
                        }
                        if (result != null) break
                    }
                    try { s.close() } catch (e: Exception) { }
                }
            } catch (e: Exception) { Log.w(TAG, "stereo session failed", e) }
            d.close()
        }
        for (r in readers.values) r.close()
        ht.quitSafely()
        Log.i(TAG, "grab: ${if (result != null) "ok ${size} zoom=$zoom" else "failed"}")
        return result
    }

    // ------------------------------------------------------------------ matching
    private fun box(src: FloatArray, w: Int, h: Int, r: Int, out: FloatArray, tmp: FloatArray) {
        val n = (2 * r + 1).toFloat()
        for (y in 0 until h) {
            var s = 0f; val o = y * w
            for (x in -r..r) s += src[o + x.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[o + x] = s / n
                s += src[o + (x + r + 1).coerceAtMost(w - 1)] - src[o + (x - r).coerceAtLeast(0)]
            }
        }
        for (x in 0 until w) {
            var s = 0f
            for (y in -r..r) s += tmp[y.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = s / n
                s += tmp[(y + r + 1).coerceAtMost(h - 1) * w + x] - tmp[(y - r).coerceAtLeast(0) * w + x]
            }
        }
    }

    private fun normalize(a: FloatArray, w: Int, h: Int): FloatArray {
        val m = FloatArray(a.size); val t = FloatArray(a.size); val sq = FloatArray(a.size); val v = FloatArray(a.size)
        box(a, w, h, 4, m, t)
        for (i in a.indices) sq[i] = a[i] * a[i]
        box(sq, w, h, 4, v, t)
        val o = FloatArray(a.size)
        for (i in a.indices) { val va = (v[i] - m[i] * m[i]).coerceAtLeast(0f); o[i] = ((a[i] - m[i]) / sqrt(va + 0.0025f)).coerceIn(-3f, 3f) }
        return o
    }

    private class Match(val k: FloatArray, val conf: FloatArray, val meanCost: Float)

    private fun matchAxis(a: FloatArray, b: FloatArray, w: Int, h: Int, ax: Int, range: Int): Match {
        val min1 = FloatArray(a.size) { 1e9f }; val min2 = FloatArray(a.size) { 1e9f }; val k1 = FloatArray(a.size)
        val cost = FloatArray(a.size); val sm = FloatArray(a.size); val tmp = FloatArray(a.size)
        for (k in -range..range) {
            for (y in 0 until h) {
                val yy = if (ax == 1) (y + k).coerceIn(0, h - 1) else y
                for (x in 0 until w) {
                    val xx = if (ax == 0) (x + k).coerceIn(0, w - 1) else x
                    cost[y * w + x] = abs(a[y * w + x] - b[yy * w + xx])
                }
            }
            box(cost, w, h, 3, sm, tmp)
            for (i in sm.indices) {
                val c = sm[i]
                if (c < min1[i]) { if (abs(k - k1[i]) > 1.5f) min2[i] = min1[i]; min1[i] = c; k1[i] = k.toFloat() }
                else if (abs(k - k1[i]) > 1.5f && c < min2[i]) min2[i] = c
            }
        }
        val conf = FloatArray(a.size); var tot = 0.0
        for (i in conf.indices) {
            conf[i] = (((min2[i] - min1[i]) / (min2[i] + 0.05f)) * 3f).coerceIn(0f, 1f) * (1f - (min1[i] / 1.2f).coerceIn(0f, 1f))
            tot += min1[i]
        }
        return Match(k1, conf, (tot / a.size).toFloat())
    }

    /** Disparity of the main view in sensor orientation, rotated upright by [rot] (the rotation the photo was saved with). */
    fun compute(fr: Frames, rot: Int): Raw? {
        val t0 = System.currentTimeMillis()
        val W = 480; val H = 360
        val sx = fr.w / W.toFloat()
        val mainS = FloatArray(W * H)
        for (y in 0 until H) for (x in 0 until W) {
            var s = 0; val bx = (x * sx).toInt(); val by = (y * sx).toInt()
            for (j in 0 until 3) for (i in 0 until 3) s += fr.main[(by + j).coerceAtMost(fr.h - 1) * fr.w + (bx + i).coerceAtMost(fr.w - 1)].toInt() and 0xFF
            mainS[y * W + x] = s / (9f * 255f)
        }
        // ultra-wide centre crop that matches the main lens' view, resampled bilinearly (zoom = how many times narrower the crop is)
        fun wideCrop(zoom: Float, ow: Int, oh: Int): FloatArray {
            val out = FloatArray(ow * oh)
            val cw = fr.w / zoom; val ch = fr.h / zoom; val cx0 = (fr.w - cw) / 2f; val cy0 = (fr.h - ch) / 2f
            for (y in 0 until oh) for (x in 0 until ow) {
                val u = cx0 + (x + 0.5f) / ow * cw - 0.5f; val v = cy0 + (y + 0.5f) / oh * ch - 0.5f
                val x0 = u.toInt().coerceIn(0, fr.w - 2); val y0 = v.toInt().coerceIn(0, fr.h - 2); val fx = u - x0; val fy = v - y0
                fun p(xx: Int, yy: Int) = (fr.wide[yy * fr.w + xx].toInt() and 0xFF) / 255f
                out[y * ow + x] = (p(x0, y0) * (1 - fx) + p(x0 + 1, y0) * fx) * (1 - fy) + (p(x0, y0 + 1) * (1 - fx) + p(x0 + 1, y0 + 1) * fx) * fy
            }
            return out
        }
        // the focal-length ratio from the specs is only approximate (the camera may crop its own picture): find the zoom that fits best
        val cw0 = 160; val ch0 = 120
        val smallMain = FloatArray(cw0 * ch0) { mainS[(it / cw0 * 3) * W + (it % cw0) * 3] }
        val nSmall = normalize(smallMain, cw0, ch0)
        var bestZ = fr.zoom; var bestCost = Float.MAX_VALUE
        var z = fr.zoom * 0.92f
        while (z <= fr.zoom * 1.08f) {
            val nz = normalize(wideCrop(z, cw0, ch0), cw0, ch0)
            for (dy in -6..6 step 2) for (dx in -6..6 step 2) {
                var c = 0f; var n = 0
                for (y in 12 until ch0 - 12 step 2) for (x in 12 until cw0 - 12 step 2) { c += abs(nSmall[y * cw0 + x] - nz[(y + dy) * cw0 + x + dx]); n++ }
                c /= n; if (c < bestCost) { bestCost = c; bestZ = z }
            }
            z += 0.02f
        }
        Log.i(TAG, "zoom: spec=${fr.zoom} fitted=$bestZ cost=$bestCost")
        val wideS = wideCrop(bestZ, W, H)
        debugDir?.let { dd -> try { for ((n, a) in listOf("stereo_main.png" to mainS, "stereo_wide.png" to wideS)) {
            val bm = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
            bm.setPixels(IntArray(W * H) { val g = (a[it].coerceIn(0f, 1f) * 255).toInt(); (0xFF shl 24) or (g shl 16) or (g shl 8) or g }, 0, W, 0, 0, W, H)
            File(dd, n).outputStream().use { bm.compress(Bitmap.CompressFormat.PNG, 100, it) } } } catch (e: Exception) { } }
        val nm = normalize(mainS, W, H); val nw = normalize(wideS, W, H)
        // the lenses sit apart along one sensor axis; try both and keep the one that matches better
        val mx = matchAxis(nm, nw, W, H, 0, 22); val my = matchAxis(nm, nw, W, H, 1, 22)
        val m = if (mx.meanCost <= my.meanCost) mx else my
        Log.i(TAG, "match: axis=${if (m === mx) "x" else "y"} cost x=${mx.meanCost} y=${my.meanCost} (${System.currentTimeMillis() - t0} ms)")
        // fill the unmatched places from their confident neighbours
        val dc = FloatArray(W * H); val cc = FloatArray(W * H)
        for (i in dc.indices) { dc[i] = m.k[i] * m.conf[i]; cc[i] = m.conf[i] }
        val a = FloatArray(W * H); val b = FloatArray(W * H); val t = FloatArray(W * H)
        box(dc, W, H, 7, a, t); box(cc, W, H, 7, b, t)
        val d = FloatArray(W * H)
        for (i in d.indices) { val fill = if (b[i] > 0.02f) a[i] / b[i] else 0f; d[i] = m.conf[i] * m.k[i] + (1f - m.conf[i]) * fill }
        return rotateRaw(Raw(W, H, d, m.conf, mainS), rot)
    }

    private fun rotateRaw(r: Raw, rot: Int): Raw {
        if (rot % 360 == 0) return r
        fun rotF(a: FloatArray): FloatArray {
            val w = r.w; val h = r.h
            return when (rot % 360) {
                90 -> FloatArray(a.size).also { o -> for (y in 0 until h) for (x in 0 until w) o[x * h + (h - 1 - y)] = a[y * w + x] }
                180 -> FloatArray(a.size).also { o -> for (y in 0 until h) for (x in 0 until w) o[(h - 1 - y) * w + (w - 1 - x)] = a[y * w + x] }
                else -> FloatArray(a.size).also { o -> for (y in 0 until h) for (x in 0 until w) o[(w - 1 - x) * h + y] = a[y * w + x] }
            }
        }
        val swap = rot % 180 != 0
        return Raw(if (swap) r.h else r.w, if (swap) r.w else r.h, rotF(r.disp), rotF(r.conf), rotF(r.luma))
    }

    // ------------------------------------------------------------------ fusion with the single-image model
    private fun pct(v: FloatArray, w: FloatArray?, lo: Float, hi: Float): Pair<Float, Float> {
        val s = ArrayList<Float>(v.size / 2)
        for (i in v.indices) if (w == null || w[i] > 0.25f) s.add(v[i])
        if (s.size < 100) return 0f to 1f
        s.sort()
        return s[(s.size * lo).toInt()] to s[((s.size - 1) * hi).toInt()]
    }

    fun fuse(src: Bitmap, midas: DepthEstimator.Depth, raw: Raw, debugDir: File?): DepthEstimator.Depth {
        val w = midas.w; val h = midas.h
        // photo luma at the stereo size, to correct for the hand moving between the stereo frames and the photo
        val small = Bitmap.createScaledBitmap(src, raw.w, raw.h, true)
        val px = IntArray(raw.w * raw.h); small.getPixels(px, 0, raw.w, 0, 0, raw.w, raw.h)
        val pl = FloatArray(px.size) { val c = px[it]; (((c shr 16) and 0xFF) * 0.299f + ((c shr 8) and 0xFF) * 0.587f + (c and 0xFF) * 0.114f) / 255f }
        val n1 = normalize(raw.luma, raw.w, raw.h); val n2 = normalize(pl, raw.w, raw.h)
        var bestDx = 0; var bestDy = 0; var bestC = Float.MAX_VALUE
        for (dy in -12..12 step 2) for (dx in -12..12 step 2) {
            var c = 0f; var n = 0
            for (y in 30 until raw.h - 30 step 6) for (x in 30 until raw.w - 30 step 6) { c += abs(n1[y * raw.w + x] - n2[(y + dy) * raw.w + x + dx]); n++ }
            c /= n; if (c < bestC) { bestC = c; bestDx = dx; bestDy = dy }
        }
        Log.i(TAG, "register: shift=($bestDx,$bestDy) cost=$bestC")

        // resample onto the model's grid (applying the shift)
        fun samp(a: FloatArray, u: Float, v: Float): Float {
            val x = (u * raw.w - 0.5f + bestDx).coerceIn(0f, raw.w - 1.001f); val y = (v * raw.h - 0.5f + bestDy).coerceIn(0f, raw.h - 1.001f)
            val x0 = x.toInt(); val y0 = y.toInt(); val fx = x - x0; val fy = y - y0; val i = y0 * raw.w + x0
            return (a[i] * (1 - fx) + a[i + 1] * fx) * (1 - fy) + (a[i + raw.w] * (1 - fx) + a[i + raw.w + 1] * fx) * fy
        }
        val s = FloatArray(w * h); val c = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) { val u = (x + 0.5f) / w; val v = (y + 0.5f) / h; s[y * w + x] = samp(raw.disp, u, v); c[y * w + x] = samp(raw.conf, u, v) }

        // which way is "near"? the one that agrees with the model
        var sm = 0f; var mm = 0f; var tw = 0f
        for (i in s.indices) { sm += s[i] * c[i]; mm += midas.d[i] * c[i]; tw += c[i] }
        sm /= max(tw, 1e-3f); mm /= max(tw, 1e-3f)
        var cov = 0f
        for (i in s.indices) cov += (s[i] - sm) * (midas.d[i] - mm) * c[i]
        val sign = if (cov >= 0f) 1f else -1f
        for (i in s.indices) s[i] *= sign
        val (lo, hi) = pct(s, c, 0.03f, 0.97f)
        for (i in s.indices) s[i] = ((s[i] - lo) / max(hi - lo, 1e-3f)).coerceIn(0f, 1f)

        // is the stereo result believable at all? It must agree with the model's overall near/far layout on the places it trusts.
        run {
            var sw0 = 0f; var ms = 0f; var mm2 = 0f
            for (i in s.indices) { sw0 += c[i]; ms += c[i] * s[i]; mm2 += c[i] * midas.d[i] }
            ms /= max(sw0, 1e-3f); mm2 /= max(sw0, 1e-3f)
            var cv = 0f; var vs = 0f; var vm = 0f
            for (i in s.indices) { val x = s[i] - ms; val y = midas.d[i] - mm2; cv += c[i] * x * y; vs += c[i] * x * x; vm += c[i] * y * y }
            val r = cv / sqrt(max(vs * vm, 1e-9f))
            val meanC0 = sw0 / s.size
            Log.i(TAG, "check: corr=$r meanConf=$meanC0")
            if (r < 0.3f || meanC0 < 0.1f) { Log.i(TAG, "stereo rejected - using the single-image depth"); return midas }
        }

        // line the model up with the stereo depth (scale + offset) where stereo is trustworthy, then blend
        var sw = 0f; var sx = 0f; var sy = 0f; var sxx = 0f; var sxy = 0f
        for (i in s.indices) { val wt = c[i]; sw += wt; sx += wt * midas.d[i]; sy += wt * s[i]; sxx += wt * midas.d[i] * midas.d[i]; sxy += wt * midas.d[i] * s[i] }
        val den = sw * sxx - sx * sx
        var a = if (abs(den) > 1e-6f) (sw * sxy - sx * sy) / den else 1f
        var b = if (sw > 1e-3f) (sy - a * sx) / sw else 0f
        if (a < 0.1f) { a = 1f; b = 0f }
        val cs = FloatArray(w * h); val tmp = FloatArray(w * h); box(c, w, h, 3, cs, tmp)
        val out = FloatArray(w * h)
        var meanC = 0f
        for (i in out.indices) {
            val pred = (a * midas.d[i] + b).coerceIn(0f, 1f)
            val k = ((cs[i] - 0.15f) / 0.4f).coerceIn(0f, 1f)
            out[i] = k * s[i] + (1f - k) * pred
            meanC += cs[i]
        }
        meanC /= out.size
        val fin = FloatArray(w * h); box(out, w, h, 1, fin, tmp)
        val (l2, h2) = pct(fin, null, 0.02f, 0.98f)
        for (i in fin.indices) fin[i] = ((fin[i] - l2) / max(h2 - l2, 1e-3f)).coerceIn(0f, 1f)
        Log.i(TAG, "fuse: sign=$sign fit a=$a b=$b meanConf=$meanC")
        if (debugDir != null) try {
            fun save(a2: FloatArray, name: String) {
                val bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bm.setPixels(IntArray(w * h) { val g = (a2[it].coerceIn(0f, 1f) * 255).toInt(); (0xFF shl 24) or (g shl 16) or (g shl 8) or g }, 0, w, 0, 0, w, h)
                File(debugDir, name).outputStream().use { bm.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            save(s, "depth_stereo.png"); save(midas.d, "depth_midas.png"); save(fin, "depth_fused.png"); save(c, "depth_conf.png")
        } catch (e: Exception) { Log.w(TAG, "debug save", e) }
        return DepthEstimator.Depth(w, h, fin)
    }
}
