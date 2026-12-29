package com.vcampro.hook

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.view.Surface
import de.robv.android.xposed.XposedBridge
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Draws the virtual camera feed into a Surface the host app already owns.
 *
 * All geometry — rotation, mirror, zoom, pan, fit/fill/stretch — happens here on
 * the GPU in one triangle pair. That is the whole reason this is chipset-neutral:
 * there is no vendor code, no per-pixel Kotlin loop, and no /dev device.
 *
 * YUV is uploaded as three luminance textures instead of being converted to RGB on
 * the CPU: a full-frame RGBA conversion at 30 fps is the most expensive thing this
 * component could possibly do.
 *
 * A private EGL context is created per target surface. Reusing the host's context
 * would be faster, but it is not ours to bind and doing it wrongly renders into
 * nothing — which is exactly how virtual cameras end up showing black.
 */
class Renderer private constructor(private val target: Surface) {

    companion object {
        private const val TAG = "VCamGL"

        @Volatile
        private var active: Renderer? = null

        /** Renders into [surface] until another surface is attached. */
        fun attach(surface: Surface) {
            runCatching {
                if (!surface.isValid) return
                if (active?.target === surface) return
                active?.release()
                active = Renderer(surface).also { it.start() }
            }.onFailure { log("attach failed: ${it.message}") }
        }

        fun attach(st: SurfaceTexture) = attach(Surface(st))

        fun frame(
            w: Int, h: Int, i420: ByteArray,
            rot: Int, mirror: Boolean, zoom: Int,
            panX: Int, panY: Int, scaleMode: Int
        ) {
            active?.submit(w, h, i420, rot, mirror, zoom, panX, panY, scaleMode)
        }

        fun detach() {
            runCatching { active?.release() }
            active = null
        }

        fun log(m: String) = runCatching { XposedBridge.log("$TAG: $m") }.getOrDefault(Unit)
    }

    // --- EGL -----------------------------------------------------------------
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    // --- GL ------------------------------------------------------------------
    private var program = 0
    private var texY = 0
    private var texU = 0
    private var texV = 0
    private var aPos = 0
    private var aUv = 0
    private var uRot = 0
    private var uMirror = 0
    private var uZoom = 0
    private var uPan = 0
    private var uScale = 0
    private var uSrc = 0
    private var uDst = 0
    private var uYs = 0
    private var uUs = 0
    private var uVs = 0

    private val quad: FloatBuffer

    // Newest frame wins; a slow GPU must never build a backlog of stale pictures.
    private var pending: ByteArray? = null
    private var pw = 0
    private var ph = 0
    private var pRot = 0
    private var pMirror = false
    private var pZoom = 100
    private var pPanX = 0
    private var pPanY = 0
    private var pScale = 0

    private val dims = IntArray(1)

    init {
        // Full-screen quad in clip space with matching texture coordinates.
        // Clip-space y runs bottom-up while I420 rows run top-down, so vUv.y is
        // flipped here once instead of in every shader calculation.
        val v = floatArrayOf(
            -1f, -1f, 0f, 1f,
            1f, -1f, 1f, 1f,
            -1f, 1f, 0f, 0f,
            1f, 1f, 1f, 0f
        )
        quad = ByteBuffer.allocateDirect(v.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }
    }

    private fun start() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) { log("no EGL display"); return }
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) { log("eglInitialize failed"); return }

        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )
        val cfg = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attrs, 0, cfg, 0, 1, n, 0) || n[0] == 0) {
            log("no EGL config"); return
        }
        context = EGL14.eglCreateContext(
            display, cfg[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        if (context == EGL14.EGL_NO_CONTEXT) { log("eglCreateContext failed"); return }

        eglSurface = EGL14.eglCreateWindowSurface(
            display, cfg[0], target, intArrayOf(EGL14.EGL_NONE), 0
        )
        if (eglSurface == EGL14.EGL_NO_SURFACE) { log("eglCreateWindowSurface failed"); return }
        if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
            log("eglMakeCurrent failed"); return
        }
        build()
    }

    private fun build() {
        val vs = """
            attribute vec4 aPos;
            attribute vec2 aUv;
            varying vec2 vUv;
            void main() {
                vUv = aUv;
                gl_Position = aPos;
            }
        """.trimIndent()

        val fs = """
            precision mediump float;
            varying vec2 vUv;

            uniform sampler2D uY;
            uniform sampler2D uU;
            uniform sampler2D uV;

            uniform vec2  uSrc;    // source size in pixels
            uniform vec2  uDst;    // target size in pixels
            uniform float uRot;    // 0, 90, 180, 270 (clockwise)
            uniform float uMirror; // 0 or 1
            uniform float uZoom;   // 1.0 = no zoom
            uniform vec2  uPan;    // -0.5..0.5 of the source frame
            uniform float uScale;  // 0 fit, 1 fill, 2 stretch

            void main() {
                // Coordinates are y-down throughout: vUv.y = 0 is the top row of
                // the source, which is also how I420 rows are stored.

                // 1. Target pixel position, centred.
                vec2 t = (vUv - 0.5) * uDst;

                // 2. Mirror is applied in screen space, so it flips what the user
                //    sees regardless of the source's own orientation.
                if (uMirror > 0.5) t.x = -t.x;

                // 3. The frame's size AFTER rotation decides the scaling.
                bool quarter = abs(uRot - 90.0) < 1.0 || abs(uRot - 270.0) < 1.0;
                vec2 rotSize = quarter ? uSrc.yx : uSrc;

                // 4. Scale: fit keeps everything, fill covers the target, stretch
                //    ignores the aspect ratio entirely.
                vec2 s;
                if (uScale > 1.5) {
                    s = uDst / rotSize;
                } else {
                    float k = (uScale > 0.5) ? max(uDst.x / rotSize.x, uDst.y / rotSize.y)
                                             : min(uDst.x / rotSize.x, uDst.y / rotSize.y);
                    s = vec2(k);
                }
                s *= max(uZoom, 0.01);

                // 5. Target pixel -> rotated-frame pixel, y-down, origin top-left.
                vec2 rp = t / s + 0.5 * rotSize + uPan * rotSize;

                // 6. Undo the rotation: rotated-frame pixel -> source pixel.
                //    90 CW  forward was (x,y) -> (sh-1-y, x), so the inverse is
                //    (x', y') -> (y', sh-1-x'); 270 is its mirror image.
                vec2 sp;
                if (uRot < 45.0)        sp = rp;
                else if (uRot < 135.0)  sp = vec2(rp.y, rotSize.x - rp.x);
                else if (uRot < 225.0)  sp = rotSize - rp;
                else                    sp = vec2(rotSize.y - rp.y, rp.x);

                vec2 uv = sp / uSrc;

                // 7. Outside the source is letterbox. This is RGB here, not YUV,
                //    so it must be black — mid-grey would paint the bars teal.
                if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }

                float y = texture2D(uY, uv).r;
                float u = texture2D(uU, uv).r - 0.5;
                float v = texture2D(uV, uv).r - 0.5;

                // BT.601 limited range -> RGB.
                float yy = (y - 0.0627) * 1.164;
                float r8 = yy + 1.596 * v;
                float g8 = yy - 0.391 * u - 0.813 * v;
                float b8 = yy + 2.018 * u;
                gl_FragColor = vec4(r8, g8, b8, 1.0);
            }
        """.trimIndent()

        val vsh = compile(GLES20.GL_VERTEX_SHADER, vs)
        val fsh = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        if (vsh == 0 || fsh == 0) return

        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vsh)
        GLES20.glAttachShader(program, fsh)
        GLES20.glLinkProgram(program)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            log("link failed: ${GLES20.glGetProgramInfoLog(program)}"); return
        }

        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aUv = GLES20.glGetAttribLocation(program, "aUv")
        uRot = GLES20.glGetUniformLocation(program, "uRot")
        uMirror = GLES20.glGetUniformLocation(program, "uMirror")
        uZoom = GLES20.glGetUniformLocation(program, "uZoom")
        uPan = GLES20.glGetUniformLocation(program, "uPan")
        uScale = GLES20.glGetUniformLocation(program, "uScale")
        uSrc = GLES20.glGetUniformLocation(program, "uSrc")
        uDst = GLES20.glGetUniformLocation(program, "uDst")
        uYs = GLES20.glGetUniformLocation(program, "uY")
        uUs = GLES20.glGetUniformLocation(program, "uU")
        uVs = GLES20.glGetUniformLocation(program, "uV")

        texY = texture(); texU = texture(); texV = texture()
        log("renderer ready")
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            log("shader compile failed: ${GLES20.glGetShaderInfoLog(s)}")
            GLES20.glDeleteShader(s)
            return 0
        }
        return s
    }

    private fun texture(): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    /**
     * Called from the socket reader thread. Keeps only the newest frame, because
     * rendering an older one after a newer one has arrived just adds latency.
     */
    @Synchronized
    fun submit(
        w: Int, h: Int, i420: ByteArray,
        rot: Int, mirror: Boolean, zoom: Int,
        panX: Int, panY: Int, scaleMode: Int
    ) {
        pending = i420
        pw = w; ph = h
        pRot = ((rot % 360) + 360) % 360
        pMirror = mirror
        pZoom = zoom
        pPanX = panX
        pPanY = panY
        pScale = scaleMode
        renderPending()
    }

    @Synchronized
    private fun renderPending() {
        val data = pending ?: return
        pending = null
        if (program == 0 || eglSurface == EGL14.EGL_NO_SURFACE) return
        if (pw <= 0 || ph <= 0) return

        val ySize = pw * ph
        val cSize = ySize / 4
        if (data.size < ySize + cSize * 2) return

        if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
            runCatching { release() }
            return
        }

        upload(texY, pw, ph, data, 0)
        upload(texU, pw / 2, ph / 2, data, ySize)
        upload(texV, pw / 2, ph / 2, data, ySize + cSize)

        val dw = surfaceDim(EGL14.EGL_WIDTH)
        val dh = surfaceDim(EGL14.EGL_HEIGHT)
        if (dw <= 0 || dh <= 0) return
        GLES20.glViewport(0, 0, dw, dh)

        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        quad.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)

        quad.position(2)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, quad)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texY)
        GLES20.glUniform1i(uYs, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texU)
        GLES20.glUniform1i(uUs, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texV)
        GLES20.glUniform1i(uVs, 2)

        GLES20.glUniform2f(uSrc, pw.toFloat(), ph.toFloat())
        GLES20.glUniform2f(uDst, dw.toFloat(), dh.toFloat())
        GLES20.glUniform1f(uRot, pRot.toFloat())
        GLES20.glUniform1f(uMirror, if (pMirror) 1f else 0f)
        GLES20.glUniform1f(uZoom, pZoom / 100f)
        GLES20.glUniform2f(uPan, pPanX / 200f, pPanY / 200f)
        GLES20.glUniform1f(uScale, pScale.toFloat())

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGL14.eglSwapBuffers(display, eglSurface)
    }

    private fun surfaceDim(what: Int): Int {
        dims[0] = 0
        EGL14.eglQuerySurface(display, eglSurface, what, dims, 0)
        return dims[0]
    }

    private fun upload(tex: Int, w: Int, h: Int, src: ByteArray, offset: Int) {
        if (w <= 0 || h <= 0) return
        if (offset + w * h > src.size) return
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE,
            ByteBuffer.wrap(src, offset, w * h)
        )
    }

    fun release() {
        runCatching {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(display, eglSurface)
                }
                if (context != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(display, context)
                }
                EGL14.eglTerminate(display)
            }
        }
        eglSurface = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT
        display = EGL14.EGL_NO_DISPLAY
        program = 0
    }
}
