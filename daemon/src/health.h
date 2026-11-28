/*
 * Disk health: SMART of SATA disks (and USB bridges that pass ATA commands) through SG_IO ATA PASS-THROUGH,
 * and the NVMe SMART / health log through the NVMe admin ioctl.
 */
#pragma once
#include <stdint.h>

#include "sysops.h"

#define ATTR_MAX 30
#define TEST_MAX 21

/* One entry of the self-test log, newest first. */
struct self_test {
	char kind[12];   /* short, extended, other */
	char result[16]; /* passed, aborted, interrupted, failed, running */
	long long hours; /* power-on hours when it ran */
};

struct smart_attr {
	int id, flags, value, worst, threshold;
	uint64_t raw;
};

struct health {
	char kind[8];    /* ata, nvme */
	char status[12]; /* good, warning, failing, unknown */
	char model[48], serial[24], firmware[12];
	int temperature;      /* Celsius; -1000 when unknown */
	long long power_on_hours; /* -1 when unknown */
	int life_used;        /* percent of the rated life used, -1 when unknown */
	long long reallocated, pending, uncorrectable, crc_errors; /* ATA, -1 when unknown */
	long long media_errors, error_entries, unsafe_shutdowns, power_cycles; /* NVMe (power cycles: both) */
	int available_spare, spare_threshold, critical_warning; /* NVMe, -1 when unknown */
	unsigned long long bytes_read, bytes_written; /* NVMe */
	int attr_count;
	struct smart_attr attrs[ATTR_MAX];
	int test_running;   /* a self-test runs now */
	int test_remaining; /* its percent left (ATA, in steps of 10) or done (NVMe: 100 - percent) */
	int test_count;
	struct self_test tests[TEST_MAX];
};

/* What the disk offers for power (IDENTIFY). */
struct power_caps {
	int has_standby, has_apm, apm_level; /* apm_level 0 when APM is off */
};

/* kind: short, extended or abort. */
const char *start_self_test(const struct sys_env *env, const struct sys_ops *ops, const char *disk, const char *kind);
const char *read_power_caps(const struct sys_env *env, const struct sys_ops *ops, const char *disk, struct power_caps *out);
/* standby: seconds until the disk spins down, 0 never, -1 leave; apm: 1..254, 255 off, -1 leave. */
const char *apply_power(const struct sys_env *env, const struct sys_ops *ops, const char *disk, int standby, int apm);
/* NULL on success, else an error code (not_available). */
const char *read_health(const struct sys_env *env, const struct sys_ops *ops, const char *disk, struct health *out);
