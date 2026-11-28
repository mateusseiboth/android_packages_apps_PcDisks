#define _GNU_SOURCE
#include "jobs.h"

#include <errno.h>
#include <fcntl.h>
#include <linux/fs.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include "util.h"

#define CHUNK (4u * 1024 * 1024)
#define PROGRESS_STEPS 200
#define BENCH_CHUNK (8u * 1024 * 1024)
#define ACCESS_SAMPLES 100
#define ACCESS_BYTES 4096
#define ALIGN 4096

static uint64_t measure_device(int fd)
{
	uint64_t size = 0;
	struct stat st;
	if (!ioctl(fd, BLKGETSIZE64, &size))
		return size;
	return !fstat(fd, &st) ? (uint64_t)st.st_size : 0;
}

/* Sequential reads, so pipes and files from other apps work too. */
static int read_full(int fd, uint8_t *buf, size_t len)
{
	size_t done = 0;
	while (done < len) {
		ssize_t n = read(fd, buf + done, len - done);
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return -1;
		done += (size_t)n;
	}
	return 0;
}

/* Copies total bytes from in to out (offset 0 of each), reporting progress about PROGRESS_STEPS times. */
static const char *copy_all(int in, int out, uint64_t total, progress_fn progress, void *ctx)
{
	uint8_t *buf = malloc(CHUNK);
	uint64_t done = 0, step = total / PROGRESS_STEPS + 1, next = 0;
	const char *error = buf ? NULL : "io_error";
	while (!error && done < total) {
		size_t n = total - done < CHUNK ? (size_t)(total - done) : CHUNK;
		error = read_full(in, buf, n) ? "read_failed" : write_all(out, buf, n) ? "write_failed" : NULL;
		done += error ? 0 : n;
		if (!error && done >= next) {
			error = progress(ctx, done, total) ? "cancelled" : NULL;
			next = done + step;
		}
	}
	free(buf);
	/* A file from another app may not support fsync (EINVAL); a disk always does. */
	return error ? error : fsync(out) && errno != EINVAL ? "write_failed" : NULL;
}

const char *save_image(const char *dev, int fd, progress_fn progress, void *ctx)
{
	int in = open(dev, O_RDONLY | O_CLOEXEC);
	if (in < 0)
		return "io_error";
	const char *error = fd < 0 ? "bad_request" : copy_all(in, fd, measure_device(in), progress, ctx);
	close(in);
	return error;
}

const char *restore_image(const char *dev, int fd, progress_fn progress, void *ctx)
{
	struct stat st;
	int out = open(dev, O_WRONLY | O_EXCL | O_CLOEXEC);
	if (out < 0)
		return errno == EBUSY ? "busy" : "io_error";
	uint64_t size = fd >= 0 && !fstat(fd, &st) ? (uint64_t)st.st_size : 0;
	const char *error = !size ? "bad_request" : size > measure_device(out) ? "image_too_big"
										: copy_all(fd, out, size, progress, ctx);
	close(out);
	return error;
}

const char *write_zeros(const char *dev, progress_fn progress, void *ctx)
{
	int out = open(dev, O_WRONLY | O_EXCL | O_CLOEXEC);
	if (out < 0)
		return errno == EBUSY ? "busy" : "io_error";
	int zero = open("/dev/zero", O_RDONLY | O_CLOEXEC);
	const char *error = zero < 0 ? "io_error" : copy_all(zero, out, measure_device(out), progress, ctx);
	if (zero >= 0)
		close(zero);
	close(out);
	return error;
}

/* ---- benchmark ------------------------------------------------------------------------ */

static double now_seconds(void)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return (double)t.tv_sec + (double)t.tv_nsec / 1e9;
}

static uint64_t align_down(uint64_t v) { return v / ALIGN * ALIGN; }

struct bench {
	int fd;
	uint8_t *buf;
	uint64_t size;
	sample_fn on_sample;
	void *ctx;
};

static const char *send_sample(const struct bench *b, const char *kind, uint64_t offset, double value)
{
	struct bench_sample s = { .offset = offset, .value = value };
	snprintf(s.kind, sizeof s.kind, "%s", kind);
	return b->on_sample(b->ctx, &s) ? "cancelled" : NULL;
}

/* One read (and, with writes, the same bytes written back) at offset; MB/s through rates. */
static const char *measure_rate(const struct bench *b, uint64_t offset, int with_writes, double *read, double *write)
{
	double start = now_seconds();
	if (pread(b->fd, b->buf, BENCH_CHUNK, (off_t)offset) != (ssize_t)BENCH_CHUNK)
		return "read_failed";
	double middle = now_seconds();
	*read = BENCH_CHUNK / 1e6 / (middle - start);
	if (!with_writes)
		return NULL;
	if (pwrite(b->fd, b->buf, BENCH_CHUNK, (off_t)offset) != (ssize_t)BENCH_CHUNK || fdatasync(b->fd))
		return "write_failed";
	*write = BENCH_CHUNK / 1e6 / (now_seconds() - middle);
	return NULL;
}

static const char *measure_rates(const struct bench *b, int samples, int with_writes, struct bench_result *out)
{
	const char *error = NULL;
	for (int i = 0; !error && i < samples; i++) {
		uint64_t offset = align_down((b->size - BENCH_CHUNK) / (uint64_t)(samples > 1 ? samples - 1 : 1) * (uint64_t)i);
		double read = 0, write = 0;
		error = measure_rate(b, offset, with_writes, &read, &write);
		error = error ? error : send_sample(b, "read", offset, read);
		error = error || !with_writes ? error : send_sample(b, "write", offset, write);
		out->read_rate += read / samples;
		out->write_rate += write / samples;
	}
	return error;
}

static const char *measure_access(const struct bench *b, struct bench_result *out)
{
	const char *error = NULL;
	unsigned seed = (unsigned)time(NULL);
	for (int i = 0; !error && i < ACCESS_SAMPLES; i++) {
		uint64_t offset = align_down((uint64_t)(((double)rand_r(&seed) / RAND_MAX) * (double)(b->size - ACCESS_BYTES)));
		double start = now_seconds();
		error = pread(b->fd, b->buf, ACCESS_BYTES, (off_t)offset) != ACCESS_BYTES ? "read_failed" : NULL;
		double ms = (now_seconds() - start) * 1000;
		error = error ? error : send_sample(b, "access", offset, ms);
		out->access_ms += ms / ACCESS_SAMPLES;
	}
	return error;
}

const char *run_benchmark(const char *dev, int samples, int with_writes, sample_fn on_sample, void *ctx,
			  struct bench_result *out)
{
	struct bench b = { .on_sample = on_sample, .ctx = ctx };
	*out = (struct bench_result){ 0 };
	b.fd = open(dev, (with_writes ? O_RDWR | O_EXCL : O_RDONLY) | O_DIRECT | O_CLOEXEC);
	if (b.fd < 0)
		return errno == EBUSY ? "busy" : "io_error";
	b.size = measure_device(b.fd);
	const char *error = b.size < 2ull * BENCH_CHUNK || posix_memalign((void **)&b.buf, ALIGN, BENCH_CHUNK) ? "too_small" : NULL;
	error = error ? error : measure_rates(&b, samples, with_writes, out);
	error = error ? error : measure_access(&b, out);
	free(b.buf);
	close(b.fd);
	return error;
}
