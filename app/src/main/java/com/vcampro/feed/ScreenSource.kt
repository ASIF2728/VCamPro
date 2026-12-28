package com.vcampro.feed

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import java.nio.ByteBuffer

/**
 * Screen capture as a camera source (MediaProjection).
 *
 * Without the one-time consent Intent nothing is captured, which keeps the feed
 * honest about what it shows.
 */
class ScreenSource(
    private val ctx: Context,
    private val resultCode: Int,
    private val consent: Intent
) : FrameSource {

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null

    private val lock = Any()
    private var compact: ByteBuffer? = null
    private var srcW = 0
    private var srcH = 0
    @Volatile private var closed = false

    private var drain: Thread? = null

    override fun size(): Pair<Int, Int> = synchronized(lock) { srcW to srcH }

    override fun open() {
        runCatching {
            val mgr = ctx.getSystemService(MediaProjectionManager::class.java)
            val p = mgr.getMediaProjection(resultCode, consent) ?: return
            projection = p

            val dm = ctx.resources.displayMetrics
            // Even dimensions: chroma subsampling needs them.
            val w = dm.widthPixels and 1.inv()
            val h = dm.heightPixels and 1.inv()
            if (w <= 0 || h <= 0) return

            val rd = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
            reader = rd
            display = p.createVirtualDisplay(
                "vcam-screen", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                rd.surface, null, null
            )

            synchronized(lock) {
                srcW = w; srcH = h
                compact = ByteBuffer.allocateDirect(Yuv.i420Size(w, h))
            }

            drain = Thread({
                while (!closed) {
                    val img = try { rd.acquireLatestImage() } catch (t: Throwable) { null }
                    if (img == null) {
                        // Wait instead of spinning the CPU.
                        try { Thread.sleep(5) } catch (e: InterruptedException) { return@Thread }
                        continue
                    }
                    try {
                        val plane = img.planes[0]
                        val stride = plane.rowStride
                        val pix = plane.pixelStride
                        // Copy the padded plane: the reader recycles it on close.
                        val buf = ByteBuffer.allocateDirect(stride * h)
                        buf.put(plane.buffer.duplicate())
                        buf.rewind()
                        synchronized(lock) {
                            compact?.let { Yuv.pushRgba(buf, w, h, stride, pix, it, w, h, 0, false) }
                        }
                    } finally {
                        img.close()
                    }
                }
            }, "vcam-screen-drain").apply { isDaemon = true; start() }
        }
    }

    override fun produce(out: ByteBuffer, w: Int, h: Int): Boolean {
        synchronized(lock) {
            val c = compact ?: return false
            if (srcW != w || srcH != h) return false
            c.position(0); out.position(0)
            out.put(c.duplicate())
            out.position(0)
            return true
        }
    }

    override fun close() {
        closed = true
        runCatching { drain?.interrupt() }
        runCatching { display?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.stop() }
        display = null; reader = null; projection = null
    }
}
