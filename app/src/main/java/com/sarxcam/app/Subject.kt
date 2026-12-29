package com.sarxcam.app

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Finds "the object I'm focusing on" in a depth map: the connected area around a seed point whose depth is close to the focus depth. */
object Subject {
    /** Returns a soft 0..1 mask (w x h). All zeros if nothing near the seed matches. */
    fun flood(d: FloatArray, w: Int, h: Int, focus: Float, seedU: Float, seedV: Float, tol: Float): FloatArray {
        val out = FloatArray(w * h)
        val sx = (seedU * w).toInt().coerceIn(0, w - 1); val sy = (seedV * h).toInt().coerceIn(0, h - 1)
        // best starting pixel: closest to the focus depth in a small window around the seed
        var best = -1; var bestDelta = Float.MAX_VALUE
        for (dy in -6..6) for (dx in -6..6) {
            val x = sx + dx; val y = sy + dy
            if (x < 0 || y < 0 || x >= w || y >= h) continue
            val delta = abs(d[y * w + x] - focus)
            if (delta < bestDelta) { bestDelta = delta; best = y * w + x }
        }
        if (best < 0 || bestDelta > tol) return out
        val queue = IntArray(w * h); var head = 0; var tail = 0
        val seen = BooleanArray(w * h)
        queue[tail++] = best; seen[best] = true
        while (head < tail) {
            val i = queue[head++]
            out[i] = 1f
            val x = i % w; val y = i / w
            if (x > 0) tryAdd(d, focus, tol, i - 1, seen, queue, tail).also { if (it) tail++ }
            if (x < w - 1) tryAdd(d, focus, tol, i + 1, seen, queue, tail).also { if (it) tail++ }
            if (y > 0) tryAdd(d, focus, tol, i - w, seen, queue, tail).also { if (it) tail++ }
            if (y < h - 1) tryAdd(d, focus, tol, i + w, seen, queue, tail).also { if (it) tail++ }
        }
        repeat(2) { boxBlur(out, w, h, 2) }
        return out
    }

    private fun tryAdd(d: FloatArray, focus: Float, tol: Float, j: Int, seen: BooleanArray, q: IntArray, tail: Int): Boolean {
        if (seen[j]) return false
        seen[j] = true
        if (abs(d[j] - focus) > tol) return false
        q[tail] = j
        return true
    }

    private fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int) {
        val tmp = FloatArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var c = 0
            for (k in max(0, x - r)..min(w - 1, x + r)) { s += a[y * w + k]; c++ }
            tmp[y * w + x] = s / c
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var c = 0
            for (k in max(0, y - r)..min(h - 1, y + r)) { s += tmp[k * w + x]; c++ }
            a[y * w + x] = s / c
        }
    }
}
