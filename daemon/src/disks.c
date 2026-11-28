#include "disks.h"

#include <ctype.h>
#include <dirent.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/statvfs.h>
#include <unistd.h>

#include "fsprobe.h"
#include "luks.h"
#include "util.h"

#define ESP_GUID "C12A7328-F81F-11D2-BA4B-00A0C93EC93B"
#define MBR_ESP 0xef

#define LOOP_TAG "pcdisks:"

/* The listing's sys_ops: loop devices are listed only when Disks attached them. */
static const struct sys_ops *LIST_OPS;

static int is_our_loop(const struct sys_env *env, const char *name, char *image, size_t cap)
{
	char tag[96];
	if (strncmp(name, "loop", 4) || !LIST_OPS || LIST_OPS->read_loop_name(env, name, tag, sizeof tag) ||
	    strncmp(tag, LOOP_TAG, strlen(LOOP_TAG)))
		return 0;
	snprintf(image, cap, "%s", tag + strlen(LOOP_TAG));
	return 1;
}

static int is_candidate(const char *name)
{
	static const char *const SKIPPED[] = { "loop", "ram", "zram", "dm-", "md", "fd", "nbd", "zd" };
	for (size_t i = 0; i < sizeof SKIPPED / sizeof *SKIPPED; i++)
		if (!strncmp(name, SKIPPED[i], strlen(SKIPPED[i])))
			return 0;
	return !strstr(name, "boot") && !strstr(name, "rpmb");
}

static void build_sys_path(char *out, size_t cap, const struct sys_env *env, const char *name, const char *file)
{
	snprintf(out, cap, "%s/class/block/%s/%s", env->sysfs, name, file);
}

static int has_sys_file(const struct sys_env *env, const char *name, const char *file)
{
	char path[PATH_MAX];
	build_sys_path(path, sizeof path, env, name, file);
	return is_file(path);
}

static unsigned long long read_sys_u64(const struct sys_env *env, const char *name, const char *file,
				       unsigned long long fallback)
{
	char path[PATH_MAX];
	unsigned long long v = fallback;
	build_sys_path(path, sizeof path, env, name, file);
	return read_u64(path, &v) ? fallback : v;
}

static void read_sys_text(const struct sys_env *env, const char *name, const char *file, char *out, size_t cap)
{
	char path[PATH_MAX];
	build_sys_path(path, sizeof path, env, name, file);
	if (read_text(path, out, cap))
		out[0] = 0;
	size_t start = strspn(out, " ");
	memmove(out, out + start, strlen(out + start) + 1);
}

void build_partition_name(char *out, size_t cap, const char *disk, int number)
{
	size_t n = strlen(disk);
	snprintf(out, cap, "%s%s%d", disk, n && isdigit((unsigned char)disk[n - 1]) ? "p" : "", number);
}

/* ---- the disk ------------------------------------------------------------------------- */

/* The bus, from where the device sits in sysfs; USB first, since a USB bridge also shows SCSI or ATA. */
static void read_transport(const struct sys_env *env, struct disk_info *d)
{
	static const struct {
		const char *mark, *transport;
	} MARKS[] = { { "/block/sr", "optical" }, { "/block/loop", "loop" }, { "/usb", "usb" }, { "/nvme", "nvme" }, { "/mmc", "mmc" }, { "/virtio", "virtio" },
		      { "/ata", "sata" }, { "/host", "scsi" } };
	char path[PATH_MAX], real[PATH_MAX];
	snprintf(path, sizeof path, "%s/class/block/%s", env->sysfs, d->name);
	snprintf(d->transport, sizeof d->transport, "other");
	if (!realpath(path, real))
		return;
	for (size_t i = 0; i < sizeof MARKS / sizeof *MARKS; i++) {
		if (!strstr(real, MARKS[i].mark))
			continue;
		snprintf(d->transport, sizeof d->transport, "%s", MARKS[i].transport);
		return;
	}
}

/* SCSI's unit serial number page: 4 header bytes, then the text. */
static void read_vpd_serial(const struct sys_env *env, const char *name, char *out, size_t cap)
{
	char path[PATH_MAX];
	unsigned char page[96];
	build_sys_path(path, sizeof path, env, name, "device/vpd_pg80");
	FILE *f = fopen(path, "rb");
	size_t n = f ? fread(page, 1, sizeof page, f) : 0;
	if (f)
		fclose(f);
	size_t len = n > 4 ? (page[3] < n - 4 ? page[3] : n - 4) : 0;
	size_t i = 0;
	for (size_t k = 4; k < 4 + len && i + 1 < cap; k++)
		if (isprint(page[k]) && !(page[k] == ' ' && i == 0))
			out[i++] = (char)page[k];
	out[i] = 0;
	for (; i && out[i - 1] == ' '; i--)
		out[i - 1] = 0;
}

static void read_identity(const struct sys_env *env, struct disk_info *d)
{
	read_sys_text(env, d->name, "device/model", d->model, sizeof d->model);
	if (!*d->model)
		read_sys_text(env, d->name, "device/name", d->model, sizeof d->model); /* MMC */
	read_sys_text(env, d->name, "device/vendor", d->vendor, sizeof d->vendor);
	if (!strcmp(d->vendor, "ATA"))
		d->vendor[0] = 0; /* SATA disks behind libata all say ATA */
	read_sys_text(env, d->name, "device/serial", d->serial, sizeof d->serial);
	if (!*d->serial)
		read_vpd_serial(env, d->name, d->serial, sizeof d->serial);
}

static void read_disk(const struct sys_env *env, const char *name, struct disk_info *d)
{
	*d = (struct disk_info){ 0 };
	snprintf(d->name, sizeof d->name, "%.31s", name);
	read_identity(env, d);
	read_transport(env, d);
	d->size = read_sys_u64(env, name, "size", 0) * 512;
	d->lbs = (unsigned)read_sys_u64(env, name, "queue/logical_block_size", 512);
	d->rotational = (int)read_sys_u64(env, name, "queue/rotational", 0);
	d->removable = (int)read_sys_u64(env, name, "removable", 0);
	d->read_only = (int)read_sys_u64(env, name, "ro", 0);
	d->is_optical = !strncmp(name, "sr", 2);
	d->is_loop = is_our_loop(env, name, d->image, sizeof d->image);
	d->has_media = d->size > 0;
}

/* ---- partitions ----------------------------------------------------------------------- */

static void read_dev_numbers(const struct sys_env *env, const char *name, unsigned *major, unsigned *minor)
{
	char text[32];
	read_sys_text(env, name, "dev", text, sizeof text);
	if (sscanf(text, "%u:%u", major, minor) != 2)
		*major = *minor = 0;
}

static void apply_table_entry(struct partition_info *p, const struct part_table *t)
{
	const struct part_entry *e = find_entry(t, p->number);
	if (!e)
		return;
	p->is_logical = e->is_logical;
	p->is_extended = e->is_extended;
	/* The kernel's node of an extended partition covers only its first boot record (1 kB): the table
	 * says how far it really goes. */
	if (e->is_extended) {
		p->start = e->start * t->lbs;
		p->size = e->size * t->lbs;
	}
	snprintf(p->part_name, sizeof p->part_name, "%s", e->name);
	if (t->kind == TABLE_GPT)
		format_guid(e->type, p->type, sizeof p->type);
	else
		snprintf(p->type, sizeof p->type, "0x%02x", e->mbr_type);
	p->is_esp = !strcmp(p->type, ESP_GUID) || e->mbr_type == MBR_ESP;
	p->attrs = e->attrs;
	p->is_boot = e->is_boot;
}

/* Btrfs shows an anonymous device in mountinfo: its source path tells the partition. */
static int is_mount_of(const struct mount *m, const struct partition_info *p)
{
	char real[PATH_MAX];
	if (m->major)
		return m->major == p->major && m->minor == p->minor;
	const char *base = realpath(m->source, real) ? strrchr(real, '/') + 1 : strrchr(m->source, '/');
	return base && !strcmp(base + (*base == '/'), p->name);
}

static int rank_mount(const struct sys_env *env, const char *point)
{
	size_t n = strlen(env->mount_root);
	if (!strncmp(point, env->mount_root, n) && point[n] == '/')
		return 3;
	return !strncmp(point, "/mnt/media_rw/", 14) ? 2 : 1;
}

static void apply_mounts(const struct sys_env *env, const struct mount_table *mounts, struct partition_info *p)
{
	int best = 0;
	for (int i = 0; i < mounts->count; i++) {
		const struct mount *m = &mounts->items[i];
		if (!is_mount_of(m, p))
			continue;
		p->mount_count++;
		p->is_system |= is_system_point(m->point);
		int rank = rank_mount(env, m->point);
		p->is_ours |= rank == 3;
		p->is_vold |= rank == 2;
		if (rank <= best)
			continue;
		best = rank;
		snprintf(p->mount, sizeof p->mount, "%s", m->point);
	}
	struct statvfs st;
	if (!*p->mount || statvfs(p->mount, &st))
		return;
	p->has_space = 1;
	p->avail = (uint64_t)st.f_bavail * st.f_frsize;
	p->used = ((uint64_t)st.f_blocks - st.f_bfree) * st.f_frsize;
}

static void probe_partition(const struct sys_env *env, struct partition_info *p)
{
	char dev[PATH_MAX];
	struct fs_info fs;
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, p->name);
	probe_device(dev, &fs);
	snprintf(p->fs, sizeof p->fs, "%s", fs.type);
	snprintf(p->label, sizeof p->label, "%s", fs.label);
	snprintf(p->uuid, sizeof p->uuid, "%s", fs.uuid);
}

static void read_partition(const struct sys_env *env, const struct mount_table *mounts, const struct part_table *t,
			   const char *disk, const char *name, struct partition_info *p)
{
	*p = (struct partition_info){ 0 };
	snprintf(p->name, sizeof p->name, "%.31s", name);
	snprintf(p->disk, sizeof p->disk, "%.31s", disk);
	p->number = strcmp(name, disk) ? (int)read_sys_u64(env, name, "partition", 0) : 0;
	p->start = p->number ? read_sys_u64(env, name, "start", 0) * 512 : 0;
	p->size = read_sys_u64(env, name, "size", 0) * 512;
	read_dev_numbers(env, name, &p->major, &p->minor);
	if (t)
		apply_table_entry(p, t);
	if (!p->is_extended)
		probe_partition(env, p);
	else
		snprintf(p->fs, sizeof p->fs, "extended");
	apply_mounts(env, mounts, p);
}

/* ---- the whole machine ---------------------------------------------------------------- */

static int compare_names(const void *a, const void *b) { return strcmp((const char *)a, (const char *)b); }

/* Names of entries of dir accepted by keep, sorted. */
static int list_names(const char *dir, int (*keep)(const struct sys_env *, const char *), const struct sys_env *env,
		      char names[][32], int max)
{
	int n = 0;
	DIR *d = opendir(dir);
	for (struct dirent *e; d && (e = readdir(d)) && n < max;)
		if (e->d_name[0] != '.' && strlen(e->d_name) < 32 && keep(env, e->d_name))
			snprintf(names[n++], 32, "%.31s", e->d_name);
	if (d)
		closedir(d);
	qsort(names, (size_t)n, 32, compare_names);
	return n;
}

/* Optical drives and card readers are listed without media too; loop devices only when Disks attached them. */
static int is_listed_disk(const struct sys_env *env, const char *name)
{
	char image[96];
	if (has_sys_file(env, name, "partition"))
		return 0;
	if (!strncmp(name, "loop", 4))
		return is_our_loop(env, name, image, sizeof image) && read_sys_u64(env, name, "size", 0) > 0;
	return is_candidate(name) &&
	       (read_sys_u64(env, name, "size", 0) > 0 || read_sys_u64(env, name, "removable", 0) || !strncmp(name, "sr", 2));
}

static int is_holder_entry(const struct sys_env *env, const char *name)
{
	(void)env;
	return !strncmp(name, "dm-", 3);
}

static void read_luks_state(const struct sys_env *env, struct partition_info *p)
{
	char dev[PATH_MAX];
	struct luks_header h;
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, p->name);
	int fd = open(dev, O_RDONLY | O_CLOEXEC);
	if (fd >= 0 && !read_luks_header(fd, &h))
		p->luks_version = h.version;
	if (fd >= 0)
		close(fd);
}

static int is_partition_entry(const struct sys_env *env, const char *name)
{
	return has_sys_file(env, name, "partition");
}

static void add_gaps(struct disk_list *l, const struct disk_info *d, const struct part_table *t)
{
	struct gap gaps[GAP_MAX];
	int n = find_logical_gaps(t, gaps, find_gaps(t, gaps, GAP_MAX), GAP_MAX);
	for (int i = 0; i < n && l->gap_count < GAP_MAX; i++) {
		struct gap_info *g = &l->gaps[l->gap_count++];
		*g = (struct gap_info){ .start = gaps[i].start * t->lbs, .size = gaps[i].size * t->lbs, .in_extended = gaps[i].in_extended };
		memcpy(g->disk, d->name, sizeof g->disk);
	}
}

#define MAX_DEPTH 2

/* Volumes the kernel stacks on a partition (an open LUKS volume, LVM logical volumes): its sysfs holders. */
static void add_children(const struct sys_env *env, const struct mount_table *mounts, struct disk_list *l,
			 struct partition_info *parent, int depth)
{
	char dir[PATH_MAX], names[8][32], path[PATH_MAX];
	if (!strcmp(parent->fs, "luks"))
		read_luks_state(env, parent);
	snprintf(dir, sizeof dir, "%s/class/block/%s/holders", env->sysfs, parent->name);
	int n = depth < MAX_DEPTH ? list_names(dir, is_holder_entry, env, names, 8) : 0;
	for (int i = 0; i < n && l->part_count < PARTITION_MAX; i++) {
		char parent_name[32];
		snprintf(parent_name, sizeof parent_name, "%s", parent->name);
		struct partition_info *c = &l->parts[l->part_count++];
		read_partition(env, mounts, NULL, parent->disk, names[i], c);
		c->number = -1;
		snprintf(c->parent, sizeof c->parent, "%s", parent_name);
		snprintf(path, sizeof path, "%s/class/block/%s/dm/name", env->sysfs, names[i]);
		if (read_text(path, c->mapping, sizeof c->mapping))
			c->mapping[0] = 0;
		parent->is_unlocked = 1;
		add_children(env, mounts, l, c, depth + 1);
	}
}

static void read_table(const struct sys_env *env, struct disk_info *d, struct part_table *t)
{
	char dev[PATH_MAX];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, d->name);
	int fd = open(dev, O_RDONLY | O_CLOEXEC);
	if (fd < 0 || read_part_table(fd, d->lbs, d->size / d->lbs, t))
		memset(t, 0, sizeof *t);
	if (fd >= 0)
		close(fd);
	d->table = t->kind;
}

static void add_disk(const struct sys_env *env, const struct mount_table *mounts, struct disk_list *l, const char *name)
{
	static struct part_table table;
	static char parts[PART_MAX][32];
	char dir[PATH_MAX];
	struct disk_info *d = &l->disks[l->disk_count++];
	read_disk(env, name, d);
	read_table(env, d, &table);
	snprintf(dir, sizeof dir, "%s/class/block/%s", env->sysfs, name);
	int n = list_names(dir, is_partition_entry, env, parts, PART_MAX);
	d->has_partitions = n > 0;
	for (int i = 0; i < n && l->part_count < PARTITION_MAX; i++) {
		read_partition(env, mounts, &table, name, parts[i], &l->parts[l->part_count++]);
		add_children(env, mounts, l, &l->parts[l->part_count - 1], 0);
	}
	if (!n && table.kind == TABLE_NONE && l->part_count < PARTITION_MAX) {
		struct partition_info *whole = &l->parts[l->part_count];
		read_partition(env, mounts, NULL, name, name, whole);
		l->part_count += strcmp(whole->fs, "unknown") || whole->mount_count ? 1 : 0;
		if (l->part_count && &l->parts[l->part_count - 1] == whole)
			add_children(env, mounts, l, whole, 0);
	}
	add_gaps(l, d, &table);
}

/* A volume inside a partition that the system uses makes the partition used too. */
static void apply_parent_marks(struct disk_list *l)
{
	for (int round = 0; round < MAX_DEPTH; round++)
		for (int i = 0; i < l->part_count; i++) {
			const struct partition_info *c = &l->parts[i];
			struct partition_info *p = (struct partition_info *)find_listed_partition(l, c->parent);
			if (!*c->parent || !p)
				continue;
			p->is_system |= c->is_system || c->is_install;
			p->is_install |= c->is_install;
		}
}

static void apply_install_mark(struct disk_list *l)
{
	for (int i = 0; *l->install && i < l->part_count; i++) {
		struct partition_info *p = &l->parts[i];
		p->is_install = !strcmp(p->name, l->install);
		for (int k = 0; p->is_install && k < l->disk_count; k++)
			l->disks[k].holds_install |= !strcmp(l->disks[k].name, p->disk);
	}
}

int find_disks(const struct sys_env *env, const struct sys_ops *ops, struct disk_list *out)
{
	static struct mount_table mounts;
	static char names[DISK_MAX][32];
	char dir[PATH_MAX];
	memset(out, 0, sizeof *out);
	LIST_OPS = ops;
	read_mounts(env, &mounts);
	if (find_install_partition(env, ops, &mounts, out->install, sizeof out->install))
		out->install[0] = 0;
	snprintf(dir, sizeof dir, "%s/class/block", env->sysfs);
	int n = list_names(dir, is_listed_disk, env, names, DISK_MAX);
	for (int i = 0; i < n; i++)
		add_disk(env, &mounts, out, names[i]);
	apply_install_mark(out);
	apply_parent_marks(out);
	return 0;
}

const struct disk_info *find_disk(const struct disk_list *l, const char *name)
{
	for (int i = 0; name && i < l->disk_count; i++)
		if (!strcmp(l->disks[i].name, name))
			return &l->disks[i];
	return NULL;
}

const struct partition_info *find_listed_partition(const struct disk_list *l, const char *name)
{
	for (int i = 0; name && i < l->part_count; i++)
		if (!strcmp(l->parts[i].name, name))
			return &l->parts[i];
	return NULL;
}

int is_protected(const struct partition_info *p)
{
	return p->is_install || p->is_system;
}

int is_disk_busy(const struct disk_list *l, const char *disk)
{
	for (int i = 0; i < l->part_count; i++)
		if (!strcmp(l->parts[i].disk, disk) &&
		    (l->parts[i].mount_count || is_protected(&l->parts[i]) || l->parts[i].is_unlocked))
			return 1;
	return 0;
}
