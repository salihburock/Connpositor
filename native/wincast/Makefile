PROTO      := protocol/zkde-screencast-unstable-v1.xml
GEN        := build/zkde-screencast-unstable-v1-client-protocol.h build/zkde-screencast-unstable-v1-protocol.c
PKGS       := wayland-client libpipewire-0.3 libavcodec libavutil libswscale
CFLAGS     ?= -O2 -g
CFLAGS     += -std=c11 -Wall -Wextra -Wno-missing-field-initializers -Ibuild $(shell pkg-config --cflags $(PKGS))
LDLIBS     += $(shell pkg-config --libs $(PKGS)) -lpthread -lm

PREFIX     ?= $(HOME)/.local
BINDIR     := $(PREFIX)/bin

all: build/wincast

build:
	mkdir -p build

build/zkde-screencast-unstable-v1-client-protocol.h: $(PROTO) | build
	wayland-scanner client-header $< $@

build/zkde-screencast-unstable-v1-protocol.c: $(PROTO) | build
	wayland-scanner private-code $< $@

build/wincast: wincast.c $(GEN)
	$(CC) $(CFLAGS) -o $@ wincast.c build/zkde-screencast-unstable-v1-protocol.c $(LDLIBS)

# KWin only offers zkde_screencast to executables listed in a .desktop file
# with X-KDE-Wayland-Interfaces, so install both together.
install: build/wincast
	install -Dm755 build/wincast $(BINDIR)/connpositor-wincast
	./install-desktop.sh $(BINDIR)/connpositor-wincast

clean:
	rm -rf build

.PHONY: all install clean
