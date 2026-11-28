#include "health.h"

#include <limits.h>
#include <stdio.h>
#include <string.h>

#include "util.h"

#define UNKNOWN_TEMPERATURE -1000

/* ---- ATA ------------------------------------------------------------------------------ */

#define ATA_PASS_THROUGH_16 0x85
#define PROTO_NON_DATA (3 << 1)
#define PROTO_PIO_IN (4 << 1)
#define FLAGS_READ_SECTORS 0x0e /* t_dir from device, byte_block, length in the sector count */
#define FLAGS_CHECK_CONDITION 0x20
#define ATA_IDENTIFY 0xec
#define ATA_SMART 0xb0
#define SMART_READ_DATA 0xd0
#define SMART_READ_THRESHOLDS 0xd1
#define SMART_RETURN_STATUS 0xda
#define SMART_LBA_MID 0x4f
#define SMART_LBA_HIGH 0xc2
#define SMART_FAILING_MID 0xf4
#define SMART_FAILING_HIGH 0x2c
#define SENSE_DESCRIPTORS 0x72
#define ATA_STATUS_DESCRIPTOR 0x09

struct ata_regs {
	uint8_t feature, count, lba_low, command;
};

static void build_ata(uint8_t cdb[16], uint8_t protocol, uint8_t flags, struct ata_regs r)
{
	memset(cdb, 0, 16);
	cdb[0] = ATA_PASS_THROUGH_16;
	cdb[1] = protocol;
	cdb[2] = flags;
	cdb[4] = r.feature;
	cdb[6] = r.count;
	cdb[8] = r.lba_low;
	cdb[10] = r.command == ATA_SMART ? SMART_LBA_MID : 0;
	cdb[12] = r.command == ATA_SMART ? SMART_LBA_HIGH : 0;
	cdb[14] = r.command;
}

static void build_cdb(uint8_t cdb[16], uint8_t protocol, uint8_t flags, uint8_t feature, uint8_t command)
{
	struct ata_regs r = { feature, flags == FLAGS_READ_SECTORS ? 1 : 0, 0, command };
	build_ata(cdb, protocol, flags, r);
}

static int run_ata_regs(const struct sys_env *env, const struct sys_ops *ops, const char *dev, struct ata_regs r, uint8_t *buf)
{
	uint8_t cdb[16], sense[32] = { 0 };
	build_ata(cdb, buf ? PROTO_PIO_IN : PROTO_NON_DATA, buf ? FLAGS_READ_SECTORS : 0, r);
	return ops->ata_command(env, dev, cdb, buf, buf ? 512 : 0, sense, sizeof sense);
}

static int run_ata(const struct sys_env *env, const struct sys_ops *ops, const char *dev, uint8_t feature,
		   uint8_t command, uint8_t *buf)
{
	uint8_t cdb[16], sense[32] = { 0 };
	build_cdb(cdb, PROTO_PIO_IN, FLAGS_READ_SECTORS, feature, command);
	return ops->ata_command(env, dev, cdb, buf, 512, sense, sizeof sense);
}

/* ATA strings are words with their bytes swapped, space padded. */
static void read_ata_string(const uint8_t *id, int first_word, int words, char *out, size_t cap)
{
	size_t n = 0;
	for (int w = first_word; w < first_word + words && n + 2 < cap; w++) {
		out[n++] = (char)id[w * 2 + 1];
		out[n++] = (char)id[w * 2];
	}
	out[n] = 0;
	while (n && out[n - 1] == ' ')
		out[--n] = 0;
	size_t lead = strspn(out, " ");
	memmove(out, out + lead, strlen(out + lead) + 1);
}

static const struct smart_attr *find_attr(const struct health *h, int id)
{
	for (int i = 0; i < h->attr_count; i++)
		if (h->attrs[i].id == id)
			return &h->attrs[i];
	return NULL;
}

static long long read_attr_raw(const struct health *h, int id, uint64_t mask)
{
	const struct smart_attr *a = find_attr(h, id);
	return a ? (long long)(a->raw & mask) : -1;
}

static void read_attributes(struct health *h, const uint8_t *data, const uint8_t *thresholds)
{
	for (int i = 0; i < ATTR_MAX; i++) {
		const uint8_t *a = data + 2 + i * 12;
		if (!a[0])
			continue;
		struct smart_attr *s = &h->attrs[h->attr_count++];
		*s = (struct smart_attr){ .id = a[0], .flags = get_le16(a + 1), .value = a[3], .worst = a[4] };
		for (int k = 5; k >= 0; k--)
			s->raw = s->raw << 8 | a[5 + k];
		for (int k = 0; thresholds && k < ATTR_MAX; k++)
			s->threshold = thresholds[2 + k * 12] == a[0] ? thresholds[3 + k * 12] : s->threshold;
	}
}

/* Normalized values of the wear attributes count the life left, 100 when new. */
static const int WEAR_ATTRS[] = { 231, 233, 177, 202, 169 };

static void apply_ata_counters(struct health *h)
{
	static const int TEMPERATURE_ATTRS[] = { 194, 190 };
	for (size_t i = 0; i < sizeof TEMPERATURE_ATTRS / sizeof *TEMPERATURE_ATTRS; i++) {
		long long raw = read_attr_raw(h, TEMPERATURE_ATTRS[i], 0xff);
		if (raw > 0 && h->temperature == UNKNOWN_TEMPERATURE)
			h->temperature = (int)raw;
	}
	h->power_on_hours = read_attr_raw(h, 9, 0xffffffffu);
	h->power_cycles = read_attr_raw(h, 12, 0xffffffffu);
	h->reallocated = read_attr_raw(h, 5, 0xffffffffu);
	h->pending = read_attr_raw(h, 197, 0xffffffffu);
	h->uncorrectable = read_attr_raw(h, 198, 0xffffffffu);
	h->crc_errors = read_attr_raw(h, 199, 0xffffffffu);
	for (size_t i = 0; i < sizeof WEAR_ATTRS / sizeof *WEAR_ATTRS && h->life_used < 0; i++) {
		const struct smart_attr *a = find_attr(h, WEAR_ATTRS[i]);
		h->life_used = a && a->value <= 100 ? 100 - a->value : -1;
	}
}

/* RETURN STATUS answers in the ATA status descriptor of the sense data: 1 failing, 0 fine, -1 unknown. */
static int read_return_status(const struct sys_env *env, const struct sys_ops *ops, const char *dev)
{
	uint8_t cdb[16], sense[32] = { 0 };
	build_cdb(cdb, PROTO_NON_DATA, FLAGS_CHECK_CONDITION, SMART_RETURN_STATUS, ATA_SMART);
	if (ops->ata_command(env, dev, cdb, NULL, 0, sense, sizeof sense) || sense[0] != SENSE_DESCRIPTORS ||
	    sense[8] != ATA_STATUS_DESCRIPTOR)
		return -1;
	uint8_t mid = sense[8 + 9], high = sense[8 + 11];
	return mid == SMART_FAILING_MID && high == SMART_FAILING_HIGH ? 1 : mid == SMART_LBA_MID ? 0 : -1;
}

static int has_failing_attr(const struct health *h)
{
	for (int i = 0; i < h->attr_count; i++)
		if (h->attrs[i].threshold && h->attrs[i].value <= h->attrs[i].threshold)
			return 1;
	return 0;
}

static void judge_ata(struct health *h, int failing)
{
	int has_bad_sectors = h->reallocated > 0 || h->pending > 0 || h->uncorrectable > 0;
	const char *status = failing > 0 || has_failing_attr(h) ? "failing"
			     : has_bad_sectors || (h->life_used >= 90) ? "warning"
			     : h->attr_count			   ? "good"
								   : "unknown";
	snprintf(h->status, sizeof h->status, "%s", status);
}

/* ---- ATA self-tests ---- */

#define SMART_EXECUTE_OFFLINE 0xd4
#define SMART_READ_LOG 0xd5
#define SELF_TEST_LOG 0x06
#define TEST_STATUS_BYTE 363
#define TEST_IN_PROGRESS 15
#define ATA_LOG_ENTRIES 21

/* The status nibble of the self-test status byte and of the log entries. */
static const char *ata_test_result(unsigned status)
{
	static const char *const RESULTS[16] = { "passed", "aborted", "interrupted", "failed", "failed", "failed", "failed",
						 "failed", "failed", "", "", "", "", "", "", "running" };
	return RESULTS[status & 15][0] ? RESULTS[status & 15] : "other";
}

static const char *ata_test_kind(uint8_t subcommand)
{
	uint8_t kind = subcommand & 0x7f;
	return kind == 1 ? "short" : kind == 2 ? "extended" : "other";
}

static void read_ata_test_state(struct health *h, const uint8_t *data)
{
	uint8_t status = data[TEST_STATUS_BYTE];
	h->test_running = status >> 4 == TEST_IN_PROGRESS;
	h->test_remaining = h->test_running ? (status & 15) * 10 : 0;
}

static void read_ata_test_log(const struct sys_env *env, const struct sys_ops *ops, const char *dev, struct health *h)
{
	uint8_t log[512];
	struct ata_regs r = { SMART_READ_LOG, 1, SELF_TEST_LOG, ATA_SMART };
	if (run_ata_regs(env, ops, dev, r, log))
		return;
	int newest = log[508];
	for (int k = 0; newest >= 1 && newest <= ATA_LOG_ENTRIES && k < ATA_LOG_ENTRIES && h->test_count < TEST_MAX; k++) {
		int index = (newest - 1 - k + ATA_LOG_ENTRIES) % ATA_LOG_ENTRIES;
		const uint8_t *e = log + 2 + index * 24;
		if (!e[0] && !e[1])
			continue;
		struct self_test *t = &h->tests[h->test_count++];
		snprintf(t->kind, sizeof t->kind, "%s", ata_test_kind(e[0]));
		snprintf(t->result, sizeof t->result, "%s", ata_test_result(e[1] >> 4));
		t->hours = get_le16(e + 2);
	}
}

static const char *read_ata_health(const struct sys_env *env, const struct sys_ops *ops, const char *dev,
				   struct health *h)
{
	uint8_t id[512], data[512], thresholds[512];
	if (run_ata(env, ops, dev, 0, ATA_IDENTIFY, id))
		return "not_available";
	snprintf(h->kind, sizeof h->kind, "ata");
	read_ata_string(id, 27, 20, h->model, sizeof h->model);
	read_ata_string(id, 10, 10, h->serial, sizeof h->serial);
	read_ata_string(id, 23, 4, h->firmware, sizeof h->firmware);
	int has_smart = get_le16(id + 82 * 2) & 1;
	if (has_smart && !run_ata(env, ops, dev, SMART_READ_DATA, ATA_SMART, data)) {
		int has_thresholds = !run_ata(env, ops, dev, SMART_READ_THRESHOLDS, ATA_SMART, thresholds);
		read_attributes(h, data, has_thresholds ? thresholds : NULL);
		apply_ata_counters(h);
		read_ata_test_state(h, data);
		read_ata_test_log(env, ops, dev, h);
	}
	judge_ata(h, has_smart ? read_return_status(env, ops, dev) : -1);
	return NULL;
}

/* ---- NVMe ----------------------------------------------------------------------------- */

#define NVME_GET_LOG_PAGE 0x02
#define NVME_IDENTIFY 0x06
#define NVME_IDENTIFY_CONTROLLER 1
#define NVME_SMART_LOG 0x02
#define NVME_GLOBAL_NSID 0xffffffffu
#define NVME_LOG_BYTES 512
#define NVME_IDENTIFY_BYTES 4096
#define NVME_DATA_UNIT 512000ull
#define KELVIN 273
/* Critical warning bits: spare below threshold, temperature, reliability, read only, backup memory. */
#define NVME_WARN_SPARE 0x01
#define NVME_WARN_TEMPERATURE 0x02
#define NVME_FAILING_BITS 0x1c

static void trim_end(char *s)
{
	for (size_t n = strlen(s); n && s[n - 1] == ' '; n--)
		s[n - 1] = 0;
}

static void read_nvme_identity(const struct sys_env *env, const struct sys_ops *ops, const char *dev, struct health *h)
{
	static uint8_t id[NVME_IDENTIFY_BYTES];
	if (ops->nvme_admin(env, dev, NVME_IDENTIFY, 0, NVME_IDENTIFY_CONTROLLER, id, sizeof id))
		return;
	snprintf(h->serial, sizeof h->serial, "%.20s", (const char *)id + 4);
	snprintf(h->model, sizeof h->model, "%.40s", (const char *)id + 24);
	snprintf(h->firmware, sizeof h->firmware, "%.8s", (const char *)id + 64);
	trim_end(h->serial);
	trim_end(h->model);
	trim_end(h->firmware);
}

#define NVME_SELF_TEST_LOG 0x06
#define NVME_SELF_TEST_BYTES 564
#define NVME_TEST_ENTRIES 20
#define NVME_ENTRY_UNUSED 0xf

static const char *nvme_test_result(unsigned code)
{
	static const char *const RESULTS[] = { "passed", "aborted", "interrupted", "aborted", "aborted", "failed",
					       "failed", "failed", "aborted" };
	return code < sizeof RESULTS / sizeof *RESULTS ? RESULTS[code] : "other";
}

static void read_nvme_tests(const struct sys_env *env, const struct sys_ops *ops, const char *dev, struct health *h)
{
	uint8_t log[NVME_SELF_TEST_BYTES];
	uint32_t cdw10 = (uint32_t)(NVME_SELF_TEST_BYTES / 4 - 1) << 16 | NVME_SELF_TEST_LOG;
	if (ops->nvme_admin(env, dev, NVME_GET_LOG_PAGE, NVME_GLOBAL_NSID, cdw10, log, sizeof log))
		return;
	h->test_running = (log[0] & 15) != 0;
	h->test_remaining = h->test_running ? 100 - (log[1] & 0x7f) : 0;
	for (int i = 0; i < NVME_TEST_ENTRIES && h->test_count < TEST_MAX; i++) {
		const uint8_t *e = log + 4 + i * 28;
		if ((e[0] & 15) == NVME_ENTRY_UNUSED)
			continue;
		struct self_test *t = &h->tests[h->test_count++];
		snprintf(t->kind, sizeof t->kind, "%s", ata_test_kind(e[0] >> 4));
		snprintf(t->result, sizeof t->result, "%s", nvme_test_result(e[0] & 15));
		t->hours = (long long)get_le64(e + 4);
	}
}

static void judge_nvme(struct health *h)
{
	int is_low_spare = (h->critical_warning & NVME_WARN_SPARE) || h->available_spare < h->spare_threshold;
	const char *status = (h->critical_warning & NVME_FAILING_BITS) || is_low_spare ? "failing"
			     : (h->critical_warning & NVME_WARN_TEMPERATURE) || h->life_used >= 90 || h->media_errors > 0
				     ? "warning"
				     : "good";
	snprintf(h->status, sizeof h->status, "%s", status);
}

static const char *read_nvme_health(const struct sys_env *env, const struct sys_ops *ops, const char *dev,
				    struct health *h)
{
	uint8_t log[NVME_LOG_BYTES];
	uint32_t cdw10 = (uint32_t)(NVME_LOG_BYTES / 4 - 1) << 16 | NVME_SMART_LOG;
	if (ops->nvme_admin(env, dev, NVME_GET_LOG_PAGE, NVME_GLOBAL_NSID, cdw10, log, sizeof log))
		return "not_available";
	snprintf(h->kind, sizeof h->kind, "nvme");
	read_nvme_identity(env, ops, dev, h);
	h->critical_warning = log[0];
	h->temperature = get_le16(log + 1) ? (int)get_le16(log + 1) - KELVIN : UNKNOWN_TEMPERATURE;
	h->available_spare = log[3];
	h->spare_threshold = log[4];
	h->life_used = log[5];
	h->bytes_read = get_le64(log + 32) * NVME_DATA_UNIT;
	h->bytes_written = get_le64(log + 48) * NVME_DATA_UNIT;
	h->power_cycles = (long long)get_le64(log + 112);
	h->power_on_hours = (long long)get_le64(log + 128);
	h->unsafe_shutdowns = (long long)get_le64(log + 144);
	h->media_errors = (long long)get_le64(log + 160);
	h->error_entries = (long long)get_le64(log + 176);
	read_nvme_tests(env, ops, dev, h);
	judge_nvme(h);
	return NULL;
}

/* ---- by bus --------------------------------------------------------------------------- */

const char *read_health(const struct sys_env *env, const struct sys_ops *ops, const char *disk, struct health *out)
{
	char dev[PATH_MAX];
	*out = (struct health){ .temperature = UNKNOWN_TEMPERATURE, .power_on_hours = -1, .life_used = -1,
				.reallocated = -1, .pending = -1, .uncorrectable = -1, .crc_errors = -1,
				.media_errors = -1, .error_entries = -1, .unsafe_shutdowns = -1, .power_cycles = -1,
				.available_spare = -1, .spare_threshold = -1, .critical_warning = -1 };
	snprintf(out->status, sizeof out->status, "unknown");
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, disk);
	if (!strncmp(disk, "nvme", 4))
		return read_nvme_health(env, ops, dev, out);
	if (!strncmp(disk, "sd", 2))
		return read_ata_health(env, ops, dev, out);
	return "not_available";
}

/* ---- self-tests and power ------------------------------------------------------------- */

#define NVME_DEVICE_SELF_TEST 0x14
#define ATA_IDLE 0xe3
#define ATA_SET_FEATURES 0xef
#define FEATURE_ENABLE_APM 0x05
#define FEATURE_DISABLE_APM 0x85
#define APM_OFF 255

static const struct {
	const char *kind;
	uint8_t ata, nvme;
} TEST_KINDS[] = {
	{ "short", 0x01, 0x1 },
	{ "extended", 0x02, 0x2 },
	{ "abort", 0x7f, 0xf },
};

const char *start_self_test(const struct sys_env *env, const struct sys_ops *ops, const char *disk, const char *kind)
{
	char dev[PATH_MAX];
	int k = -1;
	for (size_t i = 0; i < sizeof TEST_KINDS / sizeof *TEST_KINDS; i++)
		k = !strcmp(TEST_KINDS[i].kind, kind) ? (int)i : k;
	if (k < 0)
		return "bad_request";
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, disk);
	if (!strncmp(disk, "nvme", 4))
		return ops->nvme_admin(env, dev, NVME_DEVICE_SELF_TEST, NVME_GLOBAL_NSID, TEST_KINDS[k].nvme, NULL, 0)
			       ? "not_available"
			       : NULL;
	struct ata_regs r = { SMART_EXECUTE_OFFLINE, 0, TEST_KINDS[k].ata, ATA_SMART };
	return run_ata_regs(env, ops, dev, r, NULL) ? "not_available" : NULL;
}

const char *read_power_caps(const struct sys_env *env, const struct sys_ops *ops, const char *disk, struct power_caps *out)
{
	uint8_t id[512];
	char dev[PATH_MAX];
	*out = (struct power_caps){ 0 };
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, disk);
	if (strncmp(disk, "sd", 2) || run_ata(env, ops, dev, 0, ATA_IDENTIFY, id))
		return "not_available";
	out->has_standby = get_le16(id + 82 * 2) >> 3 & 1;
	out->has_apm = get_le16(id + 83 * 2) >> 3 & 1;
	out->apm_level = get_le16(id + 86 * 2) >> 3 & 1 ? get_le16(id + 91 * 2) & 0xff : 0;
	return out->has_standby || out->has_apm ? NULL : "not_available";
}

/* IDLE's count: 1..240 in 5 s steps, 241..251 in 30 min steps. */
static uint8_t encode_standby(int seconds)
{
	if (seconds <= 0)
		return 0;
	if (seconds <= 240 * 5)
		return (uint8_t)((seconds + 4) / 5);
	int halves = (seconds / 60 + 29) / 30;
	return (uint8_t)(240 + (halves > 11 ? 11 : halves));
}

const char *apply_power(const struct sys_env *env, const struct sys_ops *ops, const char *disk, int standby, int apm)
{
	struct power_caps caps;
	char dev[PATH_MAX];
	const char *error = read_power_caps(env, ops, disk, &caps);
	if (error)
		return error;
	snprintf(dev, sizeof dev, "%s/%s", env->dev_dir, disk);
	struct ata_regs idle = { 0, encode_standby(standby), 0, ATA_IDLE };
	struct ata_regs set_apm = { apm >= APM_OFF ? FEATURE_DISABLE_APM : FEATURE_ENABLE_APM, (uint8_t)(apm > 0 ? apm : 0), 0,
				    ATA_SET_FEATURES };
	int failed = (standby >= 0 && caps.has_standby && run_ata_regs(env, ops, dev, idle, NULL)) ||
		     (apm > 0 && caps.has_apm && run_ata_regs(env, ops, dev, set_apm, NULL));
	return failed ? "power_failed" : NULL;
}
