/*
 * What Disks keeps across starts, in <config_dir>/pcdisks.conf: mount options by file system UUID and power
 * settings by disk (model and serial). One line each, in the protocol's own format:
 *   MOUNT_OPTIONS uuid= auto=0/1 read_only=0/1 name= user=
 *   POWER_SETTINGS disk= standby= apm=
 */
#pragma once
#include <stddef.h>

#include "sysops.h"

#define CONFIG_MAX 128

struct mount_options {
	char uuid[40];
	int automount, read_only;
	char name[128];
	unsigned user; /* the Android user whose Files owns the files */
};

struct power_settings {
	char disk[160];
	int standby; /* seconds, 0 = never; -1 = not set */
	int apm;     /* 1..254, 255 = off; -1 = not set */
};

struct config {
	int mount_count, power_count;
	struct mount_options mounts[CONFIG_MAX];
	struct power_settings power[CONFIG_MAX];
};

int read_config(const struct sys_env *env, struct config *c);
int save_config(const struct sys_env *env, const struct config *c);
const struct mount_options *find_mount_options(const struct config *c, const char *uuid);
const struct power_settings *find_power_settings(const struct config *c, const char *disk);
void put_mount_options(struct config *c, const struct mount_options *o);
void put_power_settings(struct config *c, const struct power_settings *p);
