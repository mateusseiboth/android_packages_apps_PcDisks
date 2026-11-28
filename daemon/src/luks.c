#include "luks.h"

#include <dirent.h>
#include <fcntl.h>
#include <limits.h>
#include <openssl/evp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "util.h"

#define LUKS_MAGIC "LUKS\xba\xbe"
#define HEADER_BYTES 592
#define SLOTS 8
#define SLOT_ACTIVE 0x00ac71f3u
#define SLOT_INACTIVE 0x0000deadu
#define STRIPES 4000
#define DIGEST_BYTES 20
#define SALT_BYTES 32
#define MASTER_KEY_BYTES 64
#define SLOT_ITERATIONS 600000u
#define DIGEST_ITERATIONS 60000u
#define SLOT_ALIGN_SECTORS 8
#define PAYLOAD_ALIGN_SECTORS 2048
#define XTS_BLOCK 16
#define DM_CIPHER "aes-xts-plain64"

/* Offsets of the LUKS1 header fields (big-endian numbers). */
enum {
	OFF_VERSION = 6, OFF_CIPHER = 8, OFF_MODE = 40, OFF_HASH = 72, OFF_PAYLOAD = 104, OFF_KEY_BYTES = 108,
	OFF_MK_DIGEST = 112, OFF_MK_SALT = 132, OFF_MK_ITER = 164, OFF_UUID = 168, OFF_SLOTS = 208, SLOT_BYTES = 48,
};

static uint32_t get_be32(const uint8_t *p) { return (uint32_t)p[0] << 24 | (uint32_t)p[1] << 16 | (uint32_t)p[2] << 8 | p[3]; }

static void put_be32(uint8_t *p, uint32_t v)
{
	p[0] = (uint8_t)(v >> 24), p[1] = (uint8_t)(v >> 16), p[2] = (uint8_t)(v >> 8), p[3] = (uint8_t)v;
}

static void copy_field(char *out, const uint8_t *src, size_t len)
{
	memcpy(out, src, len);
	out[len] = 0;
}

struct slot {
	uint32_t active, iterations, offset, stripes;
	const uint8_t *salt;
};

static struct slot read_slot(const uint8_t *head, int i)
{
	const uint8_t *s = head + OFF_SLOTS + i * SLOT_BYTES;
	return (struct slot){ get_be32(s), get_be32(s + 4), get_be32(s + 40), get_be32(s + 44), s + 8 };
}

int read_luks_header(int fd, struct luks_header *out)
{
	uint8_t head[HEADER_BYTES];
	*out = (struct luks_header){ 0 };
	if (read_at(fd, head, sizeof head, 0) || memcmp(head, LUKS_MAGIC, 6))
		return -1;
	out->version = head[OFF_VERSION] << 8 | head[OFF_VERSION + 1];
	copy_field(out->uuid, head + OFF_UUID, 40);
	if (out->version != 1)
		return 0;
	copy_field(out->cipher, head + OFF_CIPHER, 32);
	copy_field(out->mode, head + OFF_MODE, 32);
	copy_field(out->hash, head + OFF_HASH, 32);
	out->payload = get_be32(head + OFF_PAYLOAD);
	out->key_bytes = get_be32(head + OFF_KEY_BYTES);
	return 0;
}

/* ---- AES-XTS on AES-ECB (sector number as the tweak: plain64) ---------------------------- */

static const EVP_CIPHER *find_ecb(size_t half)
{
	return half == 32 ? EVP_aes_256_ecb() : half == 16 ? EVP_aes_128_ecb() : NULL;
}

static int run_ecb(const EVP_CIPHER *cipher, const uint8_t *key, int encrypt, uint8_t *buf, size_t len)
{
	EVP_CIPHER_CTX *ctx = EVP_CIPHER_CTX_new();
	int out = 0;
	int ok = ctx && EVP_CipherInit_ex(ctx, cipher, NULL, key, NULL, encrypt) && EVP_CIPHER_CTX_set_padding(ctx, 0) &&
		 EVP_CipherUpdate(ctx, buf, &out, buf, (int)len) && out == (int)len;
	EVP_CIPHER_CTX_free(ctx);
	return ok ? 0 : -1;
}

static void double_tweak(uint8_t t[XTS_BLOCK])
{
	uint8_t carry = 0;
	for (int i = 0; i < XTS_BLOCK; i++) {
		uint8_t next = t[i] >> 7;
		t[i] = (uint8_t)(t[i] << 1 | carry);
		carry = next;
	}
	t[0] ^= carry ? 0x87 : 0;
}

static void apply_tweaks(uint8_t *buf, const uint8_t *tweaks, size_t len)
{
	for (size_t i = 0; i < len; i++)
		buf[i] ^= tweaks[i];
}

/* One 512-byte sector; key holds the data key, then the tweak key. */
static int run_xts(const uint8_t *key, size_t key_len, uint64_t sector, int encrypt, uint8_t *buf)
{
	const EVP_CIPHER *ecb = find_ecb(key_len / 2);
	uint8_t tweaks[LUKS_SECTOR], t[XTS_BLOCK] = { 0 };
	if (!ecb)
		return -1;
	put_le64(t, sector);
	if (run_ecb(ecb, key + key_len / 2, 1, t, sizeof t))
		return -1;
	for (size_t b = 0; b < LUKS_SECTOR; b += XTS_BLOCK, double_tweak(t))
		memcpy(tweaks + b, t, XTS_BLOCK);
	apply_tweaks(buf, tweaks, LUKS_SECTOR);
	int failed = run_ecb(ecb, key, encrypt, buf, LUKS_SECTOR);
	apply_tweaks(buf, tweaks, LUKS_SECTOR);
	return failed;
}

static int run_xts_area(const uint8_t *key, size_t key_len, int encrypt, uint8_t *buf, size_t len)
{
	for (size_t s = 0; s * LUKS_SECTOR < len; s++)
		if (run_xts(key, key_len, s, encrypt, buf + s * LUKS_SECTOR))
			return -1;
	return 0;
}

/* ---- the anti-forensic splitter ------------------------------------------------------- */

static int diffuse(const EVP_MD *md, uint8_t *buf, size_t len)
{
	size_t ds = EVP_MD_size(md);
	uint8_t out[EVP_MAX_MD_SIZE], index[4];
	for (size_t j = 0; j * ds < len; j++) {
		size_t n = len - j * ds < ds ? len - j * ds : ds;
		unsigned got = 0;
		put_be32(index, (uint32_t)j);
		EVP_MD_CTX *ctx = EVP_MD_CTX_new();
		int ok = ctx && EVP_DigestInit_ex(ctx, md, NULL) && EVP_DigestUpdate(ctx, index, 4) &&
			 EVP_DigestUpdate(ctx, buf + j * ds, n) && EVP_DigestFinal_ex(ctx, out, &got);
		EVP_MD_CTX_free(ctx);
		if (!ok)
			return -1;
		memcpy(buf + j * ds, out, n);
	}
	return 0;
}

static int merge_stripes(const EVP_MD *md, const uint8_t *material, size_t key_bytes, uint32_t stripes, uint8_t *key)
{
	memset(key, 0, key_bytes);
	for (uint32_t i = 0; i + 1 < stripes; i++) {
		apply_tweaks(key, material + (size_t)i * key_bytes, key_bytes);
		if (diffuse(md, key, key_bytes))
			return -1;
	}
	apply_tweaks(key, material + (size_t)(stripes - 1) * key_bytes, key_bytes);
	return 0;
}

/* material arrives with random stripes and leaves holding the split key. */
static int split_key(const EVP_MD *md, uint8_t *material, size_t key_bytes, uint32_t stripes, const uint8_t *key)
{
	uint8_t d[MASTER_KEY_BYTES * 2] = { 0 };
	for (uint32_t i = 0; i + 1 < stripes; i++) {
		apply_tweaks(d, material + (size_t)i * key_bytes, key_bytes);
		if (diffuse(md, d, key_bytes))
			return -1;
	}
	uint8_t *last = material + (size_t)(stripes - 1) * key_bytes;
	memcpy(last, d, key_bytes);
	apply_tweaks(last, key, key_bytes);
	memset(d, 0, sizeof d);
	return 0;
}

/* ---- key slots ------------------------------------------------------------------------ */

struct volume {
	int fd;
	uint8_t head[HEADER_BYTES];
	struct luks_header h;
	const EVP_MD *md;
};

static size_t material_bytes(size_t key_bytes, uint32_t stripes)
{
	return (key_bytes * stripes + LUKS_SECTOR - 1) / LUKS_SECTOR * LUKS_SECTOR;
}

static int derive(const struct volume *v, const char *pass, const uint8_t *salt, uint32_t iterations, uint8_t *out,
		  size_t len)
{
	return PKCS5_PBKDF2_HMAC(pass, strlen(pass), salt, SALT_BYTES, iterations, v->md, len, out) ? 0 : -1;
}

static int is_master_key(const struct volume *v, const uint8_t *key)
{
	uint8_t digest[DIGEST_BYTES];
	int ok = PKCS5_PBKDF2_HMAC((const char *)key, v->h.key_bytes, v->head + OFF_MK_SALT, SALT_BYTES,
				   get_be32(v->head + OFF_MK_ITER), v->md, DIGEST_BYTES, digest);
	return ok && !memcmp(digest, v->head + OFF_MK_DIGEST, DIGEST_BYTES);
}

static int try_slot(const struct volume *v, int i, const char *pass, uint8_t *key)
{
	struct slot s = read_slot(v->head, i);
	size_t bytes = material_bytes(v->h.key_bytes, s.stripes);
	uint8_t derived[MASTER_KEY_BYTES * 2];
	if (s.active != SLOT_ACTIVE || !s.stripes || s.stripes > STRIPES * 4 || v->h.key_bytes > sizeof derived)
		return -1;
	uint8_t *material = malloc(bytes);
	int failed = !material || derive(v, pass, s.salt, s.iterations, derived, v->h.key_bytes) ||
		     read_at(v->fd, material, bytes, (uint64_t)s.offset * LUKS_SECTOR) ||
		     run_xts_area(derived, v->h.key_bytes, 0, material, bytes) ||
		     merge_stripes(v->md, material, v->h.key_bytes, s.stripes, key) || !is_master_key(v, key);
	if (material)
		memset(material, 0, bytes), free(material);
	memset(derived, 0, sizeof derived);
	return failed ? -1 : 0;
}

/* The slot that opens with pass, its master key in key; -1 when none. */
static int find_master_key(const struct volume *v, const char *pass, uint8_t *key)
{
	for (int i = 0; i < SLOTS; i++)
		if (!try_slot(v, i, pass, key))
			return i;
	return -1;
}

static int write_slot(const struct sys_ops *ops, const struct sys_env *env, struct volume *v, int i, const char *pass,
		      const uint8_t *key)
{
	uint8_t *s = v->head + OFF_SLOTS + i * SLOT_BYTES, derived[MASTER_KEY_BYTES * 2];
	size_t bytes = material_bytes(v->h.key_bytes, STRIPES);
	uint8_t *material = calloc(1, bytes);
	int failed = !material || ops->fill_random(env, s + 8, SALT_BYTES) ||
		     ops->fill_random(env, material, v->h.key_bytes * (STRIPES - 1));
	put_be32(s + 4, SLOT_ITERATIONS);
	put_be32(s + 44, STRIPES);
	failed = failed || split_key(v->md, material, v->h.key_bytes, STRIPES, key) ||
		 derive(v, pass, s + 8, SLOT_ITERATIONS, derived, v->h.key_bytes) ||
		 run_xts_area(derived, v->h.key_bytes, 1, material, bytes) ||
		 write_at(v->fd, material, bytes, (uint64_t)read_slot(v->head, i).offset * LUKS_SECTOR);
	if (!failed)
		put_be32(s, SLOT_ACTIVE);
	if (material)
		memset(material, 0, bytes), free(material);
	memset(derived, 0, sizeof derived);
	return failed ? -1 : 0;
}

static int disable_slot(struct volume *v, int i)
{
	struct slot s = read_slot(v->head, i);
	size_t bytes = material_bytes(v->h.key_bytes, s.stripes ? s.stripes : STRIPES);
	uint8_t *zeros = calloc(1, bytes);
	int failed = !zeros || write_at(v->fd, zeros, bytes, (uint64_t)s.offset * LUKS_SECTOR);
	free(zeros);
	put_be32(v->head + OFF_SLOTS + i * SLOT_BYTES, SLOT_INACTIVE);
	return failed ? -1 : 0;
}

/* ---- opening -------------------------------------------------------------------------- */

static const char *open_volume(const struct sys_env *env, const struct partition_info *p, int flags, struct volume *v)
{
	char dev[PATH_MAX];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, p->name);
	*v = (struct volume){ .fd = open(dev, flags | O_CLOEXEC) };
	if (v->fd < 0)
		return "io_error";
	if (read_at(v->fd, v->head, sizeof v->head, 0) || read_luks_header(v->fd, &v->h))
		return "not_luks";
	if (v->h.version != 1)
		return "luks2_unsupported";
	v->md = EVP_get_digestbyname(v->h.hash);
	int is_xts = !strcmp(v->h.cipher, "aes") && !strncmp(v->h.mode, "xts-plain", 9);
	return v->md && is_xts && find_ecb(v->h.key_bytes / 2) ? NULL : "luks_cipher_unsupported";
}

static void close_volume(struct volume *v)
{
	if (v->fd >= 0)
		close(v->fd);
	v->fd = -1;
}

void build_mapping_name(char *out, size_t cap, const char *part)
{
	snprintf(out, cap, "pcdisks-%s", part);
}

int find_mapping_device(const struct sys_env *env, const struct partition_info *p, char *out, size_t cap)
{
	char name[64], dir[PATH_MAX], path[PATH_MAX * 2], text[128];
	build_mapping_name(name, sizeof name, p->name);
	snprintf(dir, sizeof dir, "%s/class/block", env->sysfs);
	DIR *d = opendir(dir);
	int found = -1;
	for (struct dirent *e; d && found && (e = readdir(d));) {
		if (strncmp(e->d_name, "dm-", 3))
			continue;
		snprintf(path, sizeof path, "%s/%s/dm/name", dir, e->d_name);
		if (!read_text(path, text, sizeof text) && !strcmp(text, name)) {
			snprintf(out, cap, "%s", e->d_name);
			found = 0;
		}
	}
	if (d)
		closedir(d);
	return found;
}

const char *unlock_luks(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			const char *passphrase)
{
	struct volume v;
	uint8_t key[MASTER_KEY_BYTES * 2];
	char name[64], dev[24];
	const char *error = open_volume(env, p, O_RDONLY, &v);
	int slot = error ? -1 : find_master_key(&v, passphrase, key);
	close_volume(&v);
	if (error)
		return error;
	if (slot < 0)
		return "wrong_passphrase";
	build_mapping_name(name, sizeof name, p->name);
	snprintf(dev, sizeof dev, "%u:%u", p->major, p->minor);
	uint64_t sectors = p->size / LUKS_SECTOR > v.h.payload ? p->size / LUKS_SECTOR - v.h.payload : 0;
	int failed = !sectors || ops->create_crypt(env, name, DM_CIPHER, key, v.h.key_bytes, dev, v.h.payload, sectors);
	memset(key, 0, sizeof key);
	return failed ? "unlock_failed" : NULL;
}

const char *lock_luks(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p)
{
	char name[64];
	build_mapping_name(name, sizeof name, p->name);
	return ops->remove_mapping(env, name) ? "busy" : NULL;
}

const char *change_luks_passphrase(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
				   const char *old_passphrase, const char *new_passphrase)
{
	struct volume v;
	uint8_t key[MASTER_KEY_BYTES * 2];
	const char *error = open_volume(env, p, O_RDWR, &v);
	int old = error ? -1 : find_master_key(&v, old_passphrase, key);
	int free_slot = -1;
	for (int i = SLOTS - 1; i >= 0; i--)
		free_slot = read_slot(v.head, i).active != SLOT_ACTIVE ? i : free_slot;
	error = error ? error : old < 0 ? "wrong_passphrase" : free_slot < 0 ? "no_free_slot" : NULL;
	/* The new slot is written and saved before the old one goes, so a failure never locks the person out. */
	int failed = error || write_slot(ops, env, &v, free_slot, new_passphrase, key) ||
		     write_at(v.fd, v.head, sizeof v.head, 0) || fsync(v.fd) || disable_slot(&v, old) ||
		     write_at(v.fd, v.head, sizeof v.head, 0) || fsync(v.fd);
	memset(key, 0, sizeof key);
	close_volume(&v);
	return error ? error : failed ? "io_error" : NULL;
}

/* ---- a new volume --------------------------------------------------------------------- */

static void build_uuid(char *out, const uint8_t r[16])
{
	snprintf(out, 37, "%02x%02x%02x%02x-%02x%02x-4%01x%02x-%01x%01x%02x-%02x%02x%02x%02x%02x%02x", r[0], r[1], r[2],
		 r[3], r[4], r[5], r[6] & 15, r[7], 8 | (r[8] & 3), r[8] >> 4, r[9], r[10], r[11], r[12], r[13], r[14],
		 r[15]);
}

static void build_new_header(struct volume *v, const uint8_t uuid_random[16])
{
	char uuid[41] = "";
	uint32_t slot_sectors = (uint32_t)((material_bytes(MASTER_KEY_BYTES, STRIPES) / LUKS_SECTOR + SLOT_ALIGN_SECTORS - 1) /
					   SLOT_ALIGN_SECTORS * SLOT_ALIGN_SECTORS);
	memset(v->head, 0, sizeof v->head);
	memcpy(v->head, LUKS_MAGIC, 6);
	v->head[OFF_VERSION + 1] = 1;
	memcpy(v->head + OFF_CIPHER, "aes", 3);
	memcpy(v->head + OFF_MODE, "xts-plain64", 11);
	memcpy(v->head + OFF_HASH, "sha256", 6);
	uint32_t end = SLOT_ALIGN_SECTORS + SLOTS * slot_sectors;
	put_be32(v->head + OFF_PAYLOAD, (end + PAYLOAD_ALIGN_SECTORS - 1) / PAYLOAD_ALIGN_SECTORS * PAYLOAD_ALIGN_SECTORS);
	put_be32(v->head + OFF_KEY_BYTES, MASTER_KEY_BYTES);
	put_be32(v->head + OFF_MK_ITER, DIGEST_ITERATIONS);
	build_uuid(uuid, uuid_random);
	memcpy(v->head + OFF_UUID, uuid, strlen(uuid));
	for (int i = 0; i < SLOTS; i++) {
		uint8_t *s = v->head + OFF_SLOTS + i * SLOT_BYTES;
		put_be32(s, SLOT_INACTIVE);
		put_be32(s + 40, SLOT_ALIGN_SECTORS + (uint32_t)i * slot_sectors);
		put_be32(s + 44, STRIPES);
	}
	v->h = (struct luks_header){ .version = 1, .key_bytes = MASTER_KEY_BYTES };
	v->md = EVP_sha256();
}

static int write_master_digest(const struct sys_env *env, const struct sys_ops *ops, struct volume *v, const uint8_t *key)
{
	uint8_t *salt = v->head + OFF_MK_SALT;
	return ops->fill_random(env, salt, SALT_BYTES) ||
			       !PKCS5_PBKDF2_HMAC((const char *)key, MASTER_KEY_BYTES, salt, SALT_BYTES, DIGEST_ITERATIONS,
						  v->md, DIGEST_BYTES, v->head + OFF_MK_DIGEST)
		       ? -1
		       : 0;
}

const char *format_luks(const struct sys_env *env, const struct sys_ops *ops, const struct partition_info *p,
			const char *passphrase)
{
	struct volume v = { .fd = -1 };
	uint8_t key[MASTER_KEY_BYTES], uuid[16];
	char dev[PATH_MAX];
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, p->name);
	v.fd = open(dev, O_RDWR | O_CLOEXEC);
	if (v.fd < 0)
		return "io_error";
	int failed = ops->fill_random(env, key, sizeof key) || ops->fill_random(env, uuid, sizeof uuid);
	if (!failed)
		build_new_header(&v, uuid);
	failed = failed || p->size / LUKS_SECTOR <= get_be32(v.head + OFF_PAYLOAD) || write_master_digest(env, ops, &v, key) ||
		 write_slot(ops, env, &v, 0, passphrase, key) || write_at(v.fd, v.head, sizeof v.head, 0) || fsync(v.fd);
	memset(key, 0, sizeof key);
	close_volume(&v);
	return failed ? "format_failed" : NULL;
}
