package com.vcampro.feed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build

/**
 * Turns a video file or a still image into I420 frames.
 *
 * No geometry is applied here: rotation, mirror, zoom, pan and the scale mode are
 * all done in the hook's GL shader. That keeps this side to plain byte copying,
 * and means one shader serves every chipset instead of a per-pixel Kotlin loop.
 *
 * The I420 produced here is exactly `w*h*3/2` bytes, Y plane then U then V.
 */
object Sources {

    /** Frame size and a converter, so callers never touch strides. */
    class Frame(val w: Int, val h: Int, val data: ByteArray)

    /**
     * Copies a YUV_420_888 Image into compact I420.
     *
     * Per-plane rowStride/pixelStride are honoured: decoders disagree about both,
     * and ignoring them is exactly what produces colour-swapped or skewed frames.
     */
    fun imageToI420(image: android.media.Image): Frame? {
        val planes = image.planes
        if (planes.size < 3) return null
        // Chroma subsampling needs even sizes.
        val w = image.width and 1.inv()
        val h = image.height and 1.inv()
        if (w <= 0 || h <= 0) return null

        val out = ByteArray(w * h * 3 / 2)
        val cw = w / 2
        val ch = h / 2

        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yRow = yPlane.rowStride
        val yPix = yPlane.pixelStride
        val uRow = uPlane.rowStride
        val uPix = uPlane.pixelStride
        val vRow = vPlane.rowStride
        val vPix = vPlane.pixelStride

        // Y
        for (row in 0 until h) {
            val base = row * yRow
            val dst = row * w
            for (col in 0 until w) {
                out[dst + col] = yBuf.get(base + col * yPix)
            }
        }
        // U and V share one loop; pixelStride 2 means interleaved UV.
        var uDst = w * h
        var vDst = uDst + cw * ch
        for (row in 0 until ch) {
            val uBase = row * uRow
            val vBase = row * vRow
            for (col in 0 until cw) {
                out[uDst + col] = uBuf.get(uBase + col * uPix)
                out[vDst + col] = vBuf.get(vBase + col * vPix)
            }
            uDst += cw
            vDst += cw
        }
        return Frame(w, h, out)
    }

    /** A solid neutral frame, so a client never renders uninitialised memory. */
    fun neutral(w: Int, h: Int): Frame {
        val n = w * h
        val data = ByteArray(n * 3 / 2)
        java.util.Arrays.fill(data, 0, n, 16.toByte())        // limited-range black
        java.util.Arrays.fill(data, n, data.size, 128.toByte())  // neutral chroma
        return Frame(w, h, data)
    }
}

/** Shared behaviour: produce() hands out the last good frame, never a blank one. */
interface FrameSource {
    fun open()
    fun close()

    /** Latest frame, or null until the first one is ready. */
    fun current(): Sources.Frame?
}

/**
 * Decodes a video file with MediaCodec to YUV_420_888 and converts each frame to
 * I420 immediately — the codec recycles its Image on release, so it cannot outlive
 * the callback. The clip loops forever, which is what a virtual camera should do.
 */
class VideoSource(private val ctx: Context, private val uri: Uri) : FrameSource {

    private val lock = Any()
    private var codec: MediaCodec? = null
    private var extractor: MediaExtractor? = null
    private var reader: ImageReader? = null
    private var frame: Sources.Frame? = null
    @Volatile private var closed = false
    @Volatile private var failed = false

    fun errorText(): String? = if (failed) "video could not be decoded" else null

    override fun current(): Sources.Frame? = synchronized(lock) { frame }

    override fun open() {
        Thread({ runCatching { setup() }.onFailure { failed = true } }, "vcam-video-open")
            .apply { isDaemon = true; start() }
    }

    private fun setup() {
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "r")
            ?: return failedRun()
        val ex = MediaExtractor()
        ex.setDataSource(pfd.fileDescriptor)

        var fmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                ex.selectTrack(i); fmt = f; break
            }
        }
        val format = fmt ?: return failedRun()
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return failedRun()

        var w = format.getInteger(MediaFormat.KEY_WIDTH) and 1.inv()
        var h = format.getInteger(MediaFormat.KEY_HEIGHT) and 1.inv()
        if (w <= 0 || h <= 0) return failedRun()

        val rd = ImageReader.newInstance(w, h, android.graphics.ImageFormat.YUV_420_888, 3)
        val c = MediaCodec.createDecoderByType(mime)
        c.configure(format, rd.surface, null, 0)
        c.start()

        synchronized(lock) {
            extractor = ex
            reader = rd
            codec = c
            frame = Sources.neutral(w, h)
        }
        pump(c, ex, rd)
    }

    private fun failedRun() {
        failed = true
    }

    private fun pump(c: MediaCodec, ex: MediaExtractor, rd: ImageReader) {
        val info = MediaCodec.BufferInfo()
        while (!closed) {
            try {
                val inIdx = c.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = c.getInputBuffer(inIdx)!!
                    val sz = ex.readSampleData(buf, 0)
                    if (sz < 0) {
                        c.queueInputBuffer(
                            inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    } else {
                        c.queueInputBuffer(inIdx, 0, sz, ex.sampleTime, 0)
                        ex.advance()
                    }
                }

                var draining = true
                while (draining && !closed) {
                    val outIdx = c.dequeueOutputBuffer(info, 0)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {}
                        outIdx >= 0 -> {
                            val img = rd.acquireLatestImage()
                            if (img != null) {
                                // Convert now: the codec recycles this on release.
                                val f = runCatching { Sources.imageToI420(img) }.getOrNull()
                                img.close()
                                if (f != null) synchronized(lock) { frame = f }
                            }
                            c.releaseOutputBuffer(outIdx, true)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                draining = false
                                c.flush()
                                ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                            }
                        }
                        else -> draining = false
                    }
                }
            } catch (t: Throwable) {
                if (closed) return
                // A decoder hiccup must not kill the feed: restart the clip.
                runCatching { ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC) }
                try { Thread.sleep(100) } catch (e: InterruptedException) { return }
            }
        }
    }

    override fun close() {
        closed = true
        synchronized(lock) {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor?.release() }
            runCatching { reader?.close() }
            codec = null; extractor = null; reader = null
        }
    }
}

/** Loads one image once and serves it forever — a live still. */
class ImageSource(private val ctx: Context, private val uri: Uri) : FrameSource {

    private val lock = Any()
    private var frame: Sources.Frame? = null
    @Volatile private var closed = false

    override fun current(): Sources.Frame? = synchronized(lock) { frame }

    override fun open() {
        Thread({
            val f = runCatching { load() }.getOrNull()
            if (f != null) synchronized(lock) { frame = f }
        }, "vcam-image-open").apply { isDaemon = true; start() }
    }

    private fun load(): Sources.Frame? {
        val bmp: Bitmap = if (Build.VERSION.SDK_INT >= 29) {
            ImageDecoder.decodeBitmap(
                ImageDecoder.createSource(ctx.contentResolver, uri)
            ) { d, _, _ -> d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE }
        } else {
            ctx.contentResolver.openInputStream(uri).use {
                BitmapFactory.decodeStream(it)
            } ?: return null
        }

        // Even dimensions keep chroma subsampling consistent; an odd image is
        // scaled by one pixel rather than slicing the pixel buffer.
        val w = bmp.width and 1.inv()
        val h = bmp.height and 1.inv()
        if (w <= 0 || h <= 0) { bmp.recycle(); return null }
        val even = if (w != bmp.width || h != bmp.height)
            Bitmap.createScaledBitmap(bmp, w, h, true) else bmp

        val pixels = IntArray(w * h)
        even.getPixels(pixels, 0, w, 0, 0, w, h)
        if (even !== bmp) even.recycle()
        if (!bmp.isRecycled) bmp.recycle()

        // RGBA -> BT.601 limited-range YUV, in integers.
        val n = w * h
        val data = ByteArray(n * 3 / 2)
        val cw = w / 2
        val ch = h / 2
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = pixels[y * w + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                data[y * w + x] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
            }
        }
        for (cy in 0 until ch) {
            for (cx in 0 until cw) {
                val p = pixels[(cy * 2) * w + cx * 2]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                data[n + cy * cw + cx] =
                    (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte()
                data[n + cw * ch + cy * cw + cx] =
                    (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte()
            }
        }
        return Sources.Frame(w, h, data)
    }

    override fun close() {
        closed = true
        synchronized(lock) { frame = null }
    }
}
