/*
 * Formatting (with the system's own mke2fs, mkfs.exfat, mkfs.ntfs and newfs_msdos) and volume labels.
 * Both need the partition unmounted; the app unmounts it first and mounts it again after a label change.
 */
#pragma once
#include <stddef.h>

#include "disks.h"
#include "sysops.h"

typedef void (*step_fn)(void *ctx, const char *step);

/* The file systems this system can format ("ext4,exfat,..."), by the tools it has. */
void list_formats(const struct sys_env *env, char *out, size_t cap);
/* NULL when the label suits fs, else an error code (label_too_long, label_invalid). */
const char *check_label(const char *fs, const char *label);
/* detail gets the tool's last output on a failure. */
const char *format_partition(const struct sys_env *env, const struct sys_ops *ops, const struct disk_info *d,
			     const struct partition_info *p, const char *fs, const char *label, step_fn step, void *ctx,
			     char *detail, size_t cap);
const char *label_partition(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			    const char *label, char *detail, size_t cap);
/* Zeroes the first and last MiB of [start, start+size) of the device at path (old signatures). */
int wipe_signatures(const char *path, unsigned long long start, unsigned long long size);
/* Sets the partition's table type to match fs (Linux data, Microsoft basic data). */
int apply_partition_type(const struct sys_env *env, const struct disk_info *d, int number, const char *fs);
