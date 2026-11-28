package org.lineageos.pcdisks.core

/** How a disk is attached; the sidebar picks its icon by it. */
enum class Bus(val wire: String) {
    NVME("nvme"), SATA("sata"), USB("usb"), MMC("mmc"), VIRTIO("virtio"), SCSI("scsi"), OTHER("other");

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
)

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
) {
    val isMounted: Boolean get() = mountCount > 0
    val isProtected: Boolean get() = isInstall || isSystem
    val isWholeDisk: Boolean get() = number == 0
}

data class FreeSpace(val disk: String, val start: Long, val size: Long)

/** Everything pc-disksd lists, in its order (disks by name, partitions by number). */
data class DiskSnapshot(val disks: List<Disk>, val partitions: List<Partition>, val free: List<FreeSpace>) {
    fun partitionsOf(disk: String): List<Partition> = partitions.filter { it.disk == disk }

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
) {
    val isNvme: Boolean get() = kind == "nvme"
}

/** The file systems Disks formats, with the wire names pc-disksd uses. */
enum class FormatKind(val wire: String) {
    EXT4("ext4"), EXFAT("exfat"), NTFS("ntfs"), FAT32("vfat");

    companion object {
        private val BY_WIRE = entries.associateBy { it.wire }

        fun fromWire(value: String?): FormatKind? = BY_WIRE[value]
    }
}

/** What a long operation is doing (pc-disksd's STEP lines). */
enum class JobStep(val wire: String) {
    TABLE("table"), WIPE("wipe"), FORMAT("format"), TYPE("type"), WORKING("");

    companion object {
        private val BY_WIRE = entries.associateBy { it.wire }

        fun fromWire(value: String?): JobStep = BY_WIRE[value] ?: WORKING
    }
}
