package com.vcampro.feed

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager

/**
 * Screen capture as a camera source (MediaProjection).
 *
 * The RGBA plane is converted to I420 here because the hook receives I420 over the
 * socket; doing it once on the capture thread keeps the 30 fps pump free.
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
    private var frame: Sources.Frame? = null
    @Volatile private var closed = false
    private var drain: Thread? = null

    override fun current(): Sources.Frame? = synchronized(lock) { frame }

    override fun open() {
        val mgr = ctx.getSystemService(MediaProjectionManager::class.java)
        val p = runCatching { mgr.getMediaProjection(resultCode, consent) }.getOrNull()
            ?: return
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
        synchronized(lock) { frame = Sources.neutral(w, h) }

        drain = Thread({
            val pix = IntArray(w * h)
            while (!closed) {
                val img = try { rd.acquireLatestImage() } catch (t: Throwable) { null }
                if (img == null) {
                    // Wait instead of spinning the CPU.
                    try { Thread.sleep(5) } catch (e: InterruptedException) { return@Thread }
                    continue
                }
                try {
                    val plane = img.planes[0]
                    val buf = plane.buffer
                    val stride = plane.rowStride
                    val base = plane.buffer.position()
                    // Snapshot the padded plane; the reader recycles it on close.
                    val raw = ByteArray(stride * h)
                    val dup = buf.duplicate()
                    dup.position(base)
                    dup.get(raw, 0, minOf(raw.size, dup.remaining()))

                    val n = w * h
                    val out = ByteArray(n * 3 / 2)
                    val cw = w / 2
                    val ch = h / 2
                    for (y in 0 until h) {
                        val rowBase = y * stride
                        for (x in 0 until w) {
                            val o = rowBase + x * 4
                            if (o + 2 >= raw.size) continue
                            val r = raw[o].toInt() and 0xFF
                            val g = raw[o + 1].toInt() and 0xFF
                            val b = raw[o + 2].toInt() and 0xFF
                            pix[y * w + x] = (r shl 16) or (g shl 8) or b
                        }
                    }
                    for (y in 0 until h) {
                        for (x in 0 until w) {
                            val c = pix[y * w + x]
                            val r = (c shr 16) and 0xFF
                            val g = (c shr 8) and 0xFF
                            val b = c and 0xFF
                            out[y * w + x] =
                                (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
                        }
                    }
                    for (cy in 0 until ch) {
                        for (cx in 0 until cw) {
                            val c = pix[(cy * 2) * w + cx * 2]
                            val r = (c shr 16) and 0xFF
                            val g = (c shr 8) and 0xFF
                            val b = c and 0xFF
                            out[n + cy * cw + cx] =
                                (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte()
                            out[n + cw * ch + cy * cw + cx] =
                                (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte()
                        }
                    }
                    synchronized(lock) { frame = Sources.Frame(w, h, out) }
                } catch (t: Throwable) {
                    // A single bad capture must not kill the feed.
                } finally {
                    img.close()
                }
            }
        }, "vcam-screen-drain").apply { isDaemon = true; start() }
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
