package com.vcampro

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri

/**
 * Read-only state bridge. Exported deliberately: it exposes only the selected
 * mode/index, never file contents. Writes are ignored.
 */
class VcamProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val ctx = context ?: return MatrixCursor(COLUMNS)
        return MatrixCursor(COLUMNS).apply {
            addRow(arrayOf(
                VcamContract.mode(ctx),
                VcamContract.index(ctx),
                VcamContract.enabled(ctx),
                VcamContract.mirror(ctx),
                VcamContract.rotation(ctx),
                VcamContract.zoom(ctx),
                VcamContract.panX(ctx),
                VcamContract.panY(ctx),
                VcamContract.scale(ctx),
                VcamContract.paused(ctx)
            ))
        }
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/vcam-state"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ): Int = 0

    private companion object {
        val COLUMNS = arrayOf(
            "mode", "index", "enabled", "mirror", "rotation",
            "zoom", "panx", "pany", "scale", "paused"
        )
    }
}
