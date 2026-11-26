package app.procam

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.sin

/**
 * Camera -> OpenGL (LUT + monitoring overlays) -> preview surface, and optionally -> encoder surface.
 * Overlays (zebra, peaking) are drawn on the preview only, never into the recording.
 */
class GlPipeline(
    private val previewSurface: Surface,
    private val rotationProvider: () -> Int
) {
    private val thread = HandlerThread("gl").also { it.start() }
    private val gh = Handler(thread.looper)

    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var cfg: EGLConfig? = null
    private var prevSurf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recSurf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recW = 0
    private var recH = 0

    private var prog = 0
    private var oesTex = 0
    private var lutTex = 0
    private var lutSize = 2
    private var lutOn = false
    private var st: SurfaceTexture? = null
    var cameraSurface: Surface? = null
        private set
    private var released = false

    @Volatile var bufW = 1920
    @Volatile var bufH = 1080
    @Volatile var lutMix = 1f
    @Volatile var zebra = 0f
    @Volatile var peaking = false
    @Volatile var falseColor = false
    @Volatile var lutInRecord = true
    @Volatile var compareHold = false
    @Volatile var fps = 30
    @Volatile var droppedFrames = 0
    @Volatile var scopeOn = false
    var onScope: ((ByteArray, Int, Int) -> Unit)? = null
    private var lastTs = 0L
    private var frameN = 0
    private var aFbo = 0
    private var aTex = 0
    private val AW = 160
    private val AH = 90
    private val aBuf: ByteBuffer = ByteBuffer.allocateDirect(160 * 90 * 4).order(ByteOrder.nativeOrder())
    @Volatile private var photoCb: ((Bitmap) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    private val stm = FloatArray(16)
    private val posBuf = fbuf(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val tcBuf = fbuf(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

    private fun fbuf(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

    fun start(w: Int, h: Int, onReady: (Surface) -> Unit) {
        bufW = w; bufH = h
        gh.post {
            try {
                initGl()
                onReady(cameraSurface!!)
            } catch (e: Exception) {
                onError?.invoke("GL init failed: ${e.message}")
            }
        }
    }

    /** Captures the next frame (with LUT, without overlays) as a Bitmap. Callback runs on the GL thread. */
    fun capturePhoto(cb: (Bitmap) -> Unit) { photoCb = cb }

    fun setLut(lut: Lut?) {
        gh.post {
            if (released) return@post
            if (lut == null) { lutOn = false } else {
                EGL14.eglMakeCurrent(dpy, prevSurf, prevSurf, ctx)
                uploadLut(lut); lutOn = true
            }
        }
    }

    fun startRecording(surface: Surface, w: Int, h: Int) {
        gh.post {
            if (released) return@post
            recW = w; recH = h
            droppedFrames = 0; lastTs = 0L
            recSurf = EGL14.eglCreateWindowSurface(dpy, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0)
        }
    }

    /** Blocks (briefly) until the encoder surface is detached, so MediaRecorder.stop() is safe afterwards. */
    fun stopRecordingBlocking() {
        val latch = CountDownLatch(1)
        gh.post {
            if (recSurf != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(dpy, prevSurf, prevSurf, ctx)
                EGL14.eglDestroySurface(dpy, recSurf)
                recSurf = EGL14.EGL_NO_SURFACE
            }
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
    }

    fun releaseBlocking() {
        val latch = CountDownLatch(1)
        gh.post {
            try { cleanup() } catch (e: Exception) { /* ignore */ }
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        thread.quitSafely()
    }

    // ---------------------------------------------------------------- GL thread

    private fun initGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        EGL14.eglInitialize(dpy, v, 0, v, 1)
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
            0x3142, 1,                          // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, attrs, 0, cfgs, 0, 1, n, 0)
        check(n[0] > 0) { "No EGL config" }
        cfg = cfgs[0]
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        prevSurf = EGL14.eglCreateWindowSurface(dpy, cfg, previewSurface, intArrayOf(EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(dpy, prevSurf, prevSurf, ctx)
        EGL14.eglSwapInterval(dpy, 0)

        prog = link(compile(GLES30.GL_VERTEX_SHADER, VS), compile(GLES30.GL_FRAGMENT_SHADER, FS))

        val t = IntArray(2)
        GLES30.glGenTextures(2, t, 0)
        oesTex = t[0]; lutTex = t[1]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        uploadLut(Luts.identity(2))

        val s = SurfaceTexture(oesTex)
        s.setDefaultBufferSize(bufW, bufH)
        s.setOnFrameAvailableListener({ onFrame() }, gh)
        st = s
        cameraSurface = Surface(s)
    }

    private fun uploadLut(l: Lut) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
        val fb = fbuf(l.data)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F, l.size, l.size, l.size, 0,
            GLES30.GL_RGB, GLES30.GL_FLOAT, fb
        )
        lutSize = l.size
    }

    private fun onFrame() {
        if (released) return
        val s = st ?: return
        try { s.updateTexImage() } catch (e: Exception) { return }
        s.getTransformMatrix(stm)

        EGL14.eglMakeCurrent(dpy, prevSurf, prevSurf, ctx)
        val w = IntArray(1); val h = IntArray(1)
        EGL14.eglQuerySurface(dpy, prevSurf, EGL14.EGL_WIDTH, w, 0)
        EGL14.eglQuerySurface(dpy, prevSurf, EGL14.EGL_HEIGHT, h, 0)
        drawScene(w[0], h[0], true, true)
        EGL14.eglSwapBuffers(dpy, prevSurf)

        val pc = photoCb
        if (pc != null) {
            photoCb = null
            try { grabPhoto(pc) } catch (e: Exception) { onError?.invoke("Photo failed: ${e.message}") }
            EGL14.eglMakeCurrent(dpy, prevSurf, prevSurf, ctx)
        }

        frameN++
        if (scopeOn && frameN % 6 == 0) {
            try { analyze() } catch (e: Exception) { }
            EGL14.eglMakeCurrent(dpy, prevSurf, prevSurf, ctx)
        }

        if (recSurf != EGL14.EGL_NO_SURFACE) {
            val ts = s.timestamp
            if (lastTs > 0 && fps > 0) {
                val per = 1_000_000_000L / fps
                val gap = ts - lastTs
                if (gap > per * 3 / 2) droppedFrames += (gap / per - 1).toInt()
            }
            lastTs = ts
            EGL14.eglMakeCurrent(dpy, recSurf, recSurf, ctx)
            drawScene(recW, recH, false, lutInRecord)
            EGLExt.eglPresentationTimeANDROID(dpy, recSurf, s.timestamp)
            EGL14.eglSwapBuffers(dpy, recSurf)
            EGL14.eglMakeCurrent(dpy, prevSurf, prevSurf, ctx)
        }
    }

    private fun grabPhoto(cb: (Bitmap) -> Unit) {
        val w = bufW; val h = bufH
        val fbo = IntArray(1); val tx = IntArray(1)
        GLES30.glGenFramebuffers(1, fbo, 0)
        GLES30.glGenTextures(1, tx, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tx[0])
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tx[0], 0)
        drawScene(w, h, false, lutInRecord)
        val bb = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bb)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, fbo, 0)
        GLES30.glDeleteTextures(1, tx, 0)
        bb.rewind()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(bb)
        val m = Matrix(); m.preScale(1f, -1f)
        val out = Bitmap.createBitmap(bmp, 0, 0, w, h, m, false)
        bmp.recycle()
        cb(out)
    }

    /** Renders a small copy (with LUT, no overlays) and hands the RGBA pixels to the scopes. */
    private fun analyze() {
        if (aFbo == 0) {
            val f = IntArray(1); val t = IntArray(1)
            GLES30.glGenFramebuffers(1, f, 0); GLES30.glGenTextures(1, t, 0)
            aFbo = f[0]; aTex = t[0]
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, aTex)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, AW, AH, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, aFbo)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, aTex, 0)
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, aFbo)
        drawScene(AW, AH, false, true)
        aBuf.rewind()
        GLES30.glReadPixels(0, 0, AW, AH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, aBuf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        val arr = ByteArray(AW * AH * 4)
        aBuf.rewind(); aBuf.get(arr)
        onScope?.invoke(arr, AW, AH)
    }

    private fun drawScene(vw: Int, vh: Int, overlays: Boolean, applyLut: Boolean) {
        if (vw <= 0 || vh <= 0) return
        val rot = rotationProvider()
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        var vx = 0; var vy = 0; var w = vw; var h = vh
        if (overlays) {
            val aspect = if (rot % 180 == 0) bufW.toFloat() / bufH else bufH.toFloat() / bufW
            val sa = vw.toFloat() / vh
            if (sa > aspect) { w = (vh * aspect).toInt(); vx = (vw - w) / 2 }
            else { h = (vw / aspect).toInt(); vy = (vh - h) / 2 }
        }
        GLES30.glViewport(vx, vy, w, h)

        GLES30.glUseProgram(prog)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)

        fun loc(n: String) = GLES30.glGetUniformLocation(prog, n)
        GLES30.glUniform1i(loc("uTex"), 0)
        GLES30.glUniform1i(loc("uLut"), 1)
        GLES30.glUniformMatrix4fv(loc("uStm"), 1, false, stm, 0)
        val a = Math.toRadians(rot.toDouble())
        val c = cos(a).toFloat(); val s = sin(a).toFloat()
        GLES30.glUniformMatrix2fv(loc("uRot"), 1, false, floatArrayOf(c, s, -s, c), 0)
        val mixEff = if (!lutOn || !applyLut) 0f else if (compareHold && overlays) 0f else lutMix
        GLES30.glUniform1f(loc("uLutMix"), mixEff)
        GLES30.glUniform1f(loc("uLutSize"), lutSize.toFloat())
        GLES30.glUniform1f(loc("uZebra"), if (overlays) zebra else 0f)
        GLES30.glUniform1f(loc("uFalse"), if (overlays && falseColor) 1f else 0f)
        GLES30.glUniform1f(loc("uPeak"), if (overlays && peaking) 1f else 0f)
        GLES30.glUniform2f(loc("uTexel"), 1.5f / bufW, 1.5f / bufH)

        val ap = GLES30.glGetAttribLocation(prog, "aPos")
        val at = GLES30.glGetAttribLocation(prog, "aTc")
        GLES30.glEnableVertexAttribArray(ap)
        GLES30.glVertexAttribPointer(ap, 2, GLES30.GL_FLOAT, false, 0, posBuf)
        GLES30.glEnableVertexAttribArray(at)
        GLES30.glVertexAttribPointer(at, 2, GLES30.GL_FLOAT, false, 0, tcBuf)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(ap)
        GLES30.glDisableVertexAttribArray(at)
    }

    private fun cleanup() {
        released = true
        try { st?.setOnFrameAvailableListener(null) } catch (e: Exception) { }
        cameraSurface?.release(); cameraSurface = null
        st?.release(); st = null
        if (dpy != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (recSurf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, recSurf)
            if (prevSurf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, prevSurf)
            if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
            EGL14.eglTerminate(dpy)
        }
        dpy = EGL14.EGL_NO_DISPLAY; ctx = EGL14.EGL_NO_CONTEXT
        prevSurf = EGL14.EGL_NO_SURFACE; recSurf = EGL14.EGL_NO_SURFACE
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(s)
            GLES30.glDeleteShader(s)
            throw RuntimeException(log)
        }
        return s
    }

    private fun link(vs: Int, fs: Int): Int {
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vs); GLES30.glAttachShader(p, fs)
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException(GLES30.glGetProgramInfoLog(p))
        return p
    }

    companion object {
        private val VS = """#version 300 es
in vec2 aPos;
in vec2 aTc;
uniform mat4 uStm;
uniform mat2 uRot;
out vec2 vTc;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vec2 c = uRot * (aTc - vec2(0.5)) + vec2(0.5);
    vTc = (uStm * vec4(c, 0.0, 1.0)).xy;
}
"""
        private val FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp sampler3D;
uniform samplerExternalOES uTex;
uniform sampler3D uLut;
uniform float uLutMix;
uniform float uLutSize;
uniform float uZebra;
uniform float uPeak;
uniform float uFalse;
uniform vec2 uTexel;
in vec2 vTc;
out vec4 o;

float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
float lm(vec2 uv) { return dot(texture(uTex, uv).rgb, vec3(0.299, 0.587, 0.114)); }

void main() {
    vec3 c = texture(uTex, vTc).rgb;
    if (uLutMix > 0.0) {
        vec3 sc = clamp(c, 0.0, 1.0) * ((uLutSize - 1.0) / uLutSize) + vec3(0.5 / uLutSize);
        c = mix(c, texture(uLut, sc).rgb, uLutMix);
    }
    if (uPeak > 0.5) {
        float gx = lm(vTc + vec2(uTexel.x, 0.0)) - lm(vTc - vec2(uTexel.x, 0.0));
        float gy = lm(vTc + vec2(0.0, uTexel.y)) - lm(vTc - vec2(0.0, uTexel.y));
        if (length(vec2(gx, gy)) > 0.12) c = vec3(1.0, 0.15, 0.1);
    }
    if (uFalse > 0.5) {
        float y = luma(c);
        vec3 f = vec3(y);
        if (y < 0.02) f = vec3(0.45, 0.0, 0.65);
        else if (y < 0.08) f = vec3(0.0, 0.25, 0.9);
        else if (y >= 0.42 && y < 0.50) f = vec3(0.2, 0.8, 0.3);
        else if (y >= 0.55 && y < 0.65) f = vec3(0.95, 0.5, 0.65);
        else if (y >= 0.90 && y < 0.97) f = vec3(1.0, 0.9, 0.1);
        else if (y >= 0.97) f = vec3(1.0, 0.0, 0.0);
        c = f;
    }
    if (uZebra > 0.0 && luma(c) >= uZebra) {
        float s = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y) / 24.0));
        c = mix(c, vec3(1.0), s * 0.7);
    }
    o = vec4(c, 1.0);
}
"""
    }
}
