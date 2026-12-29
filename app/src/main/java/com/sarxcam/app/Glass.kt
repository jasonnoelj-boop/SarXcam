package com.sarxcam.app

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.view.Window
import android.view.WindowManager

/** "Liquid glass" surfaces: a frosted translucent body, a soft top highlight and a bright rim. */
object Glass {
    /**
     * @param radiusDp corner radius in dp; use [oval] for circles
     * @param strength 1 = normal glass, >1 = brighter (selected/active), <1 = fainter
     */
    fun make(ctx: Context, radiusDp: Float, oval: Boolean = false, strength: Float = 1f): Drawable {
        val dp = ctx.resources.displayMetrics.density
        fun a(base: Int) = (base * strength).toInt().coerceIn(0, 255)
        fun shape() = GradientDrawable().apply { if (oval) shape = GradientDrawable.OVAL else cornerRadius = radiusDp * dp }

        val body = shape().apply {
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(Color.argb(a(70), 255, 255, 255), Color.argb(a(26), 255, 255, 255))
        }
        // specular highlight hugging the top edge
        val highlight = shape().apply {
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(Color.argb(a(90), 255, 255, 255), Color.argb(0, 255, 255, 255), Color.argb(0, 255, 255, 255))
        }
        // bright rim, plus a faint darker inner edge for depth
        val rim = shape().apply { setStroke((1.1f * dp).toInt().coerceAtLeast(1), Color.argb(a(150), 255, 255, 255)); setColor(Color.TRANSPARENT) }
        val inner = shape().apply { setStroke((1f * dp).toInt().coerceAtLeast(1), Color.argb(a(40), 0, 0, 0)); setColor(Color.TRANSPARENT) }

        return LayerDrawable(arrayOf(body, highlight, inner, rim)).also {
            val i = (1.2f * dp).toInt()
            it.setLayerInset(1, i, i, i, (30 * dp).toInt().coerceAtLeast(0).let { _ -> 0 })
            it.setLayerInset(2, i, i, i, i)
        }
    }

    /** A darker, larger glass sheet for dialogs and bottom sheets. */
    fun sheet(ctx: Context, topRadiusDp: Float): Drawable {
        val dp = ctx.resources.displayMetrics.density
        val r = topRadiusDp * dp
        val radii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        val body = GradientDrawable().apply {
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(0xB3202226.toInt(), 0xCC101114.toInt()); cornerRadii = radii
        }
        val rim = GradientDrawable().apply {
            setStroke((1.2f * dp).toInt().coerceAtLeast(1), 0x55FFFFFF); setColor(Color.TRANSPARENT); cornerRadii = radii
        }
        return LayerDrawable(arrayOf(body, rim))
    }

    /** A liquid-glass confirmation dialog (frosted backdrop, glass card, glass buttons) instead of the plain system one. */
    fun confirm(ctx: Context, title: String, message: String, yesLabel: String, onYes: () -> Unit, onNo: (() -> Unit)? = null) {
        val dp = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val dlg = android.app.Dialog(ctx)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        var answered = false
        fun label(t: String, size: Float, color: Int, bold: Boolean = false) = android.widget.TextView(ctx).apply {
            text = t; textSize = size; setTextColor(color); if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        fun button(t: String, color: Int, click: () -> Unit) = label(t, 16f, color, true).apply {
            gravity = android.view.Gravity.CENTER; setPadding(px(10), px(13), px(10), px(13)); background = make(ctx, 22f, false, 1f)
            setOnClickListener { answered = true; dlg.dismiss(); click() }
        }
        val card = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL; setPadding(px(22), px(22), px(22), px(18))
            background = android.graphics.drawable.LayerDrawable(arrayOf(
                GradientDrawable().apply { cornerRadius = 30 * dp; colors = intArrayOf(0xCC2A2D33.toInt(), 0xE0131418.toInt()); orientation = GradientDrawable.Orientation.TOP_BOTTOM },
                make(ctx, 30f, false, 1.1f)))
            addView(label(title, 20f, Color.WHITE, true))
            addView(label(message, 15f, 0xCCFFFFFF.toInt()), android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8); bottomMargin = px(20) })
            val row = android.widget.LinearLayout(ctx).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
            row.addView(button("Cancel", Color.WHITE) { onNo?.invoke() }, android.widget.LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(8) })
            row.addView(button(yesLabel, Color.rgb(255, 110, 110)) { onYes() }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            addView(row)
        }
        dlg.setContentView(card)
        dlg.setOnCancelListener { if (!answered) onNo?.invoke() }
        dlg.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout((ctx.resources.displayMetrics.widthPixels * 0.88f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.35f); blurBehind(this, 70)
        }
        dlg.show()
    }

    /** Frosts whatever is behind a dialog window (Android 12+; ignored where the phone doesn't allow it). */
    fun blurBehind(window: Window?, radiusPx: Int = 60) {
        window ?: return
        if (Build.VERSION.SDK_INT >= 31) {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            val lp = window.attributes
            lp.blurBehindRadius = radiusPx
            window.attributes = lp
        }
    }
}

/** A band of light that sweeps across the preview while the lens changes: the "liquid glass" highlight. */
class GlassSheenView(ctx: Context) : android.view.View(ctx) {
    var progress = 0f
        set(v) { field = v; invalidate() }
    private val p = android.graphics.Paint()
    override fun onDraw(c: android.graphics.Canvas) {
        if (progress <= 0f || progress >= 1f) return
        val w = width.toFloat(); val h = height.toFloat(); val band = w * 0.6f
        val x = -band + (w + band * 2) * progress
        p.shader = android.graphics.LinearGradient(x - band / 2, 0f, x + band / 2, h * 0.4f,
            intArrayOf(0x00FFFFFF, 0x66FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, p)
    }
}