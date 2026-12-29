@file:Suppress("UNCHECKED_CAST")
package com.sarxcam.app

import android.app.AlertDialog
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import java.util.concurrent.Executors

class MediaItem(val uri: Uri, val isVideo: Boolean, val dateAdded: Long, val name: String)

/** Everything SarXcam saved: Pictures/SarXcam and Movies/SarXcam. Our own files need no storage permission. */
object MediaRepo {
    fun query(ctx: Context): MutableList<MediaItem> {
        val out = mutableListOf<MediaItem>()
        fun run(base: Uri, folder: String, video: Boolean) {
            val proj = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.DISPLAY_NAME)
            ctx.contentResolver.query(base, proj, "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("$folder%"), null)?.use { c ->
                while (c.moveToNext()) {
                    out.add(MediaItem(ContentUris.withAppendedId(base, c.getLong(0)), video, c.getLong(1), c.getString(2) ?: ""))
                }
            }
        }
        try {
            run(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/SarXcam", false)
            run(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/SarXcam", true)
        } catch (e: Exception) { android.util.Log.e("SarXcamGallery", "query failed", e) }
        out.sortByDescending { it.dateAdded }
        return out
    }
}

private object Thumbs {
    val cache = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, v: Bitmap) = v.byteCount
    }
    val pool = Executors.newFixedThreadPool(3)
    val main = Handler(Looper.getMainLooper())

    /** Full-quality decode for the viewer (photos); falls back to the thumbnail for videos. */
    fun loadFull(ctx: Context, uri: Uri, isVideo: Boolean, maxSide: Int, target: ImageView) {
        if (isVideo) { load(ctx, uri, maxSide, target); return }
        val key = "full:$uri@$maxSide"
        target.tag = key
        cache.get(key)?.let { target.setImageBitmap(it); return }
        target.setImageDrawable(null)
        pool.execute {
            try {
                val src = android.graphics.ImageDecoder.createSource(ctx.contentResolver, uri)
                val bm = android.graphics.ImageDecoder.decodeBitmap(src) { dec, info, _ ->
                    val big = maxOf(info.size.width, info.size.height)
                    if (big > maxSide) dec.setTargetSize(info.size.width * maxSide / big, info.size.height * maxSide / big)
                    dec.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                }
                cache.put(key, bm)
                main.post { if (target.tag == key) target.setImageBitmap(bm) }
            } catch (e: Exception) { android.util.Log.w("SarXcamGallery", "full $uri", e); main.post { if (target.tag == key) load(ctx, uri, maxSide, target) } }
        }
    }

    fun load(ctx: Context, uri: Uri, size: Int, target: ImageView) {
        val key = "$uri@$size"
        target.tag = key
        cache.get(key)?.let { target.setImageBitmap(it); return }
        target.setImageDrawable(null)
        pool.execute {
            try {
                val bm = ctx.contentResolver.loadThumbnail(uri, Size(size, size), null)
                cache.put(key, bm)
                main.post { if (target.tag == key) target.setImageBitmap(bm) }
            } catch (e: Exception) { android.util.Log.w("SarXcamGallery", "thumb $uri", e) }
        }
    }
}

private fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

private fun Context.label(text: String, size: Float = 16f, color: Int = Color.WHITE) = TextView(this).apply {
    this.text = text; textSize = size; setTextColor(color); gravity = Gravity.CENTER
}

private fun Context.playBadge() = TextView(this).apply {
    text = "▶"; textSize = 28f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x88000000.toInt()) }
}

private fun Context.glassPill(text: String, size: Float = 15f, color: Int = Color.WHITE) = TextView(this).apply {
    this.text = text; textSize = size; setTextColor(color); gravity = Gravity.CENTER
    setPadding(dp(16), dp(9), dp(16), dp(9)); background = Glass.make(this@glassPill, 20f)
}

private fun Context.glassCircle(text: String, sizeDp: Int = 46) = TextView(this).apply {
    this.text = text; textSize = 26f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
    background = Glass.make(this@glassCircle, 0f, oval = true); layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    setPadding(0, 0, 0, dp(3))
}

/** Blurred, dimmed backdrop (set its bitmap with [Thumbs.load]); sits under everything in a screen. */
private fun Context.ambientBackdrop(root: FrameLayout): ImageView {
    val img = ImageView(this).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        if (android.os.Build.VERSION.SDK_INT >= 31) setRenderEffect(android.graphics.RenderEffect.createBlurEffect(50f, 50f, android.graphics.Shader.TileMode.CLAMP))
    }
    root.addView(img, FrameLayout.LayoutParams(-1, -1))
    root.addView(View(this).apply { setBackgroundColor(0x99000000.toInt()) }, FrameLayout.LayoutParams(-1, -1))
    return img
}
class GalleryActivity : AppCompatActivity() {
    private var items = mutableListOf<MediaItem>()
    private lateinit var recycler: RecyclerView
    private lateinit var empty: TextView
    private lateinit var count: TextView

    private lateinit var backdrop: ImageView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        backdrop = ambientBackdrop(root)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        top.addView(glassCircle("‹").apply { setOnClickListener { finish() } })
        top.addView(label("Gallery", 22f).apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = Gravity.START or Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        count = glassPill("", 14f, Color.LTGRAY).apply { visibility = View.GONE }
        top.addView(count)
        content.addView(top)
        val frame = FrameLayout(this)
        recycler = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@GalleryActivity, 3); clipToPadding = false; setPadding(dp(6), dp(4), dp(6), dp(24))
        }
        empty = label("No photos or videos yet", 16f, Color.GRAY).apply { visibility = View.GONE }
        frame.addView(recycler, FrameLayout.LayoutParams(-1, -1))
        frame.addView(empty, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        content.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
    }
    override fun onResume() {
        super.onResume()
        items = MediaRepo.query(this)
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        count.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        count.text = "${items.size} items"
        items.firstOrNull()?.let { Thumbs.load(this, it.uri, 96, backdrop) }
        val size = (resources.displayMetrics.widthPixels - dp(12)) / 3
        recycler.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = items.size
            override fun onCreateViewHolder(p: ViewGroup, t: Int): RecyclerView.ViewHolder {
                val cell = FrameLayout(p.context).apply {
                    layoutParams = RecyclerView.LayoutParams(size, size); setPadding(dp(3), dp(3), dp(3), dp(3))
                }
                val img = ImageView(p.context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0x33FFFFFF)
                    clipToOutline = true
                    outlineProvider = object : android.view.ViewOutlineProvider() { override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(14).toFloat()) } }
                }
                cell.addView(img, FrameLayout.LayoutParams(-1, -1))
                val badge = p.context.label("▶", 11f).apply { visibility = View.GONE; setPadding(dp(8), dp(5), dp(7), dp(5)); background = Glass.make(p.context, 0f, oval = true) }
                cell.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(10), dp(10)) })
                cell.tag = Pair(img, badge)
                return object : RecyclerView.ViewHolder(cell) {}
            }
            override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
                val (img, badge) = h.itemView.tag as Pair<ImageView, TextView>
                val it = items[pos]
                Thumbs.load(this@GalleryActivity, it.uri, 360, img)
                badge.visibility = if (it.isVideo) View.VISIBLE else View.GONE
                h.itemView.setOnClickListener { startActivity(Intent(this@GalleryActivity, ViewerActivity::class.java).putExtra("index", pos)) }
            }
        }
    }
}

class ViewerActivity : AppCompatActivity() {
    private var items = mutableListOf<MediaItem>()
    private lateinit var pager: ViewPager2
    private lateinit var title: TextView
    private lateinit var viewerBackdrop: ImageView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        items = MediaRepo.query(this)
        if (items.isEmpty()) { finish(); return }
        // edge to edge: the picture/video runs under the status and navigation bars, no gaps at the sides
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT; window.navigationBarColor = Color.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.also { it.layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        viewerBackdrop = ambientBackdrop(root)
        pager = ViewPager2(this)
        pager.adapter = PagerAdapter()
        pager.setCurrentItem(intent.getIntExtra("index", 0).coerceIn(0, items.size - 1), false)
        root.addView(pager, FrameLayout.LayoutParams(-1, -1))

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(40), dp(14), dp(10)) }
        bar.addView(glassCircle("‹").apply { setOnClickListener { finish() } })
        title = glassPill("", 14f, Color.WHITE)
        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bar.addView(title)
        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bar.addView(glassPill("Share", 15f).apply { setOnClickListener { share() } })
        bar.addView(glassPill("Delete", 15f, Color.rgb(255, 110, 110)).apply { setOnClickListener { confirmDelete() } }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        setContentView(root)
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) { requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR; updateTitle() }
        })
        updateTitle()
        if (intent.getBooleanExtra("confirm", false)) root.postDelayed({ confirmDelete() }, 800)
    }

    private fun updateTitle() {
        title.text = "${pager.currentItem + 1} / ${items.size}"
        items.getOrNull(pager.currentItem)?.let { Thumbs.load(this, it.uri, 96, viewerBackdrop) }
    }

    private fun share() {
        val it = items.getOrNull(pager.currentItem) ?: return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = if (it.isVideo) "video/mp4" else "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, it.uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Share"))
    }

    private fun confirmDelete() {
        val pos = pager.currentItem
        val it = items.getOrNull(pos) ?: return
        Glass.confirm(this, if (it.isVideo) "Delete this video?" else "Delete this photo?", "It will be removed from your phone.", "Delete", {
            try { contentResolver.delete(it.uri, null, null) } catch (e: Exception) { android.util.Log.e("SarXcamGallery", "delete", e) }
            items.removeAt(pos)
            if (items.isEmpty()) finish() else { pager.adapter!!.notifyDataSetChanged(); updateTitle() }
        })
    }

    private fun removeVideo(v: VideoView) { val zf = v.parent as? View; (zf?.parent as? ViewGroup)?.removeView(zf) }

    private inner class PagerAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int): RecyclerView.ViewHolder {
            val page = FrameLayout(p.context).apply { layoutParams = ViewGroup.LayoutParams(-1, -1) }
            val img = ZoomImageView(p.context)
            val play = p.context.playBadge().apply { visibility = View.GONE }
            page.addView(img, FrameLayout.LayoutParams(-1, -1))
            page.addView(play, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
            page.tag = Triple(img, play, arrayOfNulls<VideoView>(1))
            return object : RecyclerView.ViewHolder(page) {}
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val (img, play, vv) = h.itemView.tag as Triple<ImageView, TextView, Array<VideoView?>>
            val it = items[pos]
            vv[0]?.let { v -> v.stopPlayback(); removeVideo(v); vv[0] = null }
            img.visibility = View.VISIBLE
            Thumbs.loadFull(this@ViewerActivity, it.uri, it.isVideo, 2400, img)
            play.visibility = if (it.isVideo) View.VISIBLE else View.GONE
            play.setOnClickListener(null); img.setOnClickListener(null)
            if (it.isVideo) {
                val start = View.OnClickListener {
                    val v = VideoView(this@ViewerActivity)
                    val zf = VideoZoomFrame(this@ViewerActivity)
                    zf.addView(v, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
                    (h.itemView as FrameLayout).setBackgroundColor(Color.BLACK)   // no blurred backdrop peeking at the sides of a video
                    (h.itemView as FrameLayout).addView(zf, 1, FrameLayout.LayoutParams(-1, -1))
                    vv[0] = v
                    v.setMediaController(MediaController(this@ViewerActivity).also { mc -> mc.setAnchorView(v) })
                    v.setVideoURI(items[h.bindingAdapterPosition].uri)
                    img.visibility = View.GONE; play.visibility = View.GONE
                    // a landscape video plays in landscape: turn the viewer sideways for it (and let go again on the next page)
                    v.setOnPreparedListener { mp ->
                        zf.setVideoSize(mp.videoWidth, mp.videoHeight)
                        if (mp.videoWidth > mp.videoHeight) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        mp.start()
                    }
                }
                play.setOnClickListener(start); img.setOnClickListener(start)
            }
        }

        override fun onViewRecycled(h: RecyclerView.ViewHolder) {
            val t = h.itemView.tag as? Triple<ImageView, TextView, Array<VideoView?>>
            t?.third?.get(0)?.let { v -> v.stopPlayback(); removeVideo(v); t.third[0] = null }
        }
    }
}

/** Image view with pinch zoom (1x-6x), double-tap zoom and drag-to-pan. Zoomed in, it keeps touches from the pager so panning works. */
class ZoomImageView(ctx: Context) : ImageView(ctx) {
    private val m = android.graphics.Matrix()
    private val rect = android.graphics.RectF()
    private var scale = 1f

    private val scaler = android.view.ScaleGestureDetector(ctx, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: android.view.ScaleGestureDetector): Boolean { zoomBy(d.scaleFactor, d.focusX, d.focusY); return true }
    })
    private val taps = android.view.GestureDetector(ctx, object : android.view.GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: android.view.MotionEvent) = true
        override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
            if (scale > 1.05f) fit() else zoomBy(3f, e.x, e.y)
            return true
        }
        override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean { performClick(); return true }
        override fun onScroll(e1: android.view.MotionEvent?, e2: android.view.MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale > 1.01f) { m.postTranslate(-dx, -dy); clamp(); imageMatrix = m }
            return scale > 1.01f
        }
    })

    init { scaleType = ScaleType.MATRIX }

    override fun setImageDrawable(d: android.graphics.drawable.Drawable?) { super.setImageDrawable(d); post { fit() } }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); fit() }

    fun fit() {
        val d = drawable ?: return
        if (width == 0 || height == 0 || d.intrinsicWidth <= 0) return
        val s = minOf(width.toFloat() / d.intrinsicWidth, height.toFloat() / d.intrinsicHeight)
        m.reset(); m.postScale(s, s)
        m.postTranslate((width - d.intrinsicWidth * s) / 2f, (height - d.intrinsicHeight * s) / 2f)
        scale = 1f; imageMatrix = m
    }

    private fun zoomBy(f: Float, fx: Float, fy: Float) {
        val target = (scale * f).coerceIn(1f, 6f)
        val k = target / scale
        m.postScale(k, k, fx, fy); scale = target
        if (scale <= 1.001f) fit() else { clamp(); imageMatrix = m }
    }

    private fun clamp() {
        val d = drawable ?: return
        rect.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()); m.mapRect(rect)
        var dx = 0f; var dy = 0f
        dx = if (rect.width() <= width) (width - rect.width()) / 2f - rect.left else when { rect.left > 0 -> -rect.left; rect.right < width -> width - rect.right; else -> 0f }
        dy = if (rect.height() <= height) (height - rect.height()) / 2f - rect.top else when { rect.top > 0 -> -rect.top; rect.bottom < height -> height - rect.bottom; else -> 0f }
        m.postTranslate(dx, dy)
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        if (!scaler.isInProgress) taps.onTouchEvent(e)
        parent?.requestDisallowInterceptTouchEvent(scale > 1.01f || e.pointerCount > 1)
        return true
    }
}

/** Holds a VideoView and lets it be pinched (1x-6x), dragged and double-tapped between "fit" and "fill the screen". */
class VideoZoomFrame(ctx: Context) : FrameLayout(ctx) {
    private var vw = 0; private var vh = 0
    private var scale = 1f
    private var tx = 0f; private var ty = 0f
    private val child get() = getChildAt(0)

    fun setVideoSize(w: Int, h: Int) { vw = w; vh = h }

    /** Size the video is drawn at when it just fits inside the frame. */
    private fun fitSize(): Pair<Float, Float> {
        if (vw <= 0 || vh <= 0 || width == 0) return width.toFloat() to height.toFloat()
        val s = minOf(width.toFloat() / vw, height.toFloat() / vh)
        return vw * s to vh * s
    }

    private fun apply() {
        val c = child ?: return
        val (dw, dh) = fitSize()
        val mx = maxOf(0f, (dw * scale - width) / 2f); val my = maxOf(0f, (dh * scale - height) / 2f)
        tx = tx.coerceIn(-mx, mx); ty = ty.coerceIn(-my, my)
        c.pivotX = width / 2f; c.pivotY = height / 2f
        c.scaleX = scale; c.scaleY = scale; c.translationX = tx; c.translationY = ty
    }

    private fun setScale(s: Float) { scale = s.coerceIn(1f, 6f); if (scale <= 1.001f) { tx = 0f; ty = 0f }; apply() }

    private val scaler = android.view.ScaleGestureDetector(ctx, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: android.view.ScaleGestureDetector): Boolean { setScale(scale * d.scaleFactor); return true }
    })
    private val taps = android.view.GestureDetector(ctx, object : android.view.GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: android.view.MotionEvent) = true
        override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
            val (dw, dh) = fitSize()
            val fill = if (dw > 0 && dh > 0) maxOf(width / dw, height / dh) else 1f
            if (scale > 1.05f) setScale(1f) else setScale(maxOf(fill, 1.5f))   // fit <-> fill the screen
            return true
        }
        override fun onScroll(e1: android.view.MotionEvent?, e2: android.view.MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale > 1.01f) { tx -= dx; ty -= dy; apply(); return true }
            return false
        }
    })

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); scale = 1f; tx = 0f; ty = 0f; apply() }

    // single taps still reach the video's own controls; pinches, drags (when zoomed) and double taps are ours
    override fun onInterceptTouchEvent(e: android.view.MotionEvent): Boolean {
        scaler.onTouchEvent(e); taps.onTouchEvent(e)
        val take = e.pointerCount > 1 || scaler.isInProgress || (scale > 1.01f && e.actionMasked == android.view.MotionEvent.ACTION_MOVE)
        if (take) parent?.requestDisallowInterceptTouchEvent(true)
        return take
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        scaler.onTouchEvent(e); taps.onTouchEvent(e)
        parent?.requestDisallowInterceptTouchEvent(scale > 1.01f || e.pointerCount > 1)
        return true
    }
}