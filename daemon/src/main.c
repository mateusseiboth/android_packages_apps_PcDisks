/*
 * pc-disksd: the root service behind Disks (PcDisks). The app talks to it over a Unix socket with the line
 * protocol in README.md, one process per connection so a long format never holds up a listing.
 *
 *   pc-disksd                             serve on init's socket (/dev/socket/pc_disksd)
 *   pc-disksd --socket PATH [--root DIR]  serve on PATH; DIR replaces /sys, /dev/block, ... (host trials)
 *
 * Every start also runs the boot pass (run_boot_pass): automount and saved power settings.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <unistd.h>

#include "proto.h"
#include "server.h"
#include "util.h"

static int send_reply(void *ctx, const char *line)
{
	int fd = *(int *)ctx;
	return send(fd, line, strlen(line), MSG_NOSIGNAL) == (ssize_t)strlen(line) ? 0 : -1;
}

/* Root and the system app of any user (and, on a host trial, the daemon's own user). */
static int read_trusted_peer(int fd, unsigned *uid)
{
	struct ucred cred;
	socklen_t len = sizeof cred;
	if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len))
		return -1;
	*uid = cred.uid;
	return is_trusted_uid(cred.uid) || cred.uid == getuid() ? 0 : -1;
}

#define MAX_PASSED_FDS 4

static void replace_fd(int *pending, int fd)
{
	if (*pending >= 0)
		close(*pending);
	*pending = fd;
}

/* An image's descriptor comes with its command line (SCM_RIGHTS on the same sendmsg), as with pc-installd. */
static void take_fds(struct msghdr *mh, int *pending)
{
	for (struct cmsghdr *c = CMSG_FIRSTHDR(mh); c; c = CMSG_NXTHDR(mh, c)) {
		if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS)
			continue;
		size_t count = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
		for (size_t i = 0; i < count; i++) {
			int fd;
			memcpy(&fd, CMSG_DATA(c) + i * sizeof fd, sizeof fd);
			replace_fd(pending, fd);
		}
	}
}

static ssize_t receive(int fd, char *buf, size_t len, int *pending)
{
	char control[CMSG_SPACE(sizeof(int) * MAX_PASSED_FDS)];
	struct iovec iov = { buf, len };
	struct msghdr mh = { .msg_iov = &iov, .msg_iovlen = 1, .msg_control = control, .msg_controllen = sizeof control };
	ssize_t n = recvmsg(fd, &mh, MSG_CMSG_CLOEXEC);
	if (n >= 0)
		take_fds(&mh, pending);
	return n;
}

/* The descriptor that came with a line belongs to that command and is closed after it. */
static void serve_client(struct server *s, int fd)
{
	static char buf[LINE_MAX_LEN];
	size_t len = 0;
	ssize_t n;
	int pending = -1;
	while ((n = receive(fd, buf + len, sizeof buf - 1 - len, &pending)) > 0 || (n < 0 && errno == EINTR)) {
		len += n > 0 ? (size_t)n : 0;
		buf[len] = 0;
		for (char *nl; (nl = strchr(buf, '\n'));) {
			*nl = 0;
			handle_line_with_fd(s, buf, pending, send_reply, &fd);
			replace_fd(&pending, -1);
			len -= (size_t)(nl + 1 - buf);
			memmove(buf, nl + 1, len + 1);
		}
		len = len == sizeof buf - 1 ? 0 : len; /* drop an overlong line */
	}
	replace_fd(&pending, -1);
}

static void serve_child(const struct sys_env *env, int listener, int fd, unsigned uid)
{
	static struct server s;
	signal(SIGCHLD, SIG_DFL);
	close(listener);
	server_init(&s, env, linux_sys_ops(), uid);
	serve_client(&s, fd);
	_exit(0);
}

static int serve(int listener, const struct sys_env *env)
{
	signal(SIGCHLD, SIG_IGN); /* connection processes reap themselves */
	for (;;) {
		unsigned uid = 0;
		int fd = accept4(listener, NULL, NULL, SOCK_CLOEXEC);
		if (fd < 0 && (errno == EINTR || errno == ECONNABORTED))
			continue;
		if (fd < 0)
			return 1;
		if (!read_trusted_peer(fd, &uid) && fork() == 0)
			serve_child(env, listener, fd, uid);
		close(fd);
	}
}

/* init creates and binds /dev/socket/pc_disksd (pc-disksd.rc); listening is the service's job. */
static int open_init_socket(void)
{
	const char *value = getenv("ANDROID_SOCKET_pc_disksd");
	int fd = value ? atoi(value) : -1;
	return fd >= 0 && !listen(fd, 8) ? fd : -1;
}

static int open_path_socket(const char *path)
{
	struct sockaddr_un addr = { .sun_family = AF_UNIX };
	snprintf(addr.sun_path, sizeof addr.sun_path, "%s", path);
	unlink(path);
	int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (fd < 0 || bind(fd, (struct sockaddr *)&addr, sizeof addr) || listen(fd, 8))
		return -1;
	return fd;
}

/* ---- host trials: --root DIR ---------------------------------------------------------- */

static struct sys_env build_root_env(const char *root)
{
	static char paths[7][512];
	static const char *const RELS[] = { "sys", "dev/block", "mountinfo", "packages.list", "mnt/pcdisks", "ntfs3", "config" };
	for (int i = 0; i < 7; i++)
		snprintf(paths[i], sizeof paths[i], "%s/%s", root, RELS[i]);
	struct sys_env env = *linux_sys_env();
	env.sysfs = paths[0];
	env.dev_dir = paths[1];
	env.mountinfo = paths[2];
	env.packages_list = paths[3];
	env.mount_root = paths[4];
	env.ntfs3_proc = paths[5];
	env.context = "";
	env.config_dir = paths[6];
	return env;
}

static const char *find_option(int argc, char **argv, const char *name)
{
	for (int i = 1; i + 1 < argc; i++)
		if (!strcmp(argv[i], name))
			return argv[i + 1];
	return NULL;
}

int main(int argc, char **argv)
{
	static struct sys_env root_env;
	const char *path = find_option(argc, argv, "--socket");
	const char *root = find_option(argc, argv, "--root");
	const struct sys_env *env = linux_sys_env();
	if (root) {
		root_env = build_root_env(root);
		env = &root_env;
	}
	make_dirs(env->mount_root, 0755);
	int listener = path ? open_path_socket(path) : open_init_socket();
	if (listener < 0) {
		fprintf(stderr, "pc-disksd: no socket (%s)\n", strerror(errno));
		return 1;
	}
	signal(SIGPIPE, SIG_IGN);
	signal(SIGCHLD, SIG_IGN);
	/* init starts the service at boot (pc-disksd.rc): mounts set to mount at startup come up then. */
	if (fork() == 0) {
		close(listener);
		run_boot_pass(env, linux_sys_ops());
		_exit(0);
	}
	return serve(listener, env);
}
