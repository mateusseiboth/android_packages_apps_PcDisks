#include "editing.h"

#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include "parttable.h"
#include "util.h"

#define NODE_TRIES 50
#define NODE_WAIT_US 100000

static const struct {
	const char *name;
	void (*build)(struct part_table *t, unsigned lbs, uint64_t sectors, const uint8_t random[32]);
} TABLE_KINDS[] = {
	{ "gpt", build_gpt },
	{ "mbr", build_mbr },
};

static int open_disk(const struct sys_env *env, const struct disk_info *d, int flags)
{
	char dev[PATH_MAX];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, d->name);
	return open(dev, O_RDWR | O_CLOEXEC | flags);
}

const char *create_table(const struct sys_env *env, const struct sys_ops *ops, const struct disk_list *l,
			 const struct disk_info *d, const char *kind)
{
	static struct part_table t;
	uint8_t random[32];
	void (*build)(struct part_table *, unsigned, uint64_t, const uint8_t *) = NULL;
	for (size_t i = 0; i < sizeof TABLE_KINDS / sizeof *TABLE_KINDS; i++)
		build = !strcmp(TABLE_KINDS[i].name, kind) ? TABLE_KINDS[i].build : build;
	if (!build)
		return "bad_request";
	if (d->holds_install)
		return "protected";
	if (is_disk_busy(l, d->name))
		return "mounted";
	int fd = open_disk(env, d, O_EXCL);
	if (fd < 0)
		return "busy";
	close(fd);
	char dev[PATH_MAX];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, d->name);
	if (ops->fill_random(env, random, sizeof random) || wipe_signatures(dev, 0, d->size))
		return "io_error";
	build(&t, d->lbs, d->size / d->lbs, random);
	fd = open_disk(env, d, O_EXCL);
	int failed = fd < 0 || write_part_table(fd, &t, 1);
	if (fd >= 0)
		close(fd);
	if (failed)
		return "table_failed";
	ops->reread_table(env, d->name);
	return NULL;
}

/* The kernel learns of one partition; when BLKPG is refused and nothing of the disk is in use, the
 * whole table is read again. */
static int tell_kernel(const struct sys_env *env, const struct sys_ops *ops, const struct disk_list *l,
		       const struct disk_info *d, enum part_change change, int number, uint64_t start, uint64_t length)
{
	if (!ops->tell_partition(env, d->name, change, number, start, length))
		return 0;
	return is_disk_busy(l, d->name) ? -1 : ops->reread_table(env, d->name);
}

static int wait_for_node(const struct sys_env *env, const char *name)
{
	char dev[PATH_MAX];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, name);
	for (int i = 0; i < NODE_TRIES; i++) {
		if (!access(dev, F_OK))
			return 0;
		usleep(NODE_WAIT_US);
	}
	return -1;
}

static const char *write_new_partition(const struct sys_env *env, const struct sys_ops *ops, const struct disk_list *l,
				       const struct disk_info *d, uint64_t start, uint64_t size, const char *fs,
				       const char *label, int *number)
{
	static struct part_table t, before;
	uint8_t random[16];
	char dev[PATH_MAX];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, d->name);
	int fd = open_disk(env, d, 0);
	if (fd < 0 || read_part_table(fd, d->lbs, d->size / d->lbs, &t) || t.kind == TABLE_NONE) {
		if (fd >= 0)
			close(fd);
		return "no_table";
	}
	before = t;
	uint64_t first = start / d->lbs, count = size / d->lbs;
	int failed = ops->fill_random(env, random, sizeof random) ||
		     add_partition(&t, first, count, fs, label, random, number);
	if (failed) {
		close(fd);
		return "no_space";
	}
	failed = wipe_signatures(dev, first * d->lbs, count * d->lbs) || write_part_table(fd, &t, 0);
	if (!failed && tell_kernel(env, ops, l, d, PART_ADDED, *number, first * d->lbs, count * d->lbs)) {
		write_part_table(fd, &before, 0); /* the kernel would not see it: leave the disk as it was */
		close(fd);
		return "kernel_busy";
	}
	close(fd);
	return failed ? "table_failed" : NULL;
}

const char *create_partition(const struct sys_env *env, const struct sys_ops *ops, const struct disk_list *l,
			     const struct disk_info *d, uint64_t start, uint64_t size, const char *fs, const char *label,
			     step_fn step, void *ctx, char *part, size_t part_cap, char *detail, size_t cap)
{
	const char *error = check_label(fs, label);
	int number = 0;
	if (error)
		return error;
	if (d->table == TABLE_NONE)
		return "no_table";
	step(ctx, "table");
	error = write_new_partition(env, ops, l, d, start, size, fs, label, &number);
	if (error)
		return error;
	struct partition_info p = { .number = number, .start = start / d->lbs * d->lbs, .size = size / d->lbs * d->lbs };
	snprintf(p.disk, sizeof p.disk, "%s", d->name);
	build_partition_name(p.name, sizeof p.name, d->name, number);
	snprintf(part, part_cap, "%s", p.name);
	if (wait_for_node(env, p.name))
		return "node_missing";
	return format_partition(env, ops, d, &p, fs, label, step, ctx, detail, cap);
}

const char *delete_partition(const struct sys_env *env, const struct sys_ops *ops, const struct disk_list *l,
			     const struct disk_info *d, const struct partition_info *p)
{
	static struct part_table t;
	char dev[PATH_MAX];
	if (is_protected(p))
		return "protected";
	if (p->mount_count)
		return "mounted";
	if (!p->number || p->is_logical)
		return "read_only_entry";
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, p->name);
	int fd = open_disk(env, d, 0);
	int failed = fd < 0 || read_part_table(fd, d->lbs, d->size / d->lbs, &t) || remove_partition(&t, p->number);
	if (failed) {
		if (fd >= 0)
			close(fd);
		return "read_only_entry";
	}
	if (!p->is_extended)
		wipe_signatures(dev, 0, p->size < 1024 * 1024 ? p->size : 1024 * 1024);
	failed = write_part_table(fd, &t, 0);
	close(fd);
	if (failed)
		return "table_failed";
	return tell_kernel(env, ops, l, d, PART_REMOVED, p->number, 0, 0) ? "kernel_busy" : NULL;
}
