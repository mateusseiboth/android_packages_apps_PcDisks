#include "mounts.h"

#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "util.h"

#define LOOP_MAJOR 7
#define MOUNTINFO_MAX (512 * 1024)

void decode_mount_path(const char *in, char *out, size_t cap)
{
	size_t n = 0;
	for (const char *p = in; *p && n + 1 < cap; p++) {
		int is_escape = p[0] == '\\' && p[1] >= '0' && p[1] <= '3' && p[2] >= '0' && p[2] <= '7' && p[3] >= '0' &&
				p[3] <= '7';
		out[n++] = is_escape ? (char)((p[1] - '0') << 6 | (p[2] - '0') << 3 | (p[3] - '0')) : *p;
		p += is_escape ? 3 : 0;
	}
	out[n] = 0;
}

/* ID PARENT MAJOR:MINOR ROOT POINT OPTIONS [OPTIONAL...] - FSTYPE SOURCE SUPER */
static int parse_mount_line(const char *line, struct mount *m)
{
	char point[512], fs[64], source[256];
	const char *dash = strstr(line, " - ");
	if (!dash || sscanf(line, "%*u %*u %u:%u %*s %511s", &m->major, &m->minor, point) != 3 ||
	    sscanf(dash + 3, "%63s %255s", fs, source) != 2)
		return -1;
	decode_mount_path(point, m->point, sizeof m->point);
	snprintf(m->fs, sizeof m->fs, "%.23s", fs);
	decode_mount_path(source, m->source, sizeof m->source);
	return 0;
}

int read_mounts(const struct sys_env *env, struct mount_table *t)
{
	char *text = malloc(MOUNTINFO_MAX);
	t->count = 0;
	if (!text || read_lines(env->mountinfo, text, MOUNTINFO_MAX)) {
		free(text);
		return -1;
	}
	for (char *save = NULL, *line = strtok_r(text, "\n", &save); line && t->count < MOUNT_MAX;
	     line = strtok_r(NULL, "\n", &save))
		t->count += !parse_mount_line(line, &t->items[t->count]);
	free(text);
	return 0;
}

int read_device_name(const struct sys_env *env, unsigned major, unsigned minor, char *out, size_t cap)
{
	char path[PATH_MAX], real[PATH_MAX];
	snprintf(path, sizeof path, "%s/dev/block/%u:%u", env->sysfs, major, minor);
	if (!realpath(path, real))
		return -1;
	snprintf(out, cap, "%s", strrchr(real, '/') + 1);
	return 0;
}

/* The last mount on point wins, as the kernel shows it. */
static const struct mount *find_mount_at(const struct mount_table *t, const char *point)
{
	const struct mount *found = NULL;
	for (int i = 0; i < t->count; i++)
		found = !strcmp(t->items[i].point, point) ? &t->items[i] : found;
	return found;
}

int find_install_partition(const struct sys_env *env, const struct sys_ops *ops, const struct mount_table *t,
			   char *out, size_t cap)
{
	const struct mount *root = find_mount_at(t, "/");
	const struct mount *data = find_mount_at(t, "/data");
	const struct mount *m = root && root->major ? root : data;
	if (!m || !m->major)
		return -1;
	unsigned major = m->major, minor = m->minor;
	char loop[32];
	snprintf(loop, sizeof loop, "loop%u", minor);
	if (major == LOOP_MAJOR && ops->find_loop_backing(env, loop, &major, &minor))
		return -1;
	return read_device_name(env, major, minor, out, cap);
}

int is_system_point(const char *point)
{
	static const char *const ROOTS[] = { "/data",	     "/metadata", "/system", "/system_ext", "/vendor",
					     "/product",     "/odm",	  "/apex",   "/cache",	    "/boot",
					     "/efi",	     "/mnt/vendor", "/mnt/product", "/linkerconfig", "/second_stage_resources" };
	if (!strcmp(point, "/"))
		return 1;
	for (size_t i = 0; i < sizeof ROOTS / sizeof *ROOTS; i++) {
		size_t n = strlen(ROOTS[i]);
		if (!strncmp(point, ROOTS[i], n) && (point[n] == 0 || point[n] == '/'))
			return 1;
	}
	return 0;
}
