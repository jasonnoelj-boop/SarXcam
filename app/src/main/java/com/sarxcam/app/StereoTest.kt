package com.sarxcam.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Diagnostic: can this phone deliver main (0) and ultra-wide (2) frames at the same time, for stereo depth? Results go to logcat (tag SarXcamStereo). */
object StereoTest {
    private const val TAG = "SarXcamStereo"

    @SuppressLint("MissingPermission")
    fun run(ctx: Context) {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        Log.i(TAG, "ids=${cm.cameraIdList.toList()}")
        if (android.os.Build.VERSION.SDK_INT >= 30) Log.i(TAG, "concurrent camera id sets=${cm.concurrentCameraIds}")
        val chars = try { cm.getCameraCharacteristics("4") } catch (e: Exception) { Log.i(TAG, "no logical camera 4: $e"); return }
        val phys = chars.physicalCameraIds
        Log.i(TAG, "logical 4 physical ids=$phys")
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val yuv = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
        Log.i(TAG, "logical yuv sizes (first 8)=${yuv.take(8)}")
        // sizes per physical camera
        for (p in phys) try {
            val pm = cm.getCameraCharacteristics(p).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            Log.i(TAG, "physical $p yuv sizes (first 6)=${pm?.getOutputSizes(ImageFormat.YUV_420_888)?.take(6)}")
        } catch (e: Exception) { Log.i(TAG, "physical $p chars: $e") }

        val size = yuv.firstOrNull { it.width == 640 && it.height == 480 } ?: yuv.minByOrNull { it.width * it.height } ?: Size(640, 480)
        val pair = phys.toList().filter { it == "0" || it == "2" }
        if (pair.size < 2) { Log.i(TAG, "RESULT: logical camera 4 does not expose both 0 and 2 ($phys)"); return }

        val ht = HandlerThread("stereo").also { it.start() }
        val h = Handler(ht.looper)
        val counts = pair.associateWith { AtomicInteger(0) }
        val readers = pair.associateWith { ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4) }
        for ((id, r) in readers) r.setOnImageAvailableListener({ it.acquireLatestImage()?.let { im -> counts[id]!!.incrementAndGet(); im.close() } }, h)

        var dev: CameraDevice? = null
        // our own preview may still be shutting down: retry while the camera reports "in use" (error 2)
        for (attempt in 1..8) {
            val opened = CountDownLatch(1); var err = 0
            try {
                cm.openCamera("4", object : CameraDevice.StateCallback() {
                    override fun onOpened(c: CameraDevice) { dev = c; opened.countDown() }
                    override fun onDisconnected(c: CameraDevice) { c.close(); err = -1; opened.countDown() }
                    override fun onError(c: CameraDevice, e: Int) { c.close(); err = e; opened.countDown() }
                }, h)
            } catch (e: Exception) { Log.i(TAG, "open logical 4 threw: $e"); ht.quitSafely(); return }
            opened.await(6, TimeUnit.SECONDS)
            Log.i(TAG, "open logical 4 attempt $attempt: ${if (dev != null) "SUCCESS" else "error $err"}")
            if (dev != null) break
            Thread.sleep(700)
        }
        if (dev == null) { Log.i(TAG, "RESULT: could not open logical camera 4 after retries"); ht.quitSafely(); return }
        val d = dev!!

        // one output per physical camera
        val outs = pair.map { id -> OutputConfiguration(readers[id]!!.surface).also { it.setPhysicalCameraId(id) } }
        val ready = CountDownLatch(1); var session: CameraCaptureSession? = null
        val sc = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, Executors.newSingleThreadExecutor(), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) { session = s; Log.i(TAG, "session CONFIGURED with physical streams $pair"); ready.countDown() }
            override fun onConfigureFailed(s: CameraCaptureSession) { Log.i(TAG, "session configure FAILED"); ready.countDown() }
        })
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) Log.i(TAG, "isSessionConfigurationSupported=${d.isSessionConfigurationSupported(sc)}")
        } catch (e: Exception) { Log.i(TAG, "isSessionConfigurationSupported threw: $e") }
        try { d.createCaptureSession(sc) } catch (e: Exception) { Log.i(TAG, "createCaptureSession threw: $e") }
        ready.await(6, TimeUnit.SECONDS)
        val s = session
        if (s != null) {
            val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { for (r in readers.values) addTarget(r.surface) }.build()
            val tsMain = ArrayList<Long>(); val tsWide = ArrayList<Long>()
            s.setRepeatingRequest(req, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(sess: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    val ids = result.physicalCameraResults.keys
                    synchronized(tsMain) { if (tsMain.size < 5) tsMain.add(result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) }
                    if (tsWide.isEmpty()) Log.i(TAG, "physical results present for $ids")
                    synchronized(tsWide) { if (tsWide.size < 1) tsWide.add(1L) }
                }
            }, h)
            Thread.sleep(3000)
            Log.i(TAG, "frames in 3s: " + counts.entries.joinToString { "${it.key}=${it.value.get()}" })
            val a = counts[pair[0]]!!.get(); val b = counts[pair[1]]!!.get()
            Log.i(TAG, if (a > 10 && b > 10) "RESULT: BOTH cameras stream together (${pair[0]}=$a, ${pair[1]}=$b frames / 3s) - stereo depth is possible"
                       else "RESULT: session opened but only partial frames (${pair[0]}=$a, ${pair[1]}=$b)")
            try { s.close() } catch (e: Exception) { }
        } else Log.i(TAG, "RESULT: the phone refused two physical streams from logical 4")
        d.close(); for (r in readers.values) r.close(); ht.quitSafely()
    }
}
