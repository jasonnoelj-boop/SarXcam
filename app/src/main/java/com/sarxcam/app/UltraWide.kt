package com.sarxcam.app

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.max

/**
 * The 0.6x lens. Android's public camera list hides it, but camera id "2" (15.6 mm equivalent) can be opened directly
 * with the Camera2 API. CameraX cannot see it, so this is a small separate engine for photo and video.
 */
class UltraWideCamera(private val ctx: Context, private val view: TextureView) {

    interface Callback {
        fun onPreviewStarted()
        fun onError(message: String)
        fun onPhoto(uri: Uri?)
        fun onRecordingStarted()
        fun onRecordingSaved(uri: Uri?)
    }

    companion object {
        private const val TAG = "SarXcamUltra"
        const val ID = "2"
        /** How wide the lens is compared with the main one. 15.6 mm / 26.1 mm = 0.6. */
        const val BASE_ZOOM = 0.6f

        private fun equivFocal(c: CameraCharacteristics): Float {
            val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
            val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
            return 43.27f / Math.hypot(sensor.width.toDouble(), sensor.height.toDouble()).toFloat() * f
        }

        /** True if the phone has a back camera noticeably wider than the main one. */
        fun isAvailable(ctx: Context): Boolean = try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val wide = cm.getCameraCharacteristics(ID); val main = cm.getCameraCharacteristics("0")
            wide.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                equivFocal(wide) in 1f..(equivFocal(main) * 0.8f)
        } catch (e: Throwable) { false }
    }

    var callback: Callback? = null
    @Volatile var zoomUser = BASE_ZOOM
    @Volatile var aeIndex = 0
    @Volatile var recording = false
    /** Saved-photo crop (width / height of the upright picture); null keeps the full 4:3 frame. */
    @Volatile var photoCropAspect: Float? = null
    @Volatile var deviceDeg = 0

    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("ultrawide").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private lateinit var chars: CameraCharacteristics
    private var previewSize = Size(1440, 1080)
    private var jpegSize = Size(3264, 2448)
    private var firstFrameSent = false
    private var stopped = false
    private var recorder: MediaRecorder? = null
    private var recFd: ParcelFileDescriptor? = null
    private var recUri: Uri? = null
    private var recWithAudio = true

    val sensorOrientation get() = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val aeRange: Range<Int> get() = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val aeStep: Float get() = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.1f

    // ------------------------------------------------------------------ open / close
    fun start() { stopped = false; handler.post { openWithRetry(0) } }

    @SuppressLint("MissingPermission")
    private fun openWithRetry(attempt: Int) {
        if (stopped) return
        try {
            chars = cm.getCameraCharacteristics(ID)
            pickSizes()
            cm.openCamera(ID, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { if (stopped) { d.close(); return }; device = d; createPreviewSession() }
                override fun onDisconnected(d: CameraDevice) { d.close(); if (device === d) device = null }
                override fun onError(d: CameraDevice, error: Int) {
                    d.close(); if (device === d) device = null
                    // error 2 = still in use: the main camera is shutting down, give it a moment
                    if (!stopped && attempt < 10) handler.postDelayed({ openWithRetry(attempt + 1) }, 350)
                    else callback?.onError("camera error $error")
                }
            }, handler)
        } catch (e: Throwable) {
            Log.w(TAG, "open failed (attempt $attempt)", e)
            if (!stopped && attempt < 10) handler.postDelayed({ openWithRetry(attempt + 1) }, 350) else callback?.onError(e.message ?: "open failed")
        }
    }

    /** Releases the camera; [done] runs once it is really closed, so CameraX can take the main lens back. */
    fun stop(done: (() -> Unit)? = null) {
        stopped = true
        handler.post {
            try { if (recording) finishRecording(false) } catch (e: Throwable) { }
            try { session?.stopRepeating() } catch (e: Throwable) { }
            try { session?.close() } catch (e: Throwable) { }
            session = null
            try { reader?.close() } catch (e: Throwable) { }
            reader = null
            try { device?.close() } catch (e: Throwable) { }
            device = null
            previewSurface?.release(); previewSurface = null
            handler.postDelayed({ done?.invoke() }, 250)
        }
    }

    fun release() { stop(); handler.postDelayed({ thread.quitSafely() }, 600) }

    private fun pickSizes() {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        fun is43(s: Size) = Math.abs(s.width * 3 - s.height * 4) <= 4
        map.getOutputSizes(SurfaceTexture::class.java)?.filter { is43(it) && it.width <= 1920 }?.maxByOrNull { it.width * it.height }?.let { previewSize = it }
        map.getOutputSizes(ImageFormat.JPEG)?.filter { is43(it) }?.maxByOrNull { it.width * it.height }?.let { jpegSize = it }
        Log.i(TAG, "preview=$previewSize jpeg=$jpegSize sensorOrientation=$sensorOrientation")
    }

    // ------------------------------------------------------------------ preview
    private fun createPreviewSession() {
        val d = device ?: return
        val st = view.surfaceTexture
        if (st == null) {
            view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) { handler.post { createPreviewSession() } }
                override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
                override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
            }
            return
        }
        try {
            try { session?.close() } catch (e: Throwable) { }
            st.setDefaultBufferSize(previewSize.width, previewSize.height)
            previewSurface?.release()
            val ps = Surface(st); previewSurface = ps
            reader?.close()
            val r = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
            r.setOnImageAvailableListener({ rd -> onJpeg(rd) }, handler); reader = r
            val outs = listOf(OutputConfiguration(ps), OutputConfiguration(r.surface))
            d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, executor, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { if (stopped) { s.close(); return }; session = s; startPreviewRequest() }
                override fun onConfigureFailed(s: CameraCaptureSession) { callback?.onError("session configuration failed") }
            }))
        } catch (e: Throwable) { callback?.onError(e.message ?: "preview failed") }
    }

    private fun applyCommon(b: CaptureRequest.Builder) {
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        val af = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (af != null && af.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, aeIndex.coerceIn(aeRange.lower, aeRange.upper))
        b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        val ratio = (zoomUser / BASE_ZOOM).coerceIn(1f, 10f)
        if (android.os.Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
        else {
            val a = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
            val w = (a.width() / ratio).toInt(); val h = (a.height() / ratio).toInt()
            b.set(CaptureRequest.SCALER_CROP_REGION, Rect(a.centerX() - w / 2, a.centerY() - h / 2, a.centerX() + w / 2, a.centerY() + h / 2))
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            if (!firstFrameSent) { firstFrameSent = true; callback?.onPreviewStarted() }
        }
    }

    private fun startPreviewRequest() {
        val d = device ?: return; val s = session ?: return; val ps = previewSurface ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW); b.addTarget(ps); applyCommon(b)
            previewBuilder = b
            s.setRepeatingRequest(b.build(), previewCallback, handler)
        } catch (e: Throwable) { callback?.onError(e.message ?: "preview request failed") }
    }

    private fun refreshRequest() {
        handler.post {
            try {
                val b = previewBuilder ?: return@post; val s = session ?: return@post
                applyCommon(b); s.setRepeatingRequest(b.build(), previewCallback, handler)
            } catch (e: Throwable) { }
        }
    }

    fun setZoom(z: Float) { zoomUser = z; refreshRequest() }
    fun setExposure(i: Int) { aeIndex = i; refreshRequest() }

    // ------------------------------------------------------------------ photo
    fun capture() {
        handler.post {
            try {
                val d = device ?: return@post; val s = session ?: return@post; val r = reader ?: return@post
                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(r.surface); applyCommon(b)
                b.set(CaptureRequest.JPEG_ORIENTATION, (sensorOrientation + deviceDeg) % 360)
                b.set(CaptureRequest.JPEG_QUALITY, 96.toByte())
                lastOrientation = (sensorOrientation + deviceDeg) % 360
                s.capture(b.build(), null, handler)
            } catch (e: Throwable) { callback?.onError(e.message ?: "capture failed") }
        }
    }

    @Volatile private var lastOrientation = 90

    private fun onJpeg(rd: ImageReader) {
        val img = try { rd.acquireNextImage() } catch (e: Throwable) { null } ?: return
        val bytes = try { val buf = img.planes[0].buffer; ByteArray(buf.remaining()).also { buf.get(it) } } finally { img.close() }
        val uri = try { savePhoto(bytes) } catch (e: Throwable) { Log.e(TAG, "save failed", e); null }
        callback?.onPhoto(uri)
    }

    private fun savePhoto(bytes: ByteArray): Uri? {
        var out = bytes
        val aspect = photoCropAspect
        if (aspect != null) {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            val rot = Matrix().apply { postRotate(lastOrientation.toFloat()) }
            val up = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, rot, true)
            var w = up.width; var h = (w / aspect).toInt()
            if (h > up.height) { h = up.height; w = (h * aspect).toInt() }
            val crop = Bitmap.createBitmap(up, (up.width - w) / 2, (up.height - h) / 2, w, h)
            val bos = ByteArrayOutputStream(); crop.compress(Bitmap.CompressFormat.JPEG, 95, bos); out = bos.toByteArray()
        }
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "SarXcam_${stamp()}_UW.jpg"); put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SarXcam"); put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
        ctx.contentResolver.openOutputStream(uri)!!.use { it.write(out) }
        cv.clear(); cv.put(MediaStore.Images.Media.IS_PENDING, 0); ctx.contentResolver.update(uri, cv, null, null)
        return uri
    }

    // ------------------------------------------------------------------ video
    fun startRecording(withAudio: Boolean, displayRotation: Int) {
        handler.post {
            val d = device ?: return@post; val ps = previewSurface ?: return@post
            try {
                recWithAudio = withAudio
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val size = map?.getOutputSizes(MediaRecorder::class.java)?.filter { it.width * 9 == it.height * 16 && it.width <= 1920 }?.maxByOrNull { it.width } ?: Size(1920, 1080)
                val cv = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "SarXcam_${stamp()}_UW.mp4"); put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/SarXcam"); put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: throw IllegalStateException("insert failed")
                val pfd = ctx.contentResolver.openFileDescriptor(uri, "w") ?: throw IllegalStateException("no file")
                recUri = uri; recFd = pfd
                val hint = (sensorOrientation + deviceDeg) % 360   // follows how the phone is held, like the photo path
                val rec = MediaRecorder(ctx).apply {
                    if (withAudio) setAudioSource(MediaRecorder.AudioSource.MIC)
                    setVideoSource(MediaRecorder.VideoSource.SURFACE)
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4); setOutputFile(pfd.fileDescriptor)
                    setVideoEncodingBitRate(14_000_000); setVideoFrameRate(30); setVideoSize(size.width, size.height)
                    setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                    if (withAudio) { setAudioEncoder(MediaRecorder.AudioEncoder.AAC); setAudioEncodingBitRate(128_000); setAudioSamplingRate(48_000) }
                    setOrientationHint(hint); prepare()
                }
                recorder = rec
                try { session?.close() } catch (e: Throwable) { }
                val outs = listOf(OutputConfiguration(ps), OutputConfiguration(rec.surface))
                d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, executor, object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        try {
                            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD); b.addTarget(ps); b.addTarget(rec.surface); applyCommon(b)
                            previewBuilder = b
                            s.setRepeatingRequest(b.build(), previewCallback, handler)
                            rec.start(); recording = true; callback?.onRecordingStarted()
                        } catch (e: Throwable) { callback?.onError(e.message ?: "recording failed"); finishRecording(false) }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) { callback?.onError("recording session failed"); finishRecording(false) }
                }))
            } catch (e: Throwable) { Log.e(TAG, "start recording", e); callback?.onError(e.message ?: "recording failed"); finishRecording(false) }
        }
    }

    fun stopRecording() { handler.post { finishRecording(true) } }

    private fun finishRecording(restartPreview: Boolean) {
        val wasRecording = recording
        recording = false
        try { session?.stopRepeating(); session?.abortCaptures() } catch (e: Throwable) { }
        try { if (wasRecording) recorder?.stop() } catch (e: RuntimeException) { Log.w(TAG, "recorder stop", e) }
        try { recorder?.release() } catch (e: Throwable) { }
        recorder = null
        try { recFd?.close() } catch (e: Throwable) { }; recFd = null
        val uri = recUri; recUri = null
        if (uri != null) {
            if (wasRecording) {
                val cv = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                try { ctx.contentResolver.update(uri, cv, null, null) } catch (e: Throwable) { }
            } else try { ctx.contentResolver.delete(uri, null, null) } catch (e: Throwable) { }
        }
        if (wasRecording) callback?.onRecordingSaved(uri)
        if (restartPreview && !stopped) { firstFrameSent = true; createPreviewSession() }
    }

    // ------------------------------------------------------------------ display
    /** Fits the camera picture to the view: centre-crop in portrait, the classic rotate-and-fill in landscape. */
    fun updateTransform(vw: Int, vh: Int, rotation: Int) {
        if (vw == 0 || vh == 0) return
        val m = Matrix()
        val pw = previewSize.width.toFloat(); val ph = previewSize.height.toFloat()
        val cx = vw / 2f; val cy = vh / 2f
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            val viewRect = RectF(0f, 0f, vw.toFloat(), vh.toFloat()); val bufferRect = RectF(0f, 0f, ph, pw)
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
            m.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = max(vh / ph, vw / pw)
            m.postScale(scale, scale, cx, cy); m.postRotate(90f * (rotation - 2), cx, cy)
        } else {
            val contentAspect = ph / pw; val viewAspect = vw.toFloat() / vh
            if (viewAspect < contentAspect) m.postScale(contentAspect / viewAspect, 1f, cx, cy) else m.postScale(1f, viewAspect / contentAspect, cx, cy)
            if (rotation == Surface.ROTATION_180) m.postRotate(180f, cx, cy)
        }
        view.setTransform(m)
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
}
