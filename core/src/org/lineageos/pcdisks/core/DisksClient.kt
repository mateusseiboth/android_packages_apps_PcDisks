package org.lineageos.pcdisks.core

import java.io.IOException

/** Why something could not be done: pc-disksd's ERR codes, and the app's own. */
enum class DiskError(val wire: String) {
    UNREACHABLE("unreachable"),
    BAD_REQUEST("bad_request"),
    NOT_FOUND("not_found"),
    PROTECTED("protected"),
    MOUNTED("mounted"),
    BUSY("busy"),
    UNSUPPORTED_FS("unsupported_fs"),
    MOUNT_FAILED("mount_failed"),
    UNMOUNT_FAILED("unmount_failed"),
    NOT_OURS("not_ours"),
    NOT_MOUNTED("not_mounted"),
    FORMAT_FAILED("format_failed"),
    LABEL_FAILED("label_failed"),
    LABEL_TOO_LONG("label_too_long"),
    LABEL_INVALID("label_invalid"),
    TABLE_FAILED("table_failed"),
    NO_TABLE("no_table"),
    NO_SPACE("no_space"),
    KERNEL_BUSY("kernel_busy"),
    NODE_MISSING("node_missing"),
    READ_ONLY_ENTRY("read_only_entry"),
    IO_ERROR("io_error"),
    NOT_AVAILABLE("not_available"),
    UNKNOWN("");

    companion object {
        private val BY_WIRE = entries.associateBy { it.wire }

        fun fromWire(value: String?): DiskError = BY_WIRE[value] ?: UNKNOWN
    }
}

sealed interface DaemonResult<out T> {
    data class Ok<T>(val value: T) : DaemonResult<T>

    /** [detail]: the last output of the tool that failed, for the log. */
    data class Failed(val error: DiskError, val detail: String = "") : DaemonResult<Nothing>
}

/** One connection to pc-disksd. Implementations block; call them off the main thread. */
interface Transport {
    fun send(line: String)

    /** The next line without its newline, or null when the daemon hung up. */
    fun readLine(): String?
}

class DisksClient(private val transport: Transport) {
    fun list(): DaemonResult<DiskSnapshot> = request("LIST") { lines ->
        DiskSnapshot(
            disks = lines.filter { it.word == "DISK" }.map { it.toDisk() },
            partitions = lines.filter { it.word == "PART" }.map { it.toPartition() },
            free = lines.filter { it.word == "FREE" }.map { FreeSpace(it["disk"].orEmpty(), it.long("start"), it.long("size")) },
        )
    }

    /** The mount point. */
    fun mount(partition: String, readOnly: Boolean = false): DaemonResult<String> =
        request("MOUNT", "part" to partition, "read_only" to if (readOnly) 1 else 0) { lines -> lines.okField("path") }

    fun unmount(partition: String): DaemonResult<Unit> = request("UNMOUNT", "part" to partition) { }

    fun unmountPath(path: String): DaemonResult<Unit> = request("UNMOUNT", "path" to path) { }

    fun format(partition: String, kind: FormatKind, label: String, onStep: (JobStep) -> Unit): DaemonResult<Unit> =
        request("FORMAT", "part" to partition, "fs" to kind.wire, "label" to label, onLine = onStep.forSteps()) { }

    fun setLabel(partition: String, label: String): DaemonResult<Unit> = request("LABEL", "part" to partition, "label" to label) { }

    fun createTable(disk: String, kind: TableKind): DaemonResult<Unit> = request("NEW_TABLE", "disk" to disk, "type" to kind.wire) { }

    /** The new partition's name. */
    fun createPartition(
        disk: String, start: Long, size: Long, kind: FormatKind, label: String, onStep: (JobStep) -> Unit,
    ): DaemonResult<String> = request(
        "CREATE", "disk" to disk, "start" to start, "size" to size, "fs" to kind.wire, "label" to label,
        onLine = onStep.forSteps(),
    ) { lines -> lines.okField("part") }

    fun deletePartition(partition: String): DaemonResult<Unit> = request("DELETE", "part" to partition) { }

    fun health(disk: String): DaemonResult<DiskHealth> = request("HEALTH", "disk" to disk) { lines ->
        lines.first { it.word == "HEALTH" }.toHealth(lines.filter { it.word == "ATTR" }.map { it.toAttribute() })
    }

    private fun <T> request(
        word: String,
        vararg fields: Pair<String, Any>,
        onLine: (Message) -> Unit = {},
        build: (List<Message>) -> T,
    ): DaemonResult<T> = try {
        transport.send(LineCodec.format(word, *fields))
        readReply(onLine, build)
    } catch (e: IOException) {
        DaemonResult.Failed(DiskError.UNREACHABLE)
    }

    /** build gets the data lines and then the OK line, which carries fields for some commands. */
    private fun <T> readReply(onLine: (Message) -> Unit, build: (List<Message>) -> T): DaemonResult<T> {
        val lines = mutableListOf<Message>()
        while (true) {
            val m = transport.readLine()?.let(LineCodec::parse) ?: return DaemonResult.Failed(DiskError.UNREACHABLE)
            if (m.word == "OK") return DaemonResult.Ok(build(lines + m))
            if (m.word == "ERR") return DaemonResult.Failed(DiskError.fromWire(m["code"]), m["detail"].orEmpty())
            onLine(m)
            lines += m
        }
    }
}

private fun ((JobStep) -> Unit).forSteps(): (Message) -> Unit = { m -> if (m.word == "STEP") this(JobStep.fromWire(m["step"])) }

private fun List<Message>.okField(key: String): String = last { it.word == "OK" }[key].orEmpty()

private fun Message.optionalLong(key: String): Long? = this[key]?.toLongOrNull()

private fun Message.toDisk() = Disk(
    name = this["name"].orEmpty(), model = this["model"].orEmpty(), vendor = this["vendor"].orEmpty(),
    serial = this["serial"].orEmpty(), bus = Bus.fromWire(this["transport"]), size = long("size"),
    blockSize = long("lbs").toInt(), isRotational = flag("rotational"), isRemovable = flag("removable"),
    isReadOnly = flag("read_only"), table = TableKind.fromWire(this["table"]), holdsInstall = flag("install"),
)

private fun Message.toPartition() = Partition(
    name = this["name"].orEmpty(), disk = this["disk"].orEmpty(), number = long("number").toInt(),
    device = this["dev"].orEmpty(), start = long("start"), size = long("size"), fs = this["fs"].orEmpty(),
    label = this["label"].orEmpty(), uuid = this["uuid"].orEmpty(), type = this["type"].orEmpty(),
    partName = this["part_name"].orEmpty(), mountPoint = this["mount"].orEmpty(), mountCount = long("mounts").toInt(),
    isOurs = flag("ours"), isVold = flag("vold"), isSystem = flag("system"), isInstall = flag("install"),
    isLogical = flag("logical"), isExtended = flag("extended"), isEsp = flag("esp"),
    used = optionalLong("used"), available = optionalLong("avail"),
)

private fun Message.toHealth(attributes: List<SmartAttribute>) = DiskHealth(
    kind = this["kind"].orEmpty(), status = HealthStatus.fromWire(this["status"]), model = this["model"].orEmpty(),
    serial = this["serial"].orEmpty(), firmware = this["firmware"].orEmpty(),
    temperature = this["temperature"]?.toIntOrNull(), powerOnHours = optionalLong("power_on_hours"),
    lifeUsed = optionalLong("life_used")?.toInt(), reallocated = optionalLong("reallocated"),
    pending = optionalLong("pending"), uncorrectable = optionalLong("uncorrectable"), crcErrors = optionalLong("crc_errors"),
    mediaErrors = optionalLong("media_errors"), errorEntries = optionalLong("error_entries"),
    unsafeShutdowns = optionalLong("unsafe_shutdowns"), powerCycles = optionalLong("power_cycles"),
    availableSpare = optionalLong("available_spare")?.toInt(), spareThreshold = optionalLong("spare_threshold")?.toInt(),
    bytesRead = optionalLong("bytes_read"), bytesWritten = optionalLong("bytes_written"), attributes = attributes,
)

private fun Message.toAttribute() = SmartAttribute(
    id = long("id").toInt(), value = long("value").toInt(), worst = long("worst").toInt(),
    threshold = long("threshold").toInt(), raw = long("raw"), isPrefail = flag("prefail"),
)
