/*
 * Volume labels that live outside a superblock field: exFAT's volume label directory entry, NTFS's
 * $VOLUME_NAME attribute (read only) and FAT's boot sector plus root directory entry. fd is the partition,
 * which must not be mounted for the writers.
 */
#pragma once
#include <stddef.h>

#define EXFAT_LABEL_MAX 11 /* UTF-16 code units */
#define FAT_LABEL_MAX 11   /* bytes */

int read_exfat_label(int fd, char *out, size_t cap);
int read_ntfs_label(int fd, char *out, size_t cap);
int write_exfat_label(int fd, const char *label);
/* label: at most 11 bytes; it is written upper-case and space padded, as Windows does. */
int write_fat_label(int fd, const char *label);
