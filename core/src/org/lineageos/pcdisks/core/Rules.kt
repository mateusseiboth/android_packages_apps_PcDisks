package org.lineageos.pcdisks.core

/** vold's volume for a partition (USB sticks and memory cards): Disks mounts those through vold. */
data class VolumeLink(val id: String, val isMounted: Boolean, val path: String?)

enum class PartitionAction { OPEN, MOUNT, UNMOUNT, FORMAT, LABEL, DELETE }

enum class DiskAction { NEW_TABLE, CREATE }

/** Why an action is not offered. */
enum class Blocker { PROTECTED, SYSTEM_MOUNT, NOT_MOUNTED, ALREADY_MOUNTED, UNSUPPORTED_FS, EXTENDED, LOGICAL, WHOLE_DISK, READ_ONLY, NO_TABLE, TABLE_FULL }

/** What Disks may do with a partition or a disk. The daemon checks the same again; this greys the UI out. */
object Rules {
    val MOUNTABLE = setOf("ext4", "f2fs", "btrfs", "ntfs", "exfat", "vfat")
    private val LABELABLE = setOf("ext4", "f2fs", "btrfs", "ntfs", "exfat", "vfat")
    private const val MBR_PRIMARIES = 4

    /** Mounted by Disks or by vold: Disks can take it down before changing it. */
    fun isOwnMount(p: Partition, volume: VolumeLink?): Boolean = p.isOurs || volume?.isMounted == true

    /** Mounted somewhere Disks does not manage. */
    private fun isForeignMount(p: Partition, volume: VolumeLink?): Boolean = p.isMounted && !isOwnMount(p, volume)

    private fun changeBlocker(p: Partition, disk: Disk, volume: VolumeLink?): Blocker? = listOf(
        p.isProtected to Blocker.PROTECTED,
        disk.isReadOnly to Blocker.READ_ONLY,
        isForeignMount(p, volume) to Blocker.SYSTEM_MOUNT,
    ).firstOrNull { it.first }?.second

    private val CHECKS: Map<PartitionAction, (Partition, Disk, VolumeLink?, DiskSnapshot) -> Blocker?> = mapOf(
        PartitionAction.OPEN to { p, _, volume, _ ->
            listOf(
                p.isExtended to Blocker.EXTENDED,
                (p.isMounted && !isOwnMount(p, volume)) to Blocker.SYSTEM_MOUNT,
                (!p.isMounted && volume == null && p.fs !in MOUNTABLE) to Blocker.UNSUPPORTED_FS,
            ).firstOrNull { it.first }?.second
        },
        PartitionAction.MOUNT to { p, _, volume, _ ->
            listOf(
                p.isExtended to Blocker.EXTENDED,
                p.isMounted to Blocker.ALREADY_MOUNTED,
                (volume == null && p.fs !in MOUNTABLE) to Blocker.UNSUPPORTED_FS,
            ).firstOrNull { it.first }?.second
        },
        PartitionAction.UNMOUNT to { p, _, volume, _ ->
            listOf(
                p.isProtected to Blocker.PROTECTED,
                !p.isMounted to Blocker.NOT_MOUNTED,
                !isOwnMount(p, volume) to Blocker.SYSTEM_MOUNT,
            ).firstOrNull { it.first }?.second
        },
        PartitionAction.FORMAT to { p, disk, volume, _ ->
            changeBlocker(p, disk, volume) ?: Blocker.EXTENDED.takeIf { p.isExtended }
        },
        PartitionAction.LABEL to { p, disk, volume, _ ->
            changeBlocker(p, disk, volume) ?: Blocker.UNSUPPORTED_FS.takeIf { p.fs !in LABELABLE }
        },
        PartitionAction.DELETE to { p, disk, volume, snapshot ->
            changeBlocker(p, disk, volume) ?: listOf(
                p.isWholeDisk to Blocker.WHOLE_DISK,
                p.isLogical to Blocker.LOGICAL,
                (p.isExtended && snapshot.partitionsOf(p.disk).any { it.isLogical }) to Blocker.LOGICAL,
            ).firstOrNull { it.first }?.second
        },
    )

    fun check(action: PartitionAction, p: Partition, disk: Disk, volume: VolumeLink?, snapshot: DiskSnapshot): Blocker? =
        CHECKS.getValue(action)(p, disk, volume, snapshot)

    private class DiskRule(val blocker: Blocker, val applies: (Disk, List<Partition>, Map<String, VolumeLink>) -> Boolean)

    /** A new table erases the whole disk; a new partition only takes free space, even on the system's disk. */
    private val DISK_RULES: Map<DiskAction, List<DiskRule>> = mapOf(
        DiskAction.NEW_TABLE to listOf(
            DiskRule(Blocker.PROTECTED) { disk, _, _ -> disk.holdsInstall },
            DiskRule(Blocker.READ_ONLY) { disk, _, _ -> disk.isReadOnly },
            DiskRule(Blocker.SYSTEM_MOUNT) { _, parts, volumes -> parts.any { it.isProtected || isForeignMount(it, volumes[it.name]) } },
        ),
        DiskAction.CREATE to listOf(
            DiskRule(Blocker.READ_ONLY) { disk, _, _ -> disk.isReadOnly },
            DiskRule(Blocker.NO_TABLE) { disk, _, _ -> disk.table == TableKind.NONE },
            DiskRule(Blocker.TABLE_FULL) { disk, parts, _ -> disk.table == TableKind.MBR && parts.count { !it.isLogical } >= MBR_PRIMARIES },
        ),
    )

    /** volumes: vold's volume of each partition by name. */
    fun checkDisk(action: DiskAction, disk: Disk, snapshot: DiskSnapshot, volumes: Map<String, VolumeLink>): Blocker? {
        val parts = snapshot.partitionsOf(disk.name)
        return DISK_RULES.getValue(action).firstOrNull { it.applies(disk, parts, volumes) }?.blocker
    }
}

/** What each file system accepts as a label (pc-disksd checks the same). */
object LabelRules {
    private const val FAT_FORBIDDEN = "\"*+,./:;<=>?[\\]|"

    private class Rule(val max: Int, val countsBytes: Boolean, val isFat: Boolean = false)

    private val RULES: Map<String, Rule> = mapOf(
        "ext4" to Rule(16, countsBytes = true),
        "btrfs" to Rule(255, countsBytes = true),
        "f2fs" to Rule(255, countsBytes = false),
        "exfat" to Rule(11, countsBytes = false),
        "ntfs" to Rule(128, countsBytes = false),
        "vfat" to Rule(11, countsBytes = true, isFat = true),
    )

    fun maxLength(fs: String): Int = RULES[fs]?.max ?: 0

    /** Null when the label fits fs. */
    fun check(fs: String, label: String): DiskError? {
        val rule = RULES[fs] ?: return DiskError.UNSUPPORTED_FS
        val length = if (rule.countsBytes) label.toByteArray(Charsets.UTF_8).size else label.codePointCount(0, label.length)
        if (length > rule.max) return DiskError.LABEL_TOO_LONG
        val hasControl = label.any { it < ' ' || it == '\u007f' }
        val isBadFat = rule.isFat && (label.any { it.code > 0x7e || it in FAT_FORBIDDEN } || label.startsWith(" "))
        return DiskError.LABEL_INVALID.takeIf { hasControl || isBadFat }
    }
}

/** Extra lines a confirmation adds about what else depends on the partition or the disk. */
enum class Warning { ESP, SYSTEM_DISK, MOUNTED }

object Warnings {
    fun forPartition(p: Partition, disk: Disk): List<Warning> = listOfNotNull(
        Warning.ESP.takeIf { p.isEsp },
        Warning.SYSTEM_DISK.takeIf { disk.holdsInstall },
        Warning.MOUNTED.takeIf { p.isMounted },
    )

    fun forDisk(disk: Disk, snapshot: DiskSnapshot): List<Warning> = listOfNotNull(
        Warning.ESP.takeIf { snapshot.partitionsOf(disk.name).any { it.isEsp } },
        Warning.MOUNTED.takeIf { snapshot.partitionsOf(disk.name).any { it.isMounted } },
    )
}
