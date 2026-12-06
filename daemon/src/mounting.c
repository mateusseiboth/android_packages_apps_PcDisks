#include "mounting.h"

#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <unistd.h>

#include "util.h"

#define AID_USER_OFFSET 100000u
#define LINUX_FIRST_USER 1000u
#define STAGE_DIR ".stage"
#define MAX_SAME_NAME 99

/* How each file system is mounted: its kernel name, and the owner options of those without owners. Files owns
 * them and writes; every other app only reads (0644 files, 0755 folders), because raw paths under /mnt/pcdisks
 * have no storage permission to open them up: a player that browses them is an "other" to the kernel. */
static const struct fs_rule {
	const char *fs;
	const char *kernel;
	const char *owner_options; /* uid, gid; NULL for POSIX file systems */
} FS_RULES[] = {
	{ "ext4", "ext4", NULL },
	{ "f2fs", "f2fs", NULL },
	{ "btrfs", "btrfs", NULL },
	{ "vfat", "vfat", "uid=%u,gid=%u,fmask=0133,dmask=0022,utf8,shortname=mixed" },
	{ "exfat", "exfat", "uid=%u,gid=%u,fmask=0133,dmask=0022,iocharset=utf8" },
	{ "ntfs", "ntfs3", "uid=%u,gid=%u,fmask=0133,dmask=0022,iocharset=utf8" },
};

static const struct fs_rule *find_fs_rule(const char *fs)
{
	for (size_t i = 0; i < sizeof FS_RULES / sizeof *FS_RULES; i++)
		if (!strcmp(FS_RULES[i].fs, fs))
			return &FS_RULES[i];
	return NULL;
}

const char *find_kernel_fs(const char *fs)
{
	const struct fs_rule *r = find_fs_rule(fs);
	return r ? r->kernel : NULL;
}

/* packages.list: "<package> <appId> <debuggable> <data dir> <seinfo> <gids>". */
unsigned find_files_uid(const struct sys_env *env, unsigned caller)
{
	FILE *f = fopen(env->packages_list, "r");
	char line[1024];
	unsigned app_id = 0;
	size_t n = strlen(FILES_PACKAGE);
	while (f && !app_id && fgets(line, sizeof line, f))
		if (!strncmp(line, FILES_PACKAGE, n) && line[n] == ' ')
			app_id = (unsigned)strtoul(line + n + 1, NULL, 10);
	if (f)
		fclose(f);
	return app_id ? caller / AID_USER_OFFSET * AID_USER_OFFSET + app_id % AID_USER_OFFSET : caller;
}

/* ---- names ---------------------------------------------------------------------------- */

static void sanitize_name(const char *label, char *out, size_t cap)
{
	size_t n = 0;
	for (const unsigned char *p = (const unsigned char *)label; *p && n + 1 < cap; p++)
		out[n++] = *p < ' ' || *p == '/' || *p == 0x7f ? '_' : (char)*p;
	out[n] = 0;
	while (n && out[n - 1] == ' ')
		out[--n] = 0;
	size_t lead = strspn(out, " .");
	memmove(out, out + lead, strlen(out + lead) + 1);
}

static int is_mount_point(const char *path)
{
	char parent[PATH_MAX];
	struct stat a, b;
	snprintf(parent, sizeof parent, "%s/..", path);
	return !stat(path, &a) && !stat(parent, &b) && a.st_dev != b.st_dev;
}

static int is_free_dir(const char *path)
{
	struct stat st;
	return stat(path, &st) ? errno == ENOENT : S_ISDIR(st.st_mode) && !is_mount_point(path) && !rmdir(path);
}

/* <root>/<label>, <root>/<label> 2, ...; the partition's name when it has no label. */
static int build_mount_path(const struct sys_env *env, const struct partition_info *p, const char *name, char *out,
			    size_t cap)
{
	char base[160];
	sanitize_name(name && *name ? name : p->label, base, sizeof base);
	if (!*base)
		snprintf(base, sizeof base, "%s", p->name);
	for (int i = 1; i <= MAX_SAME_NAME; i++) {
		if (i == 1)
			snprintf(out, cap, "%s/%s", env->mount_root, base);
		else
			snprintf(out, cap, "%s/%s %d", env->mount_root, base, i);
		if (is_free_dir(out))
			return make_dirs(out, 0755);
	}
	return -1;
}

/* ---- mounting ------------------------------------------------------------------------- */

/* With our SELinux context first; a kernel or policy without it gets the mount without. */
static int mount_with_context(const struct sys_env *env, const struct sys_ops *ops, const char *dev, const char *dir,
			      const char *fs, unsigned long flags, const char *options)
{
	char data[512];
	if (*env->context) {
		snprintf(data, sizeof data, "%s%scontext=%s", options, *options ? "," : "", env->context);
		if (!ops->mount(env, dev, dir, fs, flags, data))
			return 0;
	}
	return ops->mount(env, dev, dir, fs, flags, options);
}

static unsigned long build_flags(int read_only)
{
	return MS_NOSUID | MS_NODEV | MS_NOATIME | (read_only ? MS_RDONLY : 0);
}

static int mount_owned(const struct sys_env *env, const struct sys_ops *ops, const struct fs_rule *r, const char *dev,
		       const char *dir, int read_only, unsigned owner)
{
	char options[256];
	snprintf(options, sizeof options, r->owner_options, owner, owner);
	return mount_with_context(env, ops, dev, dir, r->kernel, build_flags(read_only), options);
}

/* The disk's owner: who owns its root folder, else the first user a Linux system makes. */
static void read_disk_owner(const char *dir, unsigned *uid, unsigned *gid)
{
	struct stat st;
	int has_owner = !stat(dir, &st) && st.st_uid;
	*uid = has_owner ? st.st_uid : LINUX_FIRST_USER;
	*gid = has_owner ? st.st_gid : LINUX_FIRST_USER;
}

static int mount_posix(const struct sys_env *env, const struct sys_ops *ops, const struct fs_rule *r, const char *dev,
		       const char *dir, int read_only, unsigned owner)
{
	char stage[PATH_MAX];
	unsigned long flags = build_flags(read_only);
	snprintf(stage, sizeof stage, "%s/%s/%s", env->mount_root, STAGE_DIR, strrchr(dir, '/') + 1);
	if (make_dirs(stage, 0700) || mount_with_context(env, ops, dev, stage, r->kernel, flags, "")) {
		rmdir(stage);
		return -1;
	}
	unsigned uid, gid;
	read_disk_owner(stage, &uid, &gid);
	int failed = ops->mount_idmapped(env, stage, dir, uid, gid, owner);
	ops->umount(env, stage);
	rmdir(stage);
	return failed ? mount_with_context(env, ops, dev, dir, r->kernel, flags, "") : 0;
}

const char *mount_partition(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			    const char *name, int read_only, unsigned caller, char *path, size_t cap)
{
	const struct fs_rule *r = find_fs_rule(p->fs);
	char dev[PATH_MAX];
	if (p->is_ours) {
		snprintf(path, cap, "%s", p->mount);
		return NULL;
	}
	if (p->mount_count)
		return "mounted";
	if (!r)
		return "unsupported_fs";
	if (is_protected(p))
		return "protected";
	if (build_mount_path(env, p, name, path, cap))
		return "mount_failed";
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, p->name);
	unsigned owner = find_files_uid(env, caller);
	int failed = r->owner_options ? mount_owned(env, ops, r, dev, path, read_only, owner)
				      : mount_posix(env, ops, r, dev, path, read_only, owner);
	if (failed)
		rmdir(path);
	return failed ? "mount_failed" : NULL;
}

static const char *unmount_dir(const struct sys_env *env, const struct sys_ops *ops, const char *dir)
{
	if (ops->umount(env, dir))
		return errno == EBUSY ? "busy" : "unmount_failed";
	rmdir(dir);
	return NULL;
}

const char *unmount_partition(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p)
{
	if (is_protected(p))
		return "protected";
	if (!p->is_ours)
		return p->mount_count ? "not_ours" : "not_mounted";
	return unmount_dir(env, ops, p->mount);
}

static int is_our_mount_dir(const struct sys_env *env, const char *path)
{
	size_t n = strlen(env->mount_root);
	return !strncmp(path, env->mount_root, n) && path[n] == '/' && !strchr(path + n + 1, '/') && !strstr(path, "..") &&
	       strcmp(path + n + 1, STAGE_DIR);
}

const char *unmount_path(const struct sys_env *env, const struct sys_ops *ops, const struct disk_list *l, const char *path)
{
	if (!is_our_mount_dir(env, path))
		return "bad_request";
	for (int i = 0; i < l->part_count; i++)
		if (l->parts[i].is_ours && !strcmp(l->parts[i].mount, path))
			return unmount_partition(env, ops, &l->parts[i]);
	return "not_mounted";
}

const char *mount_private(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			  char *dir, size_t cap)
{
	const char *fs = find_kernel_fs(p->fs);
	char dev[PATH_MAX];
	snprintf(dir, cap, "%s/%s/label-%s", env->mount_root, STAGE_DIR, p->name);
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, p->name);
	if (!fs)
		return "unsupported_fs";
	if (make_dirs(dir, 0700) || ops->mount(env, dev, dir, fs, MS_NOSUID | MS_NODEV | MS_NOEXEC, "")) {
		rmdir(dir);
		return "mount_failed";
	}
	return NULL;
}

void unmount_private(const struct sys_env *env, const struct sys_ops *ops, const char *dir)
{
	ops->umount(env, dir);
	rmdir(dir);
}
