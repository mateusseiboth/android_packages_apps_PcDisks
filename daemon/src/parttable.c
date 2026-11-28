#include "parttable.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "util.h"

#define MBR_SIGNATURE 0xaa55
#define MBR_ENTRIES 446
#define MBR_PROTECTIVE 0xee
#define MBR_ESP 0xef
#define GPT_HEADER_SIZE 92
#define GPT_REVISION 0x00010000u
#define GPT_ENTRIES 128
#define GPT_ENTRY_SIZE 128
#define GPT_NAME_UNITS 36
#define MAX_LOGICAL 64
#define MBR_MAX_SECTORS 0xffffffffull
#define MIN_GAP_ALIGNS 4 /* smaller gaps are only alignment leftovers */

/* ---- CRC-32 (IEEE 802.3, as GPT uses it) ----------------------------------------------- */

static uint32_t crc32(const uint8_t *data, size_t len)
{
	uint32_t crc = 0xffffffffu;
	for (size_t i = 0; i < len; i++) {
		crc ^= data[i];
		for (int k = 0; k < 8; k++)
			crc = crc >> 1 ^ (0xedb88320u & (0u - (crc & 1)));
	}
	return ~crc;
}

/* ---- GUIDs ---------------------------------------------------------------------------- */

void format_guid(const uint8_t g[16], char *out, size_t cap)
{
	snprintf(out, cap, "%08X-%04X-%04X-%02X%02X-%02X%02X%02X%02X%02X%02X", get_le32(g), get_le16(g + 4),
		 get_le16(g + 6), g[8], g[9], g[10], g[11], g[12], g[13], g[14], g[15]);
}

int parse_guid(const char *text, uint8_t out[16])
{
	unsigned a, b, c, d[8];
	if (strlen(text) != 36 ||
	    sscanf(text, "%8x-%4x-%4x-%2x%2x-%2x%2x%2x%2x%2x%2x", &a, &b, &c, &d[0], &d[1], &d[2], &d[3], &d[4], &d[5],
		   &d[6], &d[7]) != 11)
		return -1;
	put_le32(out, a);
	put_le16(out + 4, (uint16_t)b);
	put_le16(out + 6, (uint16_t)c);
	for (int i = 0; i < 8; i++)
		out[8 + i] = (uint8_t)d[i];
	return 0;
}

static int is_zero(const uint8_t *p, size_t len)
{
	for (size_t i = 0; i < len; i++)
		if (p[i])
			return 0;
	return 1;
}

#define GUID_LINUX "0FC63DAF-8483-4772-8E79-3D69D8477DE4"
#define GUID_MS_DATA "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7"
#define GUID_ESP "C12A7328-F81F-11D2-BA4B-00A0C93EC93B"

/* The type each file system Disks formats is given. */
static const struct {
	const char *fs;
	const char *gpt;
	uint8_t mbr;
} TYPES[] = {
	{ "ext4", GUID_LINUX, 0x83 },	{ "f2fs", GUID_LINUX, 0x83 },	 { "btrfs", GUID_LINUX, 0x83 },
	{ "vfat", GUID_MS_DATA, 0x0c }, { "exfat", GUID_MS_DATA, 0x07 }, { "ntfs", GUID_MS_DATA, 0x07 },
	{ "luks", "CA7D7CCB-63ED-4C53-861C-1742536059CC", 0x83 },
};

const char *find_gpt_type(const char *fs)
{
	for (size_t i = 0; i < sizeof TYPES / sizeof *TYPES; i++)
		if (!strcmp(TYPES[i].fs, fs))
			return TYPES[i].gpt;
	return GUID_LINUX;
}

uint8_t find_mbr_type(const char *fs)
{
	for (size_t i = 0; i < sizeof TYPES / sizeof *TYPES; i++)
		if (!strcmp(TYPES[i].fs, fs))
			return TYPES[i].mbr;
	return 0x83;
}

static void make_random_guid(uint8_t g[16], const uint8_t random[16])
{
	memcpy(g, random, 16);
	g[7] = (uint8_t)((g[7] & 0x0f) | 0x40);
	g[8] = (uint8_t)((g[8] & 0x3f) | 0x80);
}

/* ---- reading GPT ---------------------------------------------------------------------- */

static uint32_t entry_sectors(const struct part_table *t)
{
	return (t->entry_count * t->entry_size + t->lbs - 1) / t->lbs;
}

static int read_gpt_header(int fd, struct part_table *t, uint64_t lba, uint8_t *head)
{
	if (read_at(fd, head, t->lbs, lba * t->lbs) || memcmp(head, "EFI PART", 8))
		return -1;
	uint32_t size = get_le32(head + 12), stored = get_le32(head + 16);
	if (size < GPT_HEADER_SIZE || size > t->lbs)
		return -1;
	put_le32(head + 16, 0);
	int valid = crc32(head, size) == stored;
	put_le32(head + 16, stored);
	return valid ? 0 : -1;
}

static void read_gpt_entry(struct part_table *t, int slot)
{
	const uint8_t *e = t->raw + (size_t)slot * t->entry_size;
	if (is_zero(e, 16) || t->count >= PART_MAX)
		return;
	struct part_entry *p = &t->entries[t->count++];
	*p = (struct part_entry){ .number = slot + 1, .slot = slot };
	memcpy(p->type, e, 16);
	memcpy(p->unique, e + 16, 16);
	p->start = get_le64(e + 32);
	p->size = get_le64(e + 40) >= p->start ? get_le64(e + 40) - p->start + 1 : 0;
	p->attrs = get_le64(e + 48);
	decode_utf16(e + 56, GPT_NAME_UNITS, p->name, sizeof p->name);
}

static int read_gpt(int fd, struct part_table *t)
{
	uint8_t *head = malloc(t->lbs);
	int failed = !head || (read_gpt_header(fd, t, 1, head) && read_gpt_header(fd, t, t->sectors - 1, head));
	if (!failed) {
		t->first_usable = get_le64(head + 40);
		t->last_usable = get_le64(head + 48);
		memcpy(t->disk_guid, head + 56, 16);
		t->entries_lba = get_le64(head + 72);
		t->entry_count = get_le32(head + 80);
		t->entry_size = get_le32(head + 84);
		failed = t->entry_size < GPT_ENTRY_SIZE || (uint64_t)t->entry_count * t->entry_size > GPT_RAW_MAX ||
			 read_at(fd, t->raw, (size_t)t->entry_count * t->entry_size, t->entries_lba * t->lbs) ||
			 crc32(t->raw, (size_t)t->entry_count * t->entry_size) != get_le32(head + 88);
	}
	free(head);
	for (uint32_t i = 0; !failed && i < t->entry_count; i++)
		read_gpt_entry(t, (int)i);
	t->kind = failed ? TABLE_NONE : TABLE_GPT;
	return failed ? -1 : 0;
}

/* ---- reading MBR ---------------------------------------------------------------------- */

static int is_extended_type(uint8_t type) { return type == 0x05 || type == 0x0f || type == 0x85; }

static void add_mbr_entry(struct part_table *t, int number, int slot, const uint8_t *e, uint64_t start, int is_logical)
{
	if (t->count >= PART_MAX)
		return;
	t->entries[t->count++] = (struct part_entry){ .number = number, .slot = slot, .mbr_type = e[4], .start = start,
						      .size = get_le32(e + 12), .is_logical = is_logical,
						      .is_boot = e[0] == 0x80, .is_extended = is_extended_type(e[4]) };
}

/* Logical partitions: a chain of extended boot records, each pointing at the next (relative to the container). */
static void read_logical(int fd, struct part_table *t, uint64_t container)
{
	uint8_t ebr[512];
	uint64_t at = container;
	for (int number = 5; number < 5 + MAX_LOGICAL; number++) {
		if (read_at(fd, ebr, sizeof ebr, at * t->lbs) || get_le16(ebr + 510) != MBR_SIGNATURE)
			return;
		const uint8_t *first = ebr + MBR_ENTRIES, *next = first + 16;
		if (first[4])
			add_mbr_entry(t, number, -1, first, at + get_le32(first + 8), 1);
		if (!is_extended_type(next[4]) || !get_le32(next + 8))
			return;
		at = container + get_le32(next + 8);
	}
}

static int is_sane_mbr(const struct part_table *t)
{
	for (int i = 0; i < 4; i++) {
		const uint8_t *e = t->mbr + MBR_ENTRIES + i * 16;
		uint64_t start = get_le32(e + 8), size = get_le32(e + 12);
		if ((e[0] != 0 && e[0] != 0x80) || (e[4] && (!start || start + size > t->sectors + 1)))
			return 0;
	}
	return 1;
}

static void read_mbr(int fd, struct part_table *t)
{
	t->kind = TABLE_MBR;
	t->first_usable = ALIGN_BYTES / t->lbs;
	t->last_usable = (t->sectors < MBR_MAX_SECTORS ? t->sectors : MBR_MAX_SECTORS) - 1;
	for (int i = 0; i < 4; i++) {
		const uint8_t *e = t->mbr + MBR_ENTRIES + i * 16;
		if (!e[4])
			continue;
		add_mbr_entry(t, i + 1, i, e, get_le32(e + 8), 0);
		if (is_extended_type(e[4]))
			read_logical(fd, t, get_le32(e + 8));
	}
}

int read_part_table(int fd, unsigned lbs, uint64_t sectors, struct part_table *t)
{
	memset(t, 0, sizeof *t);
	t->lbs = lbs;
	t->sectors = sectors;
	if (read_at(fd, t->mbr, sizeof t->mbr, 0) || get_le16(t->mbr + 510) != MBR_SIGNATURE)
		return 0;
	for (int i = 0; i < 4; i++)
		if (t->mbr[MBR_ENTRIES + i * 16 + 4] == MBR_PROTECTIVE) {
			read_gpt(fd, t); /* a broken GPT reads as no table */
			return 0;
		}
	if (is_sane_mbr(t))
		read_mbr(fd, t);
	return 0;
}

const struct part_entry *find_entry(const struct part_table *t, int number)
{
	for (int i = 0; i < t->count; i++)
		if (t->entries[i].number == number)
			return &t->entries[i];
	return NULL;
}

/* ---- free gaps ------------------------------------------------------------------------ */

static int compare_entries(const void *a, const void *b)
{
	const struct part_entry *x = *(const struct part_entry *const *)a, *y = *(const struct part_entry *const *)b;
	return x->start < y->start ? -1 : x->start > y->start;
}

/* A disk without a partition table has no sector size: align to single sectors there. */
static uint64_t align_sectors(const struct part_table *t)
{
	if (!t->lbs || ALIGN_BYTES < t->lbs)
		return 1;
	return ALIGN_BYTES / t->lbs;
}

static int add_gap(const struct part_table *t, uint64_t from, uint64_t to, struct gap *out, int count, int max)
{
	uint64_t align = align_sectors(t);
	uint64_t start = (from + align - 1) / align * align;
	uint64_t end = (to + 1) / align * align; /* exclusive */
	if (count >= max || end <= start || end - start < MIN_GAP_ALIGNS * align)
		return count;
	out[count] = (struct gap){ .start = start, .size = end - start };
	return count + 1;
}

int find_gaps(const struct part_table *t, struct gap *out, int max)
{
	const struct part_entry *sorted[PART_MAX];
	int n = 0, count = 0;
	if (t->kind == TABLE_NONE)
		return 0;
	for (int i = 0; i < t->count; i++)
		if (!t->entries[i].is_logical)
			sorted[n++] = &t->entries[i];
	qsort(sorted, (size_t)n, sizeof *sorted, compare_entries);
	uint64_t cursor = t->first_usable;
	for (int i = 0; i < n; i++) {
		if (sorted[i]->start > cursor)
			count = add_gap(t, cursor, sorted[i]->start - 1, out, count, max);
		uint64_t end = sorted[i]->start + sorted[i]->size;
		cursor = end > cursor ? end : cursor;
	}
	if (t->last_usable >= cursor)
		count = add_gap(t, cursor, t->last_usable, out, count, max);
	return count;
}

/* One alignment unit before each logical partition holds its extended boot record. */
int find_logical_gaps(const struct part_table *t, struct gap *out, int count, int max)
{
	const struct part_entry *logical[PART_MAX];
	uint64_t align = align_sectors(t);
	for (int i = 0; i < t->count; i++) {
		const struct part_entry *ext = &t->entries[i];
		if (!ext->is_extended || ext->is_logical)
			continue;
		int n = 0;
		for (int k = 0; k < t->count; k++)
			if (t->entries[k].is_logical)
				logical[n++] = &t->entries[k];
		qsort(logical, (size_t)n, sizeof *logical, compare_entries);
		uint64_t cursor = ext->start + align, end = ext->start + ext->size;
		int first = count;
		for (int k = 0; k < n; k++) {
			uint64_t ebr = logical[k]->start > align ? logical[k]->start - align : 0;
			if (ebr > cursor)
				count = add_gap(t, cursor, ebr - 1, out, count, max);
			uint64_t next = logical[k]->start + logical[k]->size + align;
			cursor = next > cursor ? next : cursor;
		}
		if (end > cursor)
			count = add_gap(t, cursor, end - 1, out, count, max);
		for (int k = first; k < count; k++)
			out[k].in_extended = 1;
	}
	return count;
}

/* ---- changes -------------------------------------------------------------------------- */

void build_gpt(struct part_table *t, unsigned lbs, uint64_t sectors, const uint8_t random[32])
{
	memset(t, 0, sizeof *t);
	t->kind = TABLE_GPT;
	t->lbs = lbs;
	t->sectors = sectors;
	t->entry_count = GPT_ENTRIES;
	t->entry_size = GPT_ENTRY_SIZE;
	t->entries_lba = 2;
	t->first_usable = 2 + entry_sectors(t);
	t->last_usable = sectors - 2 - entry_sectors(t);
	make_random_guid(t->disk_guid, random);
	uint8_t *e = t->mbr + MBR_ENTRIES;
	e[2] = 0x02; /* CHS 0/0/2 */
	e[4] = MBR_PROTECTIVE;
	e[5] = e[6] = e[7] = 0xff;
	put_le32(e + 8, 1);
	put_le32(e + 12, (uint32_t)(sectors - 1 > MBR_MAX_SECTORS ? MBR_MAX_SECTORS : sectors - 1));
	put_le16(t->mbr + 510, MBR_SIGNATURE);
}

void build_mbr(struct part_table *t, unsigned lbs, uint64_t sectors, const uint8_t random[32])
{
	memset(t, 0, sizeof *t);
	t->kind = TABLE_MBR;
	t->lbs = lbs;
	t->sectors = sectors;
	memcpy(t->mbr + 440, random, 4);
	put_le16(t->mbr + 510, MBR_SIGNATURE);
	t->first_usable = ALIGN_BYTES / lbs;
	t->last_usable = (sectors < MBR_MAX_SECTORS ? sectors : MBR_MAX_SECTORS) - 1;
}

static int overlaps(const struct part_table *t, uint64_t start, uint64_t size)
{
	for (int i = 0; i < t->count; i++) {
		const struct part_entry *p = &t->entries[i];
		if (!p->is_logical && start < p->start + p->size && p->start < start + size)
			return 1;
	}
	return 0;
}

static int add_gpt_partition(struct part_table *t, uint64_t start, uint64_t size, const char *fs, const char *name,
			     const uint8_t random[16])
{
	for (uint32_t slot = 0; slot < t->entry_count; slot++) {
		uint8_t *e = t->raw + (size_t)slot * t->entry_size;
		if (!is_zero(e, 16))
			continue;
		memset(e, 0, t->entry_size);
		parse_guid(find_gpt_type(fs), e);
		make_random_guid(e + 16, random);
		put_le64(e + 32, start);
		put_le64(e + 40, start + size - 1);
		encode_utf16(name, e + 56, GPT_NAME_UNITS);
		return (int)slot + 1;
	}
	return -1;
}

static void put_lba_only_chs(uint8_t *chs) { chs[0] = 0xfe, chs[1] = 0xff, chs[2] = 0xff; }

static int add_mbr_partition(struct part_table *t, uint64_t start, uint64_t size, const char *fs)
{
	if (start + size > MBR_MAX_SECTORS)
		return -1;
	for (int slot = 0; slot < 4; slot++) {
		uint8_t *e = t->mbr + MBR_ENTRIES + slot * 16;
		if (e[4])
			continue;
		memset(e, 0, 16);
		put_lba_only_chs(e + 1);
		e[4] = find_mbr_type(fs);
		put_lba_only_chs(e + 5);
		put_le32(e + 8, (uint32_t)start);
		put_le32(e + 12, (uint32_t)size);
		return slot + 1;
	}
	return -1;
}

int add_partition(struct part_table *t, uint64_t start, uint64_t size, const char *fs, const char *name,
		  const uint8_t random[16], int *number)
{
	if (!size || start < t->first_usable || start + size - 1 > t->last_usable || overlaps(t, start, size))
		return -1;
	*number = t->kind == TABLE_GPT ? add_gpt_partition(t, start, size, fs, name, random)
		  : t->kind == TABLE_MBR ? add_mbr_partition(t, start, size, fs)
					 : -1;
	return *number > 0 ? 0 : -1;
}

static int has_logical(const struct part_table *t)
{
	for (int i = 0; i < t->count; i++)
		if (t->entries[i].is_logical)
			return 1;
	return 0;
}

int remove_partition(struct part_table *t, int number)
{
	const struct part_entry *p = find_entry(t, number);
	if (!p || p->is_logical || (p->is_extended && has_logical(t)))
		return -1;
	if (t->kind == TABLE_GPT)
		memset(t->raw + (size_t)p->slot * t->entry_size, 0, t->entry_size);
	else
		memset(t->mbr + MBR_ENTRIES + p->slot * 16, 0, 16);
	return 0;
}

int change_type(struct part_table *t, int number, const char *fs)
{
	const struct part_entry *p = find_entry(t, number);
	uint8_t esp[16];
	parse_guid(GUID_ESP, esp);
	if (!p || p->is_logical)
		return -1;
	if (!strcmp(fs, "vfat") && (p->mbr_type == MBR_ESP || !memcmp(p->type, esp, 16)))
		return 0; /* an ESP formatted as FAT stays an ESP */
	if (t->kind == TABLE_GPT)
		return parse_guid(find_gpt_type(fs), t->raw + (size_t)p->slot * t->entry_size);
	t->mbr[MBR_ENTRIES + p->slot * 16 + 4] = find_mbr_type(fs);
	return 0;
}

static uint8_t *find_raw(struct part_table *t, const struct part_entry *p)
{
	return t->kind == TABLE_GPT ? t->raw + (size_t)p->slot * t->entry_size : t->mbr + MBR_ENTRIES + p->slot * 16;
}

static int edit_gpt(uint8_t *e, const struct entry_edit *edit)
{
	if (edit->type && parse_guid(edit->type, e))
		return -1;
	if (edit->name) {
		memset(e + 56, 0, GPT_NAME_UNITS * 2);
		encode_utf16(edit->name, e + 56, GPT_NAME_UNITS);
	}
	if (edit->attrs >= 0)
		put_le64(e + 48, (uint64_t)edit->attrs);
	return 0;
}

static int edit_mbr(uint8_t *e, const struct entry_edit *edit)
{
	unsigned type = 0;
	if (edit->type && (sscanf(edit->type, "0x%x", &type) != 1 || !type || type > 0xff || is_extended_type((uint8_t)type)))
		return -1;
	e[4] = edit->type ? (uint8_t)type : e[4];
	e[0] = edit->is_boot < 0 ? e[0] : edit->is_boot ? 0x80 : 0x00;
	return 0;
}

int edit_partition(struct part_table *t, int number, const struct entry_edit *edit)
{
	const struct part_entry *p = find_entry(t, number);
	if (!p || p->is_logical || p->is_extended)
		return -1;
	return t->kind == TABLE_GPT ? edit_gpt(find_raw(t, p), edit) : edit_mbr(find_raw(t, p), edit);
}

uint64_t find_max_size(const struct part_table *t, int number)
{
	const struct part_entry *p = find_entry(t, number);
	if (!p || p->is_logical)
		return 0;
	uint64_t limit = t->last_usable + 1;
	for (int i = 0; i < t->count; i++) {
		const struct part_entry *o = &t->entries[i];
		if (o != p && !o->is_logical && o->start > p->start && o->start < limit)
			limit = o->start;
	}
	return limit - p->start;
}

int resize_partition(struct part_table *t, int number, uint64_t size)
{
	const struct part_entry *p = find_entry(t, number);
	if (!p || p->is_logical || p->is_extended || !size || size > find_max_size(t, number))
		return -1;
	uint8_t *e = find_raw(t, p);
	if (t->kind == TABLE_GPT)
		put_le64(e + 40, p->start + size - 1);
	else
		put_le32(e + 12, (uint32_t)size);
	return 0;
}

/* ---- writing -------------------------------------------------------------------------- */

static void build_gpt_header(const struct part_table *t, uint8_t *head, uint64_t my_lba, uint64_t alt_lba,
			     uint64_t entries_lba)
{
	memset(head, 0, t->lbs);
	memcpy(head, "EFI PART", 8);
	put_le32(head + 8, GPT_REVISION);
	put_le32(head + 12, GPT_HEADER_SIZE);
	put_le64(head + 24, my_lba);
	put_le64(head + 32, alt_lba);
	put_le64(head + 40, t->first_usable);
	put_le64(head + 48, t->last_usable);
	memcpy(head + 56, t->disk_guid, 16);
	put_le64(head + 72, entries_lba);
	put_le32(head + 80, t->entry_count);
	put_le32(head + 84, t->entry_size);
	put_le32(head + 88, crc32(t->raw, (size_t)t->entry_count * t->entry_size));
	put_le32(head + 16, crc32(head, GPT_HEADER_SIZE));
}

static int write_gpt(int fd, const struct part_table *t, int is_new)
{
	size_t bytes = (size_t)t->entry_count * t->entry_size;
	uint64_t last = t->sectors - 1, backup_entries = last - entry_sectors(t);
	uint8_t *head = malloc(t->lbs);
	int failed = !head || (is_new && write_at(fd, t->mbr, sizeof t->mbr, 0));
	if (!failed) {
		build_gpt_header(t, head, 1, last, 2);
		failed = write_at(fd, t->raw, bytes, 2 * (uint64_t)t->lbs) || write_at(fd, head, t->lbs, t->lbs);
	}
	if (!failed) {
		build_gpt_header(t, head, last, 1, backup_entries);
		failed = write_at(fd, t->raw, bytes, backup_entries * t->lbs) || write_at(fd, head, t->lbs, last * t->lbs);
	}
	free(head);
	return failed ? -1 : 0;
}

int write_part_table(int fd, const struct part_table *t, int is_new)
{
	int failed = t->kind == TABLE_GPT ? write_gpt(fd, t, is_new)
		     : t->kind == TABLE_MBR ? write_at(fd, t->mbr, sizeof t->mbr, 0)
					    : -1;
	return failed || fsync(fd) ? -1 : 0;
}
