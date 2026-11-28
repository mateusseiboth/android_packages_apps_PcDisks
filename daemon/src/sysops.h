/*
 * Where pc-disksd looks (sys_env) and the privileged calls it makes (sys_ops). The device uses the real
 * paths and linux_sys_ops(); host trials (--root DIR) point the paths at a temporary tree, where the block
 * devices are plain files and the kernel calls simply fail.
 */
#pragma once
#include <stddef.h>
#include <stdint.h>

struct sys_env {
	const char *sysfs;         /* /sys */
	const char *dev_dir;       /* /dev/block */
	const char *mountinfo;     /* /proc/self/mountinfo */
	const char *packages_list; /* /data/system/packages.list */
	const char *mount_root;    /* /mnt/pcdisks: where the app's mounts go */
	const char *ntfs3_proc;    /* /proc/fs/ntfs3 */
	const char *mke2fs;
	const char *tune2fs;
	const char *mkfs_exfat;
	const char *mkfs_ntfs;
	const char *newfs_msdos;
	const char *context; /* SELinux context= mount option for our mounts; empty for none */
};

/* What the kernel is told after a partition table changes. */
enum part_change { PART_ADDED, PART_REMOVED };

struct sys_ops {
	int (*mount)(const struct sys_env *env, const char *dev, const char *dir, const char *fs, unsigned long flags,
		     const char *data);
	int (*umount)(const struct sys_env *env, const char *dir);
	/* Runs argv[0] with argv; exit status (0 on success), up to cap bytes of its output in out. */
	int (*run_tool)(const struct sys_env *env, const char *const argv[], char *out, size_t cap);
	/* The device (major:minor) holding the file behind a loop device. */
	int (*find_loop_backing)(const struct sys_env *env, const char *loop_name, unsigned *major, unsigned *minor);
	/* An id-mapped copy of the mount on stage at target: files of disk uid/gid appear as owner's. */
	int (*mount_idmapped)(const struct sys_env *env, const char *stage, const char *target, unsigned disk_uid,
			      unsigned disk_gid, unsigned owner);
	/* BLKPG for one partition of disk; start and length in bytes. */
	int (*tell_partition)(const struct sys_env *env, const char *disk, enum part_change change, int number,
			      uint64_t start, uint64_t length);
	/* BLKRRPART: the kernel reads the whole table again (only when nothing on the disk is in use). */
	int (*reread_table)(const struct sys_env *env, const char *disk);
	/* SG_IO with a 16-byte ATA PASS-THROUGH CDB; data_in: buf receives len bytes. */
	int (*ata_command)(const struct sys_env *env, const char *dev, const uint8_t cdb[16], void *buf, size_t len,
			   uint8_t *sense, size_t sense_len);
	/* NVME_IOCTL_ADMIN_CMD reading len bytes into buf. */
	int (*nvme_admin)(const struct sys_env *env, const char *dev, uint8_t opcode, uint32_t nsid, uint32_t cdw10,
			  void *buf, uint32_t len);
	int (*fill_random)(const struct sys_env *env, void *buf, size_t len);
};

const struct sys_env *linux_sys_env(void);
const struct sys_ops *linux_sys_ops(void);
