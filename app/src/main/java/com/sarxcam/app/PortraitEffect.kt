package com.sarxcam.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix as GMatrix
import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ln

/** Rotates an upright w x h array back into sensor orientation (the orientation of the GL frame texture). */
private fun uprightToSensor(src: FloatArray, wu: Int, hu: Int, rot: Int, fillIfNone: Boolean, none: Float): Pair<ByteArray, IntArray> {
    val ws = if (rot % 180 == 0) wu else hu
    val hs = if (rot % 180 == 0) hu else wu
    val out = ByteArray(ws * hs)
    for (ys in 0 until hs) for (xs in 0 until ws) {
        val xu: Int; val yu: Int
        when (rot) {
            90 -> { xu = hs - 1 - ys; yu = xs }
            180 -> { xu = wu - 1 - xs; yu = hu - 1 - ys }
            270 -> { xu = ys; yu = ws - 1 - xs }
            else -> { xu = xs; yu = ys }
        }
        val v = if (fillIfNone) none else src[yu * wu + xu]
        out[ys * ws + xs] = (v * 255f).toInt().coerceIn(0, 255).toByte()
    }
    return out to intArrayOf(ws, hs)
}

/**
 * Live analysis of camera frames: a person mask every frame (ML Kit stream mode) and, optionally, a depth map a
 * couple of times a second (MiDaS), both rotated to sensor orientation for the GL shader.
 */
class MaskAnalyzer(
    private val ctx: Context? = null,
    private val noPersonValue: Float = 1f,          // mask value when nobody is found: 1 = no blur (video), 0 = no protection (depth mode)
    private val tap: (() -> Pair<Float, Float>?)? = null,
    private val depthSink: ((ByteArray, Int, Int, Float) -> Unit)? = null,
    private val sink: (ByteArray, Int, Int) -> Unit
) : ImageAnalysis.Analyzer {
    private val seg = Segmentation.getClient(
        SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).enableRawSizeMask().build()
    )
    private val exec = Executors.newSingleThreadExecutor()
    private val depthExec = Executors.newSingleThreadExecutor()
    private var prev: FloatArray? = null
    private var prevDepth: FloatArray? = null
    private var prevFocus = -1f
    @Volatile private var lastMask: FloatArray? = null
    @Volatile private var lastPerson = false
    @Volatile private var subjectBytes: ByteArray? = null
    @Volatile private var depthBusy = false
    private var lastDepthAt = 0L
    private var lastLog = 0L

    override fun analyze(image: ImageProxy) {
        val media = image.image
        if (media == null) { image.close(); return }
        val rot = image.imageInfo.rotationDegrees

        if (depthSink != null && ctx != null && !depthBusy && System.currentTimeMillis() - lastDepthAt > ThermalGovernor.depthIntervalMs) {
            try {
                depthBusy = true; lastDepthAt = System.currentTimeMillis()
                var bmp = image.toBitmap()
                if (rot != 0) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, GMatrix().apply { postRotate(rot.toFloat()) }, true)
                depthExec.execute { try { runDepth(bmp, rot) } catch (e: Throwable) { Log.e("SarXcamDepth", "live depth", e) } finally { depthBusy = false } }
            } catch (e: Throwable) { depthBusy = false; Log.e("SarXcamDepth", "grab", e) }
        }

        seg.process(InputImage.fromMediaImage(media, rot))
            .addOnSuccessListener(exec) { m ->
                val wu = m.width; val hu = m.height; val n = wu * hu
                val buf = m.buffer; buf.rewind()
                val cur = FloatArray(n) { buf.float }
                val p = prev
                if (p != null && p.size == n) for (i in 0 until n) cur[i] = 0.5f * cur[i] + 0.5f * p[i]
                prev = cur
                var cnt = 0
                for (v in cur) if (v > 0.5f) cnt++
                val noPerson = cnt < n * 0.01f
                lastMask = cur; lastPerson = !noPerson
                val sb = subjectBytes
                val useSubject = noPerson && depthSink != null && sb != null && sb.size == wu * hu
                val (bytes0, dims) = uprightToSensor(cur, wu, hu, rot, noPerson, noPersonValue)
                val bytes = if (useSubject) sb!! else bytes0
                if (System.currentTimeMillis() - lastLog > 2000) {
                    lastLog = System.currentTimeMillis()
                    Log.i("SarXcamMask", "rot=$rot mask=${wu}x$hu person=${!noPerson} img=${image.width}x${image.height}")
                }
                sink(bytes, dims[0], dims[1])
            }
            .addOnCompleteListener(exec) { image.close() }
    }

    private fun runDepth(upright: Bitmap, rot: Int) {
        val d = DepthEstimator.run(ctx!!, upright)          // upright, 0..1, 1 = near
        val cur = d.d
        val pd = prevDepth
        if (pd != null && pd.size == cur.size) for (i in cur.indices) cur[i] = 0.5f * cur[i] + 0.5f * pd[i]
        prevDepth = cur

        // focus depth: tapped point > person (median under mask) > centre
        val t = tap?.invoke()
        var focus: Float
        val mk = lastMask
        if (t != null) focus = avgAt(cur, d.w, d.h, t.first, t.second)
        else if (lastPerson && mk != null && mk.size == cur.size) {
            val vals = ArrayList<Float>()
            for (i in cur.indices step 3) if (mk[i] > 0.6f) vals.add(cur[i])
            focus = if (vals.isEmpty()) avgAt(cur, d.w, d.h, 0.5f, 0.5f) else { vals.sort(); vals[vals.size / 2] }
        } else focus = avgAt(cur, d.w, d.h, 0.5f, 0.5f)
        if (prevFocus >= 0f) focus = 0.6f * focus + 0.4f * prevFocus
        prevFocus = focus

        val (bytes, dims) = uprightToSensor(cur, d.w, d.h, rot, false, 0f)
        // no person: protect the object around the focus point instead
        subjectBytes = if (lastPerson) null else {
            val seed = t ?: Pair(0.5f, 0.5f)
            val sm = Subject.flood(cur, d.w, d.h, focus, seed.first, seed.second, 0.16f)
            uprightToSensor(sm, d.w, d.h, rot, false, 0f).first
        }
        depthSink!!(bytes, dims[0], dims[1], focus)
    }

    private fun avgAt(a: FloatArray, w: Int, h: Int, u: Float, v: Float): Float {
        var s = 0f; var c = 0
        for (dy in -2..2) for (dx in -2..2) {
            val x = ((u + dx * 0.02f) * w).toInt().coerceIn(0, w - 1); val y = ((v + dy * 0.02f) * h).toInt().coerceIn(0, h - 1)
            s += a[y * w + x]; c++
        }
        return s / c
    }
}

/**
 * CameraX surface processor: receives camera frames, blurs the background on the GPU, and draws the result to every
 * output (the preview, and the video encoder in Cinematic). With [useDepth] the blur grows with distance from the
 * focus depth; otherwise it is a flat blur behind the person mask.
 */
class PortraitEffectProcessor(private val useDepth: Boolean = false) : SurfaceProcessor {
    private val TAG = "SarXcamGL"
    private val thread = HandlerThread("sarx-gl").also { it.start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { handler.post(it) }

    @Volatile private var fNumber = 2.0f
    @Volatile private var pendingMask: Triple<ByteArray, Int, Int>? = null
    @Volatile private var pendingDepth: Triple<ByteArray, Int, Int>? = null
    @Volatile private var focusDepth = 0.5f
    @Volatile private var released = false
    @Volatile var debugMode = 0   // 0 off, 1 subject mask tint, 2 depth map, 3 blur amount
    private var frames = 0

    fun setFNumber(f: Float) { fNumber = f }
    fun setMask(data: ByteArray, w: Int, h: Int) { pendingMask = Triple(data, w, h) }
    fun setDepth(data: ByteArray, w: Int, h: Int, focus: Float) { pendingDepth = Triple(data, w, h); focusDepth = focus }

    // EGL
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE

    // GL objects
    private var progOes = 0; private var progMask = 0; private var progBlur = 0; private var progComp = 0
    private var oesTex = 0
    private var frameTex = 0; private var frameFbo = 0
    private var texA = 0; private var fboA = 0; private var texB = 0; private var fboB = 0
    private val lvTex = IntArray(3); private val lvFbo = IntArray(3); private val tmpTex = IntArray(3); private val tmpFbo = IntArray(3)
    private val lvW = IntArray(3); private val lvH = IntArray(3)
    private var cocTex = 0; private var cocFbo = 0; private var bokehTex = 0; private var bokehFbo = 0; private var hw = 0; private var hh = 0
    private var progCoc = 0; private var progBokeh = 0; private var progSmooth = 0; private var cocSTex = 0; private var cocSFbo = 0
    private var maskTex = 0; private var depthTex = 0
    private var inW = 0; private var inH = 0; private var sw = 0; private var sh = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private val texM = FloatArray(16)
    private val ident = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val outputs = mutableListOf<Out>()

    private class Out(val output: SurfaceOutput, val surface: Surface, val egl: EGLSurface)

    private val quad = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)); position(0)
    }

    override fun onInputSurface(request: SurfaceRequest) {
        handler.post {
            if (released) { request.willNotProvideSurface(); return@post }
            try {
                initGl()
                Log.i(TAG, "input surface requested ${request.resolution}, depth=$useDepth")
                inW = request.resolution.width; inH = request.resolution.height
                sw = maxOf(16, inW / 4); sh = maxOf(16, inH / 4)
                allocTargets()
                val st = SurfaceTexture(oesTex)
                st.setDefaultBufferSize(inW, inH)
                val surf = Surface(st)
                surfaceTexture = st; inputSurface = surf
                st.setOnFrameAvailableListener({ drawFrame() }, handler)
                request.provideSurface(surf, executor) { surf.release(); st.release() }
            } catch (e: Throwable) {
                Log.e(TAG, "input init failed", e); request.willNotProvideSurface()
            }
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        handler.post {
            if (released) { surfaceOutput.close(); return@post }
            try {
                val s = surfaceOutput.getSurface(executor) { _ -> handler.post { removeOutput(surfaceOutput) } }
                val egl = EGL14.eglCreateWindowSurface(display, config, s, intArrayOf(EGL14.EGL_NONE), 0)
                outputs.add(Out(surfaceOutput, s, egl))
                Log.i(TAG, "output surface added size=${surfaceOutput.size} targets=${surfaceOutput.targets} outputs=${outputs.size}")
            } catch (e: Throwable) {
                Log.e(TAG, "output init failed", e); surfaceOutput.close()
            }
        }
    }

    private fun removeOutput(o: SurfaceOutput) {
        val it = outputs.iterator()
        while (it.hasNext()) {
            val x = it.next()
            if (x.output === o) { EGL14.eglDestroySurface(display, x.egl); it.remove(); o.close() }
        }
    }

    fun release() {
        released = true
        handler.post {
            for (o in outputs) { EGL14.eglDestroySurface(display, o.egl); o.output.close() }
            outputs.clear()
            thread.quitSafely()
        }
    }

    // ------------------------------------------------------------------ drawing
    private fun upload(tex: Int, d: Triple<ByteArray, Int, Int>) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, d.second, d.third, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(d.first))
    }

    private fun drawFrame() {
        val st = surfaceTexture ?: return
        try {
            if (released) return
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            st.updateTexImage()
            st.getTransformMatrix(texM)
            val ts = st.timestamp
            if (frames++ % 120 == 0) {
                val rt = Runtime.getRuntime()
                Log.i(TAG, "frame $frames outputs=${outputs.size} gl=${GLES20.glGetError()} thermal=${ThermalGovernor.statusName} heapMB=${(rt.totalMemory() - rt.freeMemory()) / 1048576}")
            }
            if (outputs.isEmpty()) return

            pendingMask?.let { pendingMask = null; upload(maskTex, it) }
            pendingDepth?.let { pendingDepth = null; upload(depthTex, it) }

            // pass 0: camera (external texture) -> upright 2D frame texture
            bindTarget(frameFbo, inW, inH)
            useProgram(progOes, texM)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
            GLES20.glUniform1i(loc(progOes, "uTex"), 0)
            drawQuad(progOes)

            val depthOn = if (useDepth) 1f else 0f
            if (useDepth) {
                // Gather bokeh: per-pixel circle of confusion from depth (+ subject mask), then a golden-angle disc gather.
                // A sample only contributes if it is blurry enough to reach this pixel, so sharp foreground never bleeds out.
                val t = (ln(16f / fNumber) / ln(16f / 1.4f)).coerceIn(0f, 1f)
                bindTarget(cocFbo, hw, hh)
                useProgram(progCoc, ident)
                tex2d(0, frameTex); GLES20.glUniform1i(loc(progCoc, "uFrame"), 0)
                tex2d(1, maskTex); GLES20.glUniform1i(loc(progCoc, "uMask"), 1)
                tex2d(2, depthTex); GLES20.glUniform1i(loc(progCoc, "uDepth"), 2)
                GLES20.glUniform1f(loc(progCoc, "uFocus"), focusDepth)
                GLES20.glUniform1f(loc(progCoc, "uGain"), 2.8f / fNumber)
                drawQuad(progCoc)
                // soften the blur-amount map so blurred areas fade in instead of starting with a hard edge
                bindTarget(bokehFbo, hw, hh)
                useProgram(progSmooth, ident)
                tex2d(0, cocTex); GLES20.glUniform1i(loc(progSmooth, "uSrc"), 0)
                GLES20.glUniform2f(loc(progSmooth, "uTexel"), 1f / hw, 1f / hh)
                drawQuad(progSmooth)
                bindTarget(cocSFbo, hw, hh)
                useProgram(progBokeh, ident)
                tex2d(0, bokehTex); GLES20.glUniform1i(loc(progBokeh, "uSrc"), 0)
                GLES20.glUniform2f(loc(progBokeh, "uTexel"), 1f / hw, 1f / hh)
                GLES20.glUniform1f(loc(progBokeh, "uRadius"), hw * (if (ThermalGovernor.level >= 2) 0.03f else 0.045f))
                GLES20.glUniform1f(loc(progBokeh, "uSamples"), when (ThermalGovernor.level) { 0 -> 24f; 1 -> 16f; else -> 10f })
                drawQuad(progBokeh)
            } else {
            // pass 1: low-res colour premultiplied by weight (background / blur-needed pixels only, so the subject never bleeds in)
            bindTarget(fboA, sw, sh)
            useProgram(progMask, ident)
            tex2d(0, frameTex); GLES20.glUniform1i(loc(progMask, "uFrame"), 0)
            tex2d(1, maskTex); GLES20.glUniform1i(loc(progMask, "uMask"), 1)
            tex2d(2, depthTex); GLES20.glUniform1i(loc(progMask, "uDepth"), 2)
            GLES20.glUniform2f(loc(progMask, "uTexel"), 1f / 256f, 1f / 256f)
            GLES20.glUniform1f(loc(progMask, "uUseDepth"), depthOn)
            GLES20.glUniform1f(loc(progMask, "uFocus"), focusDepth)
            drawQuad(progMask)

            // Blur pyramid: shrink 1/4 -> 1/8 -> 1/16 -> 1/32, blur the 1/8 level (mild) and the 1/32 level (strong) with a
            // small kernel, then let bilinear upsampling in the composite do the rest. No wide sparse kernels, so no banding.
            val t = (ln(16f / fNumber) / ln(16f / 1.4f)).coerceIn(0f, 1f)
            val s = 0.7f + t * 1.3f
            var src = texA
            for (i in 0..2) { blur(src, lvFbo[i], lvW[i], lvH[i], 0f, 0f, 0f); src = lvTex[i] }
            for (i in intArrayOf(0, 2)) repeat(2) {
                blur(lvTex[i], tmpFbo[i], lvW[i], lvH[i], s, 1f, 0f)
                blur(tmpTex[i], lvFbo[i], lvW[i], lvH[i], s, 0f, 1f)
            }
            }

            // final: composite into every output surface
            for (o in outputs) {
                EGL14.eglMakeCurrent(display, o.egl, o.egl, context)
                val m = FloatArray(16)
                o.output.updateTransformMatrix(m, ident)
                val sz = o.output.size
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(0, 0, sz.width, sz.height)
                useProgram(progComp, m)
                tex2d(0, frameTex); GLES20.glUniform1i(loc(progComp, "uFrame"), 0)
                tex2d(1, if (useDepth) cocSTex else lvTex[0]); GLES20.glUniform1i(loc(progComp, "uBlur1"), 1)
                tex2d(2, maskTex); GLES20.glUniform1i(loc(progComp, "uMask"), 2)
                tex2d(3, lvTex[2]); GLES20.glUniform1i(loc(progComp, "uBlur2"), 3)
                tex2d(4, depthTex); GLES20.glUniform1i(loc(progComp, "uDepth"), 4)
                GLES20.glUniform1f(loc(progComp, "uUseDepth"), depthOn)
                GLES20.glUniform1f(loc(progComp, "uFocus"), focusDepth)
                GLES20.glUniform1f(loc(progComp, "uDebug"), debugMode.toFloat())
                drawQuad(progComp)
                EGLExt.eglPresentationTimeANDROID(display, o.egl, ts)
                EGL14.eglSwapBuffers(display, o.egl)
            }
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        } catch (e: Throwable) {
            Log.e(TAG, "draw failed", e)
        }
    }

    private fun blur(src: Int, dstFbo: Int, w: Int, h: Int, step: Float, dx: Float, dy: Float) {
        bindTarget(dstFbo, w, h)
        useProgram(progBlur, ident)
        tex2d(0, src); GLES20.glUniform1i(loc(progBlur, "uTex"), 0)
        GLES20.glUniform2f(loc(progBlur, "uDir"), dx * step / w, dy * step / h)
        drawQuad(progBlur)
    }
    private fun loc(p: Int, n: String) = GLES20.glGetUniformLocation(p, n)
    private fun tex2d(unit: Int, tex: Int) { GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex) }
    private fun bindTarget(fbo: Int, w: Int, h: Int) { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo); GLES20.glViewport(0, 0, w, h) }
    private fun useProgram(p: Int, mat: FloatArray) {
        GLES20.glUseProgram(p)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(p, "uMat"), 1, false, mat, 0)
    }
    private fun drawQuad(p: Int) {
        val a = GLES20.glGetAttribLocation(p, "aPos"); val b = GLES20.glGetAttribLocation(p, "aTex")
        quad.position(0); GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 16, quad); GLES20.glEnableVertexAttribArray(a)
        quad.position(2); GLES20.glVertexAttribPointer(b, 2, GLES20.GL_FLOAT, false, 16, quad); GLES20.glEnableVertexAttribArray(b)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    // ------------------------------------------------------------------ setup
    private fun initGl() {
        if (display != EGL14.EGL_NO_DISPLAY) return
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); EGL14.eglInitialize(display, v, 0, v, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, 0x3142 /* EGL_RECORDABLE_ANDROID */, 1,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, cfgs, 0, 1, n, 0)
        config = cfgs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)

        val oes = "#extension GL_OES_EGL_image_external : require\nprecision mediump float;\nvarying vec2 vTex;\nuniform samplerExternalOES uTex;\nvoid main(){ gl_FragColor = texture2D(uTex, vTex); }"
        val vs = "attribute vec2 aPos; attribute vec2 aTex; uniform mat4 uMat; varying vec2 vTex;\nvoid main(){ gl_Position = vec4(aPos, 0.0, 1.0); vTex = (uMat * vec4(aTex, 0.0, 1.0)).xy; }"
        progOes = program(vs, oes)
        // weight: 1 where a pixel should feed the blur. Depth mode: where it is out of focus and not part of the subject.
        // Mask mode: the background. The mask is dilated a little so the subject's edge never leaks into the blur.
        progMask = program(vs, """
            precision mediump float; varying vec2 vTex;
            uniform sampler2D uFrame; uniform sampler2D uMask; uniform sampler2D uDepth;
            uniform vec2 uTexel; uniform float uUseDepth; uniform float uFocus;
            float m(vec2 uv){ return texture2D(uMask, vec2(uv.x, 1.0 - uv.y)).r; }
            void main(){
              float mk = m(vTex);
              mk = max(mk, m(vTex + vec2(uTexel.x*3.0, 0.0)));
              mk = max(mk, m(vTex - vec2(uTexel.x*3.0, 0.0)));
              mk = max(mk, m(vTex + vec2(0.0, uTexel.y*3.0)));
              mk = max(mk, m(vTex - vec2(0.0, uTexel.y*3.0)));
              float w;
              if (uUseDepth > 0.5) {
                float d = texture2D(uDepth, vec2(vTex.x, 1.0 - vTex.y)).r;
                float amount = smoothstep(0.12, 0.50, abs(d - uFocus)) * (1.0 - smoothstep(0.2, 0.5, mk));
                w = smoothstep(0.03, 0.30, amount);
              } else {
                w = 1.0 - smoothstep(0.10, 0.40, mk);
              }
              vec3 c = texture2D(uFrame, vTex).rgb;
              gl_FragColor = vec4(c * w, w);
            }""")
        progCoc = program(vs, """
            precision mediump float; varying vec2 vTex;
            uniform sampler2D uFrame; uniform sampler2D uMask; uniform sampler2D uDepth; uniform float uFocus; uniform float uGain;
            void main(){
              vec3 c = texture2D(uFrame, vTex).rgb;
              float d = texture2D(uDepth, vec2(vTex.x, 1.0 - vTex.y)).r;
              float mk = texture2D(uMask, vec2(vTex.x, 1.0 - vTex.y)).r;
              float amount = smoothstep(0.10, 0.50, abs(d - uFocus) * uGain) * (1.0 - smoothstep(0.45, 0.85, mk));
              gl_FragColor = vec4(c, amount);
            }""")
        progBokeh = program(vs, """
            precision mediump float; varying vec2 vTex;
            uniform sampler2D uSrc; uniform vec2 uTexel; uniform float uRadius; uniform float uSamples;
            void main(){
              vec4 c0 = texture2D(uSrc, vTex);
              float r0 = c0.a * uRadius;
              if (r0 < 0.75) { gl_FragColor = c0; return; }
              vec3 acc = c0.rgb * 0.5; float wsum = 0.5;
              float jitter = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)))) * 6.2831853;
              for (int i = 0; i < 24; i++) {
                if (float(i) >= uSamples) break;
                float fi = float(i) + 0.5;
                float rr = sqrt(fi / 24.0);
                float th = fi * 2.39996323 + jitter;
                vec2 off = vec2(cos(th), sin(th)) * rr * r0;
                vec4 s = texture2D(uSrc, vTex + off * uTexel);
                float w = smoothstep(rr * r0 - 1.0, rr * r0 + 1.0, s.a * uRadius);
                acc += s.rgb * w; wsum += w;
              }
              gl_FragColor = vec4(acc / wsum, c0.a);
            }""")
        progSmooth = program(vs, """
            precision mediump float; varying vec2 vTex; uniform sampler2D uSrc; uniform vec2 uTexel;
            void main(){
              vec4 c = texture2D(uSrc, vTex);
              float a = c.a;
              for (int i = 0; i < 8; i++) {
                float th = float(i) * 0.785398;
                a += texture2D(uSrc, vTex + vec2(cos(th), sin(th)) * uTexel * 4.0).a;
              }
              gl_FragColor = vec4(c.rgb, a / 9.0);
            }""")
        progBlur = program(vs, """
            precision mediump float; varying vec2 vTex; uniform sampler2D uTex; uniform vec2 uDir;
            void main(){
              vec4 s = texture2D(uTex, vTex) * 0.2270270270;
              s += (texture2D(uTex, vTex + uDir*1.3846153846) + texture2D(uTex, vTex - uDir*1.3846153846)) * 0.3162162162;
              s += (texture2D(uTex, vTex + uDir*3.2307692308) + texture2D(uTex, vTex - uDir*3.2307692308)) * 0.0702702703;
              gl_FragColor = s;
            }""")
        progComp = program(vs, """
            precision mediump float; varying vec2 vTex;
            uniform sampler2D uFrame; uniform sampler2D uBlur1; uniform sampler2D uBlur2; uniform sampler2D uMask; uniform sampler2D uDepth;
            uniform float uUseDepth; uniform float uFocus; uniform float uDebug;
            void main(){
              vec3 c = texture2D(uFrame, vTex).rgb;
              vec4 b1 = texture2D(uBlur1, vTex);
              vec4 b2 = texture2D(uBlur2, vTex);
              // trust the blurred colour only where enough background contributed (avoids noisy colour blocks at the edges)
              vec3 bg1 = mix(c, b1.rgb / max(b1.a, 0.02), smoothstep(0.04, 0.35, b1.a));
              vec3 bg2 = mix(bg1, b2.rgb / max(b2.a, 0.02), smoothstep(0.04, 0.35, b2.a));
              float mk = texture2D(uMask, vec2(vTex.x, 1.0 - vTex.y)).r;
              float keep = smoothstep(0.45, 0.85, mk);
              vec3 o;
              if (uUseDepth > 0.5) {
                vec4 bk = texture2D(uBlur1, vTex);
                o = mix(c, bk.rgb, smoothstep(0.02, 0.30, bk.a));
              } else {
                o = mix(bg2, c, keep);
              }
              if (uDebug > 2.5) o = vec3(texture2D(uBlur1, vTex).a);
              else if (uDebug > 1.5) o = vec3(texture2D(uDepth, vec2(vTex.x, 1.0 - vTex.y)).r);
              else if (uDebug > 0.5) o = mix(c, vec3(1.0, 0.0, 0.0), mk * 0.6);
              gl_FragColor = vec4(o, 1.0);
            }""")

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0); oesTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        // mask starts as "person everywhere" in video mode, "nobody" in depth mode; depth starts flat (nothing out of focus)
        maskTex = newTex(1, 1, GLES20.GL_LUMINANCE, ByteBuffer.wrap(byteArrayOf(if (useDepth) 0 else 255.toByte())))
        depthTex = newTex(1, 1, GLES20.GL_LUMINANCE, ByteBuffer.wrap(byteArrayOf(128.toByte())))
        focusDepth = 128f / 255f
    }

    private fun newTex(w: Int, h: Int, fmt: Int, data: ByteBuffer?): Int {
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, fmt, w, h, 0, fmt, GLES20.GL_UNSIGNED_BYTE, data)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    private fun fbo(tex: Int): Int {
        val f = IntArray(1); GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0)
        return f[0]
    }

    private fun allocTargets() {
        frameTex = newTex(inW, inH, GLES20.GL_RGBA, null); frameFbo = fbo(frameTex)
        texA = newTex(sw, sh, GLES20.GL_RGBA, null); fboA = fbo(texA)
        hw = maxOf(16, inW / 2); hh = maxOf(16, inH / 2)
        cocTex = newTex(hw, hh, GLES20.GL_RGBA, null); cocFbo = fbo(cocTex)
        bokehTex = newTex(hw, hh, GLES20.GL_RGBA, null); bokehFbo = fbo(bokehTex)
        cocSTex = newTex(hw, hh, GLES20.GL_RGBA, null); cocSFbo = fbo(cocSTex)
        for (i in 0..2) {
            lvW[i] = maxOf(8, sw shr (i + 1)); lvH[i] = maxOf(8, sh shr (i + 1))
            lvTex[i] = newTex(lvW[i], lvH[i], GLES20.GL_RGBA, null); lvFbo[i] = fbo(lvTex[i])
            tmpTex[i] = newTex(lvW[i], lvH[i], GLES20.GL_RGBA, null); tmpFbo[i] = fbo(tmpTex[i])
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun program(vs: String, fs: String): Int {
        fun sh(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s))
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, sh(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(p, sh(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        return p
    }
}

class PortraitEffect(targets: Int, proc: PortraitEffectProcessor, onError: (Throwable) -> Unit) :
    androidx.camera.core.CameraEffect(targets, proc.executor, proc, androidx.core.util.Consumer<Throwable> { onError(it) })
