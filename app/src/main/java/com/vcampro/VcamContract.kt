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
}
