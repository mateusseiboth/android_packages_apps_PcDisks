# Host build of pc-disksd. The device build uses Android.bp.
#   make          build the host binary (host trials: --socket PATH --root DIR)

CC ?= cc
CFLAGS ?= -O1 -g -Wall -Wextra -Werror -std=gnu11
CFLAGS += -Isrc
LDLIBS += -lcrypto
BUILD := build
SRCS := $(wildcard src/*.c)

all: $(BUILD)/pc-disksd

$(BUILD):
	mkdir -p $@

$(BUILD)/pc-disksd: $(SRCS) $(wildcard src/*.h) | $(BUILD)
	$(CC) $(CFLAGS) -o $@ $(SRCS) $(LDLIBS)

clean:
	rm -rf $(BUILD)

.PHONY: all clean
