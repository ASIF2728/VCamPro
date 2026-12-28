package com.vcampro.feed

import java.nio.ByteBuffer

/**
 * JNI wrapper around the v4l2loopback device created by the Magisk module.
 *
 * One YUV420 format is negotiated at open time and never renegotiated mid-stream
 * — renegotiation is what makes external cameras flicker in consumer apps.
 */
class V4l2Sink : AutoCloseable {

    private var fd = -1

    val isOpen: Boolean get() = fd >= 0

    /** Width/height the driver actually accepted. */
    var width = 0; private set
    var height = 0; private set

    /**
     * Opens and negotiates YUV420. [width]/[height] are updated to the size the
     * driver chose, because writing a frame of the wrong length is the usual
     * cause of torn output.
     */
    fun open(path: String = DEFAULT_DEVICE, width: Int, height: Int): Boolean {
        close()
        val dims = intArrayOf(width, height)
        fd = nativeOpen(path, width, height, dims)
        if (fd >= 0) {
            this.width = dims[0]
            this.height = dims[1]
        }
        return fd >= 0
    }

    /** True when the device node exists, regardless of whether we can open it. */
    fun deviceExists(path: String = DEFAULT_DEVICE): Boolean =
        runCatching { java.io.File(path).exists() }.getOrDefault(false)

    fun write(frame: ByteBuffer): Int = nativeWrite(fd, frame)

    override fun close() {
        if (fd >= 0) {
            nativeClose(fd)
            fd = -1
        }
    }

    private external fun nativeOpen(path: String, width: Int, height: Int, outDims: IntArray): Int
    private external fun nativeWrite(fd: Int, frame: ByteBuffer): Int
    private external fun nativeClose(fd: Int)

    companion object {
        const val DEFAULT_DEVICE = "/dev/video42"

        init {
            System.loadLibrary("vcamcore")
        }
    }
}
