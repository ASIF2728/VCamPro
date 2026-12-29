package com.vcampro.feed

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import java.io.DataOutputStream
import java.net.SocketTimeoutException

/**
 * Hands decoded frames to hooked apps over an abstract UNIX socket.
 *
 * Why a socket and not a file: the hook runs inside ANOTHER app, with that app's
 * UID. It cannot read our content URIs or our private files, and abstract sockets
 * are the one IPC channel both can use with no permission at all.
 *
 * Protocol, all big-endian, fixed 36-byte header then the payload:
 *   magic 0x5643414D ("VCAM")
 *   width, height
 *   rotation (0/90/180/270), flags (bit0 mirror)
 *   zoom (100..400), panX, panY (-100..100), scaleMode (0 fit, 1 fill, 2 stretch)
 *   I420 payload: w*h*3/2 bytes
 *
 * The framing travels with each frame rather than through a shared file, so the
 * hooked app needs no permission, no path and no configuration of its own.
 *
 * Clients that stop reading are dropped rather than allowed to block the feed —
 * one stalled app must never freeze the camera for everyone else.
 */
class FrameServer {

    companion object {
        private const val TAG = "VCamServer"

        /** Abstract name, shared with the hook: "@" is the abstract-namespace marker. */
        const val NAME = "vcampro.feed.v1"
        private const val MAGIC = 0x5643414D
    }

    private var server: LocalServerSocket? = null
    private var thread: Thread? = null
    @Volatile private var running = false

    private val clients = ArrayList<Client>()

    private class Client(val sock: LocalSocket) {
        val out: DataOutputStream = DataOutputStream(sock.outputStream)
        @Volatile var dead = false
    }

    fun start() {
        if (running) return
        running = true
        thread = Thread({ acceptLoop() }, "vcam-frame-server").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        synchronized(clients) {
            clients.forEach { runCatching { it.sock.close() } }
            clients.clear()
        }
        runCatching { server?.close() }
        server = null
    }

    private fun acceptLoop() {
        val srv = try {
            LocalServerSocket(NAME)
        } catch (t: Throwable) {
            Log.w(TAG, "cannot listen on @$NAME: ${t.message}")
            running = false
            return
        }
        server = srv
        Log.i(TAG, "serving frames on @$NAME")

        while (running) {
            val sock = try {
                srv.accept()
            } catch (t: Throwable) {
                if (!running) return
                Log.w(TAG, "accept failed: ${t.message}")
                continue
            }
            // A hooked app that stops reading its socket must not stall others,
            // so no write ever blocks indefinitely.
            runCatching { sock.soTimeout = 250 }
            val c = runCatching { Client(sock) }.getOrNull() ?: run {
                runCatching { sock.close() }
                null
            } ?: continue
            synchronized(clients) { clients.add(c) }
            Log.i(TAG, "client connected (${clients.size} total)")
        }
    }

    /** Framing that travels with every frame. */
    class Framing(
        val rotation: Int = 0,
        val mirror: Boolean = false,
        val zoom: Int = 100,
        val panX: Int = 0,
        val panY: Int = 0,
        val scaleMode: Int = 1
    )

    /**
     * Sends one I420 frame to every connected app.
     *
     * Each client is written on its own short deadline; a client whose socket is
     * full is closed and forgotten so the 30 fps pump keeps its timing.
     */
    fun publish(i420: ByteArray, width: Int, height: Int, framing: Framing) {
        if (!running) return
        val snapshot: List<Client>
        synchronized(clients) {
            if (clients.isEmpty()) return
            snapshot = ArrayList(clients)
        }
        for (c in snapshot) {
            if (c.dead) continue
            try {
                val out = c.out
                out.writeInt(MAGIC)
                out.writeInt(width)
                out.writeInt(height)
                out.writeInt(framing.rotation)
                out.writeInt(if (framing.mirror) 1 else 0)
                out.writeInt(framing.zoom)
                out.writeInt(framing.panX)
                out.writeInt(framing.panY)
                out.writeInt(framing.scaleMode)
                out.write(i420)
                out.flush()
            } catch (e: SocketTimeoutException) {
                drop(c, "stalled")
            } catch (t: Throwable) {
                drop(c, t.message ?: "write error")
            }
        }
    }

    private fun drop(c: Client, why: String) {
        c.dead = true
        synchronized(clients) { clients.remove(c) }
        runCatching { c.sock.close() }
        Log.i(TAG, "client dropped: $why")
    }

    fun clientCount(): Int = synchronized(clients) { clients.size }
}
