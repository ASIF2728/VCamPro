package com.vcampro.hook

import android.net.LocalSocket
import java.io.DataInputStream

/**
 * Reads frames from the controller app inside a hooked app's process.
 *
 * Abstract UNIX sockets need no permission, no path and no shared UID, which is
 * why this is the transport: a hooked app runs as its own user and cannot read our
 * files or content provider without being granted access for every package.
 *
 * The connection is lazy and self-healing. A missing controller is not an error —
 * the app simply never gets a virtual camera and behaves normally, which is the
 * only safe failure mode for something injected into someone else's process.
 */
object FeedClient {

    /** A decoded frame plus the framing the controller wanted applied to it. */
    class Frame(
        val w: Int,
        val h: Int,
        val data: ByteArray,
        val rotation: Int,
        val mirror: Boolean,
        val zoom: Int,
        val panX: Int,
        val panY: Int,
        val scaleMode: Int
    )

    private const val NAME = "vcampro.feed.v1"
    private const val MAGIC = 0x5643414D
    private const val HEADER_BYTES = 36

    @Volatile
    private var sock: LocalSocket? = null

    @Volatile
    private var input: DataInputStream? = null

    @Volatile
    private var running = false

    private var thread: Thread? = null

    /** Latest frame; newest always wins so latency never accumulates. */
    @Volatile
    var latest: Frame? = null
        private set

    fun start() {
        if (running) return
        running = true
        thread = Thread({ readLoop() }, "vcam-feed-client").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        closeQuietly()
        latest = null
    }

    private fun closeQuietly() {
        runCatching { input?.close() }
        runCatching { sock?.close() }
        input = null
        sock = null
    }

    private fun readLoop() {
        while (running) {
            try {
                connect()?.let { readFrames(it) }
            } catch (t: Throwable) {
                // Controller restarted, or was never there. Wait and retry rather
                // than log-spamming another app's logcat.
            }
            closeQuietly()
            latest = null
            if (!running) return
            try {
                Thread.sleep(1500)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    private fun connect(): DataInputStream? {
        val s = LocalSocket()
        s.connect(LocalSocket.LocalSocketAddress(NAME))
        val ins = DataInputStream(s.inputStream)
        sock = s
        input = ins
        Renderer.log("connected to controller")
        return ins
    }

    private fun readFrames(ins: DataInputStream) {
        val header = ByteArray(HEADER_BYTES)
        while (running) {
            ins.readFully(header)
            val h = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.BIG_ENDIAN)
            if (h.int != MAGIC) {
                // Desynchronised stream: drop the connection and reconnect.
                throw IllegalStateException("bad magic")
            }
            val w = h.int
            val ht = h.int
            val rot = h.int
            val flags = h.int
            val zoom = h.int
            val panX = h.int
            val panY = h.int
            val scale = h.int

            if (w <= 0 || ht <= 0 || w > 8192 || ht > 8192) {
                throw IllegalStateException("bad size ${w}x$ht")
            }
            val size = w * ht * 3 / 2
            val payload = ByteArray(size)
            ins.readFully(payload)

            val f = Frame(w, ht, payload, rot, (flags and 1) != 0, zoom, panX, panY, scale)
            latest = f
            Renderer.frame(w, ht, payload, rot, (flags and 1) != 0, zoom, panX, panY, scale)
        }
    }

    /** True once at least one frame has arrived. */
    fun hasFrames(): Boolean = latest != null
}
