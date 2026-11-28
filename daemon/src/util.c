#include "util.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

int read_text(const char *path, char *out, size_t cap)
{
	int fd = open(path, O_RDONLY | O_CLOEXEC);
	ssize_t n = fd >= 0 ? read(fd, out, cap - 1) : -1;
	if (fd >= 0)
		close(fd);
	out[n > 0 ? n : 0] = 0;
	out[strcspn(out, "\n")] = 0;
	for (size_t end = strlen(out); end && (out[end - 1] == ' ' || out[end - 1] == '\t'); end--)
		out[end - 1] = 0;
	return n < 0 ? -1 : 0;
}

int read_lines(const char *path, char *out, size_t cap)
{
	int fd = open(path, O_RDONLY | O_CLOEXEC);
	if (fd < 0)
		return -1;
	size_t len = 0;
	ssize_t n;
	while (len < cap - 1 && (n = read(fd, out + len, cap - 1 - len)) > 0)
		len += (size_t)n;
	close(fd);
	out[len] = 0;
	return 0;
}

int read_u64(const char *path, unsigned long long *out)
{
	char text[32], *end = NULL;
	if (read_text(path, text, sizeof text) || !*text)
		return -1;
	*out = strtoull(text, &end, 10);
	return *end ? -1 : 0;
}

int is_dir(const char *path)
{
	struct stat st;
	return !stat(path, &st) && S_ISDIR(st.st_mode);
}

int is_file(const char *path)
{
	struct stat st;
	return !stat(path, &st) && S_ISREG(st.st_mode);
}

int make_dirs(const char *path, unsigned mode)
{
	char buf[PATH_MAX];
	snprintf(buf, sizeof buf, "%s", path);
	for (char *p = buf + 1; *p; p++) {
		if (*p != '/')
			continue;
		*p = 0;
		if (mkdir(buf, mode) && errno != EEXIST)
			return -1;
		*p = '/';
	}
	return mkdir(buf, mode) && errno != EEXIST ? -1 : 0;
}

int write_all(int fd, const void *buf, size_t len)
{
	const char *p = buf;
	while (len) {
		ssize_t n = write(fd, p, len);
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return -1;
		p += n;
		len -= (size_t)n;
	}
	return 0;
}

int read_at(int fd, void *buf, size_t len, uint64_t offset)
{
	size_t done = 0;
	while (done < len) {
		ssize_t n = pread(fd, (char *)buf + done, len - done, (off_t)(offset + done));
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return -1;
		done += (size_t)n;
	}
	return 0;
}

int write_at(int fd, const void *buf, size_t len, uint64_t offset)
{
	size_t done = 0;
	while (done < len) {
		ssize_t n = pwrite(fd, (const char *)buf + done, len - done, (off_t)(offset + done));
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return -1;
		done += (size_t)n;
	}
	return 0;
}

#define AID_SYSTEM 1000
#define AID_USER_OFFSET 100000

int is_trusted_uid(unsigned uid)
{
	return uid == 0 || uid % AID_USER_OFFSET == AID_SYSTEM;
}

uint16_t get_le16(const uint8_t *p) { return (uint16_t)(p[0] | p[1] << 8); }
uint32_t get_le32(const uint8_t *p) { return (uint32_t)p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24; }
uint64_t get_le64(const uint8_t *p) { return (uint64_t)get_le32(p) | (uint64_t)get_le32(p + 4) << 32; }

void put_le16(uint8_t *p, uint16_t v)
{
	p[0] = (uint8_t)v;
	p[1] = (uint8_t)(v >> 8);
}

void put_le32(uint8_t *p, uint32_t v)
{
	put_le16(p, (uint16_t)v);
	put_le16(p + 2, (uint16_t)(v >> 16));
}

void put_le64(uint8_t *p, uint64_t v)
{
	put_le32(p, (uint32_t)v);
	put_le32(p + 4, (uint32_t)(v >> 32));
}

/* One code point from s; *len gets its byte count. Invalid bytes read as '?'. */
static unsigned next_code_point(const unsigned char *s, size_t *len)
{
	static const struct {
		unsigned char mask, lead;
		size_t bytes;
	} FORMS[] = { { 0x80, 0x00, 1 }, { 0xe0, 0xc0, 2 }, { 0xf0, 0xe0, 3 }, { 0xf8, 0xf0, 4 } };
	for (size_t f = 0; f < sizeof FORMS / sizeof *FORMS; f++) {
		if ((s[0] & FORMS[f].mask) != FORMS[f].lead)
			continue;
		unsigned c = s[0] & (unsigned char)~FORMS[f].mask;
		for (size_t i = 1; i < FORMS[f].bytes; i++) {
			if ((s[i] & 0xc0) != 0x80) {
				*len = 1;
				return '?';
			}
			c = c << 6 | (s[i] & 0x3f);
		}
		*len = FORMS[f].bytes;
		return c;
	}
	*len = 1;
	return '?';
}

size_t encode_utf16(const char *utf8, uint8_t *out, size_t max)
{
	const unsigned char *s = (const unsigned char *)utf8;
	size_t units = 0;
	while (*s && units < max) {
		size_t len = 1;
		unsigned c = next_code_point(s, &len);
		put_le16(out + units * 2, (uint16_t)(c > 0xffff ? '?' : c));
		units++;
		s += len;
	}
	return units;
}

void decode_utf16(const uint8_t *src, size_t units, char *out, size_t cap)
{
	static const unsigned char LEAD[] = { 0, 0, 0xc0, 0xe0 };
	size_t n = 0;
	for (size_t i = 0; i < units; i++) {
		unsigned c = get_le16(src + i * 2);
		int bytes = !c ? 0 : c < 0x80 ? 1 : c < 0x800 ? 2 : 3;
		if (!bytes || n + (size_t)bytes >= cap)
			break;
		char enc[4];
		for (int k = bytes - 1; k > 0; k--, c >>= 6)
			enc[k] = (char)(0x80 | (c & 0x3f));
		enc[0] = (char)(LEAD[bytes] | c);
		memcpy(out + n, enc, (size_t)bytes);
		n += (size_t)bytes;
	}
	out[n] = 0;
}

size_t count_utf8(const char *s)
{
	size_t n = 0;
	for (; *s; s++)
		n += ((unsigned char)*s & 0xc0) != 0x80;
	return n;
}

int save_text_file(const char *path, const char *text)
{
	char tmp[PATH_MAX];
	snprintf(tmp, sizeof tmp, "%s.tmp", path);
	int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
	if (fd < 0)
		return -1;
	int failed = write_all(fd, text, strlen(text)) || fsync(fd);
	failed = close(fd) || failed;
	return failed || rename(tmp, path) ? -1 : 0;
}
