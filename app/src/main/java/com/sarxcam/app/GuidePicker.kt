package com.sarxcam.app

import android.app.Dialog
import android.content.Context
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AppCompatActivity

/** A small stand-in photo (sky, sun, hills, a person on the left third) so each card shows its lines over a picture. */
class SceneView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        p.shader = LinearGradient(0f, 0f, 0f, h, 0xFF4F7FB0.toInt(), 0xFFF0C99A.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, p); p.shader = null
        p.color = 0xFFFFE9A8.toInt(); c.drawCircle(w * 0.667f, h * 0.333f, h * 0.07f, p)
        val hills = Path().apply {
            moveTo(0f, h * 0.70f); quadTo(w * 0.30f, h * 0.52f, w * 0.60f, h * 0.72f)
            quadTo(w * 0.85f, h * 0.84f, w, h * 0.66f); lineTo(w, h); lineTo(0f, h); close()
        }
        p.color = 0xFF2F4A3A.toInt(); c.drawPath(hills, p)
        val px = w * 0.333f
        p.color = 0xFF17171E.toInt()
        c.drawCircle(px, h * 0.50f, h * 0.065f, p)
        c.drawRoundRect(RectF(px - h * 0.085f, h * 0.575f, px + h * 0.085f, h * 0.92f), h * 0.05f, h * 0.05f, p)
    }
}

/** Composition menu: categories, presets, and a picture card per guide. Changes apply to the live preview behind it. */
fun showGuidePicker(act: AppCompatActivity, prefs: Prefs, startCategory: String? = null, onChange: () -> Unit) {
    val dp = act.resources.displayMetrics.density
    fun dpi(v: Int) = (v * dp).toInt()
    val gold = Color.rgb(255, 214, 0)
    val dialog = Dialog(act)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

    var category = GuideCat.values().firstOrNull { it.name == startCategory } ?: GuideCat.GRIDS
    val tabViews = mutableMapOf<GuideCat, TextView>()
    val body = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    val thumbs = mutableListOf<GuideOverlayView>()

    fun tv(t: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(act).apply {
        text = t; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    fun cropIndexOf(label: String) = CropGuide.values().indexOfFirst { it.label == label }.coerceAtLeast(0)

    fun countIn(cat: GuideCat): Int = when (cat) {
        GuideCat.RATIOS -> if (prefs.cropIdx != 0) 1 else 0
        else -> Catalog.inCategory(cat).count { it.id in prefs.guideIds }
    }

    fun refreshTabs() {
        for ((cat, v) in tabViews) {
            val on = cat == category; val n = countIn(cat)
            v.text = if (n > 0) "${cat.title} · $n" else cat.title
            v.background = Glass.make(act, 18f, strength = if (on) 2.6f else 1f)
            v.setTextColor(if (on) gold else Color.WHITE); v.typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    lateinit var buildBody: () -> Unit

    fun changed() { onChange(); refreshTabs(); for (t in thumbs) { t.flipH = prefs.flipH; t.flipV = prefs.flipV; t.invalidate() } }

    // ---- cards
    val screenW = act.resources.displayMetrics.widthPixels
    val gap = dpi(10)
    val cardW = (screenW - dpi(28) - gap) / 2
    val thumbH = cardW * 3 / 4

    fun card(title: String, selected: Boolean, setup: (GuideOverlayView) -> Unit, onTap: () -> Unit): View {
        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dpi(14).toFloat(); setColor(0x331E1E22)
                setStroke(dpi(if (selected) 3 else 1), if (selected) gold else 0x44FFFFFF)
            }
            setPadding(dpi(6), dpi(6), dpi(6), dpi(6))
        }
        val pic = FrameLayout(act).apply {
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, dpi(10).toFloat()) }
            }
        }
        pic.addView(SceneView(act), FrameLayout.LayoutParams(-1, -1))
        val ov = GuideOverlayView(act).apply {
            lineColor = Color.WHITE; opacity = 100; flipH = prefs.flipH; flipV = prefs.flipV
            val src = floatArrayOf(prefs.vp1x, prefs.vp1y, prefs.vp2x, prefs.vp2y, prefs.vp3x, prefs.vp3y)
            for (i in 0..5) vp[i] = src[i]
            setup(this)
        }
        thumbs.add(ov); pic.addView(ov, FrameLayout.LayoutParams(-1, -1))
        if (selected) {
            pic.addView(tv("✓", 14f, Color.BLACK, true).apply {
                gravity = Gravity.CENTER; background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(gold) }
            }, FrameLayout.LayoutParams(dpi(24), dpi(24), Gravity.TOP or Gravity.END).apply { setMargins(0, dpi(6), dpi(6), 0) })
        }
        card.addView(pic, LinearLayout.LayoutParams(-1, thumbH - dpi(12)))
        card.addView(tv(title, 13f).apply { setPadding(dpi(4), dpi(6), dpi(4), dpi(2)); maxLines = 2 })
        card.setOnClickListener { onTap() }
        return card
    }

    fun note(text: String) = body.addView(tv(text, 12f, 0x99FFFFFF.toInt()).apply { setPadding(dpi(4), 0, 0, dpi(10)) })

    fun addGrid(cards: List<View>) {
        for (i in cards.indices step 2) {
            val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
            for (j in i until minOf(i + 2, cards.size)) {
                row.addView(cards[j], LinearLayout.LayoutParams(cardW, -2).apply { if (j % 2 == 0) rightMargin = gap; bottomMargin = gap })
            }
            body.addView(row)
        }
    }

    buildBody = {
        body.removeAllViews(); thumbs.clear()
        val cards = mutableListOf<View>()
        if (category == GuideCat.RATIOS) {
            note("Dims everything outside the frame. Photos and videos are still captured at full size.")
            CropGuide.values().forEachIndexed { i, cg ->
                val sel = prefs.cropIdx == i && i != 0
                cards.add(card(if (i == 0) "No frame" else cg.label, sel, { ov -> ov.crop = cg }, {
                    prefs.cropIdx = if (prefs.cropIdx == i) 0 else i; changed(); buildBody()
                }))
            }
        } else {
            if (category == GuideCat.PERSPECTIVE) note("Drag the VP handles on the camera screen to place the vanishing points.")
            if (category == GuideCat.ALIGNMENT) note("Level, vertical level and horizon use the phone's sensors.")
            for (g in Catalog.inCategory(category)) {
                val sel = g.id in prefs.guideIds
                cards.add(card(g.name, sel, { ov -> if (g.thumb != null) ov.thumbOnly = g else ov.activeIds = setOf(g.id) }, {
                    prefs.guideIds = if (sel) prefs.guideIds - g.id else prefs.guideIds + g.id; changed(); buildBody()
                }))
            }
        }
        addGrid(cards)
        refreshTabs()
    }

    // ---- header
    val header = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    header.addView(tv("Composition", 21f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
    val onChip = tv("", 14f).apply { setPadding(dpi(14), dpi(7), dpi(14), dpi(7)); gravity = Gravity.CENTER }
    fun paintOn() {
        onChip.text = if (prefs.guidesOn) "Guides on" else "Guides off"
        onChip.background = Glass.make(act, 18f, strength = if (prefs.guidesOn) 2.6f else 1f)
        onChip.setTextColor(if (prefs.guidesOn) gold else Color.WHITE)
    }
    paintOn()
    onChip.setOnClickListener { prefs.guidesOn = !prefs.guidesOn; paintOn(); onChange() }
    header.addView(onChip)
    header.addView(tv("Done", 17f, gold, true).apply { setPadding(dpi(14), dpi(8), dpi(4), dpi(8)); setOnClickListener { dialog.dismiss() } })

    fun chipRow(): Pair<HorizontalScrollView, LinearLayout> {
        val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        return HorizontalScrollView(act).apply { isHorizontalScrollBarEnabled = false; addView(row) } to row
    }
    fun addChip(row: LinearLayout, label: String, on: Boolean, tap: (TextView) -> Unit): TextView {
        val t = tv(label, 14f).apply {
            setPadding(dpi(14), dpi(8), dpi(14), dpi(8)); gravity = Gravity.CENTER
            background = Glass.make(act, 18f, strength = if (on) 2.6f else 1f); setTextColor(if (on) gold else Color.WHITE)
        }
        t.setOnClickListener { tap(t) }
        row.addView(t, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dpi(8) })
        return t
    }
    fun styleToggle(t: TextView, on: Boolean) { t.background = Glass.make(act, 18f, strength = if (on) 2.6f else 1f); t.setTextColor(if (on) gold else Color.WHITE) }

    // presets and options
    val (presetScroll, presetRow) = chipRow()
    for (pr in Catalog.presets) addChip(presetRow, pr.name, false) {
        prefs.guideIds = pr.ids; prefs.cropIdx = pr.cropLabel?.let { l -> cropIndexOf(l) } ?: 0
        prefs.guidesOn = true; paintOn(); changed(); buildBody()
    }
    addChip(presetRow, "Clear all", false) { prefs.guideIds = emptySet(); prefs.cropIdx = 0; changed(); buildBody() }
    addChip(presetRow, "Mirror ⇆", prefs.flipH) { t -> prefs.flipH = !prefs.flipH; styleToggle(t, prefs.flipH); changed() }
    addChip(presetRow, "Flip ⇅", prefs.flipV) { t -> prefs.flipV = !prefs.flipV; styleToggle(t, prefs.flipV); changed() }

    // categories
    val (catScroll, catRow) = chipRow()
    for (cat in GuideCat.values()) tabViews[cat] = addChip(catRow, cat.title, cat == category) { category = cat; buildBody() }

    val root = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL; background = Glass.sheet(act, 26f); setPadding(dpi(14), dpi(12), dpi(14), dpi(8))
        addView(header)
        addView(presetScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(10) })
        addView(catScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(8); bottomMargin = dpi(10) })
        addView(ScrollView(act).apply { isVerticalScrollBarEnabled = false; addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
    }
    buildBody()

    dialog.setContentView(root)
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (act.resources.displayMetrics.heightPixels * 0.74f).toInt())
        setGravity(Gravity.BOTTOM)
        clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        Glass.blurBehind(this, 70)
    }
    dialog.setCanceledOnTouchOutside(true)
    dialog.show()
}
