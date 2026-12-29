package com.sarxcam.app

import android.content.Context
import android.graphics.Color

enum class CropGuide(val label: String, val w: Float, val h: Float) {
    NONE("Off", 0f, 0f),
    R1_1("1:1", 1f, 1f),
    R4_3("4:3", 4f, 3f),
    R3_2("3:2", 3f, 2f),
    R5_4("5:4", 5f, 4f),
    R4_5("4:5", 4f, 5f),
    R9_16("9:16", 9f, 16f),
    R16_9("16:9", 16f, 9f),
    R185("1.85:1", 1.85f, 1f),
    R200("2.00:1", 2f, 1f),
    R220("2.20:1", 2.2f, 1f),
    R235("2.35:1", 2.35f, 1f),
    R239("2.39:1", 2.39f, 1f),
    R240("2.40:1", 2.4f, 1f)
}
enum class Mode(val label: String) { PHOTO("PHOTO"), VIDEO("VIDEO"), PORTRAIT("PORTRAIT"), CINEMATIC("CINEMATIC") }

val F_STOPS = floatArrayOf(1.4f, 1.8f, 2.0f, 2.8f, 4f, 5.6f, 8f, 11f, 16f)
val LINE_COLORS = listOf("White" to Color.WHITE, "Yellow" to Color.rgb(255, 214, 0),
    "Green" to Color.rgb(80, 255, 120), "Red" to Color.rgb(255, 70, 70),
    "Cyan" to Color.rgb(0, 229, 255), "Orange" to Color.rgb(255, 152, 0))
val QUALITY_LABELS = listOf("4K", "1080p", "720p", "480p") // index = quality code: 0 UHD, 1 FHD, 2 HD, 3 SD
val VIDEO_FPS = listOf(24, 30, 60)

fun fLabel(f: Float): String = if (f == 2f) "f/2.0" else "f/" + f.toString().removeSuffix(".0")

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("sarxcam", Context.MODE_PRIVATE)

    /** Selected composition guides (ids from [Catalog]). */
    var guideIds: Set<String>
        get() = sp.getStringSet("guideIds", setOf("thirds", "hLevel"))!!.filter { Catalog.byId.containsKey(it) }.toSet()
        set(v) = sp.edit().putStringSet("guideIds", v).apply()
    /** Master switch: hides every guide and the crop mask without forgetting the selection. */
    var guidesOn by bool("guidesOn", true)
    /** Preview shape: 0 = 4:3, 1 = 16:9, 2 = full screen. */
    var ratioIdx by int("ratioIdx", 2)
    var vp1x by float("vp1x", 0.15f); var vp1y by float("vp1y", 0.42f)
    var vp2x by float("vp2x", 0.85f); var vp2y by float("vp2y", 0.42f)
    var vp3x by float("vp3x", 0.5f); var vp3y by float("vp3y", 0.08f)
    var flipH by bool("flipH", false)
    var flipV by bool("flipV", false)
    var front by bool("front", false)
    var colorIdx by int("colorIdx", 0)
    var opacity by int("opacity", 80)
    var cropIdx by int("cropIdx", 0)
    var liveCropIdx by int("liveCropIdx", 0)
    var stereoDepth by bool("stereoDepth", true)
    var liveCropFlip by bool("liveCropFlip", false)
    var liveCropMsIdx by int("liveCropMsIdx", 2)
    var modeIdx by int("modeIdx", 0)
    var qualityIdx by int("qualityIdx", 1)
    var fpsIdx by int("fpsIdx", 1)
    var fIdx by int("fIdx", 2)

    private fun bool(k: String, d: Boolean) = object : kotlin.properties.ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = sp.getBoolean(k, d)
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Boolean) =
            sp.edit().putBoolean(k, value).apply()
    }

    private fun float(k: String, d: Float) = object : kotlin.properties.ReadWriteProperty<Any?, Float> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = sp.getFloat(k, d)
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Float) = sp.edit().putFloat(k, value).apply()
    }
    private fun int(k: String, d: Int) = object : kotlin.properties.ReadWriteProperty<Any?, Int> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = sp.getInt(k, d)
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Int) =
            sp.edit().putInt(k, value).apply()
    }
}

/** Ratios for live video crop (width / height); 0 = the whole frame. */
val LIVE_CROPS = listOf("Original" to 0f, "16:9" to 16f / 9f, "4:3" to 4f / 3f, "3:2" to 3f / 2f, "1:1" to 1f, "4:5" to 0.8f, "9:16" to 9f / 16f,
    "1.85:1" to 1.85f, "2.00:1" to 2f, "2.20:1" to 2.2f, "2.35:1" to 2.35f, "2.39:1" to 2.39f, "2.40:1" to 2.4f)
/** Transition choices for live crop: label and length in ms (0 = instant). */
val LIVE_CROP_TRANSITIONS = listOf("Instant" to 0, "0.25s" to 250, "0.5s" to 500, "1s" to 1000, "2s" to 2000)