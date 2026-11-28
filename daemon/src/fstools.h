/*
 * File system tools beyond formatting: check and repair (e2fsck, fsck.f2fs, fsck.exfat, fsck.ntfs, fsck_msdos),
 * resize (ext4 with resize2fs, Btrfs online with BTRFS_IOC_RESIZE, F2FS grow with resize.f2fs) and taking
 * ownership of a POSIX file system's root.
 */
#pragma once
#include <stddef.h>
#include <stdint.h>

#include "disks.h"
#include "formatting.h"
#include "sysops.h"

/* result: clean, fixed, errors (found, not repaired), errors_left (repair could not fix all), failed. */
const char *check_filesystem(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			     int repair, char *result, size_t result_cap, char *detail, size_t cap);
/* Bytes; min == max when the file system can only grow or not change. */
const char *read_resize_limits(const struct sys_env *env, const struct sys_ops *ops, const struct disk_info *d,
			       const struct partition_info *p, uint64_t *min, uint64_t *max);
const char *resize_filesystem(const struct sys_env *env, const struct sys_ops *ops, const struct disk_info *d,
			      const struct partition_info *p, uint64_t size, step_fn step, void *ctx, char *detail,
			      size_t cap);
/* The root folder (and everything below with recursive) to uid and gid 1000, the disk owner Disks maps to Files. */
const char *take_ownership(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			   int recursive);
