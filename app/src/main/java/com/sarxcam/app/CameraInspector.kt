package com.sarxcam.app

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import kotlin.math.atan

/** Logs everything a normal third-party app can see about the phone's cameras (tag: SarXcamCam). */
object CameraInspector {
    fun dump(ctx: Context) {
        val tag = "SarXcamCam"
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            Log.i(tag, "camera ids: ${cm.cameraIdList.joinToString()}  concurrent: ${cm.concurrentCameraIds}")
            for (id in cm.cameraIdList) describe(cm, id, tag, false)
            // Probe ids the public list hides (vendors often keep the ultra-wide there)
            for (id in listOf("2", "3", "4", "5", "6", "7", "20", "21", "22", "40", "41", "42", "50", "51", "52", "61", "62")) {
                try { describe(cm, id, tag, false); Log.i(tag, "PROBE id $id is readable") } catch (e: Throwable) { Log.i(tag, "probe id $id: ${e.javaClass.simpleName}") }
            }
        } catch (e: Throwable) { Log.e(tag, "inspect failed", e) }
        openTest(ctx, cm, tag)
    }

    /** Can a normal app actually open the hidden cameras? (readable characteristics do not guarantee it) */
    @android.annotation.SuppressLint("MissingPermission")
    fun openTest(ctx: Context, cm: CameraManager, tag: String) {
        if (ctx.checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) { Log.i(tag, "open test skipped: no camera permission"); return }
        val ht = android.os.HandlerThread("open-test").also { it.start() }
        val h = android.os.Handler(ht.looper)
        for (id in listOf("2", "4", "3")) {
            val latch = java.util.concurrent.CountDownLatch(1)
            try {
                cm.openCamera(id, object : android.hardware.camera2.CameraDevice.StateCallback() {
                    override fun onOpened(c: android.hardware.camera2.CameraDevice) { Log.i(tag, "OPEN id $id: SUCCESS"); c.close(); latch.countDown() }
                    override fun onDisconnected(c: android.hardware.camera2.CameraDevice) { Log.i(tag, "OPEN id $id: disconnected"); c.close(); latch.countDown() }
                    override fun onError(c: android.hardware.camera2.CameraDevice, e: Int) { Log.i(tag, "OPEN id $id: error $e"); c.close(); latch.countDown() }
                }, h)
                latch.await(4, java.util.concurrent.TimeUnit.SECONDS)
            } catch (e: Throwable) { Log.i(tag, "OPEN id $id: ${e.javaClass.simpleName}: ${e.message}") }
            Thread.sleep(400)
        }
        ht.quitSafely()
    }

    private fun describe(cm: CameraManager, id: String, tag: String, physical: Boolean) {
        val c = cm.getCameraCharacteristics(id)
        val facing = when (c.get(CameraCharacteristics.LENS_FACING)) { 0 -> "front"; 1 -> "back"; else -> "external" }
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString() ?: "?"
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pix = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val ap = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.joinToString() ?: "?"
        val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
        val level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.joinToString() ?: ""
        val zoom = if (android.os.Build.VERSION.SDK_INT >= 30) c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.toString() else "n/a"
        var fov = "?"
        if (sensor != null && c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.isNotEmpty() == true) {
            val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!![0]
            val equiv = 43.27f / Math.hypot(sensor.width.toDouble(), sensor.height.toDouble()).toFloat() * f
            fov = "35mm-equiv %.1fmm".format(equiv)
        }
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpeg = map?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }
        val depth = map?.getOutputSizes(ImageFormat.DEPTH16)?.joinToString()
        val depthCloud = map?.getOutputSizes(ImageFormat.DEPTH_POINT_CLOUD)?.joinToString()
        Log.i(tag, "${if (physical) "  physical" else "camera"} $id: $facing focal=$focal ($fov) sensor=$sensor pixels=$pix aperture=$ap minFocus=$minFocus hwLevel=$level zoom=$zoom")
        Log.i(tag, "    caps=[$caps] (8=DEPTH_OUTPUT, 11=LOGICAL_MULTI_CAMERA, 18=ULTRA_HIGH_RES) maxJpeg=$jpeg depth16=$depth depthCloud=$depthCloud")
        val vendorKeys = c.keys.map { it.name }.filter { !it.startsWith("android.") }
        if (vendorKeys.isNotEmpty()) Log.i(tag, "    vendor keys: ${vendorKeys.joinToString()}")
        if (!physical && android.os.Build.VERSION.SDK_INT >= 28) {
            val phys = c.physicalCameraIds
            if (phys.isNotEmpty()) {
                Log.i(tag, "    logical camera made of physical ids: ${phys.joinToString()}")
                for (p in phys) try { describe(cm, p, tag, true) } catch (e: Throwable) { Log.w(tag, "    cannot read physical $p: ${e.message}") }
            }
        }
    }
}
