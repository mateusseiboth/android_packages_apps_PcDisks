package org.lineageos.pcdisks.core

import java.io.FileDescriptor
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
    CANCELLED("cancelled"),
    RESIZE_UNSUPPORTED("resize_unsupported"),
    RESIZE_FAILED("resize_failed"),
    BAD_SIZE("bad_size"),
    CHECK_FAILED("check_failed"),
    NO_UUID("no_uuid"),
    IMAGE_TOO_BIG("image_too_big"),
    READ_FAILED("read_failed"),
    WRITE_FAILED("write_failed"),
    TOO_SMALL("too_small"),
    POWER_FAILED("power_failed"),
    EJECT_FAILED("eject_failed"),
    POWER_OFF_FAILED("power_off_failed"),
    WRONG_PASSPHRASE("wrong_passphrase"),
    NOT_LUKS("not_luks"),
    LUKS2_UNSUPPORTED("luks2_unsupported"),
    LUKS_CIPHER_UNSUPPORTED("luks_cipher_unsupported"),
    UNLOCK_FAILED("unlock_failed"),
    NO_FREE_SLOT("no_free_slot"),
    ATTACH_FAILED("attach_failed"),
    FILE_UNREADABLE("file_unreadable"),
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

    /** Sends line with file's descriptor attached to the same write (SCM_RIGHTS), for images. */
    fun sendWithFile(line: String, file: FileDescriptor): Unit = throw IOException("this transport cannot pass files")

    /** The next line without its newline, or null when the daemon hung up. */
    fun readLine(): String?
}

class DisksClient(private val transport: Transport) {
    fun list(): DaemonResult<DiskSnapshot> = request("LIST") { lines ->
        DiskSnapshot(
            disks = lines.filter { it.word == "DISK" }.map { it.toDisk() },
            partitions = lines.filter { it.word == "PART" }.map { it.toPartition() },
            free = lines.filter { it.word == "FREE" }.map { FreeSpace(it["disk"].orEmpty(), it.long("start"), it.long("size"), it.long("extended") == 1L) },
            formats = lines.last { it.word == "OK" }["formats"].orEmpty().split(',').filter { it.isNotEmpty() }.toSet(),
        )
    }

    /** The mount point. */
    fun mount(partition: String, readOnly: Boolean = false): DaemonResult<String> =
        request("MOUNT", "part" to partition, "read_only" to if (readOnly) 1 else 0) { lines -> lines.okField("path") }

    fun unmount(partition: String): DaemonResult<Unit> = request("UNMOUNT", "part" to partition) { }

    fun unmountPath(path: String): DaemonResult<Unit> = request("UNMOUNT", "path" to path) { }

    /** passphrase: for [FormatKind.LUKS]. */
    fun format(partition: String, kind: FormatKind, label: String, passphrase: String = "", onStep: (JobStep) -> Unit): DaemonResult<Unit> =
        request("FORMAT", "part" to partition, "fs" to kind.wire, "label" to label, "pass" to passphrase, onLine = onStep.forSteps()) { }

    /** type: GPT GUID or MBR 0xNN; attrs: GPT attribute bits; boot: MBR active flag. */
    fun editPartition(partition: String, type: String, name: String?, attrs: Long?, boot: Boolean?): DaemonResult<Unit> =
        request(
            "EDIT_PART", "part" to partition, "type" to type,
            *listOfNotNull(name?.let { "name" to it }, attrs?.let { "attrs" to java.lang.Long.toUnsignedString(it) },
                boot?.let { "boot" to if (it) 1 else 0 }).toTypedArray(),
        ) { }

    fun resizeLimits(partition: String): DaemonResult<ResizeLimits> =
        request("RESIZE_INFO", "part" to partition) { lines -> lines.last { it.word == "OK" }.let { ResizeLimits(it.long("min"), it.long("max")) } }

    fun resize(partition: String, size: Long, onStep: (JobStep) -> Unit): DaemonResult<Unit> =
        request("RESIZE", "part" to partition, "size" to size, onLine = onStep.forSteps()) { }

    fun check(partition: String, repair: Boolean): DaemonResult<CheckResult> =
        request("CHECK", "part" to partition, "repair" to if (repair) 1 else 0) { lines -> CheckResult.fromWire(lines.okField("result")) }

    fun takeOwnership(partition: String, recursive: Boolean): DaemonResult<Unit> =
        request("OWN", "part" to partition, "recursive" to if (recursive) 1 else 0) { }

    fun setMountOptions(partition: String, options: MountOptions): DaemonResult<Unit> = request(
        "SET_OPTIONS", "part" to partition, "auto" to if (options.automount) 1 else 0,
        "read_only" to if (options.readOnly) 1 else 0, "name" to options.name,
    ) { }

    /** target: "part" or "disk" with its name; file: the image. */
    fun saveImage(target: Pair<String, String>, file: FileDescriptor, onProgress: (JobProgress) -> Unit): DaemonResult<Unit> =
        request("IMAGE_SAVE", target, file = file, onLine = onProgress.forProgress()) { }

    fun restoreImage(target: Pair<String, String>, file: FileDescriptor, onProgress: (JobProgress) -> Unit): DaemonResult<Unit> =
        request("IMAGE_RESTORE", target, file = file, onLine = onProgress.forProgress()) { }

    fun erase(disk: String, mode: EraseMode, table: TableKind, onProgress: (JobProgress) -> Unit): DaemonResult<Unit> =
        request("ERASE", "disk" to disk, "mode" to mode.wire, "table" to table.wire, onLine = onProgress.forProgress()) { }

    fun benchmark(target: Pair<String, String>, samples: Int, withWrites: Boolean, onSample: (BenchSample) -> Unit): DaemonResult<BenchResult> =
        request("BENCH", target, "samples" to samples, "write" to if (withWrites) 1 else 0, onLine = { m ->
            if (m.word == "SAMPLE") onSample(BenchSample(m["kind"].orEmpty(), m.long("offset"), m["value"]?.toDoubleOrNull() ?: 0.0))
        }) { lines ->
            lines.last { it.word == "OK" }.let { BenchResult(it.double("read"), it.double("write"), it.double("access")) }
        }

    /** kind: short, extended or abort. */
    fun selfTest(disk: String, kind: String): DaemonResult<Unit> = request("SELF_TEST", "disk" to disk, "kind" to kind) { }

    fun power(disk: String): DaemonResult<PowerInfo> = request("POWER", "disk" to disk) { lines ->
        lines.last { it.word == "OK" }.let {
            PowerInfo(it.flag("has_standby"), it.flag("has_apm"), it.long("apm_level").toInt(), it.int("standby"), it.int("apm"))
        }
    }

    fun setPower(disk: String, standby: Int, apm: Int): DaemonResult<Unit> =
        request("SET_POWER", "disk" to disk, "standby" to standby, "apm" to apm) { }

    fun eject(disk: String): DaemonResult<Unit> = request("EJECT", "disk" to disk) { }

    fun powerOff(disk: String): DaemonResult<Unit> = request("POWER_OFF", "disk" to disk) { }

    fun unlock(partition: String, passphrase: String): DaemonResult<Unit> = request("UNLOCK", "part" to partition, "pass" to passphrase) { }

    fun lock(partition: String): DaemonResult<Unit> = request("LOCK", "part" to partition) { }

    fun changePassphrase(partition: String, old: String, new: String): DaemonResult<Unit> =
        request("CHANGE_PASS", "part" to partition, "old" to old, "new" to new) { }

    /** The new disk's name (loopN). */
    fun attach(file: FileDescriptor, name: String, readOnly: Boolean): DaemonResult<String> =
        request("ATTACH", "name" to name, "read_only" to if (readOnly) 1 else 0, file = file) { lines -> lines.okField("disk") }

    fun detach(disk: String): DaemonResult<Unit> = request("DETACH", "disk" to disk) { }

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
        lines.first { it.word == "HEALTH" }.toHealth(
            lines.filter { it.word == "ATTR" }.map { it.toAttribute() },
            lines.filter { it.word == "TEST" }.map { SelfTest(it["kind"].orEmpty(), it["result"].orEmpty(), it.optionalLong("hours")) },
        )
    }

    private fun <T> request(
        word: String,
        vararg fields: Pair<String, Any>,
        file: FileDescriptor? = null,
        onLine: (Message) -> Unit = {},
        build: (List<Message>) -> T,
    ): DaemonResult<T> = try {
        val line = LineCodec.format(word, *fields)
        file?.let { transport.sendWithFile(line, it) } ?: transport.send(line)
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

private fun ((JobProgress) -> Unit).forProgress(): (Message) -> Unit =
    { m -> if (m.word == "PROGRESS") this(JobProgress(m.long("done"), m.long("total"))) }

private fun Message.double(key: String): Double = this[key]?.toDoubleOrNull() ?: 0.0

private fun Message.int(key: String): Int = this[key]?.toIntOrNull() ?: -1

private fun List<Message>.okField(key: String): String = last { it.word == "OK" }[key].orEmpty()

private fun Message.optionalLong(key: String): Long? = this[key]?.toLongOrNull()

private fun Message.toDisk() = Disk(
    name = this["name"].orEmpty(), model = this["model"].orEmpty(), vendor = this["vendor"].orEmpty(),
    serial = this["serial"].orEmpty(), bus = Bus.fromWire(this["transport"]), size = long("size"),
    blockSize = long("lbs").toInt(), isRotational = flag("rotational"), isRemovable = flag("removable"),
    isReadOnly = flag("read_only"), table = TableKind.fromWire(this["table"]), holdsInstall = flag("install"),
    isOptical = flag("optical"), isLoop = flag("loop"), hasMedia = flag("media"), image = this["image"].orEmpty(),
)

private fun Message.toPartition() = Partition(
    name = this["name"].orEmpty(), disk = this["disk"].orEmpty(), number = long("number").toInt(),
    device = this["dev"].orEmpty(), start = long("start"), size = long("size"), fs = this["fs"].orEmpty(),
    label = this["label"].orEmpty(), uuid = this["uuid"].orEmpty(), type = this["type"].orEmpty(),
    partName = this["part_name"].orEmpty(), mountPoint = this["mount"].orEmpty(), mountCount = long("mounts").toInt(),
    isOurs = flag("ours"), isVold = flag("vold"), isSystem = flag("system"), isInstall = flag("install"),
    isLogical = flag("logical"), isExtended = flag("extended"), isEsp = flag("esp"),
    used = optionalLong("used"), available = optionalLong("avail"),
    parent = this["parent"].orEmpty(), mapping = this["mapping"].orEmpty(), luksVersion = long("luks").toInt(),
    isUnlocked = flag("unlocked"), attrs = this["attrs"]?.toULongOrNull()?.toLong() ?: 0, isBoot = flag("boot"),
    options = this["auto"]?.let { MountOptions(flag("auto"), flag("read_only_option"), this["mount_name"].orEmpty()) },
)

private fun Message.toHealth(attributes: List<SmartAttribute>, tests: List<SelfTest>) = DiskHealth(
    kind = this["kind"].orEmpty(), status = HealthStatus.fromWire(this["status"]), model = this["model"].orEmpty(),
    serial = this["serial"].orEmpty(), firmware = this["firmware"].orEmpty(),
    temperature = this["temperature"]?.toIntOrNull(), powerOnHours = optionalLong("power_on_hours"),
    lifeUsed = optionalLong("life_used")?.toInt(), reallocated = optionalLong("reallocated"),
    pending = optionalLong("pending"), uncorrectable = optionalLong("uncorrectable"), crcErrors = optionalLong("crc_errors"),
    mediaErrors = optionalLong("media_errors"), errorEntries = optionalLong("error_entries"),
    unsafeShutdowns = optionalLong("unsafe_shutdowns"), powerCycles = optionalLong("power_cycles"),
    availableSpare = optionalLong("available_spare")?.toInt(), spareThreshold = optionalLong("spare_threshold")?.toInt(),
    bytesRead = optionalLong("bytes_read"), bytesWritten = optionalLong("bytes_written"), attributes = attributes,
    isTestRunning = flag("test_running"), testRemaining = long("test_remaining").toInt(), tests = tests,
)

private fun Message.toAttribute() = SmartAttribute(
    id = long("id").toInt(), value = long("value").toInt(), worst = long("worst").toInt(),
    threshold = long("threshold").toInt(), raw = long("raw"), isPrefail = flag("prefail"),
)
