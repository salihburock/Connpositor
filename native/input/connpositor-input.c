// connpositor-input — virtual pointer, keyboard and touchscreen via /dev/uinput.
//
// Reads newline-terminated commands on stdin; coordinates are in the compositor's
// global logical pixels (0..width-1, 0..height-1 as given to `init`).
//
//   init <width> <height>          create the devices (must come first)
//   move <x> <y>                   absolute pointer motion
//   btn <code> <0|1>               pointer button (BTN_LEFT = 272, BTN_RIGHT = 273, BTN_MIDDLE = 274)
//   wheel <v120> <h120>            scroll, in 1/120 detent units (positive = up / right)
//   key <code> <0|1>               keyboard key (Linux evdev code)
//   touch <slot> down <x> <y>      touchscreen contact (slot 0..9)
//   touch <slot> move <x> <y>
//   touch <slot> up
//   pad <buttons> <lx> <ly> <rx> <ry> <lt> <rt>
//                                  game controller state (an Xbox 360 pad, created on first use):
//                                  buttons = PAD_* bits, sticks -32767..32767 (up/left negative),
//                                  triggers 0..255
//   pad off                        remove the game controller
//   pen <x> <y> <pressure> <tiltx> <tilty> <flags>
//                                  drawing-tablet pen over the screen (a display tablet, created with
//                                  the other devices): pressure 0..4095, tilt -64..63 degrees, flags PEN_*
//                                  bits; without PEN_IN the pen leaves (out of proximity)
//   reset                          release all keys, buttons and touches; remove the game controller
//
// Errors are reported on stderr; stdout prints "ok" once the devices exist.

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/uinput.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define MAX_SLOTS 10

static int fd_ptr = -1, fd_kbd = -1, fd_touch = -1;
static int width, height;
static int tracking_ids[MAX_SLOTS];
static int next_tracking_id = 1;
static bool keys_down[KEY_CNT];
static bool buttons_down[KEY_CNT];

static void emit(int fd, int type, int code, int value)
{
    struct input_event ev = {.type = (unsigned short)type, .code = (unsigned short)code, .value = value};
    if (write(fd, &ev, sizeof(ev)) != sizeof(ev))
        fprintf(stderr, "write: %s\n", strerror(errno));
}

static void syn(int fd) { emit(fd, EV_SYN, SYN_REPORT, 0); }

static int clampi(int v, int lo, int hi) { return v < lo ? lo : v > hi ? hi : v; }

static void abs_setup(int fd, int code, int max, int resolution)
{
    struct uinput_abs_setup a = {.code = (unsigned short)code};
    a.absinfo.minimum = 0;
    a.absinfo.maximum = max;
    a.absinfo.resolution = resolution;
    if (ioctl(fd, UI_ABS_SETUP, &a) < 0)
        fprintf(stderr, "UI_ABS_SETUP %d: %s\n", code, strerror(errno));
}

static int create(const char *name, int product, void (*configure)(int fd))
{
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) {
        fprintf(stderr, "open /dev/uinput: %s\n", strerror(errno));
        return -1;
    }
    configure(fd);
    struct uinput_setup setup = {0};
    setup.id.bustype = BUS_VIRTUAL;
    setup.id.vendor = 0x1d6b; // Linux Foundation
    setup.id.product = (unsigned short)product;
    setup.id.version = 1;
    snprintf(setup.name, sizeof(setup.name), "%s", name);
    if (ioctl(fd, UI_DEV_SETUP, &setup) < 0 || ioctl(fd, UI_DEV_CREATE) < 0) {
        fprintf(stderr, "create %s: %s\n", name, strerror(errno));
        close(fd);
        return -1;
    }
    return fd;
}

// ---------------------------------------------------------------- drawing-tablet pen

enum { PEN_IN = 1, PEN_TIP = 2, PEN_BUTTON1 = 4, PEN_BUTTON2 = 8, PEN_ERASER = 16 };

static int fd_pen = -1;
static int pen_last = 0; // flags of the last pen event sent

static void abs_full(int fd, int code, int min, int max, int resolution)
{
    struct uinput_abs_setup a = {.code = (unsigned short)code};
    a.absinfo.minimum = min;
    a.absinfo.maximum = max;
    a.absinfo.resolution = resolution;
    if (ioctl(fd, UI_ABS_SETUP, &a) < 0)
        fprintf(stderr, "UI_ABS_SETUP %d: %s\n", code, strerror(errno));
}

// A pen display (like a Wacom Cintiq) covering the screen: libinput sees a tablet tool, so drawing
// applications get pressure and tilt; others get pointer motion and clicks from KWin.
static void configure_pen(int fd)
{
    ioctl(fd, UI_SET_PROPBIT, INPUT_PROP_DIRECT);
    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    const int keys[] = {BTN_TOOL_PEN, BTN_TOOL_RUBBER, BTN_TOUCH, BTN_STYLUS, BTN_STYLUS2};
    for (size_t i = 0; i < sizeof(keys) / sizeof(keys[0]); i++)
        ioctl(fd, UI_SET_KEYBIT, keys[i]);
    ioctl(fd, UI_SET_EVBIT, EV_ABS);
    const int axes[] = {ABS_X, ABS_Y, ABS_PRESSURE, ABS_TILT_X, ABS_TILT_Y};
    for (size_t i = 0; i < sizeof(axes) / sizeof(axes[0]); i++)
        ioctl(fd, UI_SET_ABSBIT, axes[i]);
    // Resolutions (units per mm) are required by libinput for tablets; 10 = a 0.1 mm grid.
    abs_full(fd, ABS_X, 0, width - 1, 10);
    abs_full(fd, ABS_Y, 0, height - 1, 10);
    abs_full(fd, ABS_PRESSURE, 0, 4095, 0);
    // Tilt without a resolution: libinput reads the range as degrees (as Wacom's -64..63).
    abs_full(fd, ABS_TILT_X, -64, 63, 0);
    abs_full(fd, ABS_TILT_Y, -64, 63, 0);
}

static void pen_out(void)
{
    if (fd_pen < 0 || !(pen_last & PEN_IN))
        return;
    emit(fd_pen, EV_ABS, ABS_PRESSURE, 0);
    emit(fd_pen, EV_KEY, BTN_TOUCH, 0);
    emit(fd_pen, EV_KEY, BTN_STYLUS, 0);
    emit(fd_pen, EV_KEY, BTN_STYLUS2, 0);
    emit(fd_pen, EV_KEY, (pen_last & PEN_ERASER) ? BTN_TOOL_RUBBER : BTN_TOOL_PEN, 0);
    syn(fd_pen);
    pen_last = 0;
}

static void pen(int x, int y, int pressure, int tilt_x, int tilt_y, int flags)
{
    if (!(flags & PEN_IN)) {
        pen_out();
        return;
    }
    if (fd_pen < 0) {
        fd_pen = create("Connpositor pen", 0x7004, configure_pen);
        if (fd_pen < 0)
            return;
    }
    // Turning the pen over (tip <-> eraser) is leaving with one tool and coming with the other.
    if ((pen_last & PEN_IN) && (pen_last & PEN_ERASER) != (flags & PEN_ERASER))
        pen_out();
    bool tip = flags & PEN_TIP;
    emit(fd_pen, EV_ABS, ABS_X, clampi(x, 0, width - 1));
    emit(fd_pen, EV_ABS, ABS_Y, clampi(y, 0, height - 1));
    emit(fd_pen, EV_ABS, ABS_PRESSURE, tip ? clampi(pressure, 1, 4095) : 0);
    emit(fd_pen, EV_ABS, ABS_TILT_X, clampi(tilt_x, -64, 63));
    emit(fd_pen, EV_ABS, ABS_TILT_Y, clampi(tilt_y, -64, 63));
    if (!(pen_last & PEN_IN))
        emit(fd_pen, EV_KEY, (flags & PEN_ERASER) ? BTN_TOOL_RUBBER : BTN_TOOL_PEN, 1);
    emit(fd_pen, EV_KEY, BTN_TOUCH, tip);
    emit(fd_pen, EV_KEY, BTN_STYLUS, (flags & PEN_BUTTON1) ? 1 : 0);
    emit(fd_pen, EV_KEY, BTN_STYLUS2, (flags & PEN_BUTTON2) ? 1 : 0);
    syn(fd_pen);
    pen_last = flags;
}

// ---------------------------------------------------------------- game controller

// Bits of the `pad` buttons field (same order as the protocol's Gamepad message).
enum {
    PAD_A = 1 << 0, PAD_B = 1 << 1, PAD_X = 1 << 2, PAD_Y = 1 << 3,
    PAD_LB = 1 << 4, PAD_RB = 1 << 5, PAD_VIEW = 1 << 6, PAD_MENU = 1 << 7, PAD_GUIDE = 1 << 8,
    PAD_LS = 1 << 9, PAD_RS = 1 << 10,
    PAD_UP = 1 << 11, PAD_DOWN = 1 << 12, PAD_LEFT = 1 << 13, PAD_RIGHT = 1 << 14,
};

static const struct { int bit, code; } pad_buttons[] = {
    {PAD_A, BTN_A}, {PAD_B, BTN_B}, {PAD_X, BTN_X}, {PAD_Y, BTN_Y},
    {PAD_LB, BTN_TL}, {PAD_RB, BTN_TR}, {PAD_VIEW, BTN_SELECT}, {PAD_MENU, BTN_START},
    {PAD_GUIDE, BTN_MODE}, {PAD_LS, BTN_THUMBL}, {PAD_RS, BTN_THUMBR},
};

static int fd_pad = -1;

static void abs_range(int fd, int code, int min, int max, int fuzz, int flat)
{
    struct uinput_abs_setup a = {.code = (unsigned short)code};
    a.absinfo.minimum = min;
    a.absinfo.maximum = max;
    a.absinfo.fuzz = fuzz;
    a.absinfo.flat = flat;
    if (ioctl(fd, UI_ABS_SETUP, &a) < 0)
        fprintf(stderr, "UI_ABS_SETUP %d: %s\n", code, strerror(errno));
}

// What the kernel's xpad driver exposes for a wired Xbox 360 controller, so games and SDL/Steam
// treat it as one (they recognise it by its USB ids).
static int create_pad(void)
{
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) {
        fprintf(stderr, "open /dev/uinput: %s\n", strerror(errno));
        return -1;
    }
    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    for (size_t i = 0; i < sizeof(pad_buttons) / sizeof(pad_buttons[0]); i++)
        ioctl(fd, UI_SET_KEYBIT, pad_buttons[i].code);
    ioctl(fd, UI_SET_EVBIT, EV_ABS);
    const int sticks[] = {ABS_X, ABS_Y, ABS_RX, ABS_RY};
    for (int i = 0; i < 4; i++) {
        ioctl(fd, UI_SET_ABSBIT, sticks[i]);
        abs_range(fd, sticks[i], -32768, 32767, 16, 128);
    }
    const int triggers[] = {ABS_Z, ABS_RZ};
    for (int i = 0; i < 2; i++) {
        ioctl(fd, UI_SET_ABSBIT, triggers[i]);
        abs_range(fd, triggers[i], 0, 255, 0, 0);
    }
    ioctl(fd, UI_SET_ABSBIT, ABS_HAT0X);
    abs_range(fd, ABS_HAT0X, -1, 1, 0, 0);
    ioctl(fd, UI_SET_ABSBIT, ABS_HAT0Y);
    abs_range(fd, ABS_HAT0Y, -1, 1, 0, 0);
    struct uinput_setup setup = {0};
    setup.id.bustype = BUS_USB;
    setup.id.vendor = 0x045e;   // Microsoft
    setup.id.product = 0x028e;  // Xbox 360 controller
    setup.id.version = 0x0114;
    snprintf(setup.name, sizeof(setup.name), "Connpositor Xbox 360 pad");
    if (ioctl(fd, UI_DEV_SETUP, &setup) < 0 || ioctl(fd, UI_DEV_CREATE) < 0) {
        fprintf(stderr, "create game controller: %s\n", strerror(errno));
        close(fd);
        return -1;
    }
    return fd;
}

static void pad_off(void)
{
    if (fd_pad < 0)
        return;
    ioctl(fd_pad, UI_DEV_DESTROY);
    close(fd_pad);
    fd_pad = -1;
}

static void pad_state(int buttons, int lx, int ly, int rx, int ry, int lt, int rt)
{
    if (fd_pad < 0) {
        fd_pad = create_pad();
        if (fd_pad < 0)
            return;
        printf("pad on\n");
    }
    for (size_t i = 0; i < sizeof(pad_buttons) / sizeof(pad_buttons[0]); i++)
        emit(fd_pad, EV_KEY, pad_buttons[i].code, (buttons & pad_buttons[i].bit) ? 1 : 0);
    emit(fd_pad, EV_ABS, ABS_X, clampi(lx, -32768, 32767));
    emit(fd_pad, EV_ABS, ABS_Y, clampi(ly, -32768, 32767));
    emit(fd_pad, EV_ABS, ABS_RX, clampi(rx, -32768, 32767));
    emit(fd_pad, EV_ABS, ABS_RY, clampi(ry, -32768, 32767));
    emit(fd_pad, EV_ABS, ABS_Z, clampi(lt, 0, 255));
    emit(fd_pad, EV_ABS, ABS_RZ, clampi(rt, 0, 255));
    emit(fd_pad, EV_ABS, ABS_HAT0X, (buttons & PAD_RIGHT) ? 1 : (buttons & PAD_LEFT) ? -1 : 0);
    emit(fd_pad, EV_ABS, ABS_HAT0Y, (buttons & PAD_DOWN) ? 1 : (buttons & PAD_UP) ? -1 : 0);
    syn(fd_pad);
}

static void configure_pointer(int fd)
{
    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    for (int b = BTN_LEFT; b <= BTN_TASK; b++)
        ioctl(fd, UI_SET_KEYBIT, b);
    ioctl(fd, UI_SET_EVBIT, EV_ABS);
    ioctl(fd, UI_SET_ABSBIT, ABS_X);
    ioctl(fd, UI_SET_ABSBIT, ABS_Y);
    abs_setup(fd, ABS_X, width - 1, 0);
    abs_setup(fd, ABS_Y, height - 1, 0);
    ioctl(fd, UI_SET_EVBIT, EV_REL);
    ioctl(fd, UI_SET_RELBIT, REL_WHEEL);
    ioctl(fd, UI_SET_RELBIT, REL_HWHEEL);
    ioctl(fd, UI_SET_RELBIT, REL_WHEEL_HI_RES);
    ioctl(fd, UI_SET_RELBIT, REL_HWHEEL_HI_RES);
}

static void configure_keyboard(int fd)
{
    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    ioctl(fd, UI_SET_EVBIT, EV_REP);
    for (int k = KEY_ESC; k <= KEY_MICMUTE; k++)
        ioctl(fd, UI_SET_KEYBIT, k);
}

static void configure_touch(int fd)
{
    ioctl(fd, UI_SET_PROPBIT, INPUT_PROP_DIRECT);
    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    ioctl(fd, UI_SET_KEYBIT, BTN_TOUCH);
    ioctl(fd, UI_SET_EVBIT, EV_ABS);
    int axes[] = {ABS_X, ABS_Y, ABS_MT_SLOT, ABS_MT_TRACKING_ID, ABS_MT_POSITION_X, ABS_MT_POSITION_Y};
    for (size_t i = 0; i < sizeof(axes) / sizeof(axes[0]); i++)
        ioctl(fd, UI_SET_ABSBIT, axes[i]);
    abs_setup(fd, ABS_X, width - 1, 10);
    abs_setup(fd, ABS_Y, height - 1, 10);
    abs_setup(fd, ABS_MT_POSITION_X, width - 1, 10);
    abs_setup(fd, ABS_MT_POSITION_Y, height - 1, 10);
    abs_setup(fd, ABS_MT_SLOT, MAX_SLOTS - 1, 0);
    abs_setup(fd, ABS_MT_TRACKING_ID, 65535, 0);
}

static void touch(int slot, const char *what, int x, int y)
{
    if (fd_touch < 0 || slot < 0 || slot >= MAX_SLOTS)
        return;
    x = clampi(x, 0, width - 1);
    y = clampi(y, 0, height - 1);
    int active_before = 0;
    for (int i = 0; i < MAX_SLOTS; i++)
        active_before += tracking_ids[i] > 0;

    emit(fd_touch, EV_ABS, ABS_MT_SLOT, slot);
    if (!strcmp(what, "down")) {
        if (tracking_ids[slot] <= 0) {
            tracking_ids[slot] = next_tracking_id;
            next_tracking_id = next_tracking_id >= 65535 ? 1 : next_tracking_id + 1;
        }
        emit(fd_touch, EV_ABS, ABS_MT_TRACKING_ID, tracking_ids[slot]);
        emit(fd_touch, EV_ABS, ABS_MT_POSITION_X, x);
        emit(fd_touch, EV_ABS, ABS_MT_POSITION_Y, y);
        if (active_before == 0)
            emit(fd_touch, EV_KEY, BTN_TOUCH, 1);
    } else if (!strcmp(what, "move")) {
        if (tracking_ids[slot] <= 0)
            return;
        emit(fd_touch, EV_ABS, ABS_MT_POSITION_X, x);
        emit(fd_touch, EV_ABS, ABS_MT_POSITION_Y, y);
    } else if (!strcmp(what, "up")) {
        if (tracking_ids[slot] <= 0)
            return;
        tracking_ids[slot] = 0;
        emit(fd_touch, EV_ABS, ABS_MT_TRACKING_ID, -1);
        if (active_before == 1)
            emit(fd_touch, EV_KEY, BTN_TOUCH, 0);
    }
    // Single-touch axes follow the first active contact.
    if (strcmp(what, "up")) {
        emit(fd_touch, EV_ABS, ABS_X, x);
        emit(fd_touch, EV_ABS, ABS_Y, y);
    }
    syn(fd_touch);
}

static void reset_all(void)
{
    for (int k = 0; k < KEY_CNT; k++) {
        if (keys_down[k] && fd_kbd >= 0) {
            emit(fd_kbd, EV_KEY, k, 0);
            syn(fd_kbd);
            keys_down[k] = false;
        }
        if (buttons_down[k] && fd_ptr >= 0) {
            emit(fd_ptr, EV_KEY, k, 0);
            syn(fd_ptr);
            buttons_down[k] = false;
        }
    }
    for (int s = 0; s < MAX_SLOTS; s++)
        if (tracking_ids[s] > 0)
            touch(s, "up", 0, 0);
    pen_out();
    pad_off();
}

static void handle(char *line)
{
    char cmd[16] = "", what[8] = "";
    int a = 0, b = 0, c = 0, d = 0;
    if (sscanf(line, "%15s", cmd) != 1)
        return;

    if (!strcmp(cmd, "init")) {
        if (fd_ptr >= 0)
            return;
        if (sscanf(line, "%*s %d %d", &width, &height) != 2 || width < 2 || height < 2) {
            fprintf(stderr, "bad init\n");
            return;
        }
        fd_ptr = create("Connpositor pointer", 0x7001, configure_pointer);
        fd_kbd = create("Connpositor keyboard", 0x7002, configure_keyboard);
        fd_touch = create("Connpositor touchscreen", 0x7003, configure_touch);
        // The pen from the start too: an application only learns of tablets that exist while it
        // runs from the compositor when they appear, and some (Krita on Wayland) then keep getting
        // the pen as a mouse, without pressure, if it appears after they started.
        fd_pen = create("Connpositor pen", 0x7004, configure_pen);
        printf("ok %d %d\n", width, height);
        fflush(stdout);
        return;
    }
    // The game controller does not depend on the screen: usable before `init`.
    if (!strcmp(cmd, "pad")) {
        int buttons, lx, ly, rx, ry, lt, rt;
        if (strstr(line, " off"))
            pad_off();
        else if (sscanf(line, "%*s %d %d %d %d %d %d %d", &buttons, &lx, &ly, &rx, &ry, &lt, &rt) == 7)
            pad_state(buttons, lx, ly, rx, ry, lt, rt);
        else
            fprintf(stderr, "bad pad command: %s\n", line);
        return;
    }
    if (fd_ptr < 0) {
        fprintf(stderr, "not initialised\n");
        return;
    }
    if (!strcmp(cmd, "move") && sscanf(line, "%*s %d %d", &a, &b) == 2) {
        emit(fd_ptr, EV_ABS, ABS_X, clampi(a, 0, width - 1));
        emit(fd_ptr, EV_ABS, ABS_Y, clampi(b, 0, height - 1));
        syn(fd_ptr);
    } else if (!strcmp(cmd, "btn") && sscanf(line, "%*s %d %d", &a, &b) == 2) {
        if (a >= BTN_LEFT && a <= BTN_TASK) {
            emit(fd_ptr, EV_KEY, a, b ? 1 : 0);
            syn(fd_ptr);
            buttons_down[a] = b != 0;
        }
    } else if (!strcmp(cmd, "wheel") && sscanf(line, "%*s %d %d", &a, &b) == 2) {
        if (a) {
            emit(fd_ptr, EV_REL, REL_WHEEL_HI_RES, a);
            if (a / 120)
                emit(fd_ptr, EV_REL, REL_WHEEL, a / 120);
        }
        if (b) {
            emit(fd_ptr, EV_REL, REL_HWHEEL_HI_RES, b);
            if (b / 120)
                emit(fd_ptr, EV_REL, REL_HWHEEL, b / 120);
        }
        syn(fd_ptr);
    } else if (!strcmp(cmd, "key") && sscanf(line, "%*s %d %d", &a, &b) == 2) {
        if (a > 0 && a < KEY_CNT) {
            emit(fd_kbd, EV_KEY, a, b ? 1 : 0);
            syn(fd_kbd);
            keys_down[a] = b != 0;
        }
    } else if (!strcmp(cmd, "touch") && sscanf(line, "%*s %d %7s %d %d", &a, what, &c, &d) >= 2) {
        touch(a, what, c, d);
    } else if (!strcmp(cmd, "pen")) {
        int x, y, p, tx, ty, flags;
        if (sscanf(line, "%*s %d %d %d %d %d %d", &x, &y, &p, &tx, &ty, &flags) == 6)
            pen(x, y, p, tx, ty, flags);
        else
            pen_out();
    } else if (!strcmp(cmd, "reset")) {
        reset_all();
    } else {
        fprintf(stderr, "unknown command: %s\n", line);
    }
}

int main(void)
{
    char line[256];
    setvbuf(stdout, NULL, _IOLBF, 0);
    while (fgets(line, sizeof(line), stdin)) {
        line[strcspn(line, "\r\n")] = 0;
        handle(line);
    }
    reset_all();
    if (fd_ptr >= 0) ioctl(fd_ptr, UI_DEV_DESTROY);
    if (fd_kbd >= 0) ioctl(fd_kbd, UI_DEV_DESTROY);
    if (fd_touch >= 0) ioctl(fd_touch, UI_DEV_DESTROY);
    if (fd_pen >= 0) ioctl(fd_pen, UI_DEV_DESTROY);
    pad_off();
    return 0;
}
