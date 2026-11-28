/* The Linux side of pc-disksd: mounts, id-mapped mounts, tools, partition ioctls, SG_IO and NVMe. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/blkpg.h>
#include <linux/loop.h>
#include <linux/mount.h>
#include <linux/nvme_ioctl.h>
#include <poll.h>
#include <sched.h>
#include <scsi/sg.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/random.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/wait.h>
#include <unistd.h>

#include "sysops.h"
#include "util.h"

#ifndef SYS_open_tree
#define SYS_open_tree 428
#endif
#ifndef SYS_move_mount
#define SYS_move_mount 429
#endif
#ifndef SYS_mount_setattr
#define SYS_mount_setattr 442
#endif

static int linux_mount(const struct sys_env *env, const char *dev, const char *dir, const char *fs, unsigned long flags,
		       const char *data)
{
	(void)env;
	return mount(dev, dir, fs, flags, data);
}

static int linux_umount(const struct sys_env *env, const char *dir)
{
	(void)env;
	return umount2(dir, 0);
}

/* ---- tools ---------------------------------------------------------------------------- */

static void read_output(int fd, char *out, size_t cap)
{
	size_t len = 0;
	char chunk[512];
	ssize_t n;
	while ((n = read(fd, chunk, sizeof chunk)) > 0 || (n < 0 && errno == EINTR)) {
		for (ssize_t i = 0; i < n; i++) {
			if (len + 1 >= cap)
				memmove(out, out + cap / 2, len -= cap / 2); /* keep the end: errors come last */
			out[len++] = chunk[i];
		}
	}
	out[len] = 0;
}

static int linux_run_tool(const struct sys_env *env, const char *const argv[], char *out, size_t cap)
{
	(void)env;
	int pipefd[2];
	if (pipe2(pipefd, O_CLOEXEC))
		return -1;
	pid_t pid = fork();
	if (pid == 0) {
		int null = open("/dev/null", O_RDONLY);
		dup2(null, 0);
		dup2(pipefd[1], 1);
		dup2(pipefd[1], 2);
		execv(argv[0], (char *const *)argv);
		_exit(127);
	}
	close(pipefd[1]);
	read_output(pipefd[0], out, cap);
	close(pipefd[0]);
	int status = 0;
	if (pid < 0 || waitpid(pid, &status, 0) != pid)
		return -1;
	return WIFEXITED(status) ? WEXITSTATUS(status) : 128;
}

static int linux_find_loop_backing(const struct sys_env *env, const char *loop_name, unsigned *major_out,
				   unsigned *minor_out)
{
	char dev[256];
	struct loop_info64 info;
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, loop_name);
	int fd = open(dev, O_RDONLY | O_CLOEXEC);
	int failed = fd < 0 || ioctl(fd, LOOP_GET_STATUS64, &info);
	if (fd >= 0)
		close(fd);
	if (failed)
		return -1;
	*major_out = major((dev_t)info.lo_device);
	*minor_out = minor((dev_t)info.lo_device);
	return 0;
}

/* ---- id-mapped mounts ----------------------------------------------------------------- */

static int write_proc_file(pid_t pid, const char *name, const char *text)
{
	char path[64];
	snprintf(path, sizeof path, "/proc/%d/%s", pid, name);
	int fd = open(path, O_WRONLY | O_CLOEXEC);
	int failed = fd < 0 || write_all(fd, text, strlen(text));
	if (fd >= 0)
		close(fd);
	return failed ? -1 : 0;
}

/* A user namespace that only maps the disk's owner to the app: uid_in/gid_in -> outside. Its fd, or -1. */
static int make_idmap_userns(unsigned uid_in, unsigned gid_in, unsigned outside)
{
	int ready[2], hold[2];
	if (pipe2(ready, O_CLOEXEC))
		return -1;
	if (pipe2(hold, O_CLOEXEC)) {
		close(ready[0]), close(ready[1]);
		return -1;
	}
	pid_t pid = fork();
	if (pid == 0) {
		close(hold[1]);
		close(ready[0]);
		char c = unshare(CLONE_NEWUSER) ? 'E' : 'K';
		write_all(ready[1], &c, 1);
		ssize_t ignored = read(hold[0], &c, 1);
		(void)ignored;
		_exit(0);
	}
	char c = 0, map[64], path[64];
	int fd = -1;
	if (pid > 0 && read(ready[0], &c, 1) == 1 && c == 'K') {
		snprintf(map, sizeof map, "%u %u 1\n", uid_in, outside);
		int failed = write_proc_file(pid, "uid_map", map);
		snprintf(map, sizeof map, "%u %u 1\n", gid_in, outside);
		failed = failed || write_proc_file(pid, "setgroups", "deny") || write_proc_file(pid, "gid_map", map);
		snprintf(path, sizeof path, "/proc/%d/ns/user", pid);
		fd = failed ? -1 : open(path, O_RDONLY | O_CLOEXEC);
	}
	close(hold[1]);
	if (pid > 0)
		waitpid(pid, NULL, 0);
	close(ready[0]), close(ready[1]), close(hold[0]);
	return fd;
}

static int linux_mount_idmapped(const struct sys_env *env, const char *stage, const char *target, unsigned disk_uid,
				unsigned disk_gid, unsigned owner)
{
	(void)env;
	int tree = (int)syscall(SYS_open_tree, AT_FDCWD, stage, OPEN_TREE_CLONE | OPEN_TREE_CLOEXEC);
	int userns = tree >= 0 ? make_idmap_userns(disk_uid, disk_gid, owner) : -1;
	struct mount_attr attr = { .attr_set = MOUNT_ATTR_IDMAP, .userns_fd = (unsigned)userns };
	int failed = userns < 0 || syscall(SYS_mount_setattr, tree, "", AT_EMPTY_PATH, &attr, sizeof attr) ||
		     syscall(SYS_move_mount, tree, "", AT_FDCWD, target, MOVE_MOUNT_F_EMPTY_PATH);
	if (userns >= 0)
		close(userns);
	if (tree >= 0)
		close(tree);
	return failed ? -1 : 0;
}

/* ---- partition tables ----------------------------------------------------------------- */

static int open_disk(const struct sys_env *env, const char *disk)
{
	char dev[256];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, disk);
	return open(dev, O_RDONLY | O_CLOEXEC);
}

static int linux_tell_partition(const struct sys_env *env, const char *disk, enum part_change change, int number,
				uint64_t start, uint64_t length)
{
	struct blkpg_partition part = { .start = (long long)start, .length = (long long)length, .pno = number };
	struct blkpg_ioctl_arg arg = {
		.op = change == PART_ADDED ? BLKPG_ADD_PARTITION : BLKPG_DEL_PARTITION,
		.datalen = sizeof part,
		.data = &part,
	};
	int fd = open_disk(env, disk);
	int failed = fd < 0 || ioctl(fd, BLKPG, &arg);
	if (fd >= 0)
		close(fd);
	return failed ? -1 : 0;
}

static int linux_reread_table(const struct sys_env *env, const char *disk)
{
	int fd = open_disk(env, disk);
	int failed = fd < 0 || ioctl(fd, BLKRRPART);
	if (fd >= 0)
		close(fd);
	return failed ? -1 : 0;
}

/* ---- health --------------------------------------------------------------------------- */

#define SG_TIMEOUT_MS 10000

static int linux_ata_command(const struct sys_env *env, const char *dev, const uint8_t cdb[16], void *buf, size_t len,
			     uint8_t *sense, size_t sense_len)
{
	(void)env;
	struct sg_io_hdr io = {
		.interface_id = 'S',
		.dxfer_direction = len ? SG_DXFER_FROM_DEV : SG_DXFER_NONE,
		.cmd_len = 16,
		.mx_sb_len = (unsigned char)sense_len,
		.dxfer_len = (unsigned)len,
		.dxferp = buf,
		.cmdp = (unsigned char *)cdb,
		.sbp = sense,
		.timeout = SG_TIMEOUT_MS,
	};
	int fd = open(dev, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
	int failed = fd < 0 || ioctl(fd, SG_IO, &io);
	if (fd >= 0)
		close(fd);
	/* CHECK CONDITION with sense data is how RETURN STATUS answers: the caller reads the sense. */
	return failed || (io.host_status || io.driver_status > 0x08) ? -1 : 0;
}

static int linux_nvme_admin(const struct sys_env *env, const char *dev, uint8_t opcode, uint32_t nsid, uint32_t cdw10,
			    void *buf, uint32_t len)
{
	(void)env;
	struct nvme_admin_cmd cmd = {
		.opcode = opcode,
		.nsid = nsid,
		.addr = (uint64_t)(uintptr_t)buf,
		.data_len = len,
		.cdw10 = cdw10,
		.timeout_ms = SG_TIMEOUT_MS,
	};
	int fd = open(dev, O_RDONLY | O_CLOEXEC);
	int failed = fd < 0 || ioctl(fd, NVME_IOCTL_ADMIN_CMD, &cmd);
	if (fd >= 0)
		close(fd);
	return failed ? -1 : 0;
}

static int linux_fill_random(const struct sys_env *env, void *buf, size_t len)
{
	(void)env;
	return getrandom(buf, len, 0) == (ssize_t)len ? 0 : -1;
}

static const struct sys_ops LINUX_OPS = {
	linux_mount,	      linux_umount,	   linux_run_tool,    linux_find_loop_backing, linux_mount_idmapped,
	linux_tell_partition, linux_reread_table, linux_ata_command, linux_nvme_admin,	     linux_fill_random,
};

static const struct sys_env LINUX_ENV = {
	.sysfs = "/sys",
	.dev_dir = "/dev/block",
	.mountinfo = "/proc/self/mountinfo",
	.packages_list = "/data/system/packages.list",
	.mount_root = "/mnt/pcdisks",
	.ntfs3_proc = "/proc/fs/ntfs3",
	.mke2fs = "/system/bin/mke2fs",
	.tune2fs = "/system/bin/tune2fs",
	.mkfs_exfat = "/system/bin/mkfs.exfat",
	.mkfs_ntfs = "/system/bin/mkfs.ntfs",
	.newfs_msdos = "/system/bin/newfs_msdos",
	.context = "u:object_r:pc_disks_media_file:s0",
};

const struct sys_env *linux_sys_env(void) { return &LINUX_ENV; }
const struct sys_ops *linux_sys_ops(void) { return &LINUX_OPS; }
