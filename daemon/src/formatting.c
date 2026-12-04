#include "formatting.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/fs.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include "fslabels.h"
#include "mounting.h"
#include "parttable.h"
#include "util.h"

#define WIPE_BYTES (1024 * 1024)
#define MAX_ARGS 16
#define FAT32_MIN_BYTES (64ull * 1024 * 1024)
#define LINUX_OWNER "root_owner=1000:1000"

/* ---- labels: what each file system accepts --------------------------------------------- */

enum label_unit { BYTES, CHARS };

static const char FAT_FORBIDDEN[] = "\"*+,./:;<=>?[\\]|";

static const struct label_rule {
	const char *fs;
	size_t max;
	enum label_unit unit;
	int is_fat; /* plain ASCII, FAT's forbidden characters */
} LABEL_RULES[] = {
	{ "ext4", 16, BYTES, 0 },  { "btrfs", 255, BYTES, 0 }, { "f2fs", 255, CHARS, 0 },
	{ "exfat", 11, CHARS, 0 }, { "ntfs", 128, CHARS, 0 },  { "vfat", 11, BYTES, 1 },
};

static const struct label_rule *find_label_rule(const char *fs)
{
	for (size_t i = 0; i < sizeof LABEL_RULES / sizeof *LABEL_RULES; i++)
		if (!strcmp(LABEL_RULES[i].fs, fs))
			return &LABEL_RULES[i];
	return NULL;
}

static int has_control_chars(const char *label)
{
	for (const unsigned char *p = (const unsigned char *)label; *p; p++)
		if (*p < ' ' || *p == 0x7f)
			return 1;
	return 0;
}

static int is_fat_label(const char *label)
{
	for (const unsigned char *p = (const unsigned char *)label; *p; p++)
		if (*p > 0x7e || strchr(FAT_FORBIDDEN, *p))
			return 0;
	return label[0] != ' ';
}

const char *check_label(const char *fs, const char *label)
{
	const struct label_rule *r = find_label_rule(fs);
	if (!r)
		return "unsupported_fs";
	size_t length = r->unit == BYTES ? strlen(label) : count_utf8(label);
	if (length > r->max)
		return "label_too_long";
	return has_control_chars(label) || (r->is_fat && !is_fat_label(label)) ? "label_invalid" : NULL;
}

/* ---- the format tools ------------------------------------------------------------------ */

struct tool_call {
	const char *argv[MAX_ARGS];
	int argc;
	char fat_label[16];
};

static void add_arg(struct tool_call *c, const char *arg)
{
	if (c->argc < MAX_ARGS - 1)
		c->argv[c->argc++] = arg;
	c->argv[c->argc] = NULL;
}

static void add_label(struct tool_call *c, const char *flag, const char *label)
{
	if (!*label)
		return;
	add_arg(c, flag);
	add_arg(c, label);
}

typedef void (*tool_builder)(const struct sys_env *env, const struct partition_info *p, const char *dev,
			     const char *label, struct tool_call *c);

/* The root folder belongs to the first Linux user, whom Disks' mounts show as Files' own. */
static void build_ext4(const struct sys_env *env, const struct partition_info *p, const char *dev, const char *label,
		       struct tool_call *c)
{
	(void)p;
	add_arg(c, env->mke2fs);
	add_arg(c, "-F");
	add_arg(c, "-q");
	add_arg(c, "-t");
	add_arg(c, "ext4");
	add_arg(c, "-E");
	add_arg(c, LINUX_OWNER);
	/* fs-verity: Android installs and updates apps with verified files (the Play Store's too, #123), and an
	 * ext4 without the feature answers "Operation not supported" when Android's data is on it. */
	add_arg(c, "-O");
	add_arg(c, "verity");
	add_label(c, "-L", label);
	add_arg(c, dev);
}

static void build_exfat(const struct sys_env *env, const struct partition_info *p, const char *dev, const char *label,
			struct tool_call *c)
{
	(void)p;
	add_arg(c, env->mkfs_exfat);
	add_label(c, "-L", label);
	add_arg(c, dev);
}

/* mkntfs reads the sector size and the partition's first sector (kept in the boot sector) itself. */
static void build_ntfs(const struct sys_env *env, const struct partition_info *p, const char *dev, const char *label,
		       struct tool_call *c)
{
	(void)p;
	add_arg(c, env->mkfs_ntfs);
	add_arg(c, "-Q");
	add_arg(c, "-F");
	add_label(c, "-L", label);
	add_arg(c, dev);
}

/* FAT32 needs at least 65525 clusters. newfs_msdos uses 16 KiB clusters whatever the size, which
 * leaves a 100 to 600 MiB EFI partition with too few, and the format fails (#1). The cluster size
 * follows Microsoft's own table instead: 512 bytes up to 260 MiB, then 4, 8, 16 and 32 KiB. */
static const struct {
	unsigned long long up_to;
	const char *bytes;
} FAT32_CLUSTERS[] = {
	{ 260ull << 20, "512" }, { 8ull << 30, "4096" }, { 16ull << 30, "8192" },
	{ 32ull << 30, "16384" }, { ~0ull, "32768" },
};

static const char *fat32_cluster_bytes(unsigned long long size)
{
	size_t i = 0;
	while (size > FAT32_CLUSTERS[i].up_to)
		i++;
	return FAT32_CLUSTERS[i].bytes;
}

/* FAT32 below 64 MiB is not valid; small partitions get FAT16, as other systems do. */
static void build_fat(const struct sys_env *env, const struct partition_info *p, const char *dev, const char *label,
		      struct tool_call *c)
{
	size_t n = 0;
	int fat32 = p->size >= FAT32_MIN_BYTES;
	for (; label[n] && n < FAT_LABEL_MAX; n++)
		c->fat_label[n] = (char)(label[n] >= 'a' && label[n] <= 'z' ? label[n] - 32 : label[n]);
	c->fat_label[n] = 0;
	add_arg(c, env->newfs_msdos);
	add_arg(c, "-F");
	add_arg(c, fat32 ? "32" : "16");
	if (fat32) {
		add_arg(c, "-b");
		add_arg(c, fat32_cluster_bytes(p->size));
	}
	add_arg(c, "-A");
	add_arg(c, "-O");
	add_arg(c, "android");
	add_label(c, "-L", c->fat_label);
	add_arg(c, dev);
}

static void build_f2fs(const struct sys_env *env, const struct partition_info *p, const char *dev, const char *label,
		       struct tool_call *c)
{
	(void)p;
	add_arg(c, env->make_f2fs);
	add_arg(c, "-f");
	add_arg(c, "-q");
	add_label(c, "-l", label);
	add_arg(c, dev);
}

static void build_btrfs(const struct sys_env *env, const struct partition_info *p, const char *dev, const char *label,
			struct tool_call *c)
{
	(void)p;
	add_arg(c, env->mkfs_btrfs);
	add_arg(c, "-f");
	add_label(c, "-L", label);
	add_arg(c, dev);
}

/* tool: offset of the tool's path in sys_env, to offer a format only when the system has its tool. */
static const struct {
	const char *fs;
	tool_builder build;
	size_t tool;
} FORMATS[] = {
	{ "ext4", build_ext4, offsetof(struct sys_env, mke2fs) },
	{ "exfat", build_exfat, offsetof(struct sys_env, mkfs_exfat) },
	{ "ntfs", build_ntfs, offsetof(struct sys_env, mkfs_ntfs) },
	{ "vfat", build_fat, offsetof(struct sys_env, newfs_msdos) },
	{ "f2fs", build_f2fs, offsetof(struct sys_env, make_f2fs) },
	{ "btrfs", build_btrfs, offsetof(struct sys_env, mkfs_btrfs) },
};

static int has_tool(const struct sys_env *env, size_t tool)
{
	return !access(*(const char *const *)((const char *)env + tool), X_OK);
}

void list_formats(const struct sys_env *env, char *out, size_t cap)
{
	size_t n = 0;
	out[0] = 0;
	for (size_t i = 0; i < sizeof FORMATS / sizeof *FORMATS; i++)
		if (has_tool(env, FORMATS[i].tool) && n + strlen(FORMATS[i].fs) + 2 < cap)
			n += (size_t)snprintf(out + n, cap - n, "%s%s", n ? "," : "", FORMATS[i].fs);
}

static tool_builder find_format(const struct sys_env *env, const char *fs)
{
	for (size_t i = 0; i < sizeof FORMATS / sizeof *FORMATS; i++)
		if (!strcmp(FORMATS[i].fs, fs) && has_tool(env, FORMATS[i].tool))
			return FORMATS[i].build;
	return NULL;
}

/* ---- formatting ----------------------------------------------------------------------- */

int wipe_signatures(const char *path, unsigned long long start, unsigned long long size)
{
	static unsigned char zeros[WIPE_BYTES];
	int fd = open(path, O_WRONLY | O_CLOEXEC);
	if (fd < 0)
		return -1;
	unsigned long long head = size < WIPE_BYTES ? size : WIPE_BYTES;
	int failed = write_at(fd, zeros, head, start);
	if (!failed && size > 2ull * WIPE_BYTES)
		failed = write_at(fd, zeros, WIPE_BYTES, start + size - WIPE_BYTES);
	failed = fsync(fd) || failed;
	close(fd);
	return failed ? -1 : 0;
}

int apply_partition_type(const struct sys_env *env, const struct disk_info *d, int number, const char *fs)
{
	static struct part_table t, before;
	char dev[PATH_MAX];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, d->name);
	int fd = open(dev, O_RDWR | O_CLOEXEC);
	int failed = fd < 0 || read_part_table(fd, d->lbs, d->size / d->lbs, &t) || t.kind == TABLE_NONE;
	if (!failed)
		before = t;
	failed = failed || change_type(&t, number, fs);
	if (!failed && memcmp(&t, &before, sizeof t))
		failed = write_part_table(fd, &t, 0);
	if (fd >= 0)
		close(fd);
	return failed ? -1 : 0;
}

/* Nothing else may hold the partition open while it is formatted: O_EXCL fails on a busy device. */
static int is_exclusive(const char *dev)
{
	int fd = open(dev, O_RDONLY | O_EXCL | O_CLOEXEC);
	if (fd < 0)
		return 0;
	close(fd);
	return 1;
}

const char *format_partition(const struct sys_env *env, const struct sys_ops *ops, const struct disk_info *d,
			     const struct partition_info *p, const char *fs, const char *label, step_fn step, void *ctx,
			     char *detail, size_t cap)
{
	tool_builder build = find_format(env, fs);
	struct tool_call call = { 0 };
	char dev[PATH_MAX];
	const char *bad_label = build ? check_label(fs, label) : NULL;
	if (is_protected(p))
		return "protected";
	if (!build || p->is_extended)
		return "unsupported_fs";
	if (bad_label)
		return bad_label;
	if (p->mount_count)
		return "mounted";
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, p->name);
	if (!is_exclusive(dev))
		return "busy";
	step(ctx, "wipe");
	if (wipe_signatures(dev, 0, p->size))
		return "io_error";
	step(ctx, "format");
	build(env, p, dev, label, &call);
	if (ops->run_tool(env, call.argv, detail, cap))
		return "format_failed";
	step(ctx, "type");
	if (p->number > 0 && apply_partition_type(env, d, p->number, fs))
		return "table_failed";
	return NULL;
}

/* ---- labels --------------------------------------------------------------------------- */

typedef const char *(*label_writer)(const struct sys_env *env, const struct sys_ops *ops,
				    const struct partition_info *p, const char *label, char *detail, size_t cap);

static const char *write_with_tune2fs(const struct sys_env *env, const struct sys_ops *ops,
				      const struct partition_info *p, const char *label, char *detail, size_t cap)
{
	char dev[PATH_MAX];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, p->name);
	const char *argv[] = { env->tune2fs, "-L", label, dev, NULL };
	return ops->run_tool(env, argv, detail, cap) ? "label_failed" : NULL;
}

static int set_fs_label(const char *dir, const char *label)
{
	char buf[FSLABEL_MAX] = { 0 };
	snprintf(buf, sizeof buf, "%s", label);
	int fd = open(dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
	int failed = fd < 0 || ioctl(fd, FS_IOC_SETFSLABEL, buf);
	if (fd >= 0)
		close(fd);
	return failed ? -1 : 0;
}

static const char *write_with_ioctl(const struct sys_env *env, const struct sys_ops *ops,
				    const struct partition_info *p, const char *label, char *detail, size_t cap)
{
	(void)detail, (void)cap;
	char dir[PATH_MAX];
	const char *error = mount_private(env, ops, p, dir, sizeof dir);
	if (error)
		return error;
	int failed = set_fs_label(dir, label);
	unmount_private(env, ops, dir);
	return failed ? "label_failed" : NULL;
}

static const char *write_on_device(const struct sys_env *env, const struct partition_info *p, const char *label,
				   int (*write)(int fd, const char *label))
{
	char dev[PATH_MAX];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, p->name);
	int fd = open(dev, O_RDWR | O_EXCL | O_CLOEXEC);
	int failed = fd < 0 || write(fd, label) || fsync(fd);
	if (fd >= 0)
		close(fd);
	return failed ? "label_failed" : NULL;
}

/* exFAT knows FS_IOC_SETFSLABEL only on newer kernels; otherwise the label entry is written directly. */
static const char *write_exfat(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			       const char *label, char *detail, size_t cap)
{
	if (!write_with_ioctl(env, ops, p, label, detail, cap))
		return NULL;
	return write_on_device(env, p, label, write_exfat_label);
}

static const char *write_fat(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			     const char *label, char *detail, size_t cap)
{
	(void)ops, (void)detail, (void)cap;
	return write_on_device(env, p, label, write_fat_label);
}

/* ntfs3 changes the label through its procfs entry, named after the device. */
static const char *write_ntfs(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			      const char *label, char *detail, size_t cap)
{
	(void)detail, (void)cap;
	char dir[PATH_MAX], path[PATH_MAX];
	const char *error = mount_private(env, ops, p, dir, sizeof dir);
	if (error)
		return error;
	snprintf(path, sizeof path, "%s/%s/label", env->ntfs3_proc, p->name);
	int fd = open(path, O_WRONLY | O_CLOEXEC);
	int failed = fd < 0 || write_all(fd, label, strlen(label));
	if (fd >= 0)
		close(fd);
	unmount_private(env, ops, dir);
	return failed ? "label_failed" : NULL;
}

static const struct {
	const char *fs;
	label_writer write;
} LABEL_WRITERS[] = {
	{ "ext4", write_with_tune2fs }, { "btrfs", write_with_ioctl }, { "f2fs", write_with_ioctl },
	{ "exfat", write_exfat },	{ "vfat", write_fat },	       { "ntfs", write_ntfs },
};

const char *label_partition(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			    const char *label, char *detail, size_t cap)
{
	const char *bad_label = check_label(p->fs, label);
	if (is_protected(p))
		return "protected";
	if (bad_label)
		return bad_label;
	if (p->mount_count)
		return "mounted";
	for (size_t i = 0; i < sizeof LABEL_WRITERS / sizeof *LABEL_WRITERS; i++)
		if (!strcmp(LABEL_WRITERS[i].fs, p->fs))
			return LABEL_WRITERS[i].write(env, ops, p, label, detail, cap);
	return "unsupported_fs";
}
