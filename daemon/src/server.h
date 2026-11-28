/* pc-disksd's requests: one line in, zero or more data lines out, then OK or ERR code=... */
#pragma once
#include "sysops.h"

#define PROTOCOL_VERSION 1

struct server {
	const struct sys_env *env;
	const struct sys_ops *ops;
	unsigned caller; /* the connected app's uid */
};

/* 0 when the line went out; -1 when the app hung up (long jobs stop then). */
typedef int (*reply_fn)(void *ctx, const char *line);

void server_init(struct server *s, const struct sys_env *env, const struct sys_ops *ops, unsigned caller);
void handle_line(struct server *s, const char *line, reply_fn reply, void *ctx);
/* fd: the file descriptor that came with the line (SCM_RIGHTS), or -1; the caller closes it. */
void handle_line_with_fd(struct server *s, const char *line, int fd, reply_fn reply, void *ctx);
/* At every start: mounts what is set to mount at startup and applies saved power settings. */
void run_boot_pass(const struct sys_env *env, const struct sys_ops *ops);
