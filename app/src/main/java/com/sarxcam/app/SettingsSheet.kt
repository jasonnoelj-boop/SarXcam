package com.sarxcam.app

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** Liquid-glass settings sheet: guide line colour/opacity, crop guide, video resolution and frame rate. */
/**
 * @param qualities resolutions this camera really supports, as (label, code) pairs
 * @param selectedQuality code of the resolution currently in use
 * @param fpsOptions frame rates this camera really supports
 * @param selectedFps frame rate currently in use
 */
fun showSettingsSheet(
    act: AppCompatActivity, prefs: Prefs,
    qualities: List<Pair<String, Int>>, selectedQuality: Int, fpsOptions: List<Int>, selectedFps: Int,
    onOverlayChange: () -> Unit, onVideoChange: () -> Unit
) {
    val dp = act.resources.displayMetrics.density
    fun dpi(v: Int) = (v * dp).toInt()
    val gold = Color.rgb(255, 214, 0)
    val dialog = Dialog(act)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

    fun tv(t: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(act).apply {
        text = t; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(2), 0, dpi(2), dpi(24)) }
    fun section(title: String) = col.addView(tv(title.uppercase(), 12f, 0xAAFFFFFF.toInt(), true).apply {
        letterSpacing = 0.08f; setPadding(dpi(6), dpi(18), 0, dpi(8))
    })

    /** Glass segmented control: one capsule, a brighter glass pill under the selected option. */
    fun segmented(options: List<String>, selected: Int, onPick: (Int) -> Unit): View {
        val cells = mutableListOf<TextView>()
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; background = Glass.make(act, 22f); setPadding(dpi(4), dpi(4), dpi(4), dpi(4))
        }
        fun paint(sel: Int) {
            cells.forEachIndexed { i, c ->
                c.background = if (i == sel) Glass.make(act, 18f, strength = 2.6f) else null
                c.setTextColor(if (i == sel) gold else Color.WHITE)
                c.typeface = if (i == sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }
        options.forEachIndexed { i, label ->
            val c = tv(label, 15f).apply {
                gravity = Gravity.CENTER; setPadding(dpi(8), dpi(10), dpi(8), dpi(10))
                setOnClickListener { paint(i); onPick(i) }
            }
            cells.add(c); row.addView(c, LinearLayout.LayoutParams(0, -2, 1f))
        }
        paint(selected)
        return row
    }

    // header
    val header = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    header.addView(tv("Settings", 21f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
    header.addView(tv("Done", 17f, gold, true).apply { setPadding(dpi(12), dpi(8), dpi(4), dpi(8)); setOnClickListener { dialog.dismiss() } })

    // line colour
    section("Guide line colour")
    val swatches = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dpi(8), dpi(6), dpi(8), dpi(6)) }
    val swatchViews = mutableListOf<View>()
    fun paintSwatches() {
        swatchViews.forEachIndexed { i, v ->
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(LINE_COLORS[i].second)
                setStroke(if (i == prefs.colorIdx) dpi(3) else dpi(1), if (i == prefs.colorIdx) Color.WHITE else 0x66FFFFFF)
            }
            v.scaleX = if (i == prefs.colorIdx) 1.12f else 1f; v.scaleY = v.scaleX
        }
    }
    LINE_COLORS.forEachIndexed { i, _ ->
        val v = View(act).apply { setOnClickListener { prefs.colorIdx = i; paintSwatches(); onOverlayChange() } }
        swatchViews.add(v); swatches.addView(v, LinearLayout.LayoutParams(dpi(40), dpi(40)).apply { rightMargin = dpi(12) })
    }
    paintSwatches()
    col.addView(HorizontalScrollView(act).apply { isHorizontalScrollBarEnabled = false; addView(swatches) })

    // opacity
    section("Guide line opacity")
    val valueLabel = tv("${prefs.opacity}%", 15f, gold, true)
    val sliderRow = LinearLayout(act).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = Glass.make(act, 22f)
        setPadding(dpi(16), dpi(10), dpi(16), dpi(10))
    }
    val seek = SeekBar(act).apply {
        max = 100; progress = prefs.opacity
        progressTintList = ColorStateList.valueOf(gold); thumbTintList = ColorStateList.valueOf(Color.WHITE)
        progressBackgroundTintList = ColorStateList.valueOf(0x55FFFFFF)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { prefs.opacity = p; valueLabel.text = "$p%"; onOverlayChange() }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }
    sliderRow.addView(seek, LinearLayout.LayoutParams(0, -2, 1f))
    sliderRow.addView(valueLabel, LinearLayout.LayoutParams(dpi(52), -2).apply { leftMargin = dpi(8) })
    col.addView(sliderRow)

    // crop guide
    section("Crop guide (darkens the outside)")
    val crops = CropGuide.values().toList()
    val cropCells = mutableListOf<TextView>()
    val cropRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
    fun paintCrops() = cropCells.forEachIndexed { i, c ->
        val on = i == prefs.cropIdx
        c.background = Glass.make(act, 18f, strength = if (on) 2.6f else 1f)
        c.setTextColor(if (on) gold else Color.WHITE); c.typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }
    crops.forEachIndexed { i, g ->
        val c = tv(g.label, 14f).apply {
            gravity = Gravity.CENTER; setPadding(dpi(16), dpi(9), dpi(16), dpi(9))
            setOnClickListener { prefs.cropIdx = i; paintCrops(); onOverlayChange() }
        }
        cropCells.add(c); cropRow.addView(c, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dpi(8) })
    }
    paintCrops()
    col.addView(HorizontalScrollView(act).apply { isHorizontalScrollBarEnabled = false; addView(cropRow) })

    // video
    section("Video resolution")
    col.addView(segmented(qualities.map { it.first }, qualities.indexOfFirst { it.second == selectedQuality }.coerceAtLeast(0)) { prefs.qualityIdx = qualities[it].second; onVideoChange() })
    section("Video frame rate")
    col.addView(segmented(fpsOptions.map { "$it fps" }, fpsOptions.indexOf(selectedFps).coerceAtLeast(0)) { prefs.fpsIdx = VIDEO_FPS.indexOf(fpsOptions[it]).coerceAtLeast(0); onVideoChange() })
    col.addView(tv("Only the resolutions and frame rates this phone supports are shown. Cinematic video is limited to 1080p.", 12f, 0x88FFFFFF.toInt()).apply { setPadding(dpi(6), dpi(8), 0, 0) })

    val root = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL; background = Glass.sheet(act, 26f); setPadding(dpi(16), dpi(14), dpi(16), 0)
        addView(header)
        addView(ScrollView(act).apply { isVerticalScrollBarEnabled = false; addView(col) }, LinearLayout.LayoutParams(-1, 0, 1f))
    }
    dialog.setContentView(root)
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (act.resources.displayMetrics.heightPixels * 0.72f).toInt())
        setGravity(Gravity.BOTTOM)
        clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        Glass.blurBehind(this, 70)
    }
    dialog.setCanceledOnTouchOutside(true)
    dialog.show()
}
