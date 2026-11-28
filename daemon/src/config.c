#include "config.h"

#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "proto.h"
#include "util.h"

#define CONFIG_FILE "pcdisks.conf"
#define CONFIG_BYTES (128 * 1024)

static void build_path(const struct sys_env *env, char *out, size_t cap)
{
	snprintf(out, cap, "%s/%s", env->config_dir, CONFIG_FILE);
}

static int read_int(const struct msg *m, const char *key, int fallback)
{
	const char *v = find_field(m, key);
	return v && *v ? atoi(v) : fallback;
}

static void copy_text(char *out, size_t cap, const struct msg *m, const char *key)
{
	const char *v = find_field(m, key);
	snprintf(out, cap, "%s", v ? v : "");
}

static void read_mount_line(struct config *c, const struct msg *m)
{
	if (c->mount_count >= CONFIG_MAX)
		return;
	struct mount_options *o = &c->mounts[c->mount_count++];
	*o = (struct mount_options){ .automount = read_int(m, "auto", 0), .read_only = read_int(m, "read_only", 0),
				     .user = (unsigned)read_int(m, "user", 0) };
	copy_text(o->uuid, sizeof o->uuid, m, "uuid");
	copy_text(o->name, sizeof o->name, m, "name");
}

static void read_power_line(struct config *c, const struct msg *m)
{
	if (c->power_count >= CONFIG_MAX)
		return;
	struct power_settings *p = &c->power[c->power_count++];
	*p = (struct power_settings){ .standby = read_int(m, "standby", -1), .apm = read_int(m, "apm", -1) };
	copy_text(p->disk, sizeof p->disk, m, "disk");
}

static const struct {
	const char *word;
	void (*read)(struct config *c, const struct msg *m);
} LINES[] = {
	{ "MOUNT_OPTIONS", read_mount_line },
	{ "POWER_SETTINGS", read_power_line },
};

int read_config(const struct sys_env *env, struct config *c)
{
	static struct msg m;
	char path[PATH_MAX];
	char *text = malloc(CONFIG_BYTES);
	memset(c, 0, sizeof *c);
	build_path(env, path, sizeof path);
	if (!text || read_lines(path, text, CONFIG_BYTES)) {
		free(text);
		return -1;
	}
	for (char *save = NULL, *line = strtok_r(text, "\n", &save); line; line = strtok_r(NULL, "\n", &save)) {
		if (parse_msg(line, &m))
			continue;
		for (size_t i = 0; i < sizeof LINES / sizeof *LINES; i++)
			if (!strcmp(LINES[i].word, m.word))
				LINES[i].read(c, &m);
	}
	free(text);
	return 0;
}

static void append(char *text, size_t cap, size_t *len, struct line *l)
{
	const char *s = line_end(l);
	size_t n = strlen(s);
	if (*len + n < cap) {
		memcpy(text + *len, s, n + 1);
		*len += n;
	}
}

int save_config(const struct sys_env *env, const struct config *c)
{
	char path[PATH_MAX];
	char *text = malloc(CONFIG_BYTES);
	size_t len = 0;
	struct line l;
	if (!text)
		return -1;
	text[0] = 0;
	for (int i = 0; i < c->mount_count; i++) {
		const struct mount_options *o = &c->mounts[i];
		line_begin(&l, "MOUNT_OPTIONS");
		line_add(&l, "uuid", o->uuid);
		line_add_u64(&l, "auto", (unsigned long long)o->automount);
		line_add_u64(&l, "read_only", (unsigned long long)o->read_only);
		line_add(&l, "name", o->name);
		line_add_u64(&l, "user", o->user);
		append(text, CONFIG_BYTES, &len, &l);
	}
	for (int i = 0; i < c->power_count; i++) {
		const struct power_settings *p = &c->power[i];
		char standby[16], apm[16];
		snprintf(standby, sizeof standby, "%d", p->standby);
		snprintf(apm, sizeof apm, "%d", p->apm);
		line_begin(&l, "POWER_SETTINGS");
		line_add(&l, "disk", p->disk);
		line_add(&l, "standby", standby);
		line_add(&l, "apm", apm);
		append(text, CONFIG_BYTES, &len, &l);
	}
	make_dirs(env->config_dir, 0700);
	build_path(env, path, sizeof path);
	int failed = save_text_file(path, text);
	free(text);
	return failed;
}

const struct mount_options *find_mount_options(const struct config *c, const char *uuid)
{
	for (int i = 0; *uuid && i < c->mount_count; i++)
		if (!strcmp(c->mounts[i].uuid, uuid))
			return &c->mounts[i];
	return NULL;
}

const struct power_settings *find_power_settings(const struct config *c, const char *disk)
{
	for (int i = 0; *disk && i < c->power_count; i++)
		if (!strcmp(c->power[i].disk, disk))
			return &c->power[i];
	return NULL;
}

void put_mount_options(struct config *c, const struct mount_options *o)
{
	struct mount_options *old = (struct mount_options *)find_mount_options(c, o->uuid);
	if (old)
		*old = *o;
	else if (c->mount_count < CONFIG_MAX)
		c->mounts[c->mount_count++] = *o;
}

void put_power_settings(struct config *c, const struct power_settings *p)
{
	struct power_settings *old = (struct power_settings *)find_power_settings(c, p->disk);
	if (old)
		*old = *p;
	else if (c->power_count < CONFIG_MAX)
		c->power[c->power_count++] = *p;
}
