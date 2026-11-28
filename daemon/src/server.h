/* pc-disksd's requests: one line in, zero or more data lines out, then OK or ERR code=... */
#pragma once
#include "sysops.h"

#define PROTOCOL_VERSION 1

struct server {
	const struct sys_env *env;
	const struct sys_ops *ops;
	unsigned caller; /* the connected app's uid */
};

typedef void (*reply_fn)(void *ctx, const char *line);

void server_init(struct server *s, const struct sys_env *env, const struct sys_ops *ops, unsigned caller);
void handle_line(struct server *s, const char *line, reply_fn reply, void *ctx);
