package org.lineageos.pcdisks.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.util.Locale
import org.lineageos.pcdisks.R
import org.lineageos.pcdisks.core.Blocker
import org.lineageos.pcdisks.core.Bus
import org.lineageos.pcdisks.core.Disk
import org.lineageos.pcdisks.core.FormatKind
import org.lineageos.pcdisks.core.HealthStatus
import org.lineageos.pcdisks.core.JobStep
import org.lineageos.pcdisks.core.Partition
import org.lineageos.pcdisks.core.PartType
import org.lineageos.pcdisks.core.PartTypes
import org.lineageos.pcdisks.core.Sizes
import org.lineageos.pcdisks.core.TableKind
import org.lineageos.pcdisks.core.Warning

@Composable
fun currentLocale(): Locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()

fun formatSize(context: Context, bytes: Long, locale: Locale): String =
    Sizes.format(bytes, locale) ?: context.resources.getQuantityString(R.plurals.size_bytes, bytes.toInt(), bytes.toInt())

@Composable
fun sizeText(bytes: Long): String = formatSize(LocalContext.current, bytes, currentLocale())

val BUS_NAMES: Map<Bus, Int> = mapOf(
    Bus.NVME to R.string.bus_nvme, Bus.SATA to R.string.bus_sata, Bus.USB to R.string.bus_usb, Bus.MMC to R.string.bus_mmc,
    Bus.VIRTIO to R.string.bus_virtio, Bus.SCSI to R.string.bus_scsi, Bus.OPTICAL to R.string.bus_optical,
    Bus.LOOP to R.string.bus_loop, Bus.OTHER to R.string.bus_other,
)

val TABLE_NAMES: Map<TableKind, Int> = mapOf(
    TableKind.GPT to R.string.table_gpt, TableKind.MBR to R.string.table_mbr, TableKind.NONE to R.string.table_none,
)

/** File system names; those not here are shown as pc-disksd names them. */
private val FS_NAMES: Map<String, Int> = mapOf(
    "ext4" to R.string.fs_ext4, "f2fs" to R.string.fs_f2fs, "btrfs" to R.string.fs_btrfs, "xfs" to R.string.fs_xfs,
    "ntfs" to R.string.fs_ntfs, "exfat" to R.string.fs_exfat, "vfat" to R.string.fs_vfat, "erofs" to R.string.fs_erofs,
    "iso9660" to R.string.fs_iso9660, "swap" to R.string.fs_swap, "luks" to R.string.fs_luks,
    "bitlocker" to R.string.fs_bitlocker, "lvm" to R.string.fs_lvm, "raid" to R.string.fs_raid,
    "extended" to R.string.fs_extended, "unknown" to R.string.fs_unknown,
)

fun fsName(context: Context, fs: String): String = FS_NAMES[fs]?.let(context::getString) ?: fs

val FORMAT_NAMES: Map<FormatKind, Int> = mapOf(
    FormatKind.EXT4 to R.string.fs_ext4, FormatKind.EXFAT to R.string.fs_exfat, FormatKind.NTFS to R.string.fs_ntfs,
    FormatKind.FAT32 to R.string.fs_fat32, FormatKind.F2FS to R.string.fs_f2fs, FormatKind.BTRFS to R.string.fs_btrfs,
    FormatKind.LUKS to R.string.fs_luks_ext4,
)

val FORMAT_HINTS: Map<FormatKind, Int> = mapOf(
    FormatKind.EXT4 to R.string.format_hint_ext4, FormatKind.EXFAT to R.string.format_hint_exfat,
    FormatKind.NTFS to R.string.format_hint_ntfs, FormatKind.FAT32 to R.string.format_hint_fat32,
    FormatKind.F2FS to R.string.format_hint_f2fs, FormatKind.BTRFS to R.string.format_hint_btrfs,
    FormatKind.LUKS to R.string.format_hint_luks,
)

private val PART_TYPE_NAMES: Map<PartType, Int> = mapOf(
    PartType.LINUX_LUKS to R.string.type_linux_luks, PartType.ESP to R.string.type_esp, PartType.MS_DATA to R.string.type_ms_data, PartType.MS_RESERVED to R.string.type_ms_reserved,
    PartType.WINDOWS_RECOVERY to R.string.type_windows_recovery, PartType.LINUX_FS to R.string.type_linux,
    PartType.LINUX_SWAP to R.string.type_linux_swap, PartType.LINUX_ROOT to R.string.type_linux_root,
    PartType.LINUX_HOME to R.string.type_linux_home, PartType.LINUX_LVM to R.string.type_linux_lvm,
    PartType.LINUX_RAID to R.string.type_linux_raid, PartType.BIOS_BOOT to R.string.type_bios_boot,
    PartType.APPLE to R.string.type_apple, PartType.CHROMEOS to R.string.type_chromeos, PartType.EXTENDED to R.string.type_extended,
    PartType.FAT to R.string.type_fat, PartType.NTFS_EXFAT to R.string.type_ntfs_exfat, PartType.OTHER to R.string.type_other,
)

fun partTypeName(context: Context, type: String): String =
    PartTypes.find(type)?.let { context.getString(PART_TYPE_NAMES.getValue(it)) } ?: type

/** The model, else the vendor, else the device name. */
fun diskTitle(context: Context, disk: Disk): String =
    disk.model.ifBlank { disk.vendor }.ifBlank { context.getString(R.string.disk_fallback_name, disk.name) }

/** The label, the GPT name, or "Partition N". */
fun partitionTitle(context: Context, p: Partition): String = listOf(
    p.label,
    p.partName,
    if (p.isWholeDisk) context.getString(R.string.partition_whole_disk) else context.getString(R.string.partition_number, p.number),
).first { it.isNotBlank() }

/** "Data (sdb1, 32.0 GB)": how confirmations name a partition. */
fun partitionFullName(context: Context, p: Partition, locale: Locale): String =
    context.getString(R.string.partition_full_name, partitionTitle(context, p), p.name, formatSize(context, p.size, locale))

/** "SanDisk Ultra (sdb)" */
fun diskFullName(context: Context, disk: Disk): String = context.getString(R.string.disk_full_name, diskTitle(context, disk), disk.name)

val BLOCKER_TEXTS: Map<Blocker, Int> = mapOf(
    Blocker.PROTECTED to R.string.blocker_protected,
    Blocker.SYSTEM_MOUNT to R.string.blocker_system_mount,
    Blocker.NOT_MOUNTED to R.string.blocker_not_mounted,
    Blocker.ALREADY_MOUNTED to R.string.blocker_already_mounted,
    Blocker.UNSUPPORTED_FS to R.string.blocker_unsupported_fs,
    Blocker.EXTENDED to R.string.blocker_extended,
    Blocker.LOGICAL to R.string.blocker_logical,
    Blocker.WHOLE_DISK to R.string.blocker_whole_disk,
    Blocker.READ_ONLY to R.string.blocker_read_only,
    Blocker.NO_TABLE to R.string.blocker_no_table,
    Blocker.TABLE_FULL to R.string.blocker_table_full,
    Blocker.INNER to R.string.blocker_inner,
    Blocker.RESIZE_UNSUPPORTED to R.string.blocker_resize_unsupported,
    Blocker.NOT_POSIX to R.string.blocker_not_posix,
    Blocker.NO_UUID to R.string.blocker_no_uuid,
    Blocker.VOLD_VOLUME to R.string.blocker_vold_volume,
    Blocker.NOT_LUKS to R.string.blocker_not_luks,
    Blocker.LUKS2 to R.string.blocker_luks2,
    Blocker.LOCKED to R.string.blocker_locked,
    Blocker.UNLOCKED to R.string.blocker_unlocked,
    Blocker.NO_MEDIA to R.string.blocker_no_media,
    Blocker.OPTICAL to R.string.blocker_optical,
    Blocker.NOT_AVAILABLE to R.string.blocker_not_available,
)

val STEP_TEXTS: Map<JobStep, Int> = mapOf(
    JobStep.TABLE to R.string.step_table, JobStep.WIPE to R.string.step_wipe, JobStep.FORMAT to R.string.step_format,
    JobStep.TYPE to R.string.step_type, JobStep.ENCRYPT to R.string.step_encrypt,
    JobStep.FILESYSTEM to R.string.step_filesystem, JobStep.WORKING to R.string.step_working,
)

val HEALTH_TEXTS: Map<HealthStatus, Pair<Int, Int>> = mapOf(
    HealthStatus.GOOD to (R.string.health_good to R.string.health_good_hint),
    HealthStatus.WARNING to (R.string.health_warning to R.string.health_warning_hint),
    HealthStatus.FAILING to (R.string.health_failing to R.string.health_failing_hint),
    HealthStatus.UNKNOWN to (R.string.health_unknown to R.string.health_unknown_hint),
)

val WARNING_TEXTS: Map<Warning, Int> = mapOf(
    Warning.ESP to R.string.warning_esp,
    Warning.SYSTEM_DISK to R.string.warning_system_disk,
    Warning.MOUNTED to R.string.warning_mounted,
)

/** Common SMART attributes by number; the others show their number. */
val ATTRIBUTE_NAMES: Map<Int, Int> = mapOf(
    1 to R.string.attr_read_errors, 3 to R.string.attr_spin_up, 4 to R.string.attr_start_stop, 5 to R.string.attr_reallocated,
    7 to R.string.attr_seek_errors, 9 to R.string.attr_power_on, 10 to R.string.attr_spin_retry, 12 to R.string.attr_power_cycles,
    177 to R.string.attr_wear, 183 to R.string.attr_runtime_bad_block, 184 to R.string.attr_end_to_end, 187 to R.string.attr_uncorrected,
    188 to R.string.attr_command_timeout, 190 to R.string.attr_airflow_temperature, 192 to R.string.attr_power_off_retract,
    193 to R.string.attr_load_cycles, 194 to R.string.attr_temperature, 196 to R.string.attr_realloc_events,
    197 to R.string.attr_pending, 198 to R.string.attr_offline_uncorrectable, 199 to R.string.attr_crc_errors,
    231 to R.string.attr_life_left, 233 to R.string.attr_wearout, 241 to R.string.attr_written, 242 to R.string.attr_read,
)

/** What a volume holds, in words: "ext4", "LUKS encryption, open", "Extended partition". */
fun contentName(context: Context, p: Partition): String {
    val rules: List<Pair<Boolean, () -> String>> = listOf(
        p.isExtended to { context.getString(R.string.content_extended) },
        (p.isLuks && p.isUnlocked) to { context.getString(R.string.content_luks_open, p.luksVersion) },
        p.isLuks to { context.getString(R.string.content_luks_locked, p.luksVersion) },
        (p.fs == "unknown") to { context.getString(R.string.content_unknown) },
    )
    return rules.firstOrNull { it.first }?.second?.invoke() ?: fsName(context, p.fs)
}

/** "Mount at startup, read only" from the saved mount options. */
fun optionsText(context: Context, p: Partition): String = listOfNotNull(
    context.getString(R.string.option_automount).takeIf { p.options?.automount == true },
    context.getString(R.string.option_read_only).takeIf { p.options?.readOnly == true },
).joinToString(", ")
