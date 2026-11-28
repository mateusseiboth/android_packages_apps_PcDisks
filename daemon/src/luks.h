/*
 * LUKS1 encrypted partitions, written from the public LUKS1 on-disk format specification: the header, the
 * PBKDF2 key slots with the anti-forensic splitter, aes-xts-plain64 key material, and the master key digest.
 * BoringSSL's libcrypto gives PBKDF2, the hashes and AES (XTS is built here on AES-ECB); the open volume is a
 * dm-crypt mapping made through the device-mapper ioctls (sys_ops). LUKS2 is recognized, not opened.
 */
#pragma once
#include <stddef.h>
#include <stdint.h>

#include "disks.h"
#include "sysops.h"

#define LUKS_SECTOR 512

struct luks_header {
	int version;
	char cipher[33], mode[33], hash[33];
	uint32_t payload; /* sectors */
	uint32_t key_bytes;
	char uuid[41];
};

int read_luks_header(int fd, struct luks_header *out);
/* The dm-crypt mapping name Disks gives a partition's open volume. */
void build_mapping_name(char *out, size_t cap, const char *part);
const char *unlock_luks(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			const char *passphrase);
const char *lock_luks(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p);
/* A new LUKS1 header with key slot 0 for passphrase (aes-xts-plain64, 512-bit key, sha256). */
const char *format_luks(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			const char *passphrase);
const char *change_luks_passphrase(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
				   const char *old_passphrase, const char *new_passphrase);
/* The kernel name (dm-N) of the open volume of p, or -1. */
int find_mapping_device(const struct sys_env *env, const struct partition_info *p, char *out, size_t cap);
