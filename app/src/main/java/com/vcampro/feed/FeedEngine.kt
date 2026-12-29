package com.vcampro.feed

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.vcampro.VcamContract

/**
 * Owns the frame pipeline: pick a source, pull at a fixed 30 fps, and publish to
 * every hooked app over [FrameServer].
 *
 * There is no camera device on this path at all — the virtual camera is created
 * inside each hooked app by the Xposed module, so nothing here depends on the
 * vendor camera stack.
 *
 * A source that has not produced a frame yet (or stalls) keeps the pump going with
 * the last good frame, so a client never sees a stalled or blank preview.
 */
class FeedEngine(private val ctx: Context) {

    companion object {
        private const val TAG = "VCamFeed"
        const val FPS = 30
    }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var source: FrameSource? = null
    private val server = FrameServer()

    private var modeKey = ""
    @Volatile private var running = false
    private var screenConsent: Pair<Int, Intent>? = null
    private var last: Sources.Frame? = null

    @Volatile var lastError: String? = null
        private set

    val isRunning: Boolean get() = running
    val clients: Int get() = server.clientCount()

    fun setScreenConsent(code: Int, data: Intent) {
        screenConsent = code to data
        modeKey = ""
        handler?.post { ensureSource() }
    }

    fun start() {
        if (running) return
        server.start()
        thread = HandlerThread("vcam-feed").apply { start() }
        handler = Handler(thread!!.looper)
        running = true
        handler!!.post { loop() }
    }

    private fun loop() {
        if (!running) return
        ensureSource()

        // Framing is read once per frame and sent inside the header, so a hooked
        // app always draws with exactly the settings on screen right now.
        val framing = FrameServer.Framing(
            rotation = VcamContract.rotation(ctx),
            mirror = VcamContract.mirror(ctx),
            zoom = VcamContract.zoom(ctx),
            panX = VcamContract.panX(ctx),
            panY = VcamContract.panY(ctx),
            scaleMode = VcamContract.scaleCode(ctx)
        )

        if (VcamContract.paused(ctx)) {
            // Paused keeps sending the held frame: a camera that goes silent makes
            // the app think the device died.
            last?.let { server.publish(it.data, it.w, it.h, framing) }
        } else {
            val f = source?.current()
            if (f != null) last = f
            last?.let { server.publish(it.data, it.w, it.h, framing) }
            lastError = (source as? VideoSource)?.errorText()
        }
        handler?.postDelayed({ loop() }, 1000L / FPS)
    }

    private fun ensureSource() {
        if (!running) return
        // The zoom / pan / rotate settings are read by the hook from the
        // ContentProvider, so this side only cares about WHICH file is playing.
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
        last = null

        if (source == null) {
            lastError = "no ${want} selected"
            return
        }
        source?.open()
        lastError = null
        Log.i(TAG, "source -> $key")
    }

    private fun fileUri(mode: String, idx: Int): Uri? {
        val raw = VcamContract.prefs(ctx)
            .getString(VcamContract.fileKey(mode, idx), null) ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun stop() {
        running = false
        source?.close(); source = null
        thread?.quitSafely()
        thread = null
        handler = null
        server.stop()
        last = null
    }
}
