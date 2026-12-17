CFLAGS ?= -O2 -g
CFLAGS += -std=c11 -Wall -Wextra
PREFIX ?= $(HOME)/.local

all: build/connpositor-usbip

build/connpositor-usbip: connpositor-usbip.c
	mkdir -p build
	$(CC) $(CFLAGS) -o $@ $<

install: build/connpositor-usbip
	install -Dm755 build/connpositor-usbip $(PREFIX)/bin/connpositor-usbip

clean:
	rm -rf build

.PHONY: all install clean
