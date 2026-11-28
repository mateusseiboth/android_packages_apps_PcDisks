/* Every disk and partition of the machine, as Disks lists them. */
#pragma once
#include <stdint.h>

#include "mounts.h"
#include "parttable.h"
#include "sysops.h"

#define DISK_MAX 32
#define PARTITION_MAX 256
#define GAP_MAX 128

struct partition_info {
	char name[32]; /* sda1, nvme0n1p2; the disk's own name for a disk formatted as a whole */
	char disk[32];
	int number;    /* 0 for a whole-disk file system */
	unsigned major, minor;
	uint64_t start, size; /* bytes */
	char fs[16], label[128], uuid[40];
	char type[40];      /* GPT type GUID, or the MBR type as 0xNN */
	char part_name[80]; /* GPT partition name */
	int is_logical, is_extended, is_esp;
	char mount[256]; /* where it is mounted (ours first, then vold's, then any) */
	int mount_count;
	int is_ours;    /* mounted by Disks under the mount root */
	int is_vold;    /* mounted by vold (/mnt/media_rw) */
	int is_system;  /* one of Android's own mount points */
	int is_install; /* holds the running install */
	char parent[32]; /* a volume inside another (dm-crypt, LVM): the partition it lives in */
	char mapping[64]; /* its device-mapper name */
	int luks_version; /* fs "luks": 1 or 2 */
	int is_unlocked;  /* LUKS with its volume open */
	uint64_t attrs;   /* GPT attribute bits */
	int is_boot;      /* MBR active flag */
	uint64_t used, avail;
	int has_space;
};

struct disk_info {
	char name[32];
	char model[96], vendor[48], serial[64], transport[12];
	uint64_t size; /* bytes */
	unsigned lbs;
	int rotational, removable, read_only;
	enum table_kind table;
	int holds_install;
	int has_partitions; /* the kernel lists partitions */
	int is_optical, is_loop, has_media;
	char image[96]; /* a disk image Disks attached: its name */
};

struct gap_info {
	char disk[32];
	uint64_t start, size; /* bytes */
	int in_extended;
};

struct disk_list {
	int disk_count, part_count, gap_count;
	struct disk_info disks[DISK_MAX];
	struct partition_info parts[PARTITION_MAX];
	struct gap_info gaps[GAP_MAX];
	char install[32]; /* partition of the running install, or empty */
};

int find_disks(const struct sys_env *env, const struct sys_ops *ops, struct disk_list *out);
const struct disk_info *find_disk(const struct disk_list *l, const char *name);
const struct partition_info *find_listed_partition(const struct disk_list *l, const char *name);
/* Never formatted, deleted, relabeled or unmounted: the install and Android's own mounts. */
int is_protected(const struct partition_info *p);
/* Anything of the disk in use (mounted anywhere, or holding the install). */
int is_disk_busy(const struct disk_list *l, const char *disk);
/* sda + 3 -> sda3, nvme0n1 + 2 -> nvme0n1p2 */
void build_partition_name(char *out, size_t cap, const char *disk, int number);
