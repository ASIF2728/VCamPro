package com.vcampro.feed

import android.media.Image
import java.nio.ByteBuffer

/**
 * Frame conversion, done natively.
 *
 * [imageToI420] decodes a YUV_420_888 Image honouring per-plane strides (strides
 * differ between chipset decoders — ignoring them is what produces a garbled
 * picture). [pushI420]/[pushRgba] scale, rotate, mirror and letterbox in one
 * pass, so no consumer sees a sideways or stretched frame.
 */
object Yuv {

    init {
        System.loadLibrary("vcamcore")
    }

    fun i420Size(w: Int, h: Int): Int = w * h * 3 / 2

    /** Neutral frame shown while a source is still opening. */
    fun solid(frame: ByteBuffer, w: Int, h: Int) {
        val ySize = w * h
        frame.position(0)
        frame.put(ByteArray(ySize) { 16 })          // limited-range black
        frame.put(ByteArray(ySize / 2) { 128.toByte() })
        frame.position(0)
    }

    fun imageToI420(image: Image, dst: ByteBuffer): Boolean {
        val p = image.planes
        if (p.size < 3) return false
        val w = image.width and 1.inv()
        val h = image.height and 1.inv()
        if (w <= 0 || h <= 0) return false
        if (dst.capacity() < i420Size(w, h)) return false
        val y = p[0]; val u = p[1]; val v = p[2]
        return nativeImageToI420(
            y.buffer, y.rowStride, y.pixelStride,
            u.buffer, u.rowStride, u.pixelStride,
            v.buffer, v.rowStride, v.pixelStride,
            w, h, dst, dst.capacity()
        ) == 0
    }

    fun pushI420(
        src: ByteBuffer, srcW: Int, srcH: Int,
        dst: ByteBuffer, dstW: Int, dstH: Int,
        rotation: Int, mirror: Boolean,
        zoom: Int = 100, panX: Int = 0, panY: Int = 0, scaleMode: Int = 0
    ): Boolean = nativePushI420(
        src, src.capacity(), srcW, srcH, dstW, dstH,
        rotation, mirror, zoom, panX, panY, scaleMode,
        dst, dst.capacity()
    ) == 0

    fun pushRgba(
        src: ByteBuffer, srcW: Int, srcH: Int,
        rowStride: Int, pixelStride: Int,
        dst: ByteBuffer, dstW: Int, dstH: Int,
        rotation: Int, mirror: Boolean
    ): Boolean = nativePushRgba(
        src, src.capacity(), rowStride, pixelStride, srcW, srcH, dstW, dstH,
        rotation, mirror, dst, dst.capacity()
    ) == 0

    private external fun nativeImageToI420(
        y: ByteBuffer, yRow: Int, yPix: Int,
        u: ByteBuffer, uRow: Int, uPix: Int,
        v: ByteBuffer, vRow: Int, vPix: Int,
        w: Int, h: Int, dst: ByteBuffer, dstCap: Int
    ): Int

    private external fun nativePushI420(
        src: ByteBuffer, srcCap: Int, srcW: Int, srcH: Int,
        dstW: Int, dstH: Int, rot: Int, mirror: Boolean,
        zoom: Int, panX: Int, panY: Int, scaleMode: Int,
        dst: ByteBuffer, dstCap: Int
    ): Int

    private external fun nativePushRgba(
        src: ByteBuffer, srcCap: Int, rowStride: Int, pixelStride: Int,
        srcW: Int, srcH: Int, dstW: Int, dstH: Int,
        rot: Int, mirror: Boolean, dst: ByteBuffer, dstCap: Int
    ): Int
}
