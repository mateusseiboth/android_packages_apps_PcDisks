package org.lineageos.pcdisks

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent

/** Files (PcFiles) opens a mounted partition in a tab. */
object FilesBridge {
    private const val PACKAGE = "org.lineageos.pcfiles"
    private const val ACTIVITY = "org.lineageos.pcfiles.MainActivity"
    private const val EXTRA_PATH = "org.lineageos.pcfiles.extra.PATH"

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
