/*
 * GPT and MBR partition tables: reading them (with the free gaps between partitions), and the changes
 * Disks makes: a new empty table, a partition added in a gap, one removed, one's type changed.
 * Sectors are the disk's logical blocks.
 */
#pragma once
#include <stddef.h>
#include <stdint.h>

#define PART_MAX 128
#define GPT_RAW_MAX (128 * 128)
#define ALIGN_BYTES (1024 * 1024)

enum table_kind { TABLE_NONE, TABLE_MBR, TABLE_GPT };

struct part_entry {
	int number;            /* the kernel's partition number */
	uint64_t start, size;  /* sectors */
	uint8_t type[16];      /* GPT type GUID as stored */
	uint8_t unique[16];
	char name[80];         /* GPT partition name */
	uint8_t mbr_type;
	uint64_t attrs;        /* GPT attribute bits */
	int is_boot;           /* MBR active flag */
	int is_logical;        /* MBR logical partition: listed, never changed */
	int is_extended;       /* MBR extended container */
	int slot;              /* GPT entry index, MBR primary index */
};

struct gap {
	uint64_t start, size; /* sectors, aligned to ALIGN_BYTES */
	int in_extended;      /* inside an MBR extended partition: shown, but no partition is created there */
};

struct part_table {
	enum table_kind kind;
	unsigned lbs;
	uint64_t sectors;
	uint64_t first_usable, last_usable;
	uint64_t entries_lba;
	uint32_t entry_count, entry_size;
	uint8_t disk_guid[16];
	int count;
	struct part_entry entries[PART_MAX];
	uint8_t raw[GPT_RAW_MAX]; /* GPT entry array */
	uint8_t mbr[512];
};

int read_part_table(int fd, unsigned lbs, uint64_t sectors, struct part_table *t);
const struct part_entry *find_entry(const struct part_table *t, int number);
int find_gaps(const struct part_table *t, struct gap *out, int max);
/* The free space inside each MBR extended partition, between its logical partitions; count, appended at out. */
int find_logical_gaps(const struct part_table *t, struct gap *out, int count, int max);
void format_guid(const uint8_t g[16], char *out, size_t cap);
int parse_guid(const char *text, uint8_t out[16]);
/* The type a partition should carry for fs ("ext4", "vfat"...): GPT GUID text and MBR byte. */
const char *find_gpt_type(const char *fs);
uint8_t find_mbr_type(const char *fs);

/* Fresh tables: random holds 32 bytes for the GUIDs or the MBR signature. */
void build_gpt(struct part_table *t, unsigned lbs, uint64_t sectors, const uint8_t random[32]);
void build_mbr(struct part_table *t, unsigned lbs, uint64_t sectors, const uint8_t random[32]);
/* Adds a partition in [start, start+size) for fs; its number goes to *number. -1 when no slot is free. */
int add_partition(struct part_table *t, uint64_t start, uint64_t size, const char *fs, const char *name,
		  const uint8_t random[16], int *number);
int remove_partition(struct part_table *t, int number);
int change_type(struct part_table *t, int number, const char *fs);
/* Edits of an entry: NULL or negative values leave a field as it is. type: GPT GUID text or MBR "0xNN". */
struct entry_edit {
	const char *type;
	const char *name;
	long long attrs; /* GPT */
	int is_boot;     /* MBR */
};
int edit_partition(struct part_table *t, int number, const struct entry_edit *edit);
/* New size in sectors; it must not reach the next partition or the end of the usable area. */
int resize_partition(struct part_table *t, int number, uint64_t size);
/* The largest size (sectors) the partition can grow to: up to the next partition or the usable end. */
uint64_t find_max_size(const struct part_table *t, int number);
/* Writes the table (GPT: both copies, with their checksums; a new GPT also writes the protective MBR). */
int write_part_table(int fd, const struct part_table *t, int is_new);
