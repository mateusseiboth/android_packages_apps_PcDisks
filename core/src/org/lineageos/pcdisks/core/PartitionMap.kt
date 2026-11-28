package org.lineageos.pcdisks.core

import java.util.Locale

/** A piece of a disk in the partition map: a partition or free space. */
sealed interface Segment {
    val key: String
    val start: Long
    val size: Long

    data class Part(val partition: Partition) : Segment {
        override val key: String get() = "part:${partition.name}"
        override val start: Long get() = partition.start
        override val size: Long get() = partition.size
    }

    data class Free(val space: FreeSpace) : Segment {
        override val key: String get() = "free:${space.disk}:${space.start}"
        override val start: Long get() = space.start
        override val size: Long get() = space.size
    }
}

/** A segment and its share of the bar's width. */
data class MapCell(val segment: Segment, val weight: Float)

object PartitionMap {
    /** Small partitions (an ESP next to a 2 TB one) still get a width that can be clicked. */
    private const val MIN_SHARE = 0.04f

    /** The disk's own band: its partitions (an extended one as a whole) and free gaps, in disk order. */
    fun segmentsOf(disk: Disk, snapshot: DiskSnapshot): List<Segment> {
        val parts = snapshot.partitionsOf(disk.name).filter { !it.isLogical && !it.isInner }.map { Segment.Part(it) }
        val free = snapshot.freeOf(disk.name).filterNot { it.isInExtended }.map { Segment.Free(it) }
        return (parts + free).sortedBy { it.start }
    }

    /**
     * The band under a segment: the logical partitions of an extended one with the free space between them,
     * the volumes inside a LUKS one.
     */
    fun childrenOf(segment: Segment, snapshot: DiskSnapshot): List<Segment> {
        val p = (segment as? Segment.Part)?.partition ?: return emptyList()
        val parts = snapshot.childrenOf(p).map { Segment.Part(it) }
        val free = if (p.isExtended) snapshot.freeOf(p.disk).filter { it.isInExtended && it.start in p.start until p.start + p.size }.map { Segment.Free(it) } else emptyList()
        return (parts + free).sortedBy { it.start }
    }

    /** Every segment in reading order: each one, then the band under it (keyboard order). */
    fun flatten(disk: Disk, snapshot: DiskSnapshot): List<Segment> {
        fun expand(segment: Segment): List<Segment> = listOf(segment) + childrenOf(segment, snapshot).flatMap(::expand)
        return segmentsOf(disk, snapshot).flatMap(::expand)
    }

    fun build(disk: Disk, snapshot: DiskSnapshot): List<MapCell> = weigh(segmentsOf(disk, snapshot), disk.size)

    /** Shares of a band within [total] bytes. */
    fun weigh(segments: List<Segment>, total: Long): List<MapCell> {
        if (segments.isEmpty() || total <= 0) return emptyList()
        val shares = segments.map { maxOf(it.size.toFloat() / total, MIN_SHARE) }
        val sum = shares.sum()
        return segments.zip(shares) { segment, share -> MapCell(segment, share / sum) }
    }
}

/** Sizes in decimal units with one digit ("1.2 GB"), as Files shows them. */
object Sizes {
    private val UNITS = listOf("kB", "MB", "GB", "TB", "PB")
    private const val STEP = 1000.0
    private const val ROUNDS_UP = 999.95
    const val MIB = 1024L * 1024L

    /** Null below a kilobyte: the app says "N bytes" in the user's language. */
    fun format(bytes: Long, locale: Locale): String? {
        if (bytes < STEP) return null
        var value = bytes / STEP
        var unit = 0
        while (value >= ROUNDS_UP && unit < UNITS.lastIndex) {
            value /= STEP
            unit++
        }
        return String.format(locale, "%.1f %s", value, UNITS[unit])
    }

    /** A size typed in MB or GB ("12,5" or "12.5"); null when it is not a number above zero. */
    fun parse(text: String, unitBytes: Long): Long? {
        val value = text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it > 0 } ?: return null
        return (value * unitBytes).toLong()
    }

    /** What a new partition in [free] of [wanted] bytes really gets: whole MiB, and the whole gap when it is
     * within a MiB of it. */
    fun fitPartition(wanted: Long, free: FreeSpace): Long {
        val size = minOf(wanted, free.size) / MIB * MIB
        return if (free.size - size < MIB) free.size else size
    }
}

/** Names of the partition types of GPT and MBR. */
enum class PartType { LINUX_LUKS, ESP, MS_DATA, MS_RESERVED, WINDOWS_RECOVERY, LINUX_FS, LINUX_SWAP, LINUX_ROOT, LINUX_HOME, LINUX_LVM, LINUX_RAID, BIOS_BOOT, APPLE, CHROMEOS, EXTENDED, FAT, NTFS_EXFAT, OTHER }

object PartTypes {
    private val GPT: Map<String, PartType> = mapOf(
        "C12A7328-F81F-11D2-BA4B-00A0C93EC93B" to PartType.ESP,
        "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7" to PartType.MS_DATA,
        "E3C9E316-0B5C-4DB8-817D-F92DF00215AE" to PartType.MS_RESERVED,
        "DE94BBA4-06D1-4D40-A16A-BFD50179D6AC" to PartType.WINDOWS_RECOVERY,
        "0FC63DAF-8483-4772-8E79-3D69D8477DE4" to PartType.LINUX_FS,
        "0657FD6D-A4AB-43C4-84E5-0933C84B4F4F" to PartType.LINUX_SWAP,
        "4F68BCE3-E8CD-4DB1-96E7-FBCAF984B709" to PartType.LINUX_ROOT,
        "933AC7E1-2EB4-4F13-B844-0E14E2AEF915" to PartType.LINUX_HOME,
        "E6D6D379-F507-44C2-A23C-238F2A3DF928" to PartType.LINUX_LVM,
        "A19D880F-05FC-4D3B-A006-743F0F84911E" to PartType.LINUX_RAID,
        "21686148-6449-6E6F-744E-656564454649" to PartType.BIOS_BOOT,
        "CA7D7CCB-63ED-4C53-861C-1742536059CC" to PartType.LINUX_LUKS,
        "7C3457EF-0000-11AA-AA11-00306543ECAC" to PartType.APPLE,
        "48465300-0000-11AA-AA11-00306543ECAC" to PartType.APPLE,
        "FE3A2A5D-4F32-41A7-B725-ACCC3285A309" to PartType.CHROMEOS,
        "3CB8E202-3B7E-47DD-8A3C-7FF2A13CFCEC" to PartType.CHROMEOS,
    )

    private val MBR: Map<String, PartType> = mapOf(
        "0x05" to PartType.EXTENDED, "0x0f" to PartType.EXTENDED, "0x85" to PartType.EXTENDED,
        "0x01" to PartType.FAT, "0x04" to PartType.FAT, "0x06" to PartType.FAT, "0x0b" to PartType.FAT,
        "0x0c" to PartType.FAT, "0x0e" to PartType.FAT,
        "0x07" to PartType.NTFS_EXFAT, "0x27" to PartType.WINDOWS_RECOVERY,
        "0x83" to PartType.LINUX_FS, "0x82" to PartType.LINUX_SWAP, "0x8e" to PartType.LINUX_LVM,
        "0xfd" to PartType.LINUX_RAID, "0xef" to PartType.ESP, "0xaf" to PartType.APPLE,
    )

    fun find(type: String): PartType? = GPT[type.uppercase(Locale.ROOT)] ?: MBR[type.lowercase(Locale.ROOT)]

    /** The types the edit dialog offers, one value per name. */
    val gptChoices: List<Pair<String, PartType>> = GPT.entries.distinctBy { it.value }.map { it.key to it.value }
    val mbrChoices: List<Pair<String, PartType>> = listOf("0x83", "0x82", "0x8e", "0xfd", "0x07", "0x0c", "0x27", "0xef")
        .map { it to MBR.getValue(it) }
}
