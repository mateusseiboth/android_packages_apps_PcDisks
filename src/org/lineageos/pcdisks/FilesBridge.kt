package org.lineageos.pcdisks

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns

/** Files (PcFiles) opens a mounted partition in a tab. */
object FilesBridge {
    private const val PACKAGE = "org.lineageos.pcfiles"
    private const val ACTIVITY = "org.lineageos.pcfiles.MainActivity"
    private const val EXTRA_PATH = "org.lineageos.pcfiles.extra.PATH"

    /** The display name of a picked file, else the last part of its URI. */
    fun nameOf(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            c.takeIf { it.moveToFirst() }?.getString(0)
        }
    }.getOrNull() ?: uri.lastPathSegment.orEmpty()

    fun open(context: Context, path: String): Boolean = try {
        context.startActivity(
            Intent(Intent.ACTION_MAIN).setClassName(PACKAGE, ACTIVITY).putExtra(EXTRA_PATH, path)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}
