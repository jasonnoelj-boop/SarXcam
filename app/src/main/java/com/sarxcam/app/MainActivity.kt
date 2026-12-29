package com.sarxcam.app

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.net.Uri
import android.view.TextureView
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.view.*
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.core.Camera
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity(), SensorEventListener {
    private val TAG = "SarXcam"
    private lateinit var prefs: Prefs
    private lateinit var root: FrameLayout
    private lateinit var container: FrameLayout
    private lateinit var previewView: PreviewView
    private lateinit var overlay: GuideOverlayView
    private lateinit var levelView: LevelView
    private lateinit var topBar: LinearLayout
    private lateinit var bottomPanel: LinearLayout
    private lateinit var controls: LinearLayout
    private lateinit var zoomText: TextView
    private lateinit var timerText: TextView
    private lateinit var fRow: LinearLayout
    private lateinit var fLabelText: TextView
    private lateinit var fSeek: SeekBar
    private lateinit var shutterInner: View
    private lateinit var modeViews: Map<Mode, TextView>
    private lateinit var busyText: TextView
    private lateinit var exposure: ExposureSliderView
    private lateinit var ratioChip: TextView
    private lateinit var shutterRow: LinearLayout
    private lateinit var centerBox: LinearLayout
    private var previewUc: Preview? = null
    private var videoQualities: List<Quality> = listOf(Quality.FHD, Quality.HD)
    private var videoFpsOptions: List<Int> = listOf(30)
    private val exposureHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val hideExposure = Runnable { exposure.animate().alpha(0f).setDuration(250).withEndAction { exposure.visibility = View.GONE }.start() }
    private var dispRot = 0
    // 0.6x ultra-wide (separate Camera2 engine)
    private lateinit var ultraView: TextureView
    private lateinit var switchSnap: ImageView
    private lateinit var sheen: GlassSheenView
    private var ultra: UltraWideCamera? = null
    private var useUltra = false
    private var ultraAvailable = false
    private var lensSwitching = false
    private var lastLensSwitch = 0L
    private var glassAnim: android.animation.ValueAnimator? = null
    private var ultraRecStart = 0L
    private lateinit var zoomSlider: ZoomSliderView
    private var desiredZoom = 1f                         // survives mode switches and re-binds
    private var zoomAnim: android.animation.ValueAnimator? = null
    private var zoomLive: androidx.lifecycle.LiveData<androidx.camera.core.ZoomState>? = null
    private var zoomObs: androidx.lifecycle.Observer<androidx.camera.core.ZoomState>? = null
    private var cropProc: CropEffectProcessor? = null
    private var lastDeviceLandscape = false
    private var cropPanel: View? = null
    private var pendingZoom: Float? = null                  // zoom we asked the new camera for; its earlier 1.0 state is ignored until it reports this
    private var bindGen = 0                                  // bumps on every bind so callbacks of an old camera are ignored
    private var lensChanged = false                          // front/back was flipped: re-validate the zoom on the new camera
    private val zoomHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val hideZoom = Runnable { zoomSlider.animate().alpha(0f).setDuration(250).withEndAction { zoomSlider.visibility = View.GONE }.start() }
    private var insT = 0; private var insB = 0; private var insL = 0; private var insR = 0   // system bars + camera cut-out, in px
    private lateinit var guidesIconView: View
    private var vpDrag = -1
    private lateinit var ambient: ImageView
    private lateinit var lens: View
    private lateinit var modesRow: LinearLayout
    private lateinit var modeBar: LinearLayout
    private lateinit var fDial: FStopDial
    private lateinit var fBadge: TextView
    private lateinit var flashIcon: IconView
    private lateinit var cropChip: TextView
    private lateinit var thumb: ImageView
    private var lastUri: android.net.Uri? = null
    private var flashState = 0
    private lateinit var zoomPill: LinearLayout
    private val zoomItems = mutableListOf<Pair<Float, TextView>>()
    private var tapX = -1f
    private var tapY = -1f
    private val isVideo get() = mode == Mode.VIDEO || mode == Mode.CINEMATIC
    private var processor: PortraitEffectProcessor? = null
    private var analysis: ImageAnalysis? = null

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var mode = Mode.PHOTO
    private val bg = Executors.newSingleThreadExecutor()
    private var busy = false
    private var smoothRoll = 0f
    private var smoothPitch = 0f
    private lateinit var sensors: SensorManager
    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var tapDetector: GestureDetector
    private val dp get() = resources.displayMetrics.density
    private fun dpi(v: Int) = (v * dp).toInt()

    private val permLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.CAMERA] == true || hasPerm(Manifest.permission.CAMERA)) startCamera()
        else Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show()
    }

    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                ultra?.deviceDeg = when { o >= 315 || o < 45 -> 0; o < 135 -> 90; o < 225 -> 180; else -> 270 }
                val r = when {
                    o >= 315 || o < 45 -> Surface.ROTATION_0
                    o < 135 -> Surface.ROTATION_270
                    o < 225 -> Surface.ROTATION_180
                    else -> Surface.ROTATION_90
                }
                imageCapture?.targetRotation = r
                if (recording == null) { val l = (r == Surface.ROTATION_90 || r == Surface.ROTATION_270); if (l != lastDeviceLandscape) { lastDeviceLandscape = l; cropProc?.landscape = l; runOnUiThread { refreshCanvas() } } }   // latched for the whole recording
                videoCapture?.targetRotation = r
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        mode = Mode.values()[prefs.modeIdx.coerceIn(0, Mode.values().size - 1)]
        sensors = getSystemService(SENSOR_SERVICE) as SensorManager
        buildUi()
        ThermalGovernor.start(applicationContext)
        ultraAvailable = UltraWideCamera.isAvailable(this)
        previewView.previewStreamState.observe(this) { if (it == PreviewView.StreamState.STREAMING && lensSwitching && !useUltra) glassSnapshotOut() }
        // edge-to-edge: the app draws behind the status bar, navigation bar and camera cut-out
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT; window.navigationBarColor = Color.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= 29) { window.isNavigationBarContrastEnforced = false; window.isStatusBarContrastEnforced = false }
        window.attributes = window.attributes.also {
            it.layoutInDisplayCutoutMode = if (android.os.Build.VERSION.SDK_INT >= 30) android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val b = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())
            if (b.top != insT || b.bottom != insB || b.left != insL || b.right != insR) { insT = b.top; insB = b.bottom; insL = b.left; insR = b.right; applyOrientation() }
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(root)
        if (intent.hasExtra("ratio")) prefs.ratioIdx = intent.getIntExtra("ratio", 0)
        if (intent.hasExtra("mode")) { prefs.modeIdx = intent.getIntExtra("mode", 0); mode = Mode.values()[prefs.modeIdx.coerceIn(0, Mode.values().size - 1)]; selectMode(mode, rebind = false) }
        if (intent.getBooleanExtra("stereotest", false)) window.decorView.postDelayed({
            provider?.unbindAll()
            Thread { StereoTest.run(applicationContext); runOnUiThread { bindCamera() } }.start()
        }, 4000)
        if (intent.getBooleanExtra("opentest", false)) window.decorView.postDelayed({
            provider?.unbindAll()      // release our own preview so the hidden cameras are not "in use"
            Thread { CameraInspector.openTest(applicationContext, getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager, "SarXcamCam"); runOnUiThread { bindCamera() } }.start()
        }, 5000)
        if (intent.hasExtra("front")) prefs.front = intent.getBooleanExtra("front", false)
        if (intent.hasExtra("zoom")) window.decorView.postDelayed({ userZoom(intent.getFloatExtra("zoom", 1f), false) }, 3500)
        if (intent.getBooleanExtra("shoot2", false)) window.decorView.postDelayed({ onShutter() }, 15000)
        if (intent.hasExtra("zoom2")) window.decorView.postDelayed({ userZoom(intent.getFloatExtra("zoom2", 1f), false) }, 18000)
        for (ms in listOf(7000L, 11000L, 15000L)) if (intent.getBooleanExtra("flip", false)) window.decorView.postDelayed({ prefs.front = !prefs.front; lensChanged = true; zoomAnim?.cancel(); updateZoomAvailability(); if (useUltra) { desiredZoom = 1f; stopUltraThenBind() } else bindCamera() }, ms)
        if (intent.hasExtra("cflip")) prefs.liveCropFlip = intent.getBooleanExtra("cflip", false)
        StereoDepth.debugDir = getExternalFilesDir(null)   // last depth maps are kept for inspection
        if (intent.hasExtra("stereo")) prefs.stereoDepth = intent.getBooleanExtra("stereo", true)
        if (intent.getBooleanExtra("panel", false)) window.decorView.postDelayed({ toggleCropPanel() }, 4500)
        if (intent.hasExtra("crop1")) window.decorView.postDelayed({ prefs.liveCropIdx = intent.getIntExtra("crop1", 0); cropProc?.setCrop(LIVE_CROPS[prefs.liveCropIdx].second, 0); applyOverlayPrefs() }, 11000)
        if (intent.hasExtra("crop2")) window.decorView.postDelayed({ prefs.liveCropIdx = intent.getIntExtra("crop2", 0); cropProc?.setCrop(LIVE_CROPS[prefs.liveCropIdx].second, 1000); applyOverlayPrefs() }, 14000)
        if (intent.getBooleanExtra("stop4", false)) window.decorView.postDelayed({ onShutter() }, 19000)
        if (intent.getBooleanExtra("extract", false)) window.decorView.postDelayed({
            bg.execute {
                try {
                    val v = MediaRepo.query(this).first { it.isVideo }
                    val r = android.media.MediaMetadataRetriever(); r.setDataSource(this, v.uri)
                    Log.i(TAG, "extract video ${r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)}x${r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)} rot=${r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)} dur=${r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)}")
                    for (s in listOf(1, 2, 3, 4, 5, 6, 7, 8)) r.getFrameAtTime(s * 1_000_000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST)?.let { b ->
                        java.io.FileOutputStream(java.io.File(getExternalFilesDir(null), "f$s.jpg")).use { o -> b.compress(Bitmap.CompressFormat.JPEG, 70, o) }
                    }
                } catch (e: Exception) { Log.e(TAG, "extract", e) }
            }
        }, 25000)
        if (intent.getBooleanExtra("shoot", false)) window.decorView.postDelayed({ onShutter() }, 9000)
        // test hooks: adb shell am start -n com.sarxcam.app/.MainActivity --ez gallery true  |  --ei viewer 0
        if (intent.getBooleanExtra("guides", false)) window.decorView.post { showGuidesDialog() }
        if (intent.getBooleanExtra("settings", false)) window.decorView.post { showSettingsDialog() }
        if (intent.getBooleanExtra("gallery", false)) startActivity(android.content.Intent(this, GalleryActivity::class.java))
        if (intent.hasExtra("viewer")) startActivity(android.content.Intent(this, ViewerActivity::class.java).putExtra("index", intent.getIntExtra("viewer", 0)))
        Thread { CameraInspector.dump(applicationContext) }.start()
        applyOverlayPrefs()
        selectMode(mode, rebind = false)
        updateZoomAvailability()
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
            if (r - l != orr - ol || b - t != ob - ot) relayout()
        }
        if (hasPerm(Manifest.permission.CAMERA)) startCamera()
        else permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------- UI
    private fun tv(text: String, size: Float = 14f, color: Int = Color.WHITE) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color); gravity = Gravity.CENTER
    }

    private fun pill(text: String, onClick: () -> Unit) = tv(text, 14f).apply {
        setPadding(dpi(14), dpi(8), dpi(14), dpi(8))
        background = GradientDrawable().apply { cornerRadius = dpi(20).toFloat(); setColor(0x55FFFFFF) }
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        container = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        overlay = GuideOverlayView(this)
        levelView = LevelView(this)
        container.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        ultraView = TextureView(this).apply { visibility = View.GONE }
        container.addView(ultraView, FrameLayout.LayoutParams(-1, -1))
        switchSnap = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = View.GONE }
        container.addView(switchSnap, FrameLayout.LayoutParams(-1, -1))
        sheen = GlassSheenView(this)
        container.addView(sheen, FrameLayout.LayoutParams(-1, -1))
        container.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        container.addView(levelView, FrameLayout.LayoutParams(-1, -1))

        // zoom presets like the stock camera (digital zoom on the one back lens apps can use)
        zoomPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            background = Glass.make(this@MainActivity, 26f)
            setPadding(dpi(6), dpi(4), dpi(6), dpi(4))
        }
        for (z in listOf(0.6f, 1f, 2f, 3f, 4f, 6f)) {
            val tvz = tv(if (z == 1f) "1x" else if (z < 1f) "0.6" else z.toInt().toString(), 15f).apply {
                setPadding(dpi(12), dpi(8), dpi(12), dpi(8))
                setOnClickListener { userZoom(z, true) }
            }
            zoomItems.add(z to tvz); zoomPill.addView(tvz)
        }
        container.addView(zoomPill, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dpi(14) })
        ratioChip = tv("4:3", 13f).apply {
            setPadding(dpi(12), dpi(7), dpi(12), dpi(7)); background = Glass.make(this@MainActivity, 16f)
            setOnClickListener { cycleRatio() }
        }
        container.addView(ratioChip, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dpi(12), dpi(12), 0, 0) })
        exposure = ExposureSliderView(this).apply {
            visibility = View.GONE; alpha = 0f
            onIndex = { i -> if (useUltra) ultra?.setExposure(i) else camera?.cameraControl?.setExposureCompensationIndex(i) }
            onTouched = { exposureHandler.removeCallbacks(hideExposure); exposureHandler.postDelayed(hideExposure, 3500) }
        }
        container.addView(exposure, FrameLayout.LayoutParams(dpi(48), dpi(210), Gravity.TOP or Gravity.START))
        zoomSlider = ZoomSliderView(this).apply {
            visibility = View.GONE; alpha = 0f
            onZoom = { z -> userZoom(z, false) }
            onTouched = { zoomHandler.removeCallbacks(hideZoom); zoomHandler.postDelayed(hideZoom, 2500) }
        }
        container.addView(zoomSlider, FrameLayout.LayoutParams(dpi(300), dpi(46), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dpi(70) })

        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                userZoom(currentUserZoom() * d.scaleFactor, false)
                return true
            }
        })
        tapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (useUltra) { overlay.showFocus(e.x, e.y); showExposure(e.x, e.y); return true }
                val cam = camera ?: return true
                val pt = previewView.meteringPointFactory.createPoint(e.x, e.y)
                cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(pt).build())
                overlay.showFocus(e.x, e.y)
                showExposure(e.x, e.y)
                tapX = e.x / previewView.width; tapY = e.y / previewView.height
                return true
            }
        })
        overlay.showHandles = true
        overlay.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) vpDrag = overlay.hitVp(ev.x, ev.y)
            if (vpDrag >= 0) {
                if (ev.actionMasked == MotionEvent.ACTION_MOVE) overlay.moveVp(vpDrag, ev.x, ev.y)
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    prefs.vp1x = overlay.vp[0]; prefs.vp1y = overlay.vp[1]; prefs.vp2x = overlay.vp[2]; prefs.vp2y = overlay.vp[3]; prefs.vp3x = overlay.vp[4]; prefs.vp3y = overlay.vp[5]
                    vpDrag = -1
                }
                return@setOnTouchListener true
            }
            scaleDetector.onTouchEvent(ev)
            if (!scaleDetector.isInProgress) tapDetector.onTouchEvent(ev)
            true
        }

        // top bar
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(12), 0, dpi(12), 0)
        }
        zoomText = tv("1.0x", 14f, Color.rgb(255, 214, 0))
        timerText = tv("", 14f, Color.rgb(255, 80, 80)).apply { visibility = View.GONE }
        val spacer = { View(this).also { it.layoutParams = LinearLayout.LayoutParams(0, 1, 1f) } }
        flashIcon = IconView(this, IconView.Kind.FLASH).apply { setOnClickListener { cycleFlash() } }
        val guidesIcon = IconView(this, IconView.Kind.GUIDES).apply {
            setOnClickListener { showGuidesDialog() }
            setOnLongClickListener {
                prefs.guidesOn = !prefs.guidesOn; applyOverlayPrefs(); performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                Toast.makeText(this@MainActivity, if (prefs.guidesOn) "Guides on" else "Guides off", Toast.LENGTH_SHORT).show(); true
            }
        }
        guidesIconView = guidesIcon
        val menuIcon = IconView(this, IconView.Kind.MENU).apply { setOnClickListener { showSettingsDialog() } }
        val center = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; addView(timerText, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(8) }); addView(zoomText) }
        centerBox = center
        center.background = Glass.make(this, 18f); center.setPadding(dpi(14), dpi(8), dpi(14), dpi(8))
        fun glassBtn(v: View): View = FrameLayout(this).apply {
            v.background = Glass.make(this@MainActivity, 0f, oval = true)
            addView(v, FrameLayout.LayoutParams(dpi(46), dpi(46), Gravity.CENTER))
        }
        fun slot(v: View, w: Float = 1f, centered: Boolean = false) = topBar.addView(if (centered) FrameLayout(this).apply { addView(v, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)) } else v, LinearLayout.LayoutParams(0, -1, w))
        slot(glassBtn(flashIcon)); slot(center, 1.6f, centered = true); slot(glassBtn(guidesIcon)); slot(glassBtn(menuIcon))
        // bottom panel
        bottomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        }
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dpi(6), 0, dpi(18))
        }
        fDial = FStopDial(this).apply {
            setIndex(prefs.fIdx.coerceIn(0, F_STOPS.size - 1))
            onChange = { i -> prefs.fIdx = i; processor?.setFNumber(F_STOPS[i]); fBadge.text = fLabel(F_STOPS[i]).replace("f/", "ƒ ") }
        }
        fRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(fDial, LinearLayout.LayoutParams(-1, dpi(84)))
        }
        fBadge = tv(fLabel(F_STOPS[prefs.fIdx.coerceIn(0, F_STOPS.size - 1)]).replace("f/", "ƒ "), 14f, Color.rgb(255, 214, 0)).apply {
            setPadding(dpi(14), dpi(6), dpi(14), dpi(6)); visibility = View.GONE
            setOnClickListener { processor?.let { it.debugMode = (it.debugMode + 1) % 4 } }
            background = Glass.make(this@MainActivity, 16f)
        }
        container.addView(fBadge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dpi(10) })
        busyText = tv("", 13f, Color.WHITE)
        val modes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        modesRow = modes
        val mv = LinkedHashMap<Mode, TextView>()
        for (m in listOf(Mode.VIDEO, Mode.PHOTO, Mode.PORTRAIT, Mode.CINEMATIC)) {
            val t = tv(m.label.lowercase().replaceFirstChar { it.uppercase() }, 15f).apply {
                setPadding(dpi(11), dpi(9), dpi(11), dpi(9)); setOnClickListener { selectMode(m) }
            }
            mv[m] = t; modes.addView(t)
        }
        modeViews = mv
        cropChip = tv("", 16f).apply {
            setPadding(dpi(12), 0, dpi(12), 0); gravity = Gravity.CENTER
            setOnClickListener {
                if (mode == Mode.VIDEO) toggleCropPanel() else { prefs.cropIdx = (prefs.cropIdx + 1) % CropGuide.values().size; applyOverlayPrefs() }
            }
        }
        cropChip.background = Glass.make(this, 18f)
        lens = View(this).apply { background = Glass.make(this@MainActivity, 18f, strength = 2.4f) }
        val capsule = FrameLayout(this).apply {
            background = Glass.make(this@MainActivity, 24f); setPadding(dpi(4), dpi(3), dpi(4), dpi(3))
            addView(lens, FrameLayout.LayoutParams(dpi(10), dpi(38)).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START })
            addView(modes)
        }
        modeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            addView(capsule)
            addView(cropChip, LinearLayout.LayoutParams(-2, dpi(40)).apply { marginStart = dpi(8) })
        }
        val shutter = FrameLayout(this)
        val ring = View(this).apply {
            background = Glass.make(this@MainActivity, 0f, oval = true, strength = 1.6f)
        }
        shutterInner = View(this)
        setShutterStyle(false)
        shutter.addView(ring, FrameLayout.LayoutParams(dpi(78), dpi(78), Gravity.CENTER))
        shutter.addView(shutterInner, FrameLayout.LayoutParams(dpi(64), dpi(64), Gravity.CENTER))
        shutter.setOnClickListener { onShutter() }
        shutter.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.9f).scaleY(0.9f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(android.view.animation.OvershootInterpolator(3.2f)).start()
            }
            false
        }
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Glass.make(this@MainActivity, 0f, oval = true)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) { o.setOval(0, 0, v.width, v.height) }
            }
            clipToOutline = true
            setOnClickListener { startActivity(android.content.Intent(this@MainActivity, GalleryActivity::class.java)) }
        }
        val flip = IconView(this, IconView.Kind.FLIP).apply {
            background = Glass.make(this@MainActivity, 0f, oval = true)
            setOnClickListener { prefs.front = !prefs.front; lensChanged = true; zoomAnim?.cancel(); updateZoomAvailability(); if (useUltra) { desiredZoom = 1f; stopUltraThenBind() } else bindCamera() }
        }
        shutterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun cell(v: View, size: Int) = shutterRow.addView(FrameLayout(this).apply {
            addView(v, FrameLayout.LayoutParams(dpi(size), dpi(size), Gravity.CENTER))
        }, LinearLayout.LayoutParams(0, dpi(90), 1f))
        cell(thumb, 58); cell(shutter, 90); cell(flip, 58)
        bottomPanel.addView(busyText)
        container.addView(fRow, FrameLayout.LayoutParams(-1, dpi(84), Gravity.BOTTOM).apply { bottomMargin = dpi(8) })
        controls.addView(modeBar)
        controls.addView(shutterRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(4) })
        bottomPanel.addView(controls, LinearLayout.LayoutParams(-1, -2))
        ambient = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            if (android.os.Build.VERSION.SDK_INT >= 31) setRenderEffect(android.graphics.RenderEffect.createBlurEffect(45f, 45f, android.graphics.Shader.TileMode.CLAMP))
        }
        root.addView(ambient, FrameLayout.LayoutParams(-1, -1))
        root.addView(View(this).apply { setBackgroundColor(0x77000000) }, FrameLayout.LayoutParams(-1, -1))
        root.addView(container, FrameLayout.LayoutParams(-1, -1))
        root.addView(topBar, FrameLayout.LayoutParams(-1, dpi(64), Gravity.TOP))
        root.addView(bottomPanel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
        applyOrientation()
    }

    /** Keeps the zoom buttons, the f-stop dial and the ratio chip clear of the control bars, in every layout. */
    private fun positionOverlays() {
        root.post {
            val lp = container.layoutParams as? FrameLayout.LayoutParams ?: return@post
            val land = isLandscape; val full = effectiveRatio() == 2
            val overlap = if (land) 0 else maxOf(0, (lp.topMargin + container.height) - (root.height - bottomPanel.paddingBottom - controls.height))
            val showF = fRow.visibility == View.VISIBLE
            (zoomPill.layoutParams as FrameLayout.LayoutParams).bottomMargin = dpi(14) + overlap + (if (showF) dpi(90) else 0)
            (fRow.layoutParams as FrameLayout.LayoutParams).bottomMargin = dpi(8) + overlap
            val topClear = if (full && !land) insT + dpi(64) else if (full) insT else 0
            val leftClear = if (full && land) insL + dpi(76) else 0
            (ratioChip.layoutParams as FrameLayout.LayoutParams).apply { topMargin = dpi(12) + topClear; leftMargin = dpi(12) + leftClear }
            (fBadge.layoutParams as FrameLayout.LayoutParams).topMargin = dpi(10) + topClear
            (zoomSlider.layoutParams as FrameLayout.LayoutParams).apply { bottomMargin = (zoomPill.layoutParams as FrameLayout.LayoutParams).bottomMargin + dpi(52); width = minOf(dpi(300), container.width - dpi(32)) }
            zoomPill.requestLayout(); fRow.requestLayout(); ratioChip.requestLayout(); fBadge.requestLayout(); zoomSlider.requestLayout()
        }
    }
    /** Slides the glass "lens" under the selected mode with a little spring. */
    private fun moveLens(animate: Boolean) {
        val tab = modeViews[mode] ?: return
        modesRow.post {
            val land = isLandscape
            val lp = lens.layoutParams as FrameLayout.LayoutParams
            val toPos = (if (land) modesRow.top + tab.top - lens.top else modesRow.left + tab.left - lens.left).toFloat()
            val toSize = if (land) tab.height else tab.width
            if (land) { lp.width = modesRow.width; lp.gravity = Gravity.TOP or Gravity.START } else { lp.height = dpi(38); lp.gravity = Gravity.CENTER_VERTICAL or Gravity.START }
            fun put(pos: Float, size: Int) {
                if (land) { lens.translationX = 0f; lens.translationY = pos; lp.height = size } else { lens.translationY = 0f; lens.translationX = pos; lp.width = size }
                lens.layoutParams = lp
            }
            val curSize = if (land) lp.height else lp.width
            val curPos = if (land) lens.translationY else lens.translationX
            if (!animate || curSize <= dpi(12)) { put(toPos, toSize); return@post }
            android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 380; interpolator = android.view.animation.OvershootInterpolator(1.6f)
                addUpdateListener {
                    val f = it.animatedValue as Float
                    put(curPos + (toPos - curPos) * f, (curSize + (toSize - curSize) * f).toInt().coerceAtLeast(dpi(10)))
                }
                start()
            }
        }
    }
    // ---- ambient backdrop: a tiny, heavily blurred copy of the preview behind the glass controls
    private val ambientHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val ambientTick = object : Runnable {
        override fun run() {
            try {
                if (camera != null && previewView.width > 0 && ThermalGovernor.level < 2) {
                    previewView.bitmap?.let { b ->
                        val small = Bitmap.createScaledBitmap(b, 36, (36f * b.height / b.width).toInt().coerceAtLeast(8), true)
                        ambient.setImageBitmap(small)
                    }
                }
            } catch (e: Exception) { /* preview not ready yet */ }
            ambientHandler.postDelayed(this, 700)
        }
    }

    private fun setShutterStyle(rec: Boolean) {
        shutterInner.background = GradientDrawable().apply {
            if (rec) { shape = GradientDrawable.RECTANGLE; cornerRadius = dpi(10).toFloat(); setColor(Color.rgb(255, 60, 60)) }
            else { shape = GradientDrawable.OVAL; setColor(if (isVideo) Color.rgb(255, 60, 60) else Color.WHITE) }
        }
        shutterInner.scaleX = if (rec) 0.6f else 1f; shutterInner.scaleY = if (rec) 0.6f else 1f
    }

    /** The preview container always has exactly the preview's aspect ratio, so the overlay, the preview and the photo line up. */
    private fun relayout() {
        val rw = root.width; val rh = root.height
        if (rw == 0 || rh == 0) return
        val land = isLandscape
        val rc = effectiveRatio()
        updateSystemBars(rc == 2)
        val lp: FrameLayout.LayoutParams
        if (rc == 2) {
            lp = FrameLayout.LayoutParams(-1, -1)                                    // full screen, behind every bar
        } else if (!land) {
            val ratio = if (rc == 1) 16f / 9f else 4f / 3f                           // height / width
            val top = insT + dpi(64)
            var w = rw; var h = (w * ratio).toInt()
            if (top + h > rh - insB) { h = rh - insB - top; w = (h / ratio).toInt() }
            lp = FrameLayout.LayoutParams(w, h, Gravity.TOP or Gravity.CENTER_HORIZONTAL); lp.topMargin = top
        } else {
            val ratio = if (rc == 1) 16f / 9f else 4f / 3f                           // width / height
            val sideL = insL + dpi(76); val sideR = insR + dpi(210); val availW = rw - sideL - sideR
            val availH = rh - insT - insB
            var h = availH; var w = (h * ratio).toInt()
            if (w > availW) { w = availW; h = (w / ratio).toInt() }
            lp = FrameLayout.LayoutParams(w, h, Gravity.TOP or Gravity.START)
            lp.leftMargin = sideL + (availW - w) / 2; lp.topMargin = insT + (availH - h) / 2
        }
        container.layoutParams = lp
        paintRatio()
        positionOverlays()
        if (useUltra) ultraView.post { ultra?.updateTransform(ultraView.width, ultraView.height, dispRot) }
    }

    /** Full screen hides the status and navigation bars (swipe from the edge to peek); other shapes show them over the backdrop. */
    private fun updateSystemBars(hide: Boolean) {
        val c = androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
        c.isAppearanceLightStatusBars = false; c.isAppearanceLightNavigationBars = false
        c.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hide) c.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars()) else c.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
    }
    // ---- rotation: portrait keeps the bars top and bottom; landscape puts the tools left and the camera controls right
    private val isLandscape get() = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int = windowManager.defaultDisplay.rotation

    /** Switches a LinearLayout between rows and columns, swapping the weighted children's width and height. */
    @Suppress("UNCHECKED_CAST")
    private fun reorient(g: LinearLayout, vertical: Boolean) {
        g.orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        for (i in 0 until g.childCount) {
            val v = g.getChildAt(i); val lp = v.layoutParams as? LinearLayout.LayoutParams ?: continue
            if (v.tag !is Triple<*, *, *>) { if (lp.weight > 0f) v.tag = Triple(lp.width, lp.height, lp.weight) else continue }
            val (w, h, wt) = v.tag as Triple<Int, Int, Float>
            if (vertical) { lp.width = -1; lp.height = 0 } else { lp.width = w; lp.height = h }
            lp.weight = wt; v.layoutParams = lp
        }
    }

    private fun applyOrientation() {
        val land = isLandscape
        dispRot = displayRotation()
        topBar.layoutParams = if (land) FrameLayout.LayoutParams(dpi(76) + insL, -1, Gravity.START) else FrameLayout.LayoutParams(-1, dpi(64) + insT, Gravity.TOP)
        topBar.setPadding(if (land) insL + dpi(6) else dpi(12), if (land) insT + dpi(10) else insT, if (land) dpi(6) else dpi(12), if (land) insB + dpi(10) else 0)
        reorient(topBar, land)
        centerBox.orientation = if (land) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        centerBox.setPadding(if (land) dpi(8) else dpi(14), dpi(8), if (land) dpi(8) else dpi(14), dpi(8))
        (timerText.layoutParams as LinearLayout.LayoutParams).apply { if (land) { marginEnd = 0; bottomMargin = dpi(4) } else { marginEnd = dpi(8); bottomMargin = 0 } }
        bottomPanel.layoutParams = if (land) FrameLayout.LayoutParams(dpi(210) + insR, -1, Gravity.END) else FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
        bottomPanel.setPadding(0, if (land) insT else 0, if (land) insR else 0, if (land) insB else insB)
        bottomPanel.gravity = Gravity.CENTER
        controls.layoutParams = if (land) LinearLayout.LayoutParams(-1, -1) else LinearLayout.LayoutParams(-1, -2)
        controls.orientation = if (land) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        controls.gravity = Gravity.CENTER
        controls.setPadding(if (land) dpi(6) else 0, if (land) dpi(6) else dpi(6), if (land) dpi(10) else 0, if (land) dpi(6) else dpi(18))
        modesRow.orientation = if (land) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        modeBar.orientation = if (land) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        modeBar.layoutParams = LinearLayout.LayoutParams(-2, -2)
        (cropChip.layoutParams as LinearLayout.LayoutParams).apply { if (land) { marginStart = 0; topMargin = dpi(8) } else { marginStart = dpi(8); topMargin = 0 } }
        reorient(shutterRow, land)
        shutterRow.layoutParams = if (land) LinearLayout.LayoutParams(-2, -1) else LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(4) }
        for (i in 0 until shutterRow.childCount) (shutterRow.getChildAt(i).layoutParams as LinearLayout.LayoutParams).apply { if (land) { width = dpi(76); height = 0 } }
        moveLens(false)
        relayout()
    }

    // Landscape <-> reverse landscape (and 180° flips) change the display rotation without changing the
    // configuration, so onConfigurationChanged never fires: watch the display itself so the camera turns with the UI.
    private val displayListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (displayRotation() == dispRot || !::previewView.isInitialized) return
            applyOrientation()
            if (useUltra) { ultraView.post { ultra?.updateTransform(ultraView.width, ultraView.height, dispRot) } }
            else if (recording == null) bindCamera()
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (displayRotation() == dispRot && ::previewView.isInitialized && recording != null) return
        applyOrientation()
        if (useUltra) { ultraView.post { ultra?.updateTransform(ultraView.width, ultraView.height, dispRot) }; return }
        bindCamera()   // re-binds with the new display rotation (also keeps full-screen cropping and effects correct)
    }

    // ---- preview shape: 4:3, 16:9 or full screen
    private fun ratioOptions(): List<Int> = when (mode) {
        Mode.PHOTO -> listOf(0, 1, 2)
        Mode.VIDEO -> if (useUltra) listOf(1) else listOf(1, 2)
        Mode.PORTRAIT -> listOf(0)      // live blur and masks are tied to the 4:3 frame
        Mode.CINEMATIC -> listOf(1)
    }
    /** Holding the phone sideways with a crop on: record on a standard 16:9 frame, so wide crops like 2.39:1 leave clearly visible bars
     *  (the full-screen frame is already 20:9, which leaves almost no room for them). Never changes mid-recording. */
    private fun landscapeCropCanvas() = mode == Mode.VIDEO && !useUltra && lastDeviceLandscape && liveRatio() > 0f
    private fun effectiveRatio(): Int {
        val o = ratioOptions()
        if (landscapeCropCanvas() && 1 in o) return 1
        return if (prefs.ratioIdx in o) prefs.ratioIdx else o.first()
    }
    private var canvasKey = -1
    /** Re-shapes the frame when the canvas choice changed (sideways + crop on/off); skipped while recording. */
    private fun refreshCanvas() {
        val k = effectiveRatio()
        if (k == canvasKey) return
        canvasKey = k
        if (recording != null || ultra?.recording == true || !::previewView.isInitialized) return
        relayout(); if (!useUltra) bindCamera()
    }
    private fun ultraVideoShape() = useUltra && mode == Mode.VIDEO
    private fun paintRatio() {
        if (!::ratioChip.isInitialized) return
        ratioChip.text = when (effectiveRatio()) { 0 -> "4:3"; 1 -> "16:9"; else -> "Full" }
        ratioChip.visibility = if (ratioOptions().size > 1) View.VISIBLE else View.GONE
    }
    private fun cycleRatio() {
        if (recording != null) return
        val o = ratioOptions(); if (o.size < 2) return
        prefs.ratioIdx = o[(o.indexOf(effectiveRatio()) + 1) % o.size]
        paintRatio(); relayout(); if (!useUltra) bindCamera()
    }

    /** Crops everything in the camera group (preview, photo, video) to the visible full-screen shape. */
    private fun bindUseCases(p: ProcessCameraProvider, selector: CameraSelector, vararg uc: UseCase): Camera {
        if (effectiveRatio() != 2 || root.width == 0 || root.height == 0) return p.bindToLifecycle(this, selector, *uc)
        val vp = ViewPort.Builder(android.util.Rational(root.width, root.height), displayRotation()).setScaleType(ViewPort.FILL_CENTER).build()
        val b = UseCaseGroup.Builder().setViewPort(vp)
        for (u in uc) b.addUseCase(u)
        return p.bindToLifecycle(this, selector, b.build())
    }

    /** Same as [bindUseCases] but with a GL effect on preview + video (live crop). Keeps the full-screen ViewPort. */
    private fun bindUseCasesFx(fx: androidx.camera.core.CameraEffect, p: ProcessCameraProvider, selector: CameraSelector, vararg uc: UseCase): Camera {
        val b = UseCaseGroup.Builder().addEffect(fx)
        if (effectiveRatio() == 2 && root.width > 0 && root.height > 0)
            b.setViewPort(ViewPort.Builder(android.util.Rational(root.width, root.height), displayRotation()).setScaleType(ViewPort.FILL_CENTER).build())
        for (u in uc) b.addUseCase(u)
        return p.bindToLifecycle(this, selector, b.build())
    }

    // ---- what this phone can really record
    private fun qualityOf(code: Int) = when (code) { 0 -> Quality.UHD; 1 -> Quality.FHD; 2 -> Quality.HD; else -> Quality.SD }
    private fun codeOf(q: Quality) = when (q) { Quality.UHD -> 0; Quality.FHD -> 1; Quality.HD -> 2; else -> 3 }

    private fun queryCaps(p: ProcessCameraProvider, selector: CameraSelector) {
        try {
            val info = selector.filter(p.availableCameraInfos).firstOrNull() ?: return
            val qs = QualitySelector.getSupportedQualities(info)
            if (qs.isNotEmpty()) videoQualities = qs
            val ranges = info.supportedFrameRateRanges
            val opts = VIDEO_FPS.filter { f -> ranges.any { r -> r.lower <= f && r.upper >= f } }
            videoFpsOptions = if (opts.isEmpty()) listOf(30) else opts
            Log.i(TAG, "capabilities: qualities=$qs fps=$videoFpsOptions ranges=$ranges")
        } catch (e: Exception) { Log.w(TAG, "capability query failed", e) }
    }

    /** The saved resolution if the phone supports it, otherwise the best supported one at or below 1080p. */
    private fun effectiveQualityCode(): Int {
        val codes = videoQualities.map { codeOf(it) }.sorted()
        if (prefs.qualityIdx in codes) return prefs.qualityIdx
        return codes.firstOrNull { it >= 1 } ?: codes.first()
    }

    private fun effectiveFps(): Int {
        val want = VIDEO_FPS[prefs.fpsIdx.coerceIn(0, VIDEO_FPS.size - 1)]
        return if (want in videoFpsOptions) want else (videoFpsOptions.firstOrNull { it == 30 } ?: videoFpsOptions.last())
    }

    // ---- zoom: presets, slider and pinch all go through here
    // ---- zoom spans two lenses: below 1x the ultra-wide, from 1x the main lens
    private fun ultraOk() = ultraAvailable && !prefs.front && (mode == Mode.PHOTO || mode == Mode.VIDEO)
    private fun minUserZoom() = if (ultraOk()) UltraWideCamera.BASE_ZOOM else 1f
    private fun currentUserZoom(): Float = if (useUltra) (ultra?.zoomUser ?: 0.6f) else (camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f)

    private fun updateZoomUi(z: Float) {
        Log.i("SarXcamZoom", "ui=$z front=${prefs.front} actual=${camera?.cameraInfo?.zoomState?.value?.zoomRatio} range=${camera?.cameraInfo?.zoomState?.value?.minZoomRatio}..${camera?.cameraInfo?.zoomState?.value?.maxZoomRatio}")
        zoomText.text = String.format(Locale.US, "%.1fx", z)
        updateZoomPill(z); zoomSlider.setZoom(z)
    }

    private fun updateZoomAvailability() {
        if (!::zoomSlider.isInitialized) return
        val ok = ultraOk()
        zoomItems.firstOrNull { it.first < 1f }?.second?.visibility = if (ok) View.VISIBLE else View.GONE
        val hi = if (useUltra) 10f else (camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 10f)
        val lo = if (ok) UltraWideCamera.BASE_ZOOM else (camera?.cameraInfo?.zoomState?.value?.minZoomRatio ?: 1f).coerceAtLeast(1f)
        for ((z, v) in zoomItems) if (z >= 1f) v.visibility = if (z <= hi + 0.01f) View.VISIBLE else View.GONE
        zoomSlider.minZoom = lo
        zoomSlider.maxZoom = hi.coerceIn(lo + 0.5f, 6f)
        zoomSlider.marks = (if (ok) listOf(0.6f, 1f, 2f, 3f, 4f, 6f) else listOf(1f, 2f, 3f, 4f, 6f)).filter { it <= hi + 0.01f }
        if (!ok && desiredZoom < 1f) desiredZoom = 1f
        zoomSlider.invalidate()
    }

    /** Sets the zoom the user asked for. [animate] glides there (presets); dragging and pinching apply instantly. */
    private fun userZoom(z: Float, animate: Boolean) {
        val hi = if (useUltra) 10f else (camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 10f)
        val target = z.coerceIn(minUserZoom(), hi)
        desiredZoom = target
        zoomAnim?.cancel()
        showZoomSlider()
        val wantUltra = target < 1f && ultraOk()
        if (wantUltra != useUltra) { switchLens(wantUltra); return }   // the new lens applies desiredZoom when it is live
        val from = currentUserZoom()
        fun apply(v: Float) { if (useUltra) { ultra?.setZoom(v); updateZoomUi(v) } else camera?.cameraControl?.setZoomRatio(v) }
        if (!animate || kotlin.math.abs(from - target) < 0.01f) { if (!animate) apply(target); return }
        zoomAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 330; interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { apply((from * Math.pow((target / from).toDouble(), (it.animatedValue as Float).toDouble())).toFloat()) }
            start()
        }
    }

    // ---- lens switch with the liquid-glass transition
    private fun setBlur(v: View, radius: Float) {
        if (android.os.Build.VERSION.SDK_INT < 31) return
        v.setRenderEffect(if (radius < 0.5f) null else android.graphics.RenderEffect.createBlurEffect(radius, radius, android.graphics.Shader.TileMode.CLAMP))
    }

    private fun switchLens(toUltra: Boolean) {
        val now = android.os.SystemClock.uptimeMillis()
        if (lensSwitching && now - lastLensSwitch < 6000) return
        lensSwitching = true; lastLensSwitch = now
        glassSnapshotIn { if (toUltra) startUltra() else stopUltraThenBind() }
        // never leave the glass up if the new lens is slow
        zoomHandler.postDelayed({ if (lensSwitching && android.os.SystemClock.uptimeMillis() - lastLensSwitch >= 5500) glassSnapshotOut() }, 5600)
    }

    /** Freezes the current picture, then melts it into frosted glass with a sweep of light while the lens changes. */
    private fun glassSnapshotIn(then: () -> Unit) {
        val src: Bitmap? = try { if (useUltra) ultraView.bitmap else previewView.bitmap } catch (e: Exception) { null }
        if (src == null) { then(); return }
        switchSnap.setImageBitmap(src); switchSnap.visibility = View.VISIBLE; switchSnap.alpha = 1f
        glassAnim?.cancel()
        glassAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300; interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                setBlur(switchSnap, 2f + 46f * f); switchSnap.scaleX = 1f + 0.05f * f; switchSnap.scaleY = switchSnap.scaleX
                sheen.progress = f * 0.55f
            }
            addListener(object : android.animation.AnimatorListenerAdapter() { override fun onAnimationEnd(a: android.animation.Animator) { then() } })
            start()
        }
    }

    /** The new lens is live: the glass clears, un-blurring and settling back with a little overshoot. */
    private fun glassSnapshotOut() {
        if (switchSnap.visibility != View.VISIBLE) { lensSwitching = false; return }
        glassAnim?.cancel()
        glassAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 560; interpolator = android.view.animation.DecelerateInterpolator(1.5f)
            addUpdateListener {
                val f = it.animatedValue as Float
                setBlur(switchSnap, 2f + 46f * (1f - f)); switchSnap.alpha = 1f - f
                switchSnap.scaleX = 1.05f - 0.05f * f; switchSnap.scaleY = switchSnap.scaleX
                sheen.progress = 0.55f + 0.45f * f
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    switchSnap.visibility = View.GONE; setBlur(switchSnap, 0f); sheen.progress = 0f
                    lensSwitching = false; lastLensSwitch = android.os.SystemClock.uptimeMillis()
                    val wantUltra = desiredZoom < 1f && ultraOk()
                    if (wantUltra != useUltra) userZoom(desiredZoom, false)   // the user kept going while we switched
                }
            })
            start()
        }
    }

    private fun startUltra() {
        useUltra = true
        provider?.unbindAll(); camera = null; imageCapture = null; videoCapture = null
        previewView.visibility = View.INVISIBLE
        ultraView.visibility = View.VISIBLE
        val u = UltraWideCamera(applicationContext, ultraView).also { ultra = it }
        u.zoomUser = desiredZoom.coerceIn(UltraWideCamera.BASE_ZOOM, 10f)
        u.callback = object : UltraWideCamera.Callback {
            override fun onPreviewStarted() = runOnUiThread {
                ultraView.post { u.updateTransform(ultraView.width, ultraView.height, dispRot) }
                exposure.configure(u.aeRange, u.aeStep, 0); u.aeIndex = 0
                updateZoomUi(u.zoomUser); glassSnapshotOut()
            }
            override fun onError(message: String) = runOnUiThread {
                Toast.makeText(this@MainActivity, "Ultra-wide unavailable ($message)", Toast.LENGTH_LONG).show()
                desiredZoom = 1f; stopUltraThenBind()
            }
            override fun onPhoto(uri: Uri?) = runOnUiThread {
                Toast.makeText(this@MainActivity, if (uri != null) "Ultra-wide photo saved" else "Save failed", Toast.LENGTH_SHORT).show()
                uri?.let { setThumb(it) }
            }
            override fun onRecordingStarted() = runOnUiThread { setShutterStyle(true); ultraRecStart = android.os.SystemClock.elapsedRealtime(); ultraTimerTick.run() }
            override fun onRecordingSaved(uri: Uri?) = runOnUiThread {
                zoomHandler.removeCallbacks(ultraTimerTick); timerText.visibility = View.GONE; setShutterStyle(false)
                uri?.let { setThumb(it); showSavedBar(it) }
            }
        }
        u.start()
        relayout()
    }

    /** Gives the camera back to CameraX once the ultra-wide is really closed. */
    private fun stopUltraThenBind() {
        val u = ultra; useUltra = false; ultra = null
        zoomHandler.removeCallbacks(ultraTimerTick); timerText.visibility = View.GONE
        if (u == null) { ultraView.visibility = View.GONE; previewView.visibility = View.VISIBLE; bindCamera(); return }
        u.stop { runOnUiThread { ultraView.visibility = View.GONE; previewView.visibility = View.VISIBLE; bindCamera(); zoomHandler.postDelayed({ u.release() }, 500) } }
    }

    private val ultraTimerTick = object : Runnable {
        override fun run() {
            val s = (android.os.SystemClock.elapsedRealtime() - ultraRecStart) / 1000
            timerText.visibility = View.VISIBLE; timerText.text = String.format(Locale.US, "● %02d:%02d", s / 60, s % 60)
            zoomHandler.postDelayed(this, 500)
        }
    }

    private fun ultraPhoto() {
        val u = ultra ?: return
        u.photoCropAspect = if (effectiveRatio() != 0 && container.height > 0) container.width.toFloat() / container.height else null
        u.capture()
        container.animate().alpha(0.55f).setDuration(60).withEndAction { container.animate().alpha(1f).setDuration(140).start() }.start()
    }

    private fun ultraToggleRecording() {
        val u = ultra ?: return
        if (u.recording) u.stopRecording() else u.startRecording(hasPerm(Manifest.permission.RECORD_AUDIO), dispRot)
    }
    private fun showZoomSlider() {
        zoomSlider.visibility = View.VISIBLE; zoomSlider.animate().alpha(1f).setDuration(120).start()
        zoomHandler.removeCallbacks(hideZoom); zoomHandler.postDelayed(hideZoom, 2500)
    }

    /** After a re-bind (mode switch, rotation, camera flip) bring back the zoom the user had. */
    /**
     * Called right after a successful bind. The new camera's own ZoomState is the source of truth:
     * read its range, keep the wanted zoom only if this camera supports it (else 1x), apply it with
     * this camera's CameraControl, and observe only this camera's zoom (old observers are removed,
     * and any callback from an earlier bind is ignored).
     */
    private fun syncZoomToCamera() {
        zoomObs?.let { zoomLive?.removeObserver(it) }; zoomObs = null; zoomLive = null
        zoomAnim?.cancel()
        val cam = camera ?: return
        val gen = ++bindGen
        var applied = false
        fun applyFor(lo: Float, hi: Float) {
            if (applied || gen != bindGen || camera !== cam) return
            applied = true
            if (lensChanged) {
                lensChanged = false
                if (desiredZoom < lo - 0.01f || desiredZoom > hi + 0.01f) desiredZoom = 1f.coerceIn(lo, hi)   // unsupported here: back to 1x
            }
            desiredZoom = desiredZoom.coerceIn(lo, hi)
            val want = desiredZoom
            pendingZoom = want
            fun settle() {
                if (gen != bindGen || camera !== cam) return
                pendingZoom = null
                val actual = cam.cameraInfo.zoomState.value?.zoomRatio ?: want
                if (kotlin.math.abs(actual - want) > 0.02f && desiredZoom == want) cam.cameraControl.setZoomRatio(want)   // camera dropped it: ask again
                updateZoomUi(cam.cameraInfo.zoomState.value?.zoomRatio ?: want)
            }
            try { cam.cameraControl.setZoomRatio(want).addListener({ settle() }, ContextCompat.getMainExecutor(this)) } catch (e: Exception) { settle() }
            zoomHandler.postDelayed({ if (gen == bindGen && camera === cam) settle() }, 700)
            updateZoomAvailability()
        }
        // The new camera's range may not be published yet right after binding: never clamp against a missing range.
        cam.cameraInfo.zoomState.value?.let { applyFor(it.minZoomRatio, it.maxZoomRatio) }
        val live = cam.cameraInfo.zoomState
        val obs = androidx.lifecycle.Observer<androidx.camera.core.ZoomState> { z ->
            if (gen != bindGen || camera !== cam || useUltra) return@Observer
            if (!applied) { applyFor(z.minZoomRatio, z.maxZoomRatio); return@Observer }
            val p = pendingZoom
            if (p != null && kotlin.math.abs(z.zoomRatio - p) > 0.02f) return@Observer   // still the camera's startup 1.0x, not the real zoom
            if (p != null) pendingZoom = null
            updateZoomUi(z.zoomRatio)
        }
        zoomLive = live; zoomObs = obs; live.observe(this, obs)
    }
    /** Backward-compatible name used by older call sites. */
    private fun restoreZoom() = syncZoomToCamera()

    // ---- brightness slider
    private fun showExposure(x: Float, y: Float) {
        if (!exposure.supported) return
        val w = dpi(48); val h = dpi(210)
        var px = x + dpi(54); if (px + w > container.width - dpi(6)) px = x - dpi(54) - w
        val py = (y - h / 2f).coerceIn(dpi(6).toFloat(), maxOf(dpi(6).toFloat(), container.height - h - dpi(6).toFloat()))
        exposure.translationX = px.coerceAtLeast(dpi(6).toFloat()); exposure.translationY = py
        exposure.visibility = View.VISIBLE; exposure.animate().alpha(1f).setDuration(120).start()
        exposureHandler.removeCallbacks(hideExposure); exposureHandler.postDelayed(hideExposure, 3500)
    }

    private fun configureExposure() {
        val st = camera?.cameraInfo?.exposureState ?: return
        val step = st.exposureCompensationStep
        exposure.configure(st.exposureCompensationRange, step.numerator.toFloat() / step.denominator, st.exposureCompensationIndex)
    }
    private fun selectMode(m: Mode, rebind: Boolean = true) {
        if (recording != null || ultra?.recording == true) return
        val wasVideo = isVideo
        mode = m; prefs.modeIdx = m.ordinal
        for ((k, v) in modeViews) {
            v.setTextColor(if (k == m) Color.rgb(255, 214, 0) else Color.WHITE)
            v.typeface = if (k == m) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        val showF = m == Mode.PORTRAIT || m == Mode.CINEMATIC
        fRow.visibility = if (showF) View.VISIBLE else View.GONE
        fBadge.visibility = if (showF) View.VISIBLE else View.GONE
        var skipBind = false
        updateZoomAvailability()
        if (useUltra && m != Mode.PHOTO && m != Mode.VIDEO) { desiredZoom = 1f; stopUltraThenBind(); skipBind = true }
        moveLens(rebind)
        positionOverlays()
        setShutterStyle(false)
        relayout()
        if (rebind && !skipBind && !useUltra) bindCamera()
    }

    private fun applyOverlayPrefs() {
        overlay.activeIds = prefs.guideIds
        overlay.guidesVisible = prefs.guidesOn
        overlay.vp[0] = prefs.vp1x; overlay.vp[1] = prefs.vp1y; overlay.vp[2] = prefs.vp2x; overlay.vp[3] = prefs.vp2y; overlay.vp[4] = prefs.vp3x; overlay.vp[5] = prefs.vp3y
        overlay.flipH = prefs.flipH; overlay.flipV = prefs.flipV
        overlay.lineColor = LINE_COLORS[prefs.colorIdx.coerceIn(0, LINE_COLORS.size - 1)].second
        overlay.opacity = prefs.opacity
        overlay.crop = if (mode == Mode.VIDEO) CropGuide.NONE else CropGuide.values()[prefs.cropIdx.coerceIn(0, CropGuide.values().size - 1)]
        overlay.invalidate()
        if (mode == Mode.VIDEO) {
            val lc = LIVE_CROPS[prefs.liveCropIdx.coerceIn(0, LIVE_CROPS.size - 1)]
            cropChip.text = if (lc.second == 0f) "Crop" else if (prefs.liveCropFlip) lc.first.split(":").reversed().joinToString(":") else lc.first
            cropChip.setTextColor(if (lc.second == 0f) Color.WHITE else Color.rgb(255, 214, 0))
        } else {
        cropChip.text = if (overlay.crop == CropGuide.NONE) "Crop" else overlay.crop.label
        cropChip.setTextColor(if (overlay.crop == CropGuide.NONE) Color.WHITE else Color.rgb(255, 214, 0))
        }
        val ids = prefs.guideIds; val on = prefs.guidesOn
        levelView.showHorizontal = on && "hLevel" in ids; levelView.showVertical = on && "vLevel" in ids; levelView.showHorizon = on && "artHorizon" in ids
        levelView.invalidate()
        guidesIconView.alpha = if (on) 1f else 0.4f
    }

    private fun dialogRoot(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dpi(20), dpi(8), dpi(20), dpi(8))
    }

    private fun showGuidesDialog() = showGuidePicker(this, prefs, intent.getStringExtra("cat")) { applyOverlayPrefs() }

    private fun showSettingsDialog() = showSettingsSheet(this, prefs,
        videoQualities.map { QUALITY_LABELS[codeOf(it)] to codeOf(it) }.sortedBy { it.second }, effectiveQualityCode(), videoFpsOptions, effectiveFps(),
        { applyOverlayPrefs() }, { if (isVideo) bindCamera() })

    // ---------------------------------------------------------------- camera
    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({ provider = f.get(); bindCamera() }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    private fun bindCamera() {
        val p = provider ?: return
        if (recording != null || useUltra) return
        p.unbindAll()
        val selector = if (prefs.front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        queryCaps(p, selector)
        val ratio = if (isVideo || effectiveRatio() != 0) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3
        val preview = Preview.Builder().setTargetAspectRatio(ratio).setTargetRotation(displayRotation()).build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }
        previewUc = preview
        imageCapture = null; videoCapture = null; analysis = null
        processor?.release(); processor = null
        cropProc?.release(); cropProc = null
        try {
            if (isVideo) {
                bindVideo(p, selector, preview)
            } else {
                val icb = ImageCapture.Builder().setTargetAspectRatio(ratio)
                    // plain photos: spend the extra processing time on quality (portrait keeps the fast path, it does its own heavy work)
                    .setCaptureMode(if (mode == Mode.PHOTO) ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY else ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setJpegQuality(100)
                // ask the camera's ISP for its best denoise and sharpening on still shots
                androidx.camera.camera2.interop.Camera2Interop.Extender(icb)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.NOISE_REDUCTION_MODE, android.hardware.camera2.CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.EDGE_MODE, android.hardware.camera2.CameraMetadata.EDGE_MODE_HIGH_QUALITY)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, android.hardware.camera2.CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
                val ic = icb.build()
                imageCapture = ic
                ic.flashMode = flashMode()
                if (mode == Mode.PORTRAIT) bindPortraitLive(p, selector, preview, ic) else camera = bindUseCases(p, selector, preview, ic)
            }
            camera?.cameraControl?.enableTorch(isVideo && flashState == 2)
            configureExposure()
            syncZoomToCamera()
            canvasKey = effectiveRatio()
        } catch (e: Exception) {
            Log.e(TAG, "bind failed", e)
            Toast.makeText(this, "Camera error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /** Portrait photo preview with live depth blur on the GPU; falls back to a plain preview if the phone refuses the combination. */
    private fun bindPortraitLive(p: ProcessCameraProvider, selector: CameraSelector, preview: Preview, ic: ImageCapture) {
        try {
            val proc = PortraitEffectProcessor(useDepth = true).also { it.debugMode = intent.getIntExtra("debug", 0); it.setFNumber(F_STOPS[prefs.fIdx.coerceIn(0, F_STOPS.size - 1)]); processor = it }
            val effect = PortraitEffect(CameraEffect.PREVIEW, proc) { e -> Log.e(TAG, "effect error", e) }
            val an = ImageAnalysis.Builder().setTargetResolution(android.util.Size(480, 640)).setTargetRotation(dispRot)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            analysis = an
            an.setAnalyzer(Executors.newSingleThreadExecutor(),
                MaskAnalyzer(applicationContext, 0f, { if (tapX >= 0f) Pair(tapX, tapY) else null }, { d, w, h, f -> proc.setDepth(d, w, h, f) }) { d, w, h -> proc.setMask(d, w, h) })
            val group = UseCaseGroup.Builder().addUseCase(preview).addUseCase(ic).addUseCase(an).addEffect(effect).build()
            camera = p.bindToLifecycle(this, selector, group)
        } catch (e: Exception) {
            Log.e(TAG, "live blur unavailable", e)
            p.unbindAll(); processor?.release(); processor = null; analysis = null
            preview.setSurfaceProvider(previewView.surfaceProvider)
            camera = p.bindToLifecycle(this, selector, preview, ic)
            Toast.makeText(this, "Live blur unavailable on this setup", Toast.LENGTH_SHORT).show()
        }
    }
    private fun stabilizationSupported(): Boolean = try {
        val cm = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val id = cm.cameraIdList.first { cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) == (if (prefs.front) android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT else android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK) }
        cm.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.contains(android.hardware.camera2.CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
    } catch (e: Exception) { false }

    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    private fun bindVideo(p: ProcessCameraProvider, selector: CameraSelector, preview: Preview) {
        var q = qualityOf(effectiveQualityCode())
        val cine = mode == Mode.CINEMATIC
        if (cine && q == Quality.UHD) q = Quality.FHD // GPU blur is capped at 1080p
        val recorder = Recorder.Builder()
            .setTargetVideoEncodingBitRate(if (effectiveFps() >= 60) 30_000_000 else 24_000_000)   // above the stock 20 Mbps: cleaner motion and detail
            .setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(q))).build()
        val fps = effectiveFps()
        fun attempt(withFps: Boolean): VideoCapture<Recorder> {
            val vcb = VideoCapture.Builder(recorder).apply { if (withFps) setTargetFrameRate(Range(fps, fps)) }
            if (!cine && stabilizationSupported()) androidx.camera.camera2.interop.Camera2Interop.Extender(vcb)
                .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, android.hardware.camera2.CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
            val vc = vcb.build()
            if (!cine) {
                try {
                    val cp = CropEffectProcessor().also { cropProc = it }
                    camera = bindUseCasesFx(CropEffect(cp) { e -> Log.e(TAG, "crop effect error", e) }, p, selector, preview, vc)
                    cp.setCrop(liveRatio(), 0)
                    cp.landscape = lastDeviceLandscape
                } catch (e: Exception) {
                    Log.e(TAG, "live crop unavailable, plain video", e)
                    p.unbindAll(); cropProc?.release(); cropProc = null
                    camera = bindUseCases(p, selector, preview, vc)
                }
            } else {
                processor?.release()
                val proc = PortraitEffectProcessor().also { it.setFNumber(F_STOPS[prefs.fIdx.coerceIn(0, F_STOPS.size - 1)]); processor = it }
                val effect = PortraitEffect(CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE, proc) { e -> Log.e(TAG, "effect error", e) }
                val an = ImageAnalysis.Builder().setTargetResolution(android.util.Size(360, 640))
                    .setTargetRotation(dispRot).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                an.setAnalyzer(Executors.newSingleThreadExecutor(), MaskAnalyzer { d, w, h -> proc.setMask(d, w, h) })
                analysis = an
                val group = UseCaseGroup.Builder().addUseCase(preview).addUseCase(vc).addUseCase(an).addEffect(effect).build()
                camera = p.bindToLifecycle(this, selector, group)
            }
            return vc
        }
        var vc: VideoCapture<Recorder>
        try {
            vc = attempt(true)
        } catch (e: Exception) {
            Log.w(TAG, "fps $fps not supported, retrying without", e)
            p.unbindAll()
            preview.setSurfaceProvider(previewView.surfaceProvider)
            vc = attempt(false)
            Toast.makeText(this, "$fps fps is not available at this resolution", Toast.LENGTH_SHORT).show()
        }
        videoCapture = vc
    }
    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun onShutter() {
        if (useUltra) { if (mode == Mode.VIDEO) ultraToggleRecording() else ultraPhoto(); return }
        when (mode) {
            Mode.VIDEO, Mode.CINEMATIC -> toggleRecording()
            else -> takePhoto()
        }
    }

    private fun takePhoto() {
        val ic = imageCapture ?: return
        if (busy) return
        if (mode == Mode.PORTRAIT) { takePortrait(ic); return }
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "SarXcam_${stamp()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SarXcam")
        }
        val opts = ImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv).build()
        ic.takePicture(opts, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                Toast.makeText(this@MainActivity, "Saved to Pictures/SarXcam", Toast.LENGTH_SHORT).show()
                r.savedUri?.let { setThumb(it) }
            }
            override fun onError(e: ImageCaptureException) {
                Toast.makeText(this@MainActivity, "Capture failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        })
    }

    private fun takePortrait(ic: ImageCapture) {
        busy = true
        busyText.text = "Capturing…"
        ic.takePicture(bg, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val rot = image.imageInfo.rotationDegrees
                    val buf = image.planes[0].buffer
                    val bytes = ByteArray(buf.remaining()); buf.get(bytes)
                    image.close()
                    runOnUiThread { busyText.text = "Processing portrait…" }
                    val bmp = decode(bytes, rot)
                    val f = F_STOPS[prefs.fIdx.coerceIn(0, F_STOPS.size - 1)]
                    val stereo = if (prefs.front || !prefs.stereoDepth) null else stereoDepth(rot)
                    val out = try { PortraitProcessor.process(applicationContext, bmp, f, tapX, tapY, stereo, getExternalFilesDir(null)) } catch (e: Throwable) {
                        Log.e(TAG, "portrait failed", e); null
                    }
                    if (out != null) {
                        saveBitmap(out.bitmap)
                        toast(if (out.person) "Portrait saved (${fLabel(f)})" else "Depth portrait saved (${fLabel(f)}) - no person found, focused on the centre")
                    } else {
                        saveBitmap(bmp)
                        toast("No person detected – saved a normal photo")
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "portrait", e); toast("Portrait failed: ${e.message}")
                } finally {
                    tapX = -1f; tapY = -1f
                    runOnUiThread { if (camera == null && !useUltra) bindCamera(); busy = false; busyText.text = "" }
                }
            }
            override fun onError(e: ImageCaptureException) {
                toast("Capture failed: ${e.message}")
                runOnUiThread { busy = false; busyText.text = "" }
            }
        })
    }

    /** Takes a main + ultra-wide pair for real depth. Pauses the preview for a moment (the lenses can't be shared), then restores it. */
    private fun stereoDepth(rot: Int): StereoDepth.Raw? {
        runOnUiThread { busyText.text = "Measuring depth…" }
        val unbound = java.util.concurrent.CountDownLatch(1)
        runOnUiThread { provider?.unbindAll(); camera = null; unbound.countDown() }
        unbound.await(3, java.util.concurrent.TimeUnit.SECONDS)
        Thread.sleep(250)
        return try {
            StereoDepth.grab(applicationContext)?.let { StereoDepth.compute(it, rot) }
        } catch (e: Throwable) { Log.e(TAG, "stereo failed", e); null }
        finally { }
    }

    private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

    private fun decode(bytes: ByteArray, rot: Int): Bitmap {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
        var s = 1
        while (max(b.outWidth, b.outHeight) / s > 4200) s *= 2
        val o = BitmapFactory.Options().apply { inSampleSize = s }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        if (rot == 0) return bmp
        val m = Matrix().apply { postRotate(rot.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    private fun saveBitmap(bmp: Bitmap) {
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "SarXcam_${stamp()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SarXcam")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: error("insert failed")
        contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        cv.clear(); cv.put(MediaStore.Images.Media.IS_PENDING, 0)
        contentResolver.update(uri, cv, null, null)
        runOnUiThread { setThumb(uri) }
    }

    private fun toggleRecording() {
        val vc = videoCapture ?: return
        val cur = recording
        if (cur != null) { cur.stop(); return }
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "SarXcam_${stamp()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/SarXcam")
        }
        val opts = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(cv).build()
        var pending = vc.output.prepareRecording(this, opts)
        if (hasPerm(Manifest.permission.RECORD_AUDIO)) pending = pending.withAudioEnabled()
        else Toast.makeText(this, "No microphone permission – recording without audio", Toast.LENGTH_SHORT).show()
        recording = pending.start(ContextCompat.getMainExecutor(this)) { ev ->
            when (ev) {
                is VideoRecordEvent.Start -> { setShutterStyle(true); enableChrome(false) }
                is VideoRecordEvent.Status -> {
                    val s = ev.recordingStats.recordedDurationNanos / 1_000_000_000
                    timerText.visibility = View.VISIBLE; timerText.text = String.format(Locale.US, "● %02d:%02d", s / 60, s % 60)
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null; timerText.text = ""; timerText.visibility = View.GONE; setShutterStyle(false); enableChrome(true)
                    if (ev.hasError()) Toast.makeText(this, "Recording error ${ev.error}", Toast.LENGTH_LONG).show()
                    else { setThumb(ev.outputResults.outputUri); showSavedBar(ev.outputResults.outputUri) }
                }
                else -> {}
            }
        }
    }

    private fun updateZoomPill(zoom: Float) {
        for ((z, v) in zoomItems) {
            val on = Math.abs(zoom - z) < 0.06f * z
            v.setTextColor(if (on) Color.rgb(255, 214, 0) else Color.WHITE)
            v.typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            v.background = if (on) GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x55000000) } else null
        }
    }

    private fun flashMode() = when (flashState) { 1 -> ImageCapture.FLASH_MODE_AUTO; 2 -> ImageCapture.FLASH_MODE_ON; else -> ImageCapture.FLASH_MODE_OFF }

    private fun cycleFlash() {
        flashState = (flashState + 1) % 3
        flashIcon.state = flashState
        imageCapture?.flashMode = flashMode()
        if (isVideo) camera?.cameraControl?.enableTorch(flashState == 2)
    }

    /** Shows the newest saved photo or video on the thumbnail (also at startup, and after returning from the gallery). */
    private fun refreshThumb() {
        bg.execute {
            val latest = MediaRepo.query(applicationContext).firstOrNull()
            if (latest == null) runOnUiThread { thumb.setImageDrawable(null) } else setThumb(latest.uri)
        }
    }

    /** The live-crop ratio actually applied: the chosen one, turned on its side when Flip is on (16:9 <-> 9:16). */
    private fun liveRatio(): Float { val r = LIVE_CROPS[prefs.liveCropIdx.coerceIn(0, LIVE_CROPS.size - 1)].second; return if (prefs.liveCropFlip && r > 0f) 1f / r else r }
    private fun liveMs() = LIVE_CROP_TRANSITIONS[prefs.liveCropMsIdx.coerceIn(0, LIVE_CROP_TRANSITIONS.size - 1)].second

    // ---- live crop panel (works while recording; nothing here touches the recorder)
    private fun toggleCropPanel() {
        cropPanel?.let { (it.parent as? ViewGroup)?.removeView(it); cropPanel = null; return }
        val chips = mutableListOf<Pair<TextView, () -> Boolean>>()
        fun refresh() { for ((v, sel) in chips) { val on = sel(); v.setTextColor(if (on) Color.rgb(255, 214, 0) else Color.WHITE); v.background = Glass.make(this, 16f, false, if (on) 2.2f else 0.9f) } }
        fun chip(label: String, sel: () -> Boolean, click: () -> Unit) = tv(label, 14f).apply {
            setPadding(dpi(13), dpi(8), dpi(13), dpi(8)); gravity = Gravity.CENTER
            setOnClickListener { click(); refresh() }
            chips.add(this to sel)
        }
        fun row(content: LinearLayout) = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(content) }
        val ratios = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            LIVE_CROPS.forEachIndexed { i, (label, r) ->
                addView(chip(label, { prefs.liveCropIdx == i }) {
                    prefs.liveCropIdx = i
                    cropProc?.setCrop(liveRatio(), liveMs())
                    applyOverlayPrefs(); refreshCanvas()
                }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(6) })
            }
        }
        val trans = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(chip("Rotate ↻", { prefs.liveCropFlip }) {
                prefs.liveCropFlip = !prefs.liveCropFlip
                cropProc?.setCrop(liveRatio(), liveMs()); applyOverlayPrefs()
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(12) })
            addView(tv("Transition", 13f, 0xB3FFFFFF.toInt()).apply { gravity = Gravity.CENTER_VERTICAL }, LinearLayout.LayoutParams(-2, -1).apply { marginEnd = dpi(10) })
            LIVE_CROP_TRANSITIONS.forEachIndexed { i, (label, _) ->
                addView(chip(label, { prefs.liveCropMsIdx == i }) { prefs.liveCropMsIdx = i }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(6) })
            }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dpi(12), dpi(12), dpi(12), dpi(12))
            background = Glass.make(this@MainActivity, 26f, false, 1f); elevation = dpi(6).toFloat()
            addView(row(ratios)); addView(View(this@MainActivity), LinearLayout.LayoutParams(-1, dpi(10))); addView(row(trans))
        }
        refresh()
        cropPanel = panel
        root.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { leftMargin = dpi(10); rightMargin = dpi(10); bottomMargin = insB + dpi(330) })
        panel.alpha = 0f; panel.translationY = dpi(12).toFloat(); panel.animate().alpha(1f).translationY(0f).setDuration(200).start()
    }

    private var savedBar: View? = null
    private val savedBarHide = Runnable { dismissSavedBar() }

    private fun dismissSavedBar() {
        val b = savedBar ?: return; savedBar = null
        b.animate().alpha(0f).translationY(dpi(12).toFloat()).setDuration(180).withEndAction { (b.parent as? ViewGroup)?.removeView(b) }.start()
    }

    /** After a recording: a glass bar with Delete / View for the video that was just saved. */
    private fun showSavedBar(uri: android.net.Uri) {
        zoomHandler.removeCallbacks(savedBarHide)
        savedBar?.let { (it.parent as? ViewGroup)?.removeView(it) }
        fun pill(label: String, color: Int, click: () -> Unit) = tv(label, 15f, color).apply {
            setPadding(dpi(16), dpi(9), dpi(16), dpi(9)); background = Glass.make(this@MainActivity, 18f, false, 0.8f)
            setOnClickListener { click() }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(16), dpi(8), dpi(10), dpi(8)); background = Glass.make(this@MainActivity, 26f, false, 1f)
            elevation = dpi(6).toFloat()
            addView(tv("Video saved", 15f), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(12) })
            addView(pill("Delete", Color.rgb(255, 110, 110)) {
                zoomHandler.removeCallbacks(savedBarHide)
                Glass.confirm(this@MainActivity, "Delete this video?", "It will be removed from your phone.", "Delete", {
                    try { contentResolver.delete(uri, null, null) } catch (e: Exception) { Log.e(TAG, "delete", e) }
                    dismissSavedBar(); refreshThumb()
                }, { zoomHandler.postDelayed(savedBarHide, 4000) })
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(8) })
            addView(pill("View", Color.WHITE) { dismissSavedBar(); startActivity(android.content.Intent(this@MainActivity, ViewerActivity::class.java).putExtra("index", 0)) })
        }
        savedBar = bar
        root.addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = insB + dpi(330) })
        bar.alpha = 0f; bar.translationY = dpi(12).toFloat(); bar.animate().alpha(1f).translationY(0f).setDuration(220).start()
        zoomHandler.postDelayed(savedBarHide, 6000)
    }

    private fun setThumb(uri: android.net.Uri) {
        lastUri = uri
        bg.execute {
            try {
                val bm = contentResolver.loadThumbnail(uri, android.util.Size(200, 200), null)
                runOnUiThread { thumb.setImageBitmap(bm) }
            } catch (e: Exception) { Log.w(TAG, "thumb", e) }
        }
    }

    private fun enableChrome(on: Boolean) {
        for (v in modeViews.values) v.isEnabled = on
    }

    // ---------------------------------------------------------------- level sensor
    override fun onResume() {
        super.onResume()
        refreshThumb()
        (getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager).registerDisplayListener(displayListener, null)
        ambientHandler.post(ambientTick)
        sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        orientationListener.enable()
    }

    override fun onPause() {
        super.onPause()
        ambientHandler.removeCallbacks(ambientTick)
        (getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager).unregisterDisplayListener(displayListener)
        if (useUltra) { desiredZoom = 1f; stopUltraThenBind() }
        sensors.unregisterListener(this)
        orientationListener.disable()
    }

    override fun onSensorChanged(e: SensorEvent) {
        // remap the phone's axes to the screen's, so the level works in landscape too
        val rx = e.values[0]; val ry = e.values[1]
        val ax: Float; val ay: Float
        when (dispRot) { Surface.ROTATION_90 -> { ax = -ry; ay = rx }; Surface.ROTATION_180 -> { ax = -rx; ay = -ry }; Surface.ROTATION_270 -> { ax = ry; ay = -rx }; else -> { ax = rx; ay = ry } }
        val roll = Math.toDegrees(atan2(ax.toDouble(), ay.toDouble())).toFloat()
        smoothRoll += (roll - smoothRoll) * 0.25f
        val pitch = Math.toDegrees(atan2(e.values[2].toDouble(), ay.toDouble())).toFloat()
        smoothPitch += (pitch - smoothPitch) * 0.25f
        levelView.update(smoothRoll, smoothPitch)
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    /**
     * Bluetooth selfie remotes and the volume keys act as the shutter. Most remotes present themselves as a keyboard and
     * send VOLUME_UP/DOWN, ENTER/DPAD_CENTER, CAMERA or a media key; the key code is logged (tag SarXcamKey) to identify yours.
     */
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        val shutterKey = when (code) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_FOCUS,
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BUTTON_A,
            KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> true
            else -> false
        }
        if (e.action == KeyEvent.ACTION_DOWN) Log.i("SarXcamKey", "key ${KeyEvent.keyCodeToString(code)} repeat=${e.repeatCount} device=${e.device?.name} shutter=$shutterKey")
        if (!shutterKey) return super.dispatchKeyEvent(e)
        // let dialogs (guides picker, settings) keep their own Enter/Space handling
        if (!window.decorView.hasWindowFocus()) return super.dispatchKeyEvent(e)
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
            runOnUiThread { onShutter() }
        }
        return true
    }
    override fun onDestroy() {
        super.onDestroy()
        bg.shutdown()
    }
}
