package org.lineageos.pcdisks

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlin.concurrent.thread
import org.lineageos.pcdisks.core.DaemonResult

/**
 * Files' eject button on a partition Disks mounted: the ordered broadcast carries its mount point, and the
 * result code says whether it was unmounted. Only senders with MOUNT_UNMOUNT_FILESYSTEMS reach it (the
 * manifest), and pc-disksd unmounts only its own mount points.
 */
class UnmountReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val path = intent.getStringExtra(EXTRA_PATH) ?: return
        val pending = goAsync()
        thread(name = "pcdisks-unmount") {
            val result = DaemonConnection.withClient { it.unmountPath(path) }
            val isDone = result is DaemonResult.Ok
            if (!isDone) Log.w("PcDisks", "Cannot unmount $path: $result")
            pending.resultCode = RESULT_CODES.getValue(isDone)
            pending.finish()
        }
    }

    companion object {
        const val ACTION_UNMOUNT = "org.lineageos.pcdisks.action.UNMOUNT"
        const val EXTRA_PATH = "path"
        private val RESULT_CODES = mapOf(true to Activity.RESULT_OK, false to Activity.RESULT_CANCELED)
    }
}
