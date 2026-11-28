#include "server.h"

#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <unistd.h>

#include "config.h"
#include "disks.h"
#include "editing.h"
#include "formatting.h"
#include "fstools.h"
#include "health.h"
#include "jobs.h"
#include "luks.h"
#include "mounting.h"
#include "proto.h"
#include "util.h"

struct request {
	struct server *s;
	const struct msg *m;
	reply_fn reply;
	void *ctx;
	struct line *ok;  /* the closing OK line, which some requests give fields */
	int fd;           /* the file that came with the line (images), or -1 */
	char detail[512]; /* a tool's output when it failed */
};

static struct disk_list LIST;
static struct config CONFIG;

void server_init(struct server *s, const struct sys_env *env, const struct sys_ops *ops, unsigned caller)
{
	*s = (struct server){ .env = env, .ops = ops, .caller = caller };
}

static int send_line(const struct request *q, struct line *l) { return q->reply(q->ctx, line_end(l)); }

static void refresh(const struct request *q)
{
	find_disks(q->s->env, q->s->ops, &LIST);
	read_config(q->s->env, &CONFIG);
}

static const struct partition_info *find_requested_partition(const struct request *q)
{
	refresh(q);
	return find_listed_partition(&LIST, find_field(q->m, "part"));
}

static const struct disk_info *find_requested_disk(const struct request *q)
{
	refresh(q);
	return find_disk(&LIST, find_field(q->m, "disk"));
}

static const char *find_text(const struct request *q, const char *key)
{
	const char *v = find_field(q->m, key);
	return v ? v : "";
}

/* One change at a time per disk, whatever connection asks. */
static int lock_disk(const struct request *q, const char *disk)
{
	char dev[PATH_MAX];
	snprintf(dev, sizeof dev, "%s/%s", q->s->env->dev_dir, disk);
	int fd = open(dev, O_RDONLY | O_CLOEXEC);
	if (fd >= 0 && flock(fd, LOCK_EX | LOCK_NB)) {
		close(fd);
		return -2;
	}
	return fd;
}

static void unlock_disk(int fd)
{
	if (fd >= 0)
		close(fd);
}

static void on_step(void *ctx, const char *step)
{
	const struct request *q = ctx;
	struct line l;
	line_begin(&l, "STEP");
	line_add(&l, "step", step);
	send_line(q, &l);
}

/* ---- listing -------------------------------------------------------------------------- */

static const char *table_name(enum table_kind kind)
{
	static const char *const NAMES[] = { [TABLE_NONE] = "none", [TABLE_MBR] = "mbr", [TABLE_GPT] = "gpt" };
	return NAMES[kind];
}

static void send_disk(const struct request *q, const struct disk_info *d)
{
	struct line l;
	line_begin(&l, "DISK");
	line_add(&l, "name", d->name);
	line_add(&l, "model", d->model);
	line_add(&l, "vendor", d->vendor);
	line_add(&l, "serial", d->serial);
	line_add(&l, "transport", d->transport);
	line_add_u64(&l, "size", d->size);
	line_add_u64(&l, "lbs", d->lbs);
	line_add_u64(&l, "rotational", (unsigned long long)d->rotational);
	line_add_u64(&l, "removable", (unsigned long long)d->removable);
	line_add_u64(&l, "read_only", (unsigned long long)d->read_only);
	line_add(&l, "table", table_name(d->table));
	line_add_u64(&l, "install", (unsigned long long)d->holds_install);
	line_add_u64(&l, "optical", (unsigned long long)d->is_optical);
	line_add_u64(&l, "loop", (unsigned long long)d->is_loop);
	line_add_u64(&l, "media", (unsigned long long)d->has_media);
	line_add(&l, "image", d->image);
	send_line(q, &l);
}

static void send_partition(const struct request *q, const struct partition_info *p)
{
	struct line l;
	line_begin(&l, "PART");
	line_add(&l, "name", p->name);
	line_add(&l, "disk", p->disk);
	line_add_u64(&l, "number", (unsigned long long)p->number);
	char dev[24];
	snprintf(dev, sizeof dev, "%u:%u", p->major, p->minor);
	line_add(&l, "dev", dev);
	line_add_u64(&l, "start", p->start);
	line_add_u64(&l, "size", p->size);
	line_add(&l, "fs", p->fs);
	line_add(&l, "label", p->label);
	line_add(&l, "uuid", p->uuid);
	line_add(&l, "type", p->type);
	line_add(&l, "part_name", p->part_name);
	line_add(&l, "mount", p->mount);
	line_add_u64(&l, "mounts", (unsigned long long)p->mount_count);
	line_add_u64(&l, "ours", (unsigned long long)p->is_ours);
	line_add_u64(&l, "vold", (unsigned long long)p->is_vold);
	line_add_u64(&l, "system", (unsigned long long)p->is_system);
	line_add_u64(&l, "install", (unsigned long long)p->is_install);
	line_add_u64(&l, "logical", (unsigned long long)p->is_logical);
	line_add_u64(&l, "extended", (unsigned long long)p->is_extended);
	line_add_u64(&l, "esp", (unsigned long long)p->is_esp);
	if (p->has_space) {
		line_add_u64(&l, "used", p->used);
		line_add_u64(&l, "avail", p->avail);
	}
	line_add(&l, "parent", p->parent);
	line_add(&l, "mapping", p->mapping);
	line_add_u64(&l, "luks", (unsigned long long)p->luks_version);
	line_add_u64(&l, "unlocked", (unsigned long long)p->is_unlocked);
	line_add_u64(&l, "attrs", p->attrs);
	line_add_u64(&l, "boot", (unsigned long long)p->is_boot);
	const struct mount_options *o = find_mount_options(&CONFIG, p->uuid);
	if (o) {
		line_add_u64(&l, "auto", (unsigned long long)o->automount);
		line_add_u64(&l, "read_only_option", (unsigned long long)o->read_only);
		line_add(&l, "mount_name", o->name);
	}
	send_line(q, &l);
}

static void send_gap(const struct request *q, const struct gap_info *g)
{
	struct line l;
	line_begin(&l, "FREE");
	line_add(&l, "disk", g->disk);
	line_add_u64(&l, "start", g->start);
	line_add_u64(&l, "size", g->size);
	line_add_u64(&l, "extended", (unsigned long long)g->in_extended);
	send_line(q, &l);
}

static const char *handle_hello(const struct request *q)
{
	line_add_u64(q->ok, "version", PROTOCOL_VERSION);
	return NULL;
}

static const char *handle_list(const struct request *q)
{
	refresh(q);
	for (int i = 0; i < LIST.disk_count; i++)
		send_disk(q, &LIST.disks[i]);
	for (int i = 0; i < LIST.part_count; i++)
		send_partition(q, &LIST.parts[i]);
	for (int i = 0; i < LIST.gap_count; i++)
		send_gap(q, &LIST.gaps[i]);
	char formats[128];
	list_formats(q->s->env, formats, sizeof formats);
	line_add(q->ok, "formats", formats);
	return NULL;
}

/* ---- mounting ------------------------------------------------------------------------- */

static const char *handle_mount(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	const struct disk_info *d = p ? find_disk(&LIST, p->disk) : NULL;
	char path[PATH_MAX];
	if (!p || !d)
		return "not_found";
	const struct mount_options *o = find_mount_options(&CONFIG, p->uuid);
	int read_only = d->read_only || !strcmp(find_text(q, "read_only"), "1") || (o && o->read_only);
	const char *error = mount_partition(q->s->env, q->s->ops, p, o ? o->name : NULL, read_only, q->s->caller, path,
					    sizeof path);
	if (!error)
		line_add(q->ok, "path", path);
	return error;
}

static const char *handle_unmount(const struct request *q)
{
	const char *path = find_field(q->m, "path");
	const struct partition_info *p = find_requested_partition(q);
	if (path)
		return unmount_path(q->s->env, q->s->ops, &LIST, path);
	return p ? unmount_partition(q->s->env, q->s->ops, p) : "not_found";
}

/* ---- changes -------------------------------------------------------------------------- */

/* LUKS1 with ext4 inside: the header, then the open volume formatted, then closed again. */
static const char *format_encrypted(const struct request *q, const struct disk_info *d, const struct partition_info *p)
{
	const struct sys_env *env = q->s->env;
	const char *pass = find_text(q, "pass");
	char dev[PATH_MAX], inner[32];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, p->name);
	if (is_protected(p))
		return "protected";
	if (p->mount_count || p->is_unlocked)
		return "mounted";
	if (strlen(pass) < 1)
		return "bad_request";
	on_step((void *)q, "wipe");
	if (wipe_signatures(dev, 0, p->size))
		return "io_error";
	on_step((void *)q, "encrypt");
	const char *error = format_luks(env, q->s->ops, p, pass);
	error = error ? error : unlock_luks(env, q->s->ops, p, pass);
	if (error)
		return error;
	refresh(q);
	struct partition_info volume = { 0 };
	error = find_mapping_device(env, p, inner, sizeof inner) ? "unlock_failed" : NULL;
	if (!error) {
		snprintf(volume.name, sizeof volume.name, "%s", inner);
		snprintf(volume.disk, sizeof volume.disk, "%s", d->name);
		volume.number = -1;
		volume.size = p->size;
		error = format_partition(env, q->s->ops, d, &volume, "ext4", find_text(q, "label"), on_step, (void *)q,
					 (char *)q->detail, sizeof q->detail);
	}
	lock_luks(env, q->s->ops, p);
	if (!error && p->number > 0)
		apply_partition_type(env, d, p->number, "luks");
	return error;
}

static const char *handle_format(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	const struct disk_info *d = p ? find_disk(&LIST, p->disk) : NULL;
	if (!p || !d)
		return "not_found";
	int lock = lock_disk(q, d->name);
	if (lock == -2)
		return "busy";
	const char *error = !strcmp(find_text(q, "fs"), "luks") ? format_encrypted(q, d, p)
				: format_partition(q->s->env, q->s->ops, d, p, find_text(q, "fs"), find_text(q, "label"),
						   on_step, (void *)q, (char *)q->detail, sizeof q->detail);
	unlock_disk(lock);
	return error;
}

static const char *handle_label(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	if (!p)
		return "not_found";
	int lock = lock_disk(q, p->disk);
	if (lock == -2)
		return "busy";
	const char *error = label_partition(q->s->env, q->s->ops, p, find_text(q, "label"), (char *)q->detail,
					    sizeof q->detail);
	unlock_disk(lock);
	return error;
}

static const char *handle_new_table(const struct request *q)
{
	const struct disk_info *d = find_requested_disk(q);
	if (!d)
		return "not_found";
	int lock = lock_disk(q, d->name);
	if (lock == -2)
		return "busy";
	const char *error = create_table(q->s->env, q->s->ops, &LIST, d, find_text(q, "type"));
	unlock_disk(lock);
	return error;
}

static const char *handle_create(const struct request *q)
{
	const struct disk_info *d = find_requested_disk(q);
	unsigned long long start = 0, size = 0;
	char part[32] = "";
	if (!d)
		return "not_found";
	if (find_u64(q->m, "start", &start) || find_u64(q->m, "size", &size))
		return "bad_request";
	int lock = lock_disk(q, d->name);
	if (lock == -2)
		return "busy";
	const char *error = create_partition(q->s->env, q->s->ops, &LIST, d, start, size, find_text(q, "fs"),
					     find_text(q, "label"), on_step, (void *)q, part, sizeof part,
					     (char *)q->detail, sizeof q->detail);
	unlock_disk(lock);
	if (*part)
		line_add(q->ok, "part", part);
	return error;
}

static const char *handle_delete(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	const struct disk_info *d = p ? find_disk(&LIST, p->disk) : NULL;
	if (!p || !d)
		return "not_found";
	int lock = lock_disk(q, d->name);
	if (lock == -2)
		return "busy";
	const char *error = delete_partition(q->s->env, q->s->ops, &LIST, d, p);
	unlock_disk(lock);
	return error;
}

/* ---- health --------------------------------------------------------------------------- */

static void add_known(struct line *l, const char *key, long long value)
{
	if (value >= 0)
		line_add_u64(l, key, (unsigned long long)value);
}

static void send_health(const struct request *q, const struct health *h)
{
	struct line l;
	line_begin(&l, "HEALTH");
	line_add(&l, "kind", h->kind);
	line_add(&l, "status", h->status);
	line_add(&l, "model", h->model);
	line_add(&l, "serial", h->serial);
	line_add(&l, "firmware", h->firmware);
	if (h->temperature > -1000) {
		char t[16];
		snprintf(t, sizeof t, "%d", h->temperature);
		line_add(&l, "temperature", t);
	}
	add_known(&l, "power_on_hours", h->power_on_hours);
	add_known(&l, "life_used", h->life_used);
	add_known(&l, "reallocated", h->reallocated);
	add_known(&l, "pending", h->pending);
	add_known(&l, "uncorrectable", h->uncorrectable);
	add_known(&l, "crc_errors", h->crc_errors);
	add_known(&l, "media_errors", h->media_errors);
	add_known(&l, "error_entries", h->error_entries);
	add_known(&l, "unsafe_shutdowns", h->unsafe_shutdowns);
	add_known(&l, "power_cycles", h->power_cycles);
	add_known(&l, "available_spare", h->available_spare);
	add_known(&l, "spare_threshold", h->spare_threshold);
	add_known(&l, "critical_warning", h->critical_warning);
	line_add_u64(&l, "test_running", (unsigned long long)h->test_running);
	line_add_u64(&l, "test_remaining", (unsigned long long)h->test_remaining);
	if (!strcmp(h->kind, "nvme")) {
		line_add_u64(&l, "bytes_read", h->bytes_read);
		line_add_u64(&l, "bytes_written", h->bytes_written);
	}
	send_line(q, &l);
}

static void send_attr(const struct request *q, const struct smart_attr *a)
{
	struct line l;
	line_begin(&l, "ATTR");
	line_add_u64(&l, "id", (unsigned long long)a->id);
	line_add_u64(&l, "value", (unsigned long long)a->value);
	line_add_u64(&l, "worst", (unsigned long long)a->worst);
	line_add_u64(&l, "threshold", (unsigned long long)a->threshold);
	line_add_u64(&l, "raw", a->raw);
	line_add_u64(&l, "prefail", (unsigned long long)(a->flags & 1));
	send_line(q, &l);
}

static const char *handle_health(const struct request *q)
{
	static struct health h;
	const struct disk_info *d = find_requested_disk(q);
	if (!d)
		return "not_found";
	const char *error = read_health(q->s->env, q->s->ops, d->name, &h);
	if (error)
		return error;
	send_health(q, &h);
	for (int i = 0; i < h.attr_count; i++)
		send_attr(q, &h.attrs[i]);
	for (int i = 0; i < h.test_count; i++) {
		struct line l;
		line_begin(&l, "TEST");
		line_add(&l, "kind", h.tests[i].kind);
		line_add(&l, "result", h.tests[i].result);
		if (h.tests[i].hours >= 0)
			line_add_u64(&l, "hours", (unsigned long long)h.tests[i].hours);
		send_line(q, &l);
	}
	return NULL;
}

/* ---- partitions: edit, resize, check, ownership, options ------------------------------ */

static long long find_signed(const struct request *q, const char *key)
{
	unsigned long long v = 0;
	return find_u64(q->m, key, &v) ? -1 : (long long)v;
}

static const char *handle_edit_part(const struct request *q)
{
	static struct part_table t;
	const struct partition_info *p = find_requested_partition(q);
	const struct disk_info *d = p ? find_disk(&LIST, p->disk) : NULL;
	char dev[PATH_MAX];
	if (!p || !d || p->number <= 0)
		return "not_found";
	if (is_protected(p))
		return "protected";
	struct entry_edit edit = { find_field(q->m, "type"), find_field(q->m, "name"), find_signed(q, "attrs"),
				   (int)find_signed(q, "boot") };
	snprintf(dev, sizeof dev, "%s/%s", q->s->env->dev_dir, d->name);
	int lock = lock_disk(q, d->name);
	int fd = lock == -2 ? -1 : open(dev, O_RDWR | O_CLOEXEC);
	const char *error = lock == -2 ? "busy" : fd < 0 ? "io_error" : NULL;
	error = error ? error : read_part_table(fd, d->lbs, d->size / d->lbs, &t) || t.kind == TABLE_NONE ? "no_table" : NULL;
	error = error ? error : edit_partition(&t, p->number, &edit) ? "bad_request" : write_part_table(fd, &t, 0) ? "table_failed" : NULL;
	if (fd >= 0)
		close(fd);
	unlock_disk(lock);
	return error;
}

static const char *handle_resize_info(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	const struct disk_info *d = p ? find_disk(&LIST, p->disk) : NULL;
	uint64_t min = 0, max = 0;
	if (!p || !d)
		return "not_found";
	const char *error = is_protected(p) ? "protected" : read_resize_limits(q->s->env, q->s->ops, d, p, &min, &max);
	if (!error) {
		line_add_u64(q->ok, "min", min);
		line_add_u64(q->ok, "max", max);
	}
	return error;
}

static const char *handle_resize(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	const struct disk_info *d = p ? find_disk(&LIST, p->disk) : NULL;
	unsigned long long size = 0;
	if (!p || !d)
		return "not_found";
	if (find_u64(q->m, "size", &size))
		return "bad_request";
	int lock = lock_disk(q, d->name);
	if (lock == -2)
		return "busy";
	const char *error = resize_filesystem(q->s->env, q->s->ops, d, p, size, on_step, (void *)q, (char *)q->detail,
					      sizeof q->detail);
	unlock_disk(lock);
	return error;
}

static const char *handle_check(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	char result[16] = "";
	if (!p)
		return "not_found";
	int lock = lock_disk(q, p->disk);
	if (lock == -2)
		return "busy";
	const char *error = check_filesystem(q->s->env, q->s->ops, p, !strcmp(find_text(q, "repair"), "1"), result,
					     sizeof result, (char *)q->detail, sizeof q->detail);
	unlock_disk(lock);
	if (!error)
		line_add(q->ok, "result", result);
	return error;
}

static const char *handle_own(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	return p ? take_ownership(q->s->env, q->s->ops, p, !strcmp(find_text(q, "recursive"), "1")) : "not_found";
}

static const char *handle_set_options(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	struct mount_options o = { .automount = !strcmp(find_text(q, "auto"), "1"),
				   .read_only = !strcmp(find_text(q, "read_only"), "1"),
				   .user = q->s->caller / 100000 };
	if (!p)
		return "not_found";
	if (!*p->uuid)
		return "no_uuid";
	snprintf(o.uuid, sizeof o.uuid, "%s", p->uuid);
	snprintf(o.name, sizeof o.name, "%s", find_text(q, "name"));
	put_mount_options(&CONFIG, &o);
	return save_config(q->s->env, &CONFIG) ? "io_error" : NULL;
}

/* ---- whole devices: images, erase, benchmark ------------------------------------------ */

static int on_progress(void *ctx, uint64_t done, uint64_t total)
{
	const struct request *q = ctx;
	struct line l;
	line_begin(&l, "PROGRESS");
	line_add_u64(&l, "done", done);
	line_add_u64(&l, "total", total);
	return send_line(q, &l);
}

/* A disk (disk=) or a partition (part=) to stream; writing ones may not hold or touch the install or a mount. */
struct target {
	char name[32];
	char disk[32];
	int is_busy, is_protected;
};

static const char *find_target(const struct request *q, struct target *t)
{
	const struct partition_info *p = find_requested_partition(q);
	const struct disk_info *d = p ? NULL : find_disk(&LIST, find_field(q->m, "disk"));
	*t = (struct target){ 0 };
	if (!p && !d)
		return "not_found";
	snprintf(t->name, sizeof t->name, "%s", p ? p->name : d->name);
	snprintf(t->disk, sizeof t->disk, "%s", p ? p->disk : d->name);
	t->is_busy = p ? p->mount_count > 0 || p->is_unlocked : is_disk_busy(&LIST, d->name);
	t->is_protected = p ? is_protected(p) : d->holds_install;
	return NULL;
}

static const char *check_writable(const struct target *t)
{
	return t->is_protected ? "protected" : t->is_busy ? "mounted" : NULL;
}

static void build_target_dev(const struct request *q, const struct target *t, char *out, size_t cap)
{
	snprintf(out, cap, "%s/%s", q->s->env->dev_dir, t->name);
}

static const char *handle_image_save(const struct request *q)
{
	struct target t;
	char dev[PATH_MAX];
	const char *error = find_target(q, &t);
	if (error)
		return error;
	build_target_dev(q, &t, dev, sizeof dev);
	return save_image(dev, q->fd, on_progress, (void *)q);
}

static const char *handle_image_restore(const struct request *q)
{
	struct target t;
	char dev[PATH_MAX];
	const char *error = find_target(q, &t);
	error = error ? error : check_writable(&t);
	if (error)
		return error;
	int lock = lock_disk(q, t.disk);
	if (lock == -2)
		return "busy";
	build_target_dev(q, &t, dev, sizeof dev);
	error = restore_image(dev, q->fd, on_progress, (void *)q);
	unlock_disk(lock);
	if (!strcmp(t.disk, t.name))
		q->s->ops->reread_table(q->s->env, t.disk);
	return error;
}

static const struct {
	const char *mode;
	int is_full;
} ERASE_MODES[] = { { "quick", 0 }, { "zeros", 1 } };

/* quick: old signatures and tables go; zeros: every byte. Then table=gpt/mbr/none. */
static const char *handle_erase(const struct request *q)
{
	struct target t;
	char dev[PATH_MAX];
	int mode = -1;
	for (size_t i = 0; i < sizeof ERASE_MODES / sizeof *ERASE_MODES; i++)
		mode = !strcmp(ERASE_MODES[i].mode, find_text(q, "mode")) ? (int)i : mode;
	const struct disk_info *d = find_requested_disk(q);
	const char *error = mode < 0 ? "bad_request" : find_target(q, &t);
	error = error ? error : check_writable(&t);
	if (error)
		return error;
	int lock = lock_disk(q, d->name);
	if (lock == -2)
		return "busy";
	build_target_dev(q, &t, dev, sizeof dev);
	error = ERASE_MODES[mode].is_full ? write_zeros(dev, on_progress, (void *)q)
					  : wipe_signatures(dev, 0, d->size) ? "io_error" : NULL;
	const char *table = find_text(q, "table");
	if (!error && strcmp(table, "none"))
		error = create_table(q->s->env, q->s->ops, &LIST, d, table);
	if (!error && !strcmp(table, "none"))
		q->s->ops->reread_table(q->s->env, d->name);
	unlock_disk(lock);
	return error;
}

static int on_sample(void *ctx, const struct bench_sample *s)
{
	const struct request *q = ctx;
	struct line l;
	char value[32];
	snprintf(value, sizeof value, "%.3f", s->value);
	line_begin(&l, "SAMPLE");
	line_add(&l, "kind", s->kind);
	line_add_u64(&l, "offset", s->offset);
	line_add(&l, "value", value);
	return send_line(q, &l);
}

static void add_double(struct line *l, const char *key, double v)
{
	char text[32];
	snprintf(text, sizeof text, "%.3f", v);
	line_add(l, key, text);
}

#define BENCH_SAMPLES_MAX 200

static const char *handle_bench(const struct request *q)
{
	struct target t;
	struct bench_result r;
	char dev[PATH_MAX];
	unsigned long long samples = 50;
	int with_writes = !strcmp(find_text(q, "write"), "1");
	const char *error = find_target(q, &t);
	error = error || !with_writes ? error : check_writable(&t);
	if (error)
		return error;
	find_u64(q->m, "samples", &samples);
	build_target_dev(q, &t, dev, sizeof dev);
	error = run_benchmark(dev, samples < 2 || samples > BENCH_SAMPLES_MAX ? 50 : (int)samples, with_writes, on_sample,
			      (void *)q, &r);
	if (!error) {
		add_double(q->ok, "read", r.read_rate);
		add_double(q->ok, "write", r.write_rate);
		add_double(q->ok, "access", r.access_ms);
	}
	return error;
}

/* ---- disk: self-tests, power, eject, power off ---------------------------------------- */

static const char *handle_self_test(const struct request *q)
{
	const struct disk_info *d = find_requested_disk(q);
	return d ? start_self_test(q->s->env, q->s->ops, d->name, find_text(q, "kind")) : "not_found";
}

static void build_disk_id(const struct disk_info *d, char *out, size_t cap)
{
	snprintf(out, cap, "%s/%s", d->model, d->serial);
}

static const char *handle_power(const struct request *q)
{
	const struct disk_info *d = find_requested_disk(q);
	struct power_caps caps;
	char id[160];
	if (!d)
		return "not_found";
	const char *error = read_power_caps(q->s->env, q->s->ops, d->name, &caps);
	if (error)
		return error;
	build_disk_id(d, id, sizeof id);
	const struct power_settings *saved = find_power_settings(&CONFIG, id);
	char standby[16], apm[16];
	snprintf(standby, sizeof standby, "%d", saved ? saved->standby : -1);
	snprintf(apm, sizeof apm, "%d", saved ? saved->apm : -1);
	line_add_u64(q->ok, "has_standby", (unsigned long long)caps.has_standby);
	line_add_u64(q->ok, "has_apm", (unsigned long long)caps.has_apm);
	line_add_u64(q->ok, "apm_level", (unsigned long long)caps.apm_level);
	line_add(q->ok, "standby", standby);
	line_add(q->ok, "apm", apm);
	return NULL;
}

static const char *handle_set_power(const struct request *q)
{
	const struct disk_info *d = find_requested_disk(q);
	struct power_settings p = { .standby = -1, .apm = -1 };
	if (!d)
		return "not_found";
	p.standby = find_field(q->m, "standby") ? atoi(find_field(q->m, "standby")) : -1;
	p.apm = find_field(q->m, "apm") ? atoi(find_field(q->m, "apm")) : -1;
	const char *error = apply_power(q->s->env, q->s->ops, d->name, p.standby, p.apm);
	if (error)
		return error;
	build_disk_id(d, p.disk, sizeof p.disk);
	put_power_settings(&CONFIG, &p);
	return save_config(q->s->env, &CONFIG) ? "io_error" : NULL;
}

static const char *handle_eject(const struct request *q)
{
	const struct disk_info *d = find_requested_disk(q);
	if (!d)
		return "not_found";
	if (is_disk_busy(&LIST, d->name))
		return "mounted";
	return q->s->ops->eject_media(q->s->env, d->name) ? "eject_failed" : NULL;
}

static int write_sys_one(const char *path)
{
	int fd = open(path, O_WRONLY | O_CLOEXEC);
	int failed = fd < 0 || write_all(fd, "1", 1);
	if (fd >= 0)
		close(fd);
	return failed ? -1 : 0;
}

/* The USB device above a disk: the nearest folder with a "remove" file whose name has no ':' (2-1, not 2-1:1.0). */
static int find_usb_device(const char *device, char *out, size_t cap)
{
	char path[PATH_MAX - 16], file[PATH_MAX];
	snprintf(path, sizeof path, "%.4000s", device);
	for (char *slash = strrchr(path, '/'); slash && slash > path; slash = strrchr(path, '/')) {
		snprintf(file, sizeof file, "%s/remove", path);
		if (!strchr(slash + 1, ':') && is_file(file)) {
			snprintf(out, cap, "%s", file);
			return 0;
		}
		*slash = 0;
	}
	return -1;
}

/* SCSI delete flushes and detaches the disk; the USB port's remove then cuts its power. */
static const char *handle_power_off(const struct request *q)
{
	const struct disk_info *d = find_requested_disk(q);
	char path[PATH_MAX], real[PATH_MAX], remove[PATH_MAX];
	if (!d)
		return "not_found";
	if (strcmp(d->transport, "usb"))
		return "bad_request";
	if (d->holds_install)
		return "protected";
	if (is_disk_busy(&LIST, d->name))
		return "mounted";
	snprintf(path, sizeof path, "%s/class/block/%s/device", q->s->env->sysfs, d->name);
	int has_usb = realpath(path, real) && !find_usb_device(real, remove, sizeof remove);
	snprintf(path, sizeof path, "%s/class/block/%s/device/delete", q->s->env->sysfs, d->name);
	if (write_sys_one(path))
		return "power_off_failed";
	if (has_usb)
		write_sys_one(remove);
	return NULL;
}

/* ---- LUKS and disk images ------------------------------------------------------------- */

static const char *handle_unlock(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	if (!p)
		return "not_found";
	if (p->is_unlocked)
		return NULL;
	return unlock_luks(q->s->env, q->s->ops, p, find_text(q, "pass"));
}

static const char *handle_lock(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	if (!p)
		return "not_found";
	for (int i = 0; i < LIST.part_count; i++)
		if (!strcmp(LIST.parts[i].parent, p->name) && LIST.parts[i].mount_count)
			return is_protected(&LIST.parts[i]) ? "protected" : "mounted";
	return lock_luks(q->s->env, q->s->ops, p);
}

static const char *handle_change_pass(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	if (!p)
		return "not_found";
	if (!*find_text(q, "new"))
		return "bad_request";
	return change_luks_passphrase(q->s->env, q->s->ops, p, find_text(q, "old"), find_text(q, "new"));
}

static const char *handle_attach(const struct request *q)
{
	char tag[64], loop[32];
	if (q->fd < 0)
		return "bad_request";
	snprintf(tag, sizeof tag, "pcdisks:%s", find_text(q, "name"));
	if (q->s->ops->attach_loop(q->s->env, q->fd, !strcmp(find_text(q, "read_only"), "1"), tag, loop, sizeof loop))
		return "attach_failed";
	line_add(q->ok, "disk", loop);
	return NULL;
}

static const char *handle_detach(const struct request *q)
{
	const struct disk_info *d = find_requested_disk(q);
	if (!d || !d->is_loop)
		return "not_found";
	if (is_disk_busy(&LIST, d->name))
		return "mounted";
	return q->s->ops->detach_loop(q->s->env, d->name) ? "busy" : NULL;
}

/* ---- dispatch ------------------------------------------------------------------------- */

static const struct {
	const char *word;
	const char *(*handle)(const struct request *);
} HANDLERS[] = {
	{ "HELLO", handle_hello },   { "LIST", handle_list },	{ "MOUNT", handle_mount },
	{ "UNMOUNT", handle_unmount }, { "FORMAT", handle_format }, { "LABEL", handle_label },
	{ "NEW_TABLE", handle_new_table }, { "CREATE", handle_create }, { "DELETE", handle_delete },
	{ "HEALTH", handle_health }, { "EDIT_PART", handle_edit_part }, { "RESIZE_INFO", handle_resize_info },
	{ "RESIZE", handle_resize }, { "CHECK", handle_check }, { "OWN", handle_own },
	{ "SET_OPTIONS", handle_set_options }, { "IMAGE_SAVE", handle_image_save },
	{ "IMAGE_RESTORE", handle_image_restore }, { "ERASE", handle_erase }, { "BENCH", handle_bench },
	{ "SELF_TEST", handle_self_test }, { "POWER", handle_power }, { "SET_POWER", handle_set_power },
	{ "EJECT", handle_eject }, { "POWER_OFF", handle_power_off }, { "UNLOCK", handle_unlock }, { "LOCK", handle_lock },
	{ "CHANGE_PASS", handle_change_pass }, { "ATTACH", handle_attach }, { "DETACH", handle_detach },
};

static const char *dispatch(const struct request *q)
{
	for (size_t i = 0; i < sizeof HANDLERS / sizeof *HANDLERS; i++)
		if (!strcmp(HANDLERS[i].word, q->m->word))
			return HANDLERS[i].handle(q);
	return "bad_request";
}

void handle_line(struct server *s, const char *line, reply_fn reply, void *ctx)
{
	handle_line_with_fd(s, line, -1, reply, ctx);
}

void handle_line_with_fd(struct server *s, const char *line, int fd, reply_fn reply, void *ctx)
{
	static struct msg m;
	static struct request q;
	struct line ok;
	q = (struct request){ s, &m, reply, ctx, &ok, fd, "" };
	line_begin(&ok, "OK");
	const char *error = parse_msg(line, &m) ? "bad_request" : dispatch(&q);
	if (!error) {
		send_line(&q, &ok);
		return;
	}
	struct line l;
	line_begin(&l, "ERR");
	line_add(&l, "code", error);
	if (*q.detail)
		line_add(&l, "detail", q.detail);
	send_line(&q, &l);
}

/* ---- at every start ------------------------------------------------------------------- */

#define AID_USER_OFFSET 100000u

void run_boot_pass(const struct sys_env *env, const struct sys_ops *ops)
{
	static struct disk_list l;
	static struct config c;
	char path[PATH_MAX], id[160];
	if (read_config(env, &c))
		return;
	find_disks(env, ops, &l);
	for (int i = 0; i < l.part_count; i++) {
		const struct partition_info *p = &l.parts[i];
		const struct mount_options *o = find_mount_options(&c, p->uuid);
		if (o && o->automount && !p->mount_count && !p->is_vold)
			mount_partition(env, ops, p, o->name, o->read_only, o->user * AID_USER_OFFSET, path, sizeof path);
	}
	for (int i = 0; i < l.disk_count; i++) {
		build_disk_id(&l.disks[i], id, sizeof id);
		const struct power_settings *saved = find_power_settings(&c, id);
		if (saved)
			apply_power(env, ops, l.disks[i].name, saved->standby, saved->apm);
	}
}
