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
import java.nio.ByteBuffer

/**
 * A source produces frames at its own pace. The engine pulls on a fixed clock,
 * so a slow or ended source never stalls the camera — it repeats the last good
 * frame, which keeps the preview steady instead of stuttering.
 */
interface FrameSource {
    fun size(): Pair<Int, Int>
    fun open()
    fun close()
    fun produce(out: ByteBuffer, w: Int, h: Int): Boolean
}

/* -------------------------------------------------------------------------- */
/* Video                                                                       */
/* -------------------------------------------------------------------------- */

/**
 * Decodes a video file with MediaCodec to YUV_420_888 and converts each frame to
 * compact I420 immediately — the codec recycles its buffer on release, so an
 * Image cannot outlive the callback.
 */
class VideoSource(private val ctx: Context, private val uri: Uri) : FrameSource {

    private val lock = Any()
    private var codec: MediaCodec? = null
    private var extractor: MediaExtractor? = null
    private var reader: ImageReader? = null
    private var frame: ByteBuffer? = null
    private var frameW = 0
    private var frameH = 0
    @Volatile private var closed = false

    override fun size(): Pair<Int, Int> = synchronized(lock) { frameW to frameH }

    /** A bad or unreadable file leaves the feed holding its last frame. */
    override fun open() {
        runCatching {
            val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: return
            val ex = MediaExtractor()
            ex.setDataSource(pfd.fileDescriptor)

            var format: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    ex.selectTrack(i); format = f; break
                }
            }
            val fmt = format ?: return

            var w = fmt.getInteger(MediaFormat.KEY_WIDTH) and 1.inv()
            var h = fmt.getInteger(MediaFormat.KEY_HEIGHT) and 1.inv()
            // A portrait clip is often stored landscape with a rotation flag.
            if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                val rot = fmt.getInteger(MediaFormat.KEY_ROTATION)
                if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            }
            if (w <= 0 || h <= 0) return

            // YUV_420_888 keeps the decoder on its native path; asking for RGBA
            // would force a colour conversion on every frame.
            val rd = ImageReader.newInstance(w, h, android.graphics.ImageFormat.YUV_420_888, 3)
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            c.configure(fmt, rd.surface, null, 0)
            c.start()

            synchronized(lock) {
                extractor = ex
                reader = rd
                codec = c
                frameW = w
                frameH = h
                frame = ByteBuffer.allocateDirect(Yuv.i420Size(w, h))
            }
            Thread({ pump() }, "vcam-video-decode").apply { isDaemon = true }.start()
        }
    }

    /** Feed input and drain output, looping the clip until closed. */
    private fun pump() {
        val c = synchronized(lock) { codec } ?: return
        val ex = synchronized(lock) { extractor } ?: return
        val rd = synchronized(lock) { reader } ?: return
        val info = MediaCodec.BufferInfo()

        while (!closed) {
            try {
                val inIdx = c.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = c.getInputBuffer(inIdx)!!
                    val sz = ex.readSampleData(buf, 0)
                    if (sz < 0) {
                        c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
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
                                // Copy out now: the codec recycles this on release.
                                synchronized(lock) {
                                    val w = img.width and 1.inv()
                                    val h = img.height and 1.inv()
                                    // The coded size can exceed the display size;
                                    // grow the buffer instead of rejecting frames.
                                    val need = Yuv.i420Size(w, h)
                                    if (frame == null || frame!!.capacity() < need) {
                                        frame = ByteBuffer.allocateDirect(need)
                                        frameW = w
                                        frameH = h
                                    }
                                    frame?.let { Yuv.imageToI420(img, it) }
                                }
                                img.close()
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
                Thread.sleep(100)
            }
        }
    }

    override fun produce(out: ByteBuffer, w: Int, h: Int): Boolean {
        synchronized(lock) {
            val src = frame ?: return false
            if (frameW != w || frameH != h) return false
            src.position(0)
            out.position(0)
            out.put(src.duplicate())
            out.position(0)
            return true
        }
    }

    override fun close() {
        closed = true
        synchronized(lock) {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor?.release() }
            runCatching { reader?.close() }
            codec = null; extractor = null; reader = null; frame = null
        }
    }
}

/* -------------------------------------------------------------------------- */
/* Still image                                                                 */
/* -------------------------------------------------------------------------- */

/** Loads one image and returns it every tick — a live still. */
class ImageSource(private val ctx: Context, private val uri: Uri) : FrameSource {

    private var srcW = 0
    private var srcH = 0
    private var compact: ByteBuffer = ByteBuffer.allocateDirect(0)
    private val lock = Any()

    override fun size(): Pair<Int, Int> = synchronized(lock) { srcW to srcH }

    override fun open() {
        runCatching {
            val bmp: Bitmap = if (Build.VERSION.SDK_INT >= 29) {
                ImageDecoder.decodeBitmap(
                    ImageDecoder.createSource(ctx.contentResolver, uri)
                ) { d, _, _ -> d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE }
            } else {
                ctx.contentResolver.openInputStream(uri).use {
                    BitmapFactory.decodeStream(it)
                } ?: return
            }
            // Even dimensions keep chroma subsampling consistent. An odd image is
            // scaled by one pixel rather than slicing the pixel buffer, which
            // would overflow on copyPixelsToBuffer.
            val w = bmp.width and 1.inv()
            val h = bmp.height and 1.inv()
            if (w <= 0 || h <= 0) { bmp.recycle(); return }
            val even = if (w != bmp.width || h != bmp.height)
                Bitmap.createScaledBitmap(bmp, w, h, true) else bmp
            val buf = ByteBuffer.allocateDirect(w * h * 4)
            even.copyPixelsToBuffer(buf)
            if (even !== bmp) even.recycle()
            bmp.recycle()
            buf.rewind()

            val dst = ByteBuffer.allocateDirect(Yuv.i420Size(w, h))
            // A still never changes, so convert once instead of 30x a second.
            Yuv.pushRgba(buf, w, h, w * 4, 4, dst, w, h, 0, false)

            synchronized(lock) {
                srcW = w
                srcH = h
                compact = dst
            }
        }
    }

    override fun produce(out: ByteBuffer, w: Int, h: Int): Boolean {
        synchronized(lock) {
            if (srcW == 0 || srcW != w || srcH != h) return false
            compact.position(0); out.position(0)
            out.put(compact.duplicate())
            out.position(0)
            return true
        }
    }

    override fun close() {
        synchronized(lock) { srcW = 0; srcH = 0 }
    }
}
