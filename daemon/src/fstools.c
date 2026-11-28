#define _GNU_SOURCE
#include "fstools.h"

#include <errno.h>
#include <fcntl.h>
#include <ftw.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/statvfs.h>
#include <unistd.h>

#include "mounting.h"
#include "parttable.h"
#include "util.h"

#define MIB (1024ull * 1024)
#define MAX_ARGS 8
#define OWNER_ID 1000
#define BTRFS_MARGIN (256 * MIB)
#define OPEN_FDS 64

static uint64_t round_up_mib(uint64_t v) { return (v + MIB - 1) / MIB * MIB; }

static void build_dev(const struct sys_env *env, const struct partition_info *p, char *out, size_t cap)
{
	snprintf(out, cap, "%s/%s", env->dev_dir, p->name);
}

/* ---- check and repair ----------------------------------------------------------------- */

/* Exit codes: 0 clean; fixed_codes (bit per code) say it repaired; anything else found or left errors. */
static const struct check_rule {
	const char *fs;
	size_t tool; /* offset of the tool's path in sys_env */
	const char *check[MAX_ARGS];
	const char *repair[MAX_ARGS];
	unsigned fixed_codes;
} CHECK_RULES[] = {
	{ "ext4", offsetof(struct sys_env, e2fsck), { "-f", "-n" }, { "-f", "-y" }, 1u << 1 | 1u << 2 },
	{ "f2fs", offsetof(struct sys_env, fsck_f2fs), { 0 }, { "-f" }, 1u << 1 },
	{ "exfat", offsetof(struct sys_env, fsck_exfat), { "-n" }, { "-y" }, 1u << 1 },
	{ "ntfs", offsetof(struct sys_env, fsck_ntfs), { "-n" }, { 0 }, 0 },
	{ "vfat", offsetof(struct sys_env, fsck_msdos), { "-n" }, { "-y" }, 0 },
};

#define TOOL_FAILED 8 /* fsck's "operational error" and above */

static const char *judge_check(int code, int repair, unsigned fixed_codes)
{
	if (code == 0)
		return "clean";
	if (code < 0 || code >= TOOL_FAILED * 2)
		return "failed";
	if (repair && code < 32 && (fixed_codes >> code & 1))
		return "fixed";
	return repair ? "errors_left" : "errors";
}

const char *check_filesystem(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			     int repair, char *result, size_t result_cap, char *detail, size_t cap)
{
	const struct check_rule *r = NULL;
	for (size_t i = 0; i < sizeof CHECK_RULES / sizeof *CHECK_RULES; i++)
		r = !strcmp(CHECK_RULES[i].fs, p->fs) ? &CHECK_RULES[i] : r;
	if (!r)
		return "unsupported_fs";
	if (p->mount_count)
		return "mounted";
	if (repair && is_protected(p))
		return "protected";
	char dev[PATH_MAX];
	const char *argv[MAX_ARGS + 3] = { *(const char *const *)((const char *)env + r->tool) };
	const char *const *args = repair ? r->repair : r->check;
	int argc = 1;
	for (int i = 0; i < MAX_ARGS && args[i]; i++)
		argv[argc++] = args[i];
	build_dev(env, p, dev, sizeof dev);
	argv[argc++] = dev;
	argv[argc] = NULL;
	snprintf(result, result_cap, "%s", judge_check(ops->run_tool(env, argv, detail, cap), repair, r->fixed_codes));
	return NULL;
}

/* ---- resize --------------------------------------------------------------------------- */

static int read_table_of(const struct sys_env *env, const struct disk_info *d, int flags, struct part_table *t)
{
	char dev[PATH_MAX];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, d->name);
	int fd = open(dev, flags | O_CLOEXEC);
	if (fd < 0 || read_part_table(fd, d->lbs, d->size / d->lbs, t) || t->kind == TABLE_NONE) {
		if (fd >= 0)
			close(fd);
		return -1;
	}
	return fd;
}

static uint64_t find_max_bytes(const struct sys_env *env, const struct disk_info *d, const struct partition_info *p)
{
	static struct part_table t;
	int fd = read_table_of(env, d, O_RDONLY, &t);
	if (fd < 0)
		return 0;
	close(fd);
	uint64_t max = find_max_size(&t, p->number) * d->lbs;
	return max / MIB * MIB > p->size ? max / MIB * MIB : p->size;
}

/* ext4: resize2fs -P estimates the minimum in blocks; the block size is in the superblock. */
static uint64_t find_ext4_min(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p)
{
	char dev[PATH_MAX], out[2048];
	uint8_t sb[4];
	build_dev(env, p, dev, sizeof dev);
	const char *argv[] = { env->resize2fs, "-P", dev, NULL };
	if (ops->run_tool(env, argv, out, sizeof out))
		return 0;
	const char *mark = strstr(out, "minimum size of the filesystem: ");
	int fd = open(dev, O_RDONLY | O_CLOEXEC);
	int failed = !mark || fd < 0 || read_at(fd, sb, sizeof sb, 1024 + 24);
	if (fd >= 0)
		close(fd);
	if (failed)
		return 0;
	uint64_t blocks = strtoull(mark + strlen("minimum size of the filesystem: "), NULL, 10);
	return round_up_mib(blocks * (1024ull << get_le32(sb)) + blocks * (1024ull << get_le32(sb)) / 100);
}

/* Btrfs moves data off the end while mounted: its used space plus room to work. */
static uint64_t find_btrfs_min(const char *dir, uint64_t size)
{
	struct statvfs st;
	if (statvfs(dir, &st))
		return size;
	uint64_t used = ((uint64_t)st.f_blocks - st.f_bfree) * st.f_frsize;
	uint64_t min = round_up_mib(used + used / 10 + BTRFS_MARGIN);
	return min < size ? min : size;
}

/* A mount to work through: the partition's own, else a private one; *is_private says which. */
static const char *find_work_mount(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
				   char *dir, size_t cap, int *is_private)
{
	*is_private = !p->mount_count;
	if (!*is_private) {
		snprintf(dir, cap, "%s", p->mount);
		return NULL;
	}
	return mount_private(env, ops, p, dir, cap);
}

const char *read_resize_limits(const struct sys_env *env, const struct sys_ops *ops, const struct disk_info *d,
			       const struct partition_info *p, uint64_t *min, uint64_t *max)
{
	char dir[PATH_MAX];
	int is_private = 0;
	if (p->number <= 0 || p->is_logical || p->is_extended)
		return "resize_unsupported";
	*max = find_max_bytes(env, d, p);
	*min = p->size;
	if (!strcmp(p->fs, "ext4"))
		*min = find_ext4_min(env, ops, p);
	if (!strcmp(p->fs, "btrfs") && !find_work_mount(env, ops, p, dir, sizeof dir, &is_private)) {
		*min = find_btrfs_min(dir, p->size);
		if (is_private)
			unmount_private(env, ops, dir);
	}
	int is_known = !strcmp(p->fs, "ext4") || !strcmp(p->fs, "btrfs") || !strcmp(p->fs, "f2fs");
	return !is_known ? "resize_unsupported" : !*min ? "resize_failed" : NULL;
}

/* The partition entry and the kernel's view of it. */
static const char *resize_entry(const struct sys_env *env, const struct sys_ops *ops, const struct disk_info *d,
				const struct partition_info *p, uint64_t size)
{
	static struct part_table t;
	int fd = read_table_of(env, d, O_RDWR, &t);
	if (fd < 0)
		return "no_table";
	int failed = resize_partition(&t, p->number, size / d->lbs) || write_part_table(fd, &t, 0);
	close(fd);
	if (failed)
		return "table_failed";
	return ops->tell_partition(env, d->name, PART_RESIZED, p->number, p->start, size) ? "kernel_busy" : NULL;
}

static const char *run_resize2fs(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
				 uint64_t size, char *detail, size_t cap)
{
	char dev[PATH_MAX], target[32];
	build_dev(env, p, dev, sizeof dev);
	snprintf(target, sizeof target, "%lluK", (unsigned long long)(size / 1024));
	const char *argv[] = { env->resize2fs, dev, target, NULL };
	return ops->run_tool(env, argv, detail, cap) ? "resize_failed" : NULL;
}

/* resize2fs refuses to shrink a file system that was not checked just before. */
static const char *check_before_shrink(const struct sys_env *env, const struct sys_ops *ops,
				       const struct partition_info *p, char *detail, size_t cap)
{
	char dev[PATH_MAX];
	build_dev(env, p, dev, sizeof dev);
	const char *argv[] = { env->e2fsck, "-f", "-y", dev, NULL };
	int code = ops->run_tool(env, argv, detail, cap);
	return code == 0 || code == 1 ? NULL : "check_failed";
}

struct btrfs_resize_args {
	int64_t fd;
	char name[4088];
};
#define BTRFS_RESIZE _IOW(0x94, 3, struct btrfs_resize_args)

static const char *run_btrfs_resize(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
				    const char *amount)
{
	char dir[PATH_MAX];
	int is_private = 0;
	struct btrfs_resize_args args = { 0 };
	const char *error = find_work_mount(env, ops, p, dir, sizeof dir, &is_private);
	if (error)
		return error;
	snprintf(args.name, sizeof args.name, "1:%s", amount);
	int fd = open(dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
	int failed = fd < 0 || ioctl(fd, BTRFS_RESIZE, &args);
	if (fd >= 0)
		close(fd);
	if (is_private)
		unmount_private(env, ops, dir);
	return failed ? "resize_failed" : NULL;
}

typedef const char *(*resize_step)(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
				   uint64_t size, char *detail, size_t cap);

static const char *shrink_ext4(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			       uint64_t size, char *detail, size_t cap)
{
	const char *error = p->mount_count ? "mounted" : check_before_shrink(env, ops, p, detail, cap);
	return error ? error : run_resize2fs(env, ops, p, size, detail, cap);
}

/* After the partition grew: resize2fs with no size fills it (online when mounted). */
static const char *grow_ext4(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			     uint64_t size, char *detail, size_t cap)
{
	(void)size;
	char dev[PATH_MAX];
	build_dev(env, p, dev, sizeof dev);
	const char *argv[] = { env->resize2fs, dev, NULL };
	return ops->run_tool(env, argv, detail, cap) ? "resize_failed" : NULL;
}

static const char *shrink_btrfs(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
				uint64_t size, char *detail, size_t cap)
{
	(void)detail, (void)cap;
	char amount[32];
	snprintf(amount, sizeof amount, "%llu", (unsigned long long)size);
	return run_btrfs_resize(env, ops, p, amount);
}

static const char *grow_btrfs(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			      uint64_t size, char *detail, size_t cap)
{
	(void)size, (void)detail, (void)cap;
	return run_btrfs_resize(env, ops, p, "max");
}

static const char *grow_f2fs(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			     uint64_t size, char *detail, size_t cap)
{
	(void)size;
	char dev[PATH_MAX];
	if (p->mount_count)
		return "mounted";
	build_dev(env, p, dev, sizeof dev);
	const char *argv[] = { env->resize_f2fs, dev, NULL };
	return ops->run_tool(env, argv, detail, cap) ? "resize_failed" : NULL;
}

/* Shrinking resizes the file system first, then the partition; growing the other way round. */
static const struct resize_rule {
	const char *fs;
	resize_step shrink, grow;
} RESIZE_RULES[] = {
	{ "ext4", shrink_ext4, grow_ext4 },
	{ "btrfs", shrink_btrfs, grow_btrfs },
	{ "f2fs", NULL, grow_f2fs },
};

const char *resize_filesystem(const struct sys_env *env, const struct sys_ops *ops, const struct disk_info *d,
			      const struct partition_info *p, uint64_t size, step_fn step, void *ctx, char *detail,
			      size_t cap)
{
	const struct resize_rule *r = NULL;
	uint64_t min = 0, max = 0;
	for (size_t i = 0; i < sizeof RESIZE_RULES / sizeof *RESIZE_RULES; i++)
		r = !strcmp(RESIZE_RULES[i].fs, p->fs) ? &RESIZE_RULES[i] : r;
	if (is_protected(p))
		return "protected";
	const char *error = r ? read_resize_limits(env, ops, d, p, &min, &max) : "resize_unsupported";
	size = size / MIB * MIB;
	error = error ? error : size < min || size > max ? "bad_size" : NULL;
	if (error || size == p->size)
		return error;
	int is_shrink = size < p->size;
	if (is_shrink && !r->shrink)
		return "resize_unsupported";
	step(ctx, is_shrink ? "filesystem" : "table");
	error = is_shrink ? r->shrink(env, ops, p, size, detail, cap) : resize_entry(env, ops, d, p, size);
	if (error)
		return error;
	step(ctx, is_shrink ? "table" : "filesystem");
	return is_shrink ? resize_entry(env, ops, d, p, size) : r->grow(env, ops, p, size, detail, cap);
}

/* ---- ownership ------------------------------------------------------------------------ */

static int chown_entry(const char *path, const struct stat *st, int flag, struct FTW *ftw)
{
	(void)st, (void)flag, (void)ftw;
	return lchown(path, OWNER_ID, OWNER_ID) ? -1 : 0;
}

const char *take_ownership(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			   int recursive)
{
	static const char *const POSIX[] = { "ext4", "f2fs", "btrfs" };
	int is_posix = 0;
	char dir[PATH_MAX];
	for (size_t i = 0; i < sizeof POSIX / sizeof *POSIX; i++)
		is_posix |= !strcmp(POSIX[i], p->fs);
	if (!is_posix)
		return "unsupported_fs";
	if (is_protected(p))
		return "protected";
	if (p->mount_count)
		return "mounted";
	const char *error = mount_private(env, ops, p, dir, sizeof dir);
	if (error)
		return error;
	int failed = recursive ? nftw(dir, chown_entry, OPEN_FDS, FTW_PHYS | FTW_MOUNT) : lchown(dir, OWNER_ID, OWNER_ID);
	unmount_private(env, ops, dir);
	return failed ? "io_error" : NULL;
}
