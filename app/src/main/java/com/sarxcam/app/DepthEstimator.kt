package com.sarxcam.app

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/** Monocular depth (MiDaS v2.1 small). Output is relative inverse depth: bigger = closer. */
object DepthEstimator {
    private const val TAG = "SarXcamDepth"
    class Depth(val w: Int, val h: Int, val d: FloatArray) // normalised 0..1, 1 = nearest

    private var interp: Interpreter? = null
    private var inW = 256
    private var inH = 256
    private var outW = 256
    private var outH = 256
    private var usingGpu = false

    @Synchronized
    private fun ensure(ctx: Context): Interpreter {
        interp?.let { return it }
        val fd = ctx.assets.openFd("midas_small.tflite")
        val buf = FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        var it: Interpreter? = null
        try {
            if (CompatibilityList().isDelegateSupportedOnThisDevice) {
                it = Interpreter(buf, Interpreter.Options().addDelegate(GpuDelegate()))
                usingGpu = true
            }
        } catch (e: Throwable) { Log.w(TAG, "GPU delegate failed, using CPU", e); it = null }
        if (it == null) it = Interpreter(buf, Interpreter.Options().setNumThreads(4))
        val ishape = it.getInputTensor(0).shape()   // [1,H,W,3]
        inH = ishape[1]; inW = ishape[2]
        val oshape = it.getOutputTensor(0).shape()
        outH = oshape[1]; outW = oshape[2]
        Log.i(TAG, "model ready gpu=$usingGpu in=${inW}x$inH out=${outW}x$outH")
        interp = it
        return it
    }

    @Synchronized
    fun run(ctx: Context, src: Bitmap): Depth {
        val t0 = System.currentTimeMillis()
        val ip = ensure(ctx)
        val small = Bitmap.createScaledBitmap(src, inW, inH, true)
        val px = IntArray(inW * inH); small.getPixels(px, 0, inW, 0, 0, inW, inH)
        val input = ByteBuffer.allocateDirect(inW * inH * 3 * 4).order(ByteOrder.nativeOrder())
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f); val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        for (p in px) {
            input.putFloat((((p shr 16) and 255) / 255f - mean[0]) / std[0])
            input.putFloat((((p shr 8) and 255) / 255f - mean[1]) / std[1])
            input.putFloat(((p and 255) / 255f - mean[2]) / std[2])
        }
        input.rewind()
        val out = ByteBuffer.allocateDirect(outW * outH * 4).order(ByteOrder.nativeOrder())
        ip.run(input, out)
        out.rewind()
        val d = FloatArray(outW * outH) { out.float }
        // robust normalise to 0..1 with 2nd / 98th percentile
        val sorted = d.copyOf(); sorted.sort()
        val lo = sorted[(sorted.size * 0.02f).toInt()]; val hi = sorted[(sorted.size * 0.98f).toInt()]
        val range = maxOf(1e-6f, hi - lo)
        for (i in d.indices) d[i] = ((d[i] - lo) / range).coerceIn(0f, 1f)
        Log.i(TAG, "depth done in ${System.currentTimeMillis() - t0} ms (gpu=$usingGpu)")
        return Depth(outW, outH, d)
    }
}
