package com.sarxcam.app

import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import kotlin.math.exp
import kotlin.math.ln

/**
 * Live crop for video. Every camera frame goes through this GL pass on its way to BOTH the preview and the video encoder,
 * so the crop box the user chooses is burned into the recorded frames at exactly the frame where it changes.
 * The encoder, its audio and its frame rate are never touched: only the pixels it receives change.
 *
 * The frame size of an MP4 cannot change mid-file, so a crop is a centred window of the chosen ratio with black outside it,
 * and "Original" opens the window to the whole frame. Smooth transitions interpolate the window using the frames' own timestamps.
 */
class CropEffectProcessor : SurfaceProcessor {
    private val TAG = "SarXcamCrop"
    private val thread = HandlerThread("sarx-crop").also { it.start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { handler.post(it) }

    @Volatile private var released = false
    private val lock = Any()
    private var pending: Pair<Float, Int>? = null     // target ratio (w/h, 0 = original) and transition length in ms
    private var fromR = 0f; private var toR = 0f; private var startTs = 0L; private var durNs = 0L
    /** True when the recorded video will be viewed landscape (phone held sideways when recording starts). Ratios are width:height as the video is viewed. */
    @Volatile var landscape = false
    @Volatile var currentRatio = 0f; private set       // the ratio on screen right now (0 until the first frame)

    /** [ratio] = width / height of the window, 0 for the whole frame. [durationMs] 0 = switch on the very next frame. */
    fun setCrop(ratio: Float, durationMs: Int) { synchronized(lock) { pending = ratio to durationMs } }

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var progOes = 0; private var progCrop = 0
    private var oesTex = 0; private var frameTex = 0; private var frameFbo = 0
    private var inW = 0; private var inH = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val texM = FloatArray(16)
    private val ident = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val outputs = mutableListOf<Out>()
    private class Out(val output: SurfaceOutput, val surface: Surface, val egl: EGLSurface)
    private var frames = 0

    private val quad = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)); position(0)
    }

    override fun onInputSurface(request: SurfaceRequest) {
        handler.post {
            if (released) { request.willNotProvideSurface(); return@post }
            try {
                initGl()
                inW = request.resolution.width; inH = request.resolution.height
                if (frameTex == 0) {
                    frameTex = newTex(inW, inH); frameFbo = fbo(frameTex)
                }
                val st = SurfaceTexture(oesTex)
                st.setDefaultBufferSize(inW, inH)
                val surf = Surface(st)
                surfaceTexture = st
                st.setOnFrameAvailableListener({ drawFrame() }, handler)
                request.provideSurface(surf, executor) { surf.release(); st.release() }
                Log.i(TAG, "input ${request.resolution}")
            } catch (e: Throwable) { Log.e(TAG, "input init failed", e); request.willNotProvideSurface() }
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        handler.post {
            if (released) { surfaceOutput.close(); return@post }
            try {
                val s = surfaceOutput.getSurface(executor) { _ -> handler.post { removeOutput(surfaceOutput) } }
                val egl = EGL14.eglCreateWindowSurface(display, config, s, intArrayOf(EGL14.EGL_NONE), 0)
                outputs.add(Out(surfaceOutput, s, egl))
                Log.i(TAG, "output size=${surfaceOutput.size} targets=${surfaceOutput.targets} n=${outputs.size}")
            } catch (e: Throwable) { Log.e(TAG, "output init failed", e); surfaceOutput.close() }
        }
    }

    private fun removeOutput(o: SurfaceOutput) {
        val it = outputs.iterator()
        while (it.hasNext()) { val x = it.next(); if (x.output === o) { EGL14.eglDestroySurface(display, x.egl); it.remove(); o.close() } }
    }

    fun release() {
        released = true
        handler.post {
            for (o in outputs) { EGL14.eglDestroySurface(display, o.egl); o.output.close() }
            outputs.clear(); thread.quitSafely()
        }
    }

    private fun drawFrame() {
        val st = surfaceTexture ?: return
        try {
            if (released) return
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            st.updateTexImage(); st.getTransformMatrix(texM)
            val ts = st.timestamp
            if (outputs.isEmpty()) return

            synchronized(lock) {
                pending?.let { (r, ms) ->
                    pending = null
                    fromR = currentRatio; toR = r; startTs = ts; durNs = ms * 1_000_000L
                }
            }
            val e = if (durNs <= 0L) 1f else ((ts - startTs).toFloat() / durNs).coerceIn(0f, 1f)
            val s = e * e * (3f - 2f * e)

            bindTarget(frameFbo, inW, inH)
            useProgram(progOes, texM)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
            GLES20.glUniform1i(loc(progOes, "uTex"), 0)
            drawQuad(progOes)

            for (o in outputs) {
                EGL14.eglMakeCurrent(display, o.egl, o.egl, context)
                val m = FloatArray(16); o.output.updateTransformMatrix(m, ident)
                val sz = o.output.size
                val bufLand = sz.width >= sz.height
                val quarter = bufLand != landscape                 // the viewed picture is turned 90 degrees against this buffer
                val ac = if (quarter) sz.height.toFloat() / sz.width else sz.width.toFloat() / sz.height   // aspect as viewed
                val ra = if (fromR <= 0f) ac else fromR
                val rb = if (toR <= 0f) ac else toR
                val r = exp(ln(ra) + (ln(rb) - ln(ra)) * s)        // glide in log space so wide<->tall feels even
                currentRatio = r
                val vx = if (r > ac) 1f else r / ac                // half-extents as viewed...
                val vy = if (r > ac) ac / r else 1f
                val hx = if (quarter) vy else vx                   // ...turned back into buffer space
                val hy = if (quarter) vx else vy
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(0, 0, sz.width, sz.height)
                useProgram(progCrop, m)
                tex2d(0, frameTex); GLES20.glUniform1i(loc(progCrop, "uFrame"), 0)
                GLES20.glUniform2f(loc(progCrop, "uHalf"), hx, hy)
                drawQuad(progCrop)
                EGLExt.eglPresentationTimeANDROID(display, o.egl, ts)
                EGL14.eglSwapBuffers(display, o.egl)
            }
            if (e >= 1f && toR <= 0f) currentRatio = 0f
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            if (frames++ % 150 == 0) Log.i(TAG, "frame $frames ratio=$currentRatio outputs=${outputs.size} gl=${GLES20.glGetError()}")
        } catch (e: Throwable) { Log.e(TAG, "draw failed", e) }
    }

    private fun loc(p: Int, n: String) = GLES20.glGetUniformLocation(p, n)
    private fun tex2d(unit: Int, tex: Int) { GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex) }
    private fun bindTarget(fbo: Int, w: Int, h: Int) { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo); GLES20.glViewport(0, 0, w, h) }
    private fun useProgram(p: Int, mat: FloatArray) { GLES20.glUseProgram(p); GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(p, "uMat"), 1, false, mat, 0) }
    private fun drawQuad(p: Int) {
        val a = GLES20.glGetAttribLocation(p, "aPos"); val b = GLES20.glGetAttribLocation(p, "aTex")
        quad.position(0); GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 16, quad); GLES20.glEnableVertexAttribArray(a)
        quad.position(2); GLES20.glVertexAttribPointer(b, 2, GLES20.GL_FLOAT, false, 16, quad); GLES20.glEnableVertexAttribArray(b)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun initGl() {
        if (display != EGL14.EGL_NO_DISPLAY) return
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); EGL14.eglInitialize(display, v, 0, v, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, 0x3142 /* EGL_RECORDABLE_ANDROID */, 1,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE)
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, cfgs, 0, 1, n, 0)
        config = cfgs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)

        val vs = "attribute vec2 aPos; attribute vec2 aTex; uniform mat4 uMat; varying vec2 vTex; varying vec2 vPos;\n" +
            "void main(){ gl_Position = vec4(aPos, 0.0, 1.0); vTex = (uMat * vec4(aTex, 0.0, 1.0)).xy; vPos = aTex * 2.0 - 1.0; }"
        progOes = program(vs, "#extension GL_OES_EGL_image_external : require\nprecision mediump float;\nvarying vec2 vTex;\nuniform samplerExternalOES uTex;\n" +
            "void main(){ gl_FragColor = texture2D(uTex, vTex); }")
        // inside the window: the picture; outside: black
        progCrop = program(vs, "precision mediump float; varying vec2 vTex; varying vec2 vPos;\nuniform sampler2D uFrame; uniform vec2 uHalf;\n" +
            "void main(){ vec2 d = abs(vPos) - uHalf; float inside = 1.0 - step(0.0, max(d.x, d.y));\n" +
            "  gl_FragColor = vec4(texture2D(uFrame, vTex).rgb * inside, 1.0); }")
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0); oesTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun newTex(w: Int, h: Int): Int {
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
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
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return f[0]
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

class CropEffect(proc: CropEffectProcessor, onError: (Throwable) -> Unit) :
    androidx.camera.core.CameraEffect(PREVIEW or VIDEO_CAPTURE, proc.executor, proc, androidx.core.util.Consumer<Throwable> { onError(it) })
