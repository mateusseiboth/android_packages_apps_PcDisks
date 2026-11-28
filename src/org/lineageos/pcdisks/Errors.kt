package org.lineageos.pcdisks

import org.lineageos.pcdisks.core.DiskError

/** What the person reads when something fails, by pc-disksd's error code. */
private val ERROR_TEXTS: Map<DiskError, Int> = mapOf(
    DiskError.UNREACHABLE to R.string.error_unreachable,
    DiskError.NOT_FOUND to R.string.error_not_found,
    DiskError.PROTECTED to R.string.error_protected,
    DiskError.MOUNTED to R.string.error_mounted,
    DiskError.BUSY to R.string.error_busy,
    DiskError.UNSUPPORTED_FS to R.string.error_unsupported_fs,
    DiskError.MOUNT_FAILED to R.string.error_mount_failed,
    DiskError.UNMOUNT_FAILED to R.string.error_unmount_failed,
    DiskError.NOT_OURS to R.string.error_not_ours,
    DiskError.NOT_MOUNTED to R.string.error_not_mounted,
    DiskError.FORMAT_FAILED to R.string.error_format_failed,
    DiskError.LABEL_FAILED to R.string.error_label_failed,
    DiskError.LABEL_TOO_LONG to R.string.error_label_too_long,
    DiskError.LABEL_INVALID to R.string.error_label_invalid,
    DiskError.TABLE_FAILED to R.string.error_table_failed,
    DiskError.NO_TABLE to R.string.error_no_table,
    DiskError.NO_SPACE to R.string.error_no_space,
    DiskError.KERNEL_BUSY to R.string.error_kernel_busy,
    DiskError.NODE_MISSING to R.string.error_node_missing,
    DiskError.READ_ONLY_ENTRY to R.string.error_read_only_entry,
    DiskError.IO_ERROR to R.string.error_io,
    DiskError.NOT_AVAILABLE to R.string.error_not_available,
)

fun errorText(error: DiskError): Int = ERROR_TEXTS[error] ?: R.string.error_unknown
