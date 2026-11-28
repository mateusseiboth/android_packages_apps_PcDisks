/* Small file helpers shared by the sysfs, procfs and block device readers. */
#pragma once
#include <stddef.h>
#include <stdint.h>

/* The first line of a small text file, without its newline and trailing spaces; -1 when missing. */
int read_text(const char *path, char *out, size_t cap);
/* The whole file, every line (procfs tables such as mountinfo, which come in several reads). */
int read_lines(const char *path, char *out, size_t cap);
int read_u64(const char *path, unsigned long long *out);
int is_dir(const char *path);
int is_file(const char *path);
/* write() until done; -1 on an error (errno set). */
int write_all(int fd, const void *buf, size_t len);
/* pread/pwrite of exactly len bytes; -1 otherwise. */
int read_at(int fd, void *buf, size_t len, uint64_t offset);
int write_at(int fd, const void *buf, size_t len, uint64_t offset);
/* mkdir -p */
int make_dirs(const char *path, unsigned mode);
/* Root, or the system app (android.uid.system) of any user: HSUM runs it as user 10 (uid 1001000). */
int is_trusted_uid(unsigned uid);
/* Little-endian readers and writers for on-disk structures. */
uint16_t get_le16(const uint8_t *p);
uint32_t get_le32(const uint8_t *p);
uint64_t get_le64(const uint8_t *p);
void put_le16(uint8_t *p, uint16_t v);
void put_le32(uint8_t *p, uint32_t v);
void put_le64(uint8_t *p, uint64_t v);
/* UTF-8 to UTF-16LE (Basic Multilingual Plane): number of code units written, at most max. */
size_t encode_utf16(const char *utf8, uint8_t *out, size_t max);
/* UTF-16LE (BMP) to UTF-8. */
void decode_utf16(const uint8_t *src, size_t units, char *out, size_t cap);
/* Number of characters (code points) of a UTF-8 string. */
size_t count_utf8(const char *s);
/* Writes text to path.tmp, then renames it over path. */
int save_text_file(const char *path, const char *text);
