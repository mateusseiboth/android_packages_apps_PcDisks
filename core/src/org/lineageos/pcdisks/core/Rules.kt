package org.lineageos.pcdisks.core

/** vold's volume for a partition (USB sticks and memory cards): Disks mounts those through vold. */
data class VolumeLink(val id: String, val isMounted: Boolean, val path: String?)

enum class PartitionAction {
    OPEN, MOUNT, UNMOUNT, FORMAT, LABEL, DELETE, EDIT, RESIZE, CHECK, REPAIR, OWN, OPTIONS,
    IMAGE_SAVE, IMAGE_RESTORE, BENCH, UNLOCK, LOCK, CHANGE_PASS,
}

enum class DiskAction { NEW_TABLE, CREATE, ERASE, IMAGE_SAVE, IMAGE_RESTORE, BENCH, SMART, POWER, EJECT, POWER_OFF, DETACH }

/** Why an action is not offered. */
enum class Blocker {
    PROTECTED, SYSTEM_MOUNT, NOT_MOUNTED, ALREADY_MOUNTED, UNSUPPORTED_FS, EXTENDED, LOGICAL, WHOLE_DISK, READ_ONLY,
    NO_TABLE, TABLE_FULL, INNER, RESIZE_UNSUPPORTED, NOT_POSIX, NO_UUID, VOLD_VOLUME, NOT_LUKS, LUKS2, LOCKED,
    UNLOCKED, NO_MEDIA, OPTICAL, NOT_AVAILABLE,
}

/** What Disks may do with a partition or a disk. The daemon checks the same again; this greys the UI out. */
object Rules {
    val MOUNTABLE = setOf("ext4", "f2fs", "btrfs", "ntfs", "exfat", "vfat")
    private val LABELABLE = setOf("ext4", "f2fs", "btrfs", "ntfs", "exfat", "vfat")
    val RESIZABLE = setOf("ext4", "btrfs", "f2fs")
    private val CHECKABLE = setOf("ext4", "f2fs", "exfat", "ntfs", "vfat")
    private val POSIX = setOf("ext4", "f2fs", "btrfs")
    private val ATA_BUSES = setOf(Bus.SATA, Bus.USB, Bus.SCSI)
    private val SMART_BUSES = ATA_BUSES + Bus.NVME
    private const val MBR_PRIMARIES = 4

    /** Mounted by Disks or by vold: Disks can take it down before changing it. */
    fun isOwnMount(p: Partition, volume: VolumeLink?): Boolean = p.isOurs || volume?.isMounted == true

    /** Mounted somewhere Disks does not manage. */
    private fun isForeignMount(p: Partition, volume: VolumeLink?): Boolean = p.isMounted && !isOwnMount(p, volume)

    private class Check(val blocker: Blocker, val applies: (Partition, Disk, VolumeLink?, DiskSnapshot) -> Boolean)

    private fun check(blocker: Blocker, applies: (Partition, Disk, VolumeLink?, DiskSnapshot) -> Boolean) = Check(blocker, applies)

    /** Anything that changes the partition: never the system's, never on a read-only disk or under a foreign mount. */
    private val CHANGE = listOf(
        check(Blocker.PROTECTED) { p, _, _, _ -> p.isProtected },
        check(Blocker.READ_ONLY) { _, d, _, _ -> d.isReadOnly },
        check(Blocker.SYSTEM_MOUNT) { p, _, v, _ -> isForeignMount(p, v) },
    )
    private val NOT_EXTENDED = check(Blocker.EXTENDED) { p, _, _, _ -> p.isExtended }
    private val TABLE_ENTRY = listOf(
        check(Blocker.WHOLE_DISK) { p, _, _, _ -> p.isWholeDisk },
        check(Blocker.INNER) { p, _, _, _ -> p.isInner },
        check(Blocker.LOGICAL) { p, _, _, _ -> p.isLogical },
    )
    private val LUKS_ONLY = listOf(
        check(Blocker.NOT_LUKS) { p, _, _, _ -> !p.isLuks },
        check(Blocker.LUKS2) { p, _, _, _ -> p.luksVersion != 1 },
    )

    private val CHECKS: Map<PartitionAction, List<Check>> = mapOf(
        PartitionAction.OPEN to listOf(
            NOT_EXTENDED,
            check(Blocker.SYSTEM_MOUNT) { p, _, v, _ -> isForeignMount(p, v) },
            check(Blocker.UNSUPPORTED_FS) { p, _, v, _ -> !p.isMounted && v == null && p.fs !in MOUNTABLE },
        ),
        PartitionAction.MOUNT to listOf(
            NOT_EXTENDED,
            check(Blocker.ALREADY_MOUNTED) { p, _, _, _ -> p.isMounted },
            check(Blocker.UNSUPPORTED_FS) { p, _, v, _ -> v == null && p.fs !in MOUNTABLE },
        ),
        PartitionAction.UNMOUNT to listOf(
            check(Blocker.PROTECTED) { p, _, _, _ -> p.isProtected },
            check(Blocker.NOT_MOUNTED) { p, _, _, _ -> !p.isMounted },
            check(Blocker.SYSTEM_MOUNT) { p, _, v, _ -> !isOwnMount(p, v) },
        ),
        PartitionAction.FORMAT to CHANGE + NOT_EXTENDED,
        PartitionAction.LABEL to CHANGE + check(Blocker.UNSUPPORTED_FS) { p, _, _, _ -> p.fs !in LABELABLE },
        PartitionAction.DELETE to CHANGE + TABLE_ENTRY.take(2) + listOf(
            check(Blocker.LOGICAL) { p, _, _, s -> p.isLogical || (p.isExtended && s.partitionsOf(p.disk).any { it.isLogical }) },
            check(Blocker.UNLOCKED) { p, _, _, _ -> p.isUnlocked },
        ),
        PartitionAction.EDIT to CHANGE + TABLE_ENTRY + NOT_EXTENDED,
        PartitionAction.RESIZE to CHANGE + TABLE_ENTRY + NOT_EXTENDED +
            check(Blocker.RESIZE_UNSUPPORTED) { p, _, _, _ -> p.fs !in RESIZABLE },
        PartitionAction.CHECK to listOf(
            check(Blocker.SYSTEM_MOUNT) { p, _, v, _ -> isForeignMount(p, v) },
            check(Blocker.UNSUPPORTED_FS) { p, _, _, _ -> p.fs !in CHECKABLE },
        ),
        PartitionAction.REPAIR to CHANGE + check(Blocker.UNSUPPORTED_FS) { p, _, _, _ -> p.fs !in CHECKABLE },
        PartitionAction.OWN to CHANGE + check(Blocker.NOT_POSIX) { p, _, _, _ -> p.fs !in POSIX },
        PartitionAction.OPTIONS to listOf(
            check(Blocker.PROTECTED) { p, _, _, _ -> p.isProtected },
            check(Blocker.VOLD_VOLUME) { _, _, v, _ -> v != null },
            check(Blocker.UNSUPPORTED_FS) { p, _, _, _ -> p.fs !in MOUNTABLE },
            check(Blocker.NO_UUID) { p, _, _, _ -> p.uuid.isBlank() },
        ),
        PartitionAction.IMAGE_SAVE to listOf(NOT_EXTENDED),
        PartitionAction.IMAGE_RESTORE to CHANGE + NOT_EXTENDED + check(Blocker.UNLOCKED) { p, _, _, _ -> p.isUnlocked },
        PartitionAction.BENCH to listOf(NOT_EXTENDED),
        PartitionAction.UNLOCK to LUKS_ONLY + check(Blocker.UNLOCKED) { p, _, _, _ -> p.isUnlocked },
        PartitionAction.LOCK to listOf(
            check(Blocker.NOT_LUKS) { p, _, _, _ -> !p.isLuks },
            check(Blocker.LOCKED) { p, _, _, _ -> !p.isUnlocked },
            check(Blocker.PROTECTED) { p, _, _, _ -> p.isProtected },
        ),
        PartitionAction.CHANGE_PASS to LUKS_ONLY + check(Blocker.PROTECTED) { p, _, _, _ -> p.isProtected },
    )

    fun check(action: PartitionAction, p: Partition, disk: Disk, volume: VolumeLink?, snapshot: DiskSnapshot): Blocker? =
        CHECKS.getValue(action).firstOrNull { it.applies(p, disk, volume, snapshot) }?.blocker

    private class DiskRule(val blocker: Blocker, val applies: (Disk, List<Partition>, Map<String, VolumeLink>) -> Boolean)

    private val NO_MEDIA = DiskRule(Blocker.NO_MEDIA) { disk, _, _ -> !disk.hasMedia }

    /** Erasing or restoring takes the whole disk: never the system's, nothing of it mounted elsewhere. */
    private val WHOLE_DISK_CHANGE = listOf(
        NO_MEDIA,
        DiskRule(Blocker.PROTECTED) { disk, _, _ -> disk.holdsInstall },
        DiskRule(Blocker.OPTICAL) { disk, _, _ -> disk.isOptical },
        DiskRule(Blocker.READ_ONLY) { disk, _, _ -> disk.isReadOnly },
        DiskRule(Blocker.SYSTEM_MOUNT) { _, parts, volumes -> parts.any { it.isProtected || isForeignMount(it, volumes[it.name]) } },
    )

    /** A new partition only takes free space, even on the system's disk. */
    private val DISK_RULES: Map<DiskAction, List<DiskRule>> = mapOf(
        DiskAction.NEW_TABLE to WHOLE_DISK_CHANGE,
        DiskAction.ERASE to WHOLE_DISK_CHANGE,
        DiskAction.IMAGE_RESTORE to WHOLE_DISK_CHANGE,
        DiskAction.CREATE to listOf(
            NO_MEDIA,
            DiskRule(Blocker.READ_ONLY) { disk, _, _ -> disk.isReadOnly },
            DiskRule(Blocker.NO_TABLE) { disk, _, _ -> disk.table == TableKind.NONE },
            DiskRule(Blocker.TABLE_FULL) { disk, parts, _ -> disk.table == TableKind.MBR && parts.count { !it.isLogical && !it.isInner } >= MBR_PRIMARIES },
        ),
        DiskAction.IMAGE_SAVE to listOf(NO_MEDIA),
        DiskAction.BENCH to listOf(NO_MEDIA),
        DiskAction.SMART to listOf(NO_MEDIA, DiskRule(Blocker.NOT_AVAILABLE) { disk, _, _ -> disk.bus !in SMART_BUSES || disk.isOptical }),
        DiskAction.POWER to listOf(DiskRule(Blocker.NOT_AVAILABLE) { disk, _, _ -> disk.bus !in ATA_BUSES || disk.isOptical }),
        DiskAction.EJECT to listOf(DiskRule(Blocker.NOT_AVAILABLE) { disk, _, _ -> !disk.isOptical }),
        DiskAction.POWER_OFF to listOf(
            DiskRule(Blocker.NOT_AVAILABLE) { disk, _, _ -> !disk.canPowerOff },
            DiskRule(Blocker.SYSTEM_MOUNT) { _, parts, volumes -> parts.any { isForeignMount(it, volumes[it.name]) } },
        ),
        DiskAction.DETACH to listOf(
            DiskRule(Blocker.NOT_AVAILABLE) { disk, _, _ -> !disk.isLoop },
            DiskRule(Blocker.SYSTEM_MOUNT) { _, parts, volumes -> parts.any { isForeignMount(it, volumes[it.name]) } },
        ),
    )

    /** volumes: vold's volume of each partition by name. */
    fun checkDisk(action: DiskAction, disk: Disk, snapshot: DiskSnapshot, volumes: Map<String, VolumeLink>): Blocker? {
        val parts = snapshot.partitionsOf(disk.name)
        return DISK_RULES.getValue(action).firstOrNull { it.applies(disk, parts, volumes) }?.blocker
    }
}

/** GPT attribute bits and the names Disks shows for them. */
enum class PartFlag(val bit: Int) { REQUIRED(0), LEGACY_BOOT(2), READ_ONLY(60), HIDDEN(62), NO_AUTOMOUNT(63) }

object PartFlags {
    fun has(attrs: Long, flag: PartFlag): Boolean = attrs ushr flag.bit and 1L == 1L

    fun with(attrs: Long, flag: PartFlag, on: Boolean): Long {
        val mask = 1L shl flag.bit
        return attrs and mask.inv() or (mask.takeIf { on } ?: 0L)
    }
}

/** Standby timer choices (seconds, 0 = never) and APM levels the power dialog offers. */
object PowerChoices {
    val STANDBY = listOf(0, 60, 120, 300, 600, 900, 1200, 1800, 3600, 7200)
    val APM = listOf(255, 254, 192, 128, 64, 1)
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
