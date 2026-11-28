#include "fslabels.h"

#include <ctype.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "util.h"

#define DIR_ENTRY 32
#define MAX_DIR_CLUSTERS 64
#define MAX_CLUSTER_BYTES (1u << 20)

/* ---- exFAT ---------------------------------------------------------------------------- */

#define EXFAT_LABEL_USED 0x83
#define EXFAT_LABEL_UNUSED 0x03
#define EXFAT_END 0x00
#define EXFAT_EOC 0xfffffff8u

struct exfat_geometry {
	uint64_t fat;  /* byte offset of the FAT */
	uint64_t heap; /* byte offset of cluster 2 */
	uint32_t cluster_bytes;
	uint32_t root;
};

static int read_exfat_geometry(int fd, struct exfat_geometry *g)
{
	uint8_t boot[512];
	if (read_at(fd, boot, sizeof boot, 0) || memcmp(boot + 3, "EXFAT   ", 8))
		return -1;
	unsigned bps_shift = boot[108], spc_shift = boot[109];
	if (bps_shift < 9 || bps_shift > 12 || bps_shift + spc_shift > 25)
		return -1;
	g->fat = (uint64_t)get_le32(boot + 80) << bps_shift;
	g->heap = (uint64_t)get_le32(boot + 88) << bps_shift;
	g->cluster_bytes = 1u << (bps_shift + spc_shift);
	g->root = get_le32(boot + 96);
	return g->root >= 2 ? 0 : -1;
}

static uint32_t next_exfat_cluster(int fd, const struct exfat_geometry *g, uint32_t cluster)
{
	uint8_t entry[4];
	return read_at(fd, entry, sizeof entry, g->fat + (uint64_t)cluster * 4) ? EXFAT_EOC : get_le32(entry);
}

/* The byte offset of the first root directory entry whose type is in types (a NUL-terminated list), or 0. */
static uint64_t find_exfat_entry(int fd, const struct exfat_geometry *g, const char *types)
{
	uint8_t entry[DIR_ENTRY];
	uint32_t cluster = g->root;
	for (int visited = 0; cluster >= 2 && cluster < EXFAT_EOC && visited < MAX_DIR_CLUSTERS; visited++) {
		uint64_t base = g->heap + (uint64_t)(cluster - 2) * g->cluster_bytes;
		for (uint32_t off = 0; off < g->cluster_bytes; off += DIR_ENTRY) {
			if (read_at(fd, entry, sizeof entry, base + off))
				return 0;
			if (entry[0] == EXFAT_END)
				return 0;
			if (strchr(types, entry[0]))
				return base + off;
		}
		cluster = next_exfat_cluster(fd, g, cluster);
	}
	return 0;
}

int read_exfat_label(int fd, char *out, size_t cap)
{
	struct exfat_geometry g;
	uint8_t entry[DIR_ENTRY];
	const char used[] = { (char)EXFAT_LABEL_USED, 0 };
	out[0] = 0;
	uint64_t at = fd >= 0 && !read_exfat_geometry(fd, &g) ? find_exfat_entry(fd, &g, used) : 0;
	if (!at || read_at(fd, entry, sizeof entry, at))
		return -1;
	unsigned count = entry[1] > EXFAT_LABEL_MAX ? EXFAT_LABEL_MAX : entry[1];
	decode_utf16(entry + 2, count, out, cap);
	return 0;
}

/* The label entry when there is one, else the end of the directory, which the label then takes. */
static uint64_t find_exfat_label_slot(int fd, const struct exfat_geometry *g)
{
	const char labels[] = { (char)EXFAT_LABEL_USED, (char)EXFAT_LABEL_UNUSED, 0 };
	uint64_t at = find_exfat_entry(fd, g, labels);
	uint8_t entry[DIR_ENTRY];
	uint32_t cluster = g->root;
	if (at)
		return at;
	for (int visited = 0; cluster >= 2 && cluster < EXFAT_EOC && visited < MAX_DIR_CLUSTERS; visited++) {
		uint64_t base = g->heap + (uint64_t)(cluster - 2) * g->cluster_bytes;
		for (uint32_t off = 0; off < g->cluster_bytes; off += DIR_ENTRY) {
			if (read_at(fd, entry, sizeof entry, base + off))
				return 0;
			if (entry[0] == EXFAT_END)
				return base + off;
		}
		cluster = next_exfat_cluster(fd, g, cluster);
	}
	return 0;
}

int write_exfat_label(int fd, const char *label)
{
	struct exfat_geometry g;
	uint8_t entry[DIR_ENTRY] = { 0 };
	if (read_exfat_geometry(fd, &g))
		return -1;
	uint64_t at = find_exfat_label_slot(fd, &g);
	if (!at)
		return -1;
	size_t units = encode_utf16(label, entry + 2, EXFAT_LABEL_MAX);
	entry[0] = units ? EXFAT_LABEL_USED : EXFAT_LABEL_UNUSED;
	entry[1] = (uint8_t)units;
	return write_at(fd, entry, sizeof entry, at);
}

/* ---- NTFS ----------------------------------------------------------------------------- */

#define NTFS_VOLUME_RECORD 3
#define NTFS_VOLUME_NAME 0x60
#define NTFS_END 0xffffffffu
#define NTFS_MAX_RECORD 4096

static uint32_t read_ntfs_cluster_bytes(const uint8_t *boot)
{
	uint32_t bps = get_le16(boot + 0x0b);
	uint8_t spc = boot[0x0d];
	return spc > 0x80 ? 1u << (256 - spc) : bps * spc;
}

static uint32_t read_ntfs_record_bytes(const uint8_t *boot, uint32_t cluster)
{
	int8_t v = (int8_t)boot[0x40];
	return v < 0 ? 1u << -v : (uint32_t)v * cluster;
}

/* Every 512-byte stride ends with the update sequence number; the real bytes are kept in the array. */
static int apply_fixups(uint8_t *rec, uint32_t len)
{
	uint16_t usa = get_le16(rec + 4), count = get_le16(rec + 6);
	if ((uint32_t)usa + (uint32_t)count * 2 > len)
		return -1;
	for (uint16_t i = 1; i < count && i * 512u <= len; i++)
		memcpy(rec + i * 512 - 2, rec + usa + i * 2, 2);
	return 0;
}

int read_ntfs_label(int fd, char *out, size_t cap)
{
	uint8_t boot[512], rec[NTFS_MAX_RECORD];
	out[0] = 0;
	if (fd < 0 || read_at(fd, boot, sizeof boot, 0) || memcmp(boot + 3, "NTFS    ", 8))
		return -1;
	uint32_t cluster = read_ntfs_cluster_bytes(boot);
	uint32_t size = read_ntfs_record_bytes(boot, cluster);
	uint64_t at = get_le64(boot + 0x30) * cluster + (uint64_t)NTFS_VOLUME_RECORD * size;
	if (!cluster || size < 512 || size > sizeof rec || read_at(fd, rec, size, at) || memcmp(rec, "FILE", 4) ||
	    apply_fixups(rec, size))
		return -1;
	for (uint32_t a = get_le16(rec + 0x14); a + 0x18 <= size;) {
		uint32_t type = get_le32(rec + a), len = get_le32(rec + a + 4);
		if (type == NTFS_END || len < 0x18 || a + len > size)
			return -1;
		uint32_t value_len = get_le32(rec + a + 0x10);
		uint16_t value_off = get_le16(rec + a + 0x14);
		if (type == NTFS_VOLUME_NAME && !rec[a + 8] && value_off + value_len <= len) {
			decode_utf16(rec + a + value_off, value_len / 2, out, cap);
			return 0;
		}
		a += len;
	}
	return -1;
}

/* ---- FAT ------------------------------------------------------------------------------ */

#define FAT_ATTR_LABEL 0x08
#define FAT_ATTR_DIR 0x10
#define FAT_ATTR_LFN 0x0f
#define FAT_DELETED 0xe5
#define FAT32_EOC 0x0ffffff8u

struct fat_geometry {
	uint32_t bps;
	uint64_t fat;       /* byte offset of the first FAT */
	uint64_t root;      /* FAT12/16: byte offset of the fixed root directory */
	uint32_t root_size; /* its bytes */
	uint64_t data;      /* byte offset of cluster 2 */
	uint32_t cluster_bytes;
	uint32_t root_cluster; /* FAT32 */
	int is_fat32;
	uint32_t backup_boot; /* FAT32: sector of the backup boot sector, 0 when none */
};

static int read_fat_geometry(int fd, uint8_t *boot, struct fat_geometry *g)
{
	if (read_at(fd, boot, 512, 0) || get_le16(boot + 510) != 0xaa55)
		return -1;
	g->bps = get_le16(boot + 11);
	uint32_t spc = boot[13], reserved = get_le16(boot + 14), fats = boot[16], root_entries = get_le16(boot + 17);
	uint32_t fat_size = get_le16(boot + 22) ? get_le16(boot + 22) : get_le32(boot + 36);
	if (g->bps < 512 || !spc || !fats || !fat_size)
		return -1;
	g->is_fat32 = !get_le16(boot + 22);
	g->fat = (uint64_t)reserved * g->bps;
	g->root = g->fat + (uint64_t)fats * fat_size * g->bps;
	g->root_size = root_entries * DIR_ENTRY;
	uint32_t root_sectors = (g->root_size + g->bps - 1) / g->bps;
	g->data = g->root + (uint64_t)root_sectors * g->bps;
	g->cluster_bytes = spc * g->bps;
	g->root_cluster = g->is_fat32 ? get_le32(boot + 44) : 0;
	g->backup_boot = g->is_fat32 ? get_le16(boot + 50) : 0;
	return g->cluster_bytes <= MAX_CLUSTER_BYTES ? 0 : -1;
}

static int is_label_entry(const uint8_t *e)
{
	return e[0] != FAT_DELETED && e[11] != FAT_ATTR_LFN && (e[11] & FAT_ATTR_LABEL) && !(e[11] & FAT_ATTR_DIR);
}

/* A label slot in one directory region: the label entry, else the first free one; 0 when none. */
static uint64_t find_fat_slot_in(int fd, uint64_t base, uint32_t bytes, uint64_t *free_slot, int *ended)
{
	uint8_t e[DIR_ENTRY];
	for (uint32_t off = 0; off < bytes; off += DIR_ENTRY) {
		if (read_at(fd, e, sizeof e, base + off))
			return 0;
		if (e[0] == 0x00) {
			*free_slot = *free_slot ? *free_slot : base + off;
			*ended = 1;
			return 0;
		}
		if (e[0] == FAT_DELETED && !*free_slot)
			*free_slot = base + off;
		if (is_label_entry(e))
			return base + off;
	}
	return 0;
}

static uint32_t next_fat32_cluster(int fd, const struct fat_geometry *g, uint32_t cluster)
{
	uint8_t entry[4];
	return read_at(fd, entry, sizeof entry, g->fat + (uint64_t)cluster * 4) ? FAT32_EOC : get_le32(entry) & 0x0fffffffu;
}

static uint64_t find_fat_label_slot(int fd, const struct fat_geometry *g, int *exists)
{
	uint64_t free_slot = 0, at = 0;
	int ended = 0;
	if (!g->is_fat32)
		at = find_fat_slot_in(fd, g->root, g->root_size, &free_slot, &ended);
	uint32_t cluster = g->root_cluster;
	for (int visited = 0; g->is_fat32 && !at && !ended && cluster >= 2 && cluster < FAT32_EOC &&
			      visited < MAX_DIR_CLUSTERS;
	     visited++) {
		at = find_fat_slot_in(fd, g->data + (uint64_t)(cluster - 2) * g->cluster_bytes, g->cluster_bytes, &free_slot,
				      &ended);
		cluster = next_fat32_cluster(fd, g, cluster);
	}
	*exists = at != 0;
	return at ? at : free_slot;
}

static void build_fat_name(const char *label, char name[11])
{
	memset(name, ' ', 11);
	for (size_t i = 0; i < FAT_LABEL_MAX && label[i]; i++)
		name[i] = (char)toupper((unsigned char)label[i]);
}

static int write_boot_label(int fd, const struct fat_geometry *g, const char name[11])
{
	uint64_t field = g->is_fat32 ? 71 : 43;
	if (write_at(fd, name, 11, field))
		return -1;
	return g->backup_boot ? write_at(fd, name, 11, (uint64_t)g->backup_boot * g->bps + field) : 0;
}

int write_fat_label(int fd, const char *label)
{
	uint8_t boot[512], entry[DIR_ENTRY] = { 0 };
	struct fat_geometry g;
	char name[11];
	int exists = 0;
	if (read_fat_geometry(fd, boot, &g))
		return -1;
	build_fat_name(*label ? label : "NO NAME", name);
	if (write_boot_label(fd, &g, name))
		return -1;
	uint64_t at = find_fat_label_slot(fd, &g, &exists);
	if (!at)
		return 0; /* a full root directory: the boot sector alone carries the label */
	memcpy(entry, name, 11);
	entry[11] = FAT_ATTR_LABEL;
	entry[0] = *label ? entry[0] : FAT_DELETED;
	return exists || *label ? write_at(fd, entry, sizeof entry, at) : 0;
}
