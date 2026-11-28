/*
 * Disk health: SMART of SATA disks (and USB bridges that pass ATA commands) through SG_IO ATA PASS-THROUGH,
 * and the NVMe SMART / health log through the NVMe admin ioctl.
 */
#pragma once
#include <stdint.h>

#include "sysops.h"

#define ATTR_MAX 30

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
};

/* NULL on success, else an error code (not_available). */
const char *read_health(const struct sys_env *env, const struct sys_ops *ops, const char *disk, struct health *out);
