#include "server.h"

#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <unistd.h>

#include "disks.h"
#include "editing.h"
#include "formatting.h"
#include "health.h"
#include "mounting.h"
#include "proto.h"
#include "util.h"

struct request {
	struct server *s;
	const struct msg *m;
	reply_fn reply;
	void *ctx;
	struct line *ok;  /* the closing OK line, which some requests give fields */
	char detail[512]; /* a tool's output when it failed */
};

static struct disk_list LIST;

void server_init(struct server *s, const struct sys_env *env, const struct sys_ops *ops, unsigned caller)
{
	*s = (struct server){ .env = env, .ops = ops, .caller = caller };
}

static void send_line(const struct request *q, struct line *l) { q->reply(q->ctx, line_end(l)); }

static void refresh(const struct request *q) { find_disks(q->s->env, q->s->ops, &LIST); }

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
	send_line(q, &l);
}

static void send_gap(const struct request *q, const struct gap_info *g)
{
	struct line l;
	line_begin(&l, "FREE");
	line_add(&l, "disk", g->disk);
	line_add_u64(&l, "start", g->start);
	line_add_u64(&l, "size", g->size);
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
	int read_only = d->read_only || !strcmp(find_text(q, "read_only"), "1");
	const char *error = mount_partition(q->s->env, q->s->ops, p, read_only, q->s->caller, path, sizeof path);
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

static const char *handle_format(const struct request *q)
{
	const struct partition_info *p = find_requested_partition(q);
	const struct disk_info *d = p ? find_disk(&LIST, p->disk) : NULL;
	if (!p || !d)
		return "not_found";
	int lock = lock_disk(q, d->name);
	if (lock == -2)
		return "busy";
	const char *error = format_partition(q->s->env, q->s->ops, d, p, find_text(q, "fs"), find_text(q, "label"),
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
	return NULL;
}

/* ---- dispatch ------------------------------------------------------------------------- */

static const struct {
	const char *word;
	const char *(*handle)(const struct request *);
} HANDLERS[] = {
	{ "HELLO", handle_hello },   { "LIST", handle_list },	{ "MOUNT", handle_mount },
	{ "UNMOUNT", handle_unmount }, { "FORMAT", handle_format }, { "LABEL", handle_label },
	{ "NEW_TABLE", handle_new_table }, { "CREATE", handle_create }, { "DELETE", handle_delete },
	{ "HEALTH", handle_health },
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
	static struct msg m;
	static struct request q;
	struct line ok;
	q = (struct request){ s, &m, reply, ctx, &ok, "" };
	line_begin(&ok, "OK");
	const char *error = parse_msg(line, &m) ? "bad_request" : dispatch(&q);
	if (!error)
		return send_line(&q, &ok);
	struct line l;
	line_begin(&l, "ERR");
	line_add(&l, "code", error);
	if (*q.detail)
		line_add(&l, "detail", q.detail);
	send_line(&q, &l);
}
