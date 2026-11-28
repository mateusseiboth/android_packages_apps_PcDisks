/*
 * Long jobs that stream a whole device: disk and partition images (to and from a file descriptor the app
 * passes), overwriting with zeros, and the benchmark. progress returns nonzero to stop (the app hung up).
 */
#pragma once
#include <stddef.h>
#include <stdint.h>

#include "sysops.h"

typedef int (*progress_fn)(void *ctx, uint64_t done, uint64_t total);

/* dev: the device path; fd: the image file. */
const char *save_image(const char *dev, int fd, progress_fn progress, void *ctx);
const char *restore_image(const char *dev, int fd, progress_fn progress, void *ctx);
const char *write_zeros(const char *dev, progress_fn progress, void *ctx);

struct bench_sample {
	char kind[8];  /* read, write, access */
	uint64_t offset;
	double value;  /* MB/s, or ms for access */
};

typedef int (*sample_fn)(void *ctx, const struct bench_sample *s);

struct bench_result {
	double read_rate, write_rate, access_ms; /* averages; write_rate 0 when not measured */
};

/* samples: rate samples across the device; writes rewrite the data each sample read (same bytes back). */
const char *run_benchmark(const char *dev, int samples, int with_writes, sample_fn on_sample, void *ctx,
			  struct bench_result *out);
