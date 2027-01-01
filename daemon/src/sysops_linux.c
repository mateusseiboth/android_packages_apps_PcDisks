/* The Linux side of pc-disksd: mounts, id-mapped mounts, tools, partition ioctls, SG_IO and NVMe. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/blkpg.h>
#include <linux/cdrom.h>
#include <linux/dm-ioctl.h>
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
#include <sys/socket.h>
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

/* How the id-mapped mount shows each disk id (uid or gid). The disk's owner shows as Files' uid, so the person
 * owns their files. Every other disk id, root included, shows as HIDDEN_BASE plus itself: an id no Android process
 * has (Android uids and gids are Java ints, below 2^31). Every disk file then has a valid id, so root (uid 0 with
 * its DAC capabilities) reads all of it, root-owned folders included (#687), while apps gain nothing: an app is
 * never a hidden id, so the owner and group bits never match it and it gets the other bits, as before, and it
 * cannot create files (its uid has no disk id). Root cannot create files either (uid 0 has no disk id). No extent
 * maps to uid 0 outside, so the map needs no CAP_SETFCAP (verify_root_map in kernel/user_namespace.c). Disk ids
 * from HIDDEN_END up stay unmapped (overflowuid): the kernel refuses an extent that reaches (u32)-1. */
#define HIDDEN_BASE 0x80000000u
#define HIDDEN_END 0x7fffffffu

struct idmap_extent {
	unsigned inside; /* disk id */
	unsigned outside; /* id the system sees */
	unsigned count;
};

/* Up to 3 extents: owner, the hidden ids below the owner (disk root among them), the hidden ids above it. */
static int build_full_idmap(unsigned disk_id, unsigned person, struct idmap_extent *e)
{
	unsigned split = disk_id < HIDDEN_END ? disk_id : HIDDEN_END;
	unsigned above = split + 1;
	int n = 0;
	e[n++] = (struct idmap_extent){ disk_id, person, 1 };
	e[n] = (struct idmap_extent){ 0, HIDDEN_BASE, split };
	n += e[n].count > 0;
	e[n] = (struct idmap_extent){ above, HIDDEN_BASE + above, HIDDEN_END > above ? HIDDEN_END - above : 0 };
	n += e[n].count > 0;
	return n;
}

/* Only the owner, as before #687: what is left when the kernel or the policy refuses the full map. */
static int build_owner_idmap(unsigned disk_id, unsigned person, struct idmap_extent *e)
{
	e[0] = (struct idmap_extent){ disk_id, person, 1 };
	return 1;
}

typedef int (*idmap_builder)(unsigned disk_id, unsigned person, struct idmap_extent *e);
static const idmap_builder IDMAP_BUILDERS[] = { build_full_idmap, build_owner_idmap };

static void format_idmap(const struct idmap_extent *e, int n, char *out, size_t cap)
{
	size_t len = 0;
	out[0] = 0;
	for (int i = 0; i < n && len < cap; i++) {
		int w = snprintf(out + len, cap - len, "%u %u %u\n", e[i].inside, e[i].outside, e[i].count);
		len += w > 0 ? (size_t)w : 0;
	}
}

static int write_idmap(pid_t pid, const char *name, idmap_builder build, unsigned disk_id, unsigned person)
{
	struct idmap_extent e[4];
	char map[192];
	format_idmap(e, build(disk_id, person, e), map, sizeof map);
	return write_proc_file(pid, name, map);
}

/* The child's side of make_idmap_userns: a new user namespace, and its own /proc/self/ns/user sent back over sock
 * with 'K' ('E' when unshare failed). The parent opening /proc/<child>/ns/user instead is a ptrace access to a child
 * in another user namespace, which takes CAP_SYS_PTRACE there: SELinux never grants it here. The parent's writes to
 * /proc/<child>/uid_map, setgroups and gid_map need no ptrace access only because the service is in the readproc group
 * (pc-disksd.rc): outside it, /proc's hidepid=2 makes every /proc/<pid> lookup a ptrace check. */
static void send_own_userns(int sock)
{
	char c = 'E';
	int ns = unshare(CLONE_NEWUSER) ? -1 : open("/proc/self/ns/user", O_RDONLY | O_CLOEXEC);
	char control[CMSG_SPACE(sizeof(int))] = { 0 };
	struct iovec iov = { .iov_base = &c, .iov_len = 1 };
	struct msghdr mh = { .msg_iov = &iov, .msg_iovlen = 1 };
	if (ns >= 0) {
		c = 'K';
		mh.msg_control = control;
		mh.msg_controllen = sizeof control;
		struct cmsghdr *cm = CMSG_FIRSTHDR(&mh);
		cm->cmsg_level = SOL_SOCKET;
		cm->cmsg_type = SCM_RIGHTS;
		cm->cmsg_len = CMSG_LEN(sizeof(int));
		memcpy(CMSG_DATA(cm), &ns, sizeof ns);
	}
	ssize_t ignored = sendmsg(sock, &mh, MSG_NOSIGNAL);
	(void)ignored;
}

/* The descriptor the child sent with 'K', or -1. */
static int receive_userns(int sock)
{
	char c = 0;
	char control[CMSG_SPACE(sizeof(int))] = { 0 };
	struct iovec iov = { .iov_base = &c, .iov_len = 1 };
	struct msghdr mh = { .msg_iov = &iov, .msg_iovlen = 1, .msg_control = control, .msg_controllen = sizeof control };
	if (recvmsg(sock, &mh, MSG_CMSG_CLOEXEC) != 1 || c != 'K')
		return -1;
	struct cmsghdr *cm = CMSG_FIRSTHDR(&mh);
	if (!cm || cm->cmsg_level != SOL_SOCKET || cm->cmsg_type != SCM_RIGHTS || cm->cmsg_len != CMSG_LEN(sizeof(int)))
		return -1;
	int fd;
	memcpy(&fd, CMSG_DATA(cm), sizeof fd);
	return fd;
}

/* A user namespace whose maps (from build) show the disk's owner uid_in/gid_in as outside. Its fd, or -1. */
static int make_idmap_userns(idmap_builder build, unsigned uid_in, unsigned gid_in, unsigned outside)
{
	int ready[2], hold[2];
	if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, ready))
		return -1;
	if (pipe2(hold, O_CLOEXEC)) {
		close(ready[0]), close(ready[1]);
		return -1;
	}
	pid_t pid = fork();
	if (pid == 0) {
		close(hold[1]);
		close(ready[0]);
		send_own_userns(ready[1]);
		char c;
		ssize_t ignored = read(hold[0], &c, 1);
		(void)ignored;
		_exit(0);
	}
	int fd = pid > 0 ? receive_userns(ready[0]) : -1;
	if (fd >= 0) {
		int failed = write_idmap(pid, "uid_map", build, uid_in, outside);
		failed = failed || write_proc_file(pid, "setgroups", "deny") ||
			 write_idmap(pid, "gid_map", build, gid_in, outside);
		if (failed)
			close(fd), fd = -1;
	}
	close(hold[1]);
	if (pid > 0)
		waitpid(pid, NULL, 0);
	close(ready[0]), close(ready[1]), close(hold[0]);
	return fd;
}

/* The first map of IDMAP_BUILDERS the kernel accepts. */
static int find_idmap_userns(unsigned disk_uid, unsigned disk_gid, unsigned owner)
{
	int fd = -1;
	for (size_t i = 0; fd < 0 && i < sizeof IDMAP_BUILDERS / sizeof *IDMAP_BUILDERS; i++)
		fd = make_idmap_userns(IDMAP_BUILDERS[i], disk_uid, disk_gid, owner);
	return fd;
}

static int linux_mount_idmapped(const struct sys_env *env, const char *stage, const char *target, unsigned disk_uid,
				unsigned disk_gid, unsigned owner)
{
	(void)env;
	int tree = (int)syscall(SYS_open_tree, AT_FDCWD, stage, OPEN_TREE_CLONE | OPEN_TREE_CLOEXEC);
	int userns = tree >= 0 ? find_idmap_userns(disk_uid, disk_gid, owner) : -1;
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
	static const int OPS[] = { [PART_ADDED] = BLKPG_ADD_PARTITION, [PART_REMOVED] = BLKPG_DEL_PARTITION,
				   [PART_RESIZED] = BLKPG_RESIZE_PARTITION };
	struct blkpg_ioctl_arg arg = {
		.op = OPS[change],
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


/* ---- loop devices --------------------------------------------------------------------- */

#define NODE_TRIES 50
#define NODE_WAIT_US 20000

static int open_when_present(const char *path, int flags)
{
	for (int i = 0; i < NODE_TRIES; i++) {
		int fd = open(path, flags);
		if (fd >= 0 || errno != ENOENT)
			return fd;
		usleep(NODE_WAIT_US);
	}
	return -1;
}

static int linux_read_loop_name(const struct sys_env *env, const char *loop_name, char *out, size_t cap)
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
	snprintf(out, cap, "%.*s", (int)sizeof info.lo_file_name, (const char *)info.lo_file_name);
	return 0;
}

/* Partitions inside the image show too (LO_FLAGS_PARTSCAN); it stays until it is detached. */
static int linux_attach_loop(const struct sys_env *env, int fd, int read_only, const char *tag, char *out, size_t cap)
{
	int ctl = open("/dev/loop-control", O_RDWR | O_CLOEXEC);
	int n = ctl >= 0 ? ioctl(ctl, LOOP_CTL_GET_FREE) : -1;
	if (ctl >= 0)
		close(ctl);
	if (n < 0)
		return -1;
	char dev[64];
	snprintf(dev, sizeof dev, "%s/loop%d", env->dev_dir, n);
	int loop = open_when_present(dev, O_RDWR | O_CLOEXEC);
	struct loop_config cfg = { .fd = (unsigned)fd,
				   .info = { .lo_flags = LO_FLAGS_PARTSCAN | (read_only ? LO_FLAGS_READ_ONLY : 0) } };
	snprintf((char *)cfg.info.lo_file_name, sizeof cfg.info.lo_file_name, "%s", tag);
	int failed = loop < 0 || ioctl(loop, LOOP_CONFIGURE, &cfg);
	if (loop >= 0)
		close(loop);
	snprintf(out, cap, "loop%d", n);
	return failed ? -1 : 0;
}

static int linux_detach_loop(const struct sys_env *env, const char *loop_name)
{
	char dev[256];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, loop_name);
	int fd = open(dev, O_RDONLY | O_CLOEXEC);
	int failed = fd < 0 || ioctl(fd, LOOP_CLR_FD, 0);
	if (fd >= 0)
		close(fd);
	return failed ? -1 : 0;
}

static int linux_eject_media(const struct sys_env *env, const char *disk)
{
	char dev[256];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, disk);
	int fd = open(dev, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
	int failed = fd < 0 || ioctl(fd, CDROMEJECT, 0);
	if (fd >= 0)
		close(fd);
	return failed ? -1 : 0;
}

/* ---- device mapper (dm-crypt) ---------------------------------------------------------- */

#define DM_BUFFER 4096

struct dm_request {
	struct dm_ioctl io;
	char data[DM_BUFFER];
};

static void init_dm(struct dm_request *r, const char *name)
{
	memset(r, 0, sizeof *r);
	r->io.version[0] = DM_VERSION_MAJOR;
	r->io.data_size = sizeof *r;
	r->io.data_start = sizeof r->io;
	snprintf(r->io.name, sizeof r->io.name, "%s", name);
}

static int run_dm(const struct sys_env *env, unsigned long request, struct dm_request *r)
{
	int fd = open(env->dm_control, O_RDWR | O_CLOEXEC);
	int failed = fd < 0 || ioctl(fd, request, r);
	if (fd >= 0)
		close(fd);
	return failed ? -1 : 0;
}

static void write_hex(char *out, const uint8_t *key, size_t len)
{
	static const char DIGITS[] = "0123456789abcdef";
	for (size_t i = 0; i < len; i++) {
		out[i * 2] = DIGITS[key[i] >> 4];
		out[i * 2 + 1] = DIGITS[key[i] & 15];
	}
	out[len * 2] = 0;
}

static int load_crypt_table(const struct sys_env *env, struct dm_request *r, const char *cipher, const uint8_t *key,
			    size_t key_len, const char *dev, uint64_t offset, uint64_t sectors)
{
	char hex[2 * 128 + 1];
	if (key_len > 128)
		return -1;
	struct dm_target_spec *spec = (struct dm_target_spec *)r->data;
	char *params = r->data + sizeof *spec;
	write_hex(hex, key, key_len);
	r->io.target_count = 1;
	spec->sector_start = 0;
	spec->length = sectors;
	snprintf(spec->target_type, sizeof spec->target_type, "crypt");
	snprintf(params, DM_BUFFER - sizeof *spec, "%s %s 0 %s %llu", cipher, hex, dev, (unsigned long long)offset);
	spec->next = (uint32_t)((sizeof *spec + strlen(params) + 8) & ~7u);
	memset(hex, 0, sizeof hex);
	int failed = run_dm(env, DM_TABLE_LOAD, r);
	memset(params, 0, DM_BUFFER - sizeof *spec);
	return failed;
}

static int linux_create_crypt(const struct sys_env *env, const char *name, const char *cipher, const uint8_t *key,
			      size_t key_len, const char *dev, uint64_t offset, uint64_t sectors)
{
	static struct dm_request r;
	init_dm(&r, name);
	if (run_dm(env, DM_DEV_CREATE, &r))
		return -1;
	init_dm(&r, name);
	int failed = load_crypt_table(env, &r, cipher, key, key_len, dev, offset, sectors);
	init_dm(&r, name);
	failed = failed || run_dm(env, DM_DEV_SUSPEND, &r); /* no SUSPEND flag: resume, the table goes live */
	if (failed) {
		init_dm(&r, name);
		run_dm(env, DM_DEV_REMOVE, &r);
	}
	return failed ? -1 : 0;
}

static int linux_remove_mapping(const struct sys_env *env, const char *name)
{
	static struct dm_request r;
	init_dm(&r, name);
	return run_dm(env, DM_DEV_REMOVE, &r);
}

static const struct sys_ops LINUX_OPS = {
	linux_mount,	      linux_umount,	   linux_run_tool,    linux_find_loop_backing, linux_mount_idmapped,
	linux_tell_partition, linux_reread_table, linux_ata_command, linux_nvme_admin,	     linux_fill_random,
	linux_read_loop_name, linux_attach_loop,  linux_detach_loop, linux_eject_media,	     linux_create_crypt,
	linux_remove_mapping,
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
	.make_f2fs = "/system/bin/make_f2fs",
	.resize2fs = "/system/bin/resize2fs",
	.resize_f2fs = "/system/bin/resize.f2fs",
	.e2fsck = "/system/bin/e2fsck",
	.fsck_f2fs = "/system/bin/fsck.f2fs",
	.fsck_exfat = "/system/bin/fsck.exfat",
	.fsck_ntfs = "/system/bin/fsck.ntfs",
	.fsck_msdos = "/system/bin/fsck_msdos",
	.ntfsresize = "/system/bin/ntfsresize",
	.mkfs_btrfs = "/system/bin/mkfs.btrfs",
	.config_dir = "/data/misc/pcdisks",
	.dm_control = "/dev/device-mapper",
};

const struct sys_env *linux_sys_env(void) { return &LINUX_ENV; }
const struct sys_ops *linux_sys_ops(void) { return &LINUX_OPS; }
