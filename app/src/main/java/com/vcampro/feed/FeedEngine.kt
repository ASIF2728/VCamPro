package com.vcampro.feed

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.vcampro.VcamContract
import java.nio.ByteBuffer

/**
 * Drives the virtual camera: opens the device, owns one source at a time and
 * pumps I420 frames into v4l2loopback at a fixed 30 fps.
 *
 *  - One resolution + YUV420 negotiated at open, never changed mid-stream.
 *  - Rotation, mirror and letterboxing happen natively.
 *  - A neutral frame goes out first, so apps never open to garbage memory.
 *  - The pump never blocks on the source: a stalled source repeats its last
 *    good frame instead of starving the camera device.
 */
class FeedEngine(private val ctx: Context) {

    companion object {
        private const val TAG = "VCamFeed"
        const val DEVICE = V4l2Sink.DEFAULT_DEVICE
        private val SIZES = listOf(1280 to 720, 640 to 480, 1920 to 1080)
        const val FPS = 30
    }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var sink: V4l2Sink? = null
    private var source: FrameSource? = null

    private var outFrame: ByteBuffer = ByteBuffer.allocateDirect(0)
    private var srcFrame: ByteBuffer = ByteBuffer.allocateDirect(0)
    private var srcW = 0
    private var srcH = 0
    private var frameW = 0
    private var frameH = 0

    private var modeKey = ""
    @Volatile private var running = false
    private var screenConsent: Pair<Int, Intent>? = null

    /** Human-readable reason the feed is not running, if any. */
    @Volatile var lastError: String? = null
        private set

    val isRunning: Boolean get() = running

    fun setScreenConsent(code: Int, data: Intent) {
        screenConsent = code to data
        modeKey = ""
        handler?.post { ensureSource() }
    }

    fun start() {
        if (running) return
        thread = HandlerThread("vcam-feed").apply { start() }
        handler = Handler(thread!!.looper)
        running = true
        handler!!.post { loop() }
    }

    private fun loop() {
        if (!running) return
        if (!ensureSink()) {
            handler?.postDelayed({ loop() }, 2000)
            return
        }
        ensureSource()

        // Follow the decoder if it settled on a different coded size; otherwise
        // produce() keeps rejecting frames and the feed freezes.
        source?.let { s ->
            val (w, h) = s.size()
            val ew = w and 1.inv()
            val eh = h and 1.inv()
            if (ew > 0 && eh > 0 && (ew != srcW || eh != srcH)) {
                srcW = ew; srcH = eh
                srcFrame = ByteBuffer.allocateDirect(Yuv.i420Size(srcW, srcH))
                Yuv.solid(srcFrame, srcW, srcH)
            }
        }

        // Paused means "stop advancing the picture", not "stop the camera": the
        // device keeps receiving the last frame so apps do not see a dead feed.
        if (srcW > 0 && srcH > 0) {
            if (!VcamContract.paused(ctx)) source?.produce(srcFrame, srcW, srcH)
            compose()
            sink?.write(outFrame)
        }
        handler?.postDelayed({ loop() }, 1000L / FPS)
    }

    /**
     * Rotate + mirror + zoom + pan + scale mode in one native pass.
     *
     * Split out of [loop] so the settings are read once per frame rather than
     * three times, and so a pause still recomposes (a setting change while paused
     * must be visible immediately, which is what people expect from a camera).
     */
    private fun compose() {
        Yuv.pushI420(
            srcFrame, srcW, srcH, outFrame, frameW, frameH,
            VcamContract.rotation(ctx),
            VcamContract.mirror(ctx),
            VcamContract.zoom(ctx),
            VcamContract.panX(ctx),
            VcamContract.panY(ctx),
            VcamContract.scaleCode(ctx)
        )
    }

    private fun ensureSink(): Boolean {
        if (sink?.isOpen == true) return true
        val s = V4l2Sink()
        val size = SIZES.firstOrNull { (w, h) -> s.open(DEVICE, w, h) }
        if (size == null) {
            lastError = if (s.deviceExists(DEVICE)) {
                "$DEVICE exists but cannot be opened — apply magisk/sepolicy.rule"
            } else {
                "$DEVICE missing — install the Magisk module and reboot"
            }
            Log.w(TAG, lastError!!)
            s.close()
            return false
        }
        sink = s
        frameW = s.width
        frameH = s.height
        outFrame = ByteBuffer.allocateDirect(Yuv.i420Size(frameW, frameH))
        Yuv.solid(outFrame, frameW, frameH)
        s.write(outFrame)
        lastError = null
        Log.i(TAG, "virtual camera ready at ${frameW}x$frameH")
        return true
    }

    private fun ensureSource() {
        if (!running) return
        val want = VcamContract.mode(ctx)
        val idx = VcamContract.index(ctx)
        val key = if (want == VcamContract.MODE_SCREEN) "screen" else "$want#$idx"
        if (key == modeKey) return

        source?.close()
        source = when (want) {
            VcamContract.MODE_IMAGE -> fileUri(want, idx)?.let { ImageSource(ctx, it) }
            VcamContract.MODE_SCREEN -> screenConsent?.let { (c, i) -> ScreenSource(ctx, c, i) }
            else -> fileUri(want, idx)?.let { VideoSource(ctx, it) }
        }
        modeKey = key

        if (source == null) {
            srcW = frameW; srcH = frameH
            srcFrame = ByteBuffer.allocateDirect(Yuv.i420Size(srcW, srcH))
            Yuv.solid(srcFrame, srcW, srcH)
            return
        }

        source?.open()
        val (w, h) = source?.size() ?: (frameW to frameH)
        srcW = w and 1.inv()
        srcH = h and 1.inv()
        if (srcW <= 0 || srcH <= 0) { srcW = frameW; srcH = frameH }
        srcFrame = ByteBuffer.allocateDirect(Yuv.i420Size(srcW, srcH))
        Yuv.solid(srcFrame, srcW, srcH)
        Log.i(TAG, "source -> $key (${srcW}x$srcH)")
    }

    private fun fileUri(mode: String, idx: Int): Uri? {
        val raw = VcamContract.prefs(ctx)
            .getString(VcamContract.fileKey(mode, idx), null) ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun stop() {
        running = false
        source?.close(); source = null
        sink?.close(); sink = null
        thread?.quitSafely()
        thread = null
        handler = null
    }
}
