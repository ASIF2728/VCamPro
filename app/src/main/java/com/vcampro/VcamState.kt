package com.vcampro

import android.content.Context
import android.net.Uri

/** State mutations for the virtual camera. */
object VcamState {

    @Synchronized
    fun shiftFile(c: Context, delta: Int) {
        val p = VcamContract.prefs(c)
        val mode = VcamContract.mode(c)
        val n = countFor(c, mode).coerceAtLeast(1)
        val cur = p.getInt(VcamContract.K_INDEX, 0)
        p.edit().putInt(VcamContract.K_INDEX, ((cur + delta) % n + n) % n).apply()
    }

    @Synchronized
    fun cycleMode(c: Context) {
        val p = VcamContract.prefs(c)
        val cur = VcamContract.mode(c)
        val next = VcamContract.MODES[
            (VcamContract.MODES.indexOf(cur).coerceAtLeast(0) + 1) % VcamContract.MODES.size
        ]
        p.edit().putString(VcamContract.K_MODE, next).putInt(VcamContract.K_INDEX, 0).apply()
    }

    @Synchronized
    fun toggleMirror(c: Context) {
        val p = VcamContract.prefs(c)
        p.edit().putBoolean(VcamContract.K_MIRROR, !VcamContract.mirror(c)).apply()
    }

    /** Cycle 0 / 90 / 180 / 270 degrees. */
    @Synchronized
    fun rotate(c: Context) {
        val p = VcamContract.prefs(c)
        p.edit().putInt(VcamContract.K_ROTATION, (VcamContract.rotation(c) + 90) % 360).apply()
    }

    @Synchronized
    fun setFile(c: Context, mode: String, index: Int, uri: Uri) {
        VcamContract.prefs(c).edit()
            .putString(VcamContract.fileKey(mode, index), uri.toString())
            .apply()
    }

    /** File at [index] in a mode, as a raw stored string, or null. */
    fun fileAt(c: Context, mode: String, index: Int): String? =
        VcamContract.prefs(c).getString(VcamContract.fileKey(mode, index), null)

    /** Display name for the playlist, without pulling the URI apart twice. */
    fun displayName(raw: String?): String {
        if (raw == null) return "(empty)"
        val cut = raw.substringAfterLast('/').substringAfterLast(':')
        return cut.ifBlank { raw }.take(48)
    }

    /** Removes one entry and closes the gap so indexes stay dense. */
    @Synchronized
    fun removeAt(c: Context, mode: String, index: Int) {
        val p = VcamContract.prefs(c)
        val n = countFor(c, mode)
        if (index !in 0 until n) return
        val e = p.edit()
        for (i in index until n - 1) {
            val next = p.getString(VcamContract.fileKey(mode, i + 1), null)
            if (next != null) e.putString(VcamContract.fileKey(mode, i), next)
        }
        e.remove(VcamContract.fileKey(mode, n - 1))
        val cur = p.getInt(VcamContract.K_INDEX, 0)
        if (cur >= n - 1) e.putInt(VcamContract.K_INDEX, (n - 2).coerceAtLeast(0))
        e.apply()
    }

    fun countFor(c: Context, mode: String): Int {
        if (mode == VcamContract.MODE_SCREEN) return 1
        val p = VcamContract.prefs(c)
        var n = 0
        while (p.getString(VcamContract.fileKey(mode, n), null) != null) n++
        return n
    }

    @Synchronized
    fun clearMode(c: Context, mode: String) {
        val p = VcamContract.prefs(c)
        val e = p.edit()
        var i = 0
        while (p.getString(VcamContract.fileKey(mode, i), null) != null) {
            e.remove(VcamContract.fileKey(mode, i))
            i++
        }
        e.putInt(VcamContract.K_INDEX, 0).apply()
    }
}
