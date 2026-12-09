CFLAGS ?= -O2 -g
CFLAGS += -std=c11 -Wall -Wextra
PREFIX ?= $(HOME)/.local

all: build/connpositor-input

build/connpositor-input: connpositor-input.c
	mkdir -p build
	$(CC) $(CFLAGS) -o $@ $<

install: build/connpositor-input
	install -Dm755 build/connpositor-input $(PREFIX)/bin/connpositor-input

clean:
	rm -rf build

.PHONY: all install clean
