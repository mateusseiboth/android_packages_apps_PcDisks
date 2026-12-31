/*
 * Mounting partitions for the person: under the mount root (/mnt/pcdisks/<label>), where Files finds them.
 * FAT, exFAT and NTFS have no owners, so the files belong to Files' uid of the caller's user; ext4, F2FS and
 * Btrfs keep their owners, and an id-mapped mount shows the disk's owner as Files' uid (other disk ids, root
 * included, as 2^31 plus themselves).
 */
#pragma once
#include <stddef.h>

#include "disks.h"
#include "sysops.h"

#define FILES_PACKAGE "org.lineageos.pcfiles"

/* NULL on success (path gets the mount point), else an error code. name: the mount folder's name, NULL for
 * the label. */
const char *mount_partition(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			    const char *name, int read_only, unsigned caller, char *path, size_t cap);
const char *unmount_partition(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p);
/* path: one of our mount points (Files' eject). */
const char *unmount_path(const struct sys_env *env, const struct sys_ops *ops, const struct disk_list *l, const char *path);
/* A short-lived private mount (labels): NULL when mounted on dir. */
const char *mount_private(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			  char *dir, size_t cap);
void unmount_private(const struct sys_env *env, const struct sys_ops *ops, const char *dir);
/* The kernel's name for a file system Disks knows (ntfs -> ntfs3); NULL when it cannot be mounted. */
const char *find_kernel_fs(const char *fs);
unsigned find_files_uid(const struct sys_env *env, unsigned caller);
