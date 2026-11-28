package org.lineageos.pcdisks

import android.content.Context
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.os.storage.VolumeInfo
import android.util.Log
import org.lineageos.pcdisks.core.Partition
import org.lineageos.pcdisks.core.VolumeLink

private const val TAG = "PcDisks"

/**
 * vold's public volumes (USB sticks, memory cards). Their ids name the partition ("public:8,17" for 8:17), so
 * each partition finds its volume; Disks mounts and unmounts those through vold, which keeps them in Files.
 */
class VoldVolumes(private val context: Context) {
    private val manager = context.getSystemService(StorageManager::class.java)
    private val mountedStates = setOf(VolumeInfo.STATE_MOUNTED, VolumeInfo.STATE_MOUNTED_READ_ONLY)

    /** vold's volume of each partition, by partition name. */
    fun linksFor(partitions: List<Partition>): Map<String, VolumeLink> {
        val volumes = manager.volumes.filter { it.getType() == VolumeInfo.TYPE_PUBLIC }.associateBy { it.getId() }
        return partitions.mapNotNull { p ->
            volumes[idFor(p.device)]?.let { p.name to VolumeLink(it.getId(), it.getState() in mountedStates, it.getPath()?.path) }
        }.toMap()
    }

    private fun idFor(device: String): String = "public:" + device.replace(':', ',')

    /** Blocks until vold is done. */
    fun mount(id: String): Boolean = call("mount", id) { manager.mount(it) }

    fun unmount(id: String): Boolean = call("unmount", id) { manager.unmount(it) }

    private fun call(what: String, id: String, action: (String) -> Unit): Boolean = try {
        action(id)
        true
    } catch (error: RuntimeException) {
        Log.w(TAG, "Cannot $what $id", error)
        false
    }

    fun watch(onChange: () -> Unit) {
        manager.registerStorageVolumeCallback(context.mainExecutor, object : StorageManager.StorageVolumeCallback() {
            override fun onStateChanged(volume: StorageVolume) = onChange()
        })
    }
}
