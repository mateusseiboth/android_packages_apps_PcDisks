package org.lineageos.pcdisks.core

/** How a disk is attached; the sidebar picks its icon by it. */
enum class Bus(val wire: String) {
    NVME("nvme"), SATA("sata"), USB("usb"), MMC("mmc"), VIRTIO("virtio"), SCSI("scsi"), OPTICAL("optical"), LOOP("loop"),
    OTHER("other");

    companion object {
        private val BY_WIRE = entries.associateBy { it.wire }

        fun fromWire(value: String?): Bus = BY_WIRE[value] ?: OTHER
    }
}

enum class TableKind(val wire: String) {
    GPT("gpt"), MBR("mbr"), NONE("none");

    companion object {
        private val BY_WIRE = entries.associateBy { it.wire }

        fun fromWire(value: String?): TableKind = BY_WIRE[value] ?: NONE
    }
}

data class Disk(
    val name: String,
    val model: String,
    val vendor: String,
    val serial: String,
    val bus: Bus,
    val size: Long,
    val blockSize: Int,
    val isRotational: Boolean,
    val isRemovable: Boolean,
    val isReadOnly: Boolean,
    val table: TableKind,
    /** Holds the partition the running system starts from. */
    val holdsInstall: Boolean,
    val isOptical: Boolean = false,
    /** A disk image Disks attached; [image] is its file's name. */
    val isLoop: Boolean = false,
    val hasMedia: Boolean = true,
    val image: String = "",
) {
    val canPowerOff: Boolean get() = bus == Bus.USB && !holdsInstall
}

data class Partition(
    val name: String,
    val disk: String,
    val number: Int,
    /** major:minor, which also names vold's volume (public:major,minor). */
    val device: String,
    val start: Long,
    val size: Long,
    val fs: String,
    val label: String,
    val uuid: String,
    /** GPT type GUID or MBR type (0xNN). */
    val type: String,
    val partName: String,
    val mountPoint: String,
    val mountCount: Int,
    val isOurs: Boolean,
    val isVold: Boolean,
    val isSystem: Boolean,
    val isInstall: Boolean,
    val isLogical: Boolean,
    val isExtended: Boolean,
    val isEsp: Boolean,
    val used: Long?,
    val available: Long?,
    /** A volume inside another one (an open LUKS volume, an LVM volume): the partition it lives in. */
    val parent: String = "",
    val mapping: String = "",
    val luksVersion: Int = 0,
    val isUnlocked: Boolean = false,
    /** GPT attribute bits. */
    val attrs: Long = 0,
    /** MBR active flag. */
    val isBoot: Boolean = false,
    val options: MountOptions? = null,
) {
    val isMounted: Boolean get() = mountCount > 0
    val isProtected: Boolean get() = isInstall || isSystem
    val isWholeDisk: Boolean get() = number == 0
    val isInner: Boolean get() = parent.isNotEmpty()
    val isLuks: Boolean get() = fs == "luks"
}

/** Kept by pc-disksd across starts, by file system UUID. */
data class MountOptions(val automount: Boolean, val readOnly: Boolean, val name: String)

/** Free space; [isInExtended] when it lies inside an MBR extended partition, where none is created. */
data class FreeSpace(val disk: String, val start: Long, val size: Long, val isInExtended: Boolean = false)

/** Everything pc-disksd lists, in its order (disks by name, partitions by number). */
data class DiskSnapshot(
    val disks: List<Disk>,
    val partitions: List<Partition>,
    val free: List<FreeSpace>,
    /** The file systems this system can format (by the tools it has). */
    val formats: Set<String> = emptySet(),
) {
    fun partitionsOf(disk: String): List<Partition> = partitions.filter { it.disk == disk }

    /** Volumes stacked on a partition: logical ones inside an extended, open LUKS or LVM volumes. */
    fun childrenOf(p: Partition): List<Partition> = partitions.filter { c ->
        c.disk == p.disk && (c.parent == p.name || (p.isExtended && c.isLogical))
    }

    fun freeOf(disk: String): List<FreeSpace> = free.filter { it.disk == disk }

    fun disk(name: String?): Disk? = disks.firstOrNull { it.name == name }

    fun partition(name: String?): Partition? = partitions.firstOrNull { it.name == name }

    companion object {
        val EMPTY = DiskSnapshot(emptyList(), emptyList(), emptyList())
    }
}

enum class HealthStatus(val wire: String) {
    GOOD("good"), WARNING("warning"), FAILING("failing"), UNKNOWN("unknown");

    companion object {
        private val BY_WIRE = entries.associateBy { it.wire }

        fun fromWire(value: String?): HealthStatus = BY_WIRE[value] ?: UNKNOWN
    }
}

data class SmartAttribute(val id: Int, val value: Int, val worst: Int, val threshold: Int, val raw: Long, val isPrefail: Boolean) {
    val isFailing: Boolean get() = threshold > 0 && value <= threshold
}

/** SMART (ATA) or the NVMe health log. Null fields were not reported by the disk. */
data class DiskHealth(
    val kind: String,
    val status: HealthStatus,
    val model: String,
    val serial: String,
    val firmware: String,
    val temperature: Int?,
    val powerOnHours: Long?,
    val lifeUsed: Int?,
    val reallocated: Long?,
    val pending: Long?,
    val uncorrectable: Long?,
    val crcErrors: Long?,
    val mediaErrors: Long?,
    val errorEntries: Long?,
    val unsafeShutdowns: Long?,
    val powerCycles: Long?,
    val availableSpare: Int?,
    val spareThreshold: Int?,
    val bytesRead: Long?,
    val bytesWritten: Long?,
    val attributes: List<SmartAttribute>,
    val isTestRunning: Boolean = false,
    /** Percent of the running self-test still to go. */
    val testRemaining: Int = 0,
    val tests: List<SelfTest> = emptyList(),
) {
    val isNvme: Boolean get() = kind == "nvme"
}

/** One run of the disk's self-test, newest first. */
data class SelfTest(val kind: String, val result: String, val hours: Long?)

/** The file systems Disks formats, with the wire names pc-disksd uses. LUKS is LUKS1 with ext4 inside. */
enum class FormatKind(val wire: String) {
    EXT4("ext4"), EXFAT("exfat"), NTFS("ntfs"), FAT32("vfat"), F2FS("f2fs"), BTRFS("btrfs"), LUKS("luks");

    companion object {
        private val BY_WIRE = entries.associateBy { it.wire }

        fun fromWire(value: String?): FormatKind? = BY_WIRE[value]
    }
}

/** What a long operation is doing (pc-disksd's STEP lines). */
enum class JobStep(val wire: String) {
    TABLE("table"), WIPE("wipe"), FORMAT("format"), TYPE("type"), ENCRYPT("encrypt"), FILESYSTEM("filesystem"), WORKING("");

    companion object {
        private val BY_WIRE = entries.associateBy { it.wire }

        fun fromWire(value: String?): JobStep = BY_WIRE[value] ?: WORKING
    }
}

/** How far a long job is (images, erasing with zeros). */
data class JobProgress(val done: Long, val total: Long) {
    val fraction: Float get() = (done.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f)
}

data class ResizeLimits(val min: Long, val max: Long)

enum class CheckResult(val wire: String) {
    CLEAN("clean"), FIXED("fixed"), ERRORS("errors"), ERRORS_LEFT("errors_left"), FAILED("failed");

    companion object {
        private val BY_WIRE = entries.associateBy { it.wire }

        fun fromWire(value: String?): CheckResult = BY_WIRE[value] ?: FAILED
    }
}

/** What a disk offers for power, and what Disks saved for it (-1: not set). */
data class PowerInfo(val hasStandby: Boolean, val hasApm: Boolean, val apmLevel: Int, val standby: Int, val apm: Int)

data class BenchSample(val kind: String, val offset: Long, val value: Double)

data class BenchResult(val readRate: Double, val writeRate: Double, val accessMs: Double)

/** How a whole disk is erased. */
enum class EraseMode(val wire: String) { QUICK("quick"), ZEROS("zeros") }
