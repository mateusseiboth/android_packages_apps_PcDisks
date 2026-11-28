/*
 * Changing partition tables: a new empty table, a partition created (and formatted) in a free gap, a
 * partition deleted. The kernel learns each change with BLKPG for just that partition, which works while
 * other partitions of the disk are mounted; BLKRRPART is the fallback when nothing is.
 */
#pragma once
#include <stddef.h>
#include <stdint.h>

#include "disks.h"
#include "formatting.h"
#include "sysops.h"

const char *create_table(const struct sys_env *env, const struct sys_ops *ops, const struct disk_list *l,
			 const struct disk_info *d, const char *kind);
/* part gets the new partition's name. */
const char *create_partition(const struct sys_env *env, const struct sys_ops *ops, const struct disk_list *l,
			     const struct disk_info *d, uint64_t start, uint64_t size, const char *fs, const char *label,
			     step_fn step, void *ctx, char *part, size_t part_cap, char *detail, size_t cap);
const char *delete_partition(const struct sys_env *env, const struct sys_ops *ops, const struct disk_list *l,
			     const struct disk_info *d, const struct partition_info *p);
