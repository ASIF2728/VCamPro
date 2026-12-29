package com.vcampro

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri

/** Shared state between the controller and the frame engine. */
object VcamContract {

    const val AUTHORITY = "com.vcampro.settings"
    const val PREFS = "vcam_prefs"

    const val MODE_VIDEO = "video"
    const val MODE_IMAGE = "image"
    const val MODE_SCREEN = "screen"

    val MODES = listOf(MODE_VIDEO, MODE_IMAGE, MODE_SCREEN)

    const val K_MODE = "mode"
    const val K_INDEX = "index"
    const val K_ENABLED = "enabled"
    const val K_MIRROR = "mirror"
    const val K_ROTATION = "rotation"
    const val K_ZOOM = "zoom"          // percent, 100 = source fits the frame
    const val K_PANX = "panx"          // -100..100, percent of the slack
    const val K_PANY = "pany"
    const val K_SCALE = "scale"        // fit | stretch | fill
    const val K_PAUSED = "paused"

    const val SCALE_FIT = "fit"
    const val SCALE_STRETCH = "stretch"
    const val SCALE_FILL = "fill"
    val SCALES = listOf(SCALE_FIT, SCALE_FILL, SCALE_STRETCH)

    /** Scale mode as the native layer wants it: 0 fit, 1 fill, 2 stretch. */
    fun scaleCode(c: Context): Int = when (scale(c)) {
        SCALE_FILL -> 1
        SCALE_STRETCH -> 2
        else -> 0
    }

    fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun fileKey(mode: String, index: Int) = "${mode}_$index"

    fun stateUri(): Uri = Uri.parse("content://$AUTHORITY/state")

    fun mode(c: Context): String =
        prefs(c).getString(K_MODE, MODE_VIDEO)?.takeIf { it in MODES } ?: MODE_VIDEO

    fun index(c: Context): Int = prefs(c).getInt(K_INDEX, 0)

    fun enabled(c: Context): Boolean = prefs(c).getBoolean(K_ENABLED, false)

    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(K_ENABLED, on).apply()
    }

    fun mirror(c: Context): Boolean = prefs(c).getBoolean(K_MIRROR, false)

    fun rotation(c: Context): Int = prefs(c).getInt(K_ROTATION, 0)

    /** 100-400 percent. Below 100 would show bars for no reason. */
    fun zoom(c: Context): Int = prefs(c).getInt(K_ZOOM, 100).coerceIn(100, 400)

    fun panX(c: Context): Int = prefs(c).getInt(K_PANX, 0).coerceIn(-100, 100)
    fun panY(c: Context): Int = prefs(c).getInt(K_PANY, 0).coerceIn(-100, 100)

    fun scale(c: Context): String =
        prefs(c).getString(K_SCALE, SCALE_FILL)?.takeIf { it in SCALES } ?: SCALE_FILL

    fun paused(c: Context): Boolean = prefs(c).getBoolean(K_PAUSED, false)

    fun setPaused(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(K_PAUSED, on).apply()
    }

    fun setZoom(c: Context, v: Int) {
        prefs(c).edit().putInt(K_ZOOM, v.coerceIn(100, 400)).apply()
    }

    fun setPan(c: Context, x: Int, y: Int) {
        prefs(c).edit()
            .putInt(K_PANX, x.coerceIn(-100, 100))
            .putInt(K_PANY, y.coerceIn(-100, 100))
            .apply()
    }

    fun setScale(c: Context, v: String) {
        prefs(c).edit().putString(K_SCALE, if (v in SCALES) v else SCALE_FILL).apply()
    }
}
