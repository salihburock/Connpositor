/*
 * connpositor-usbip: attaches a USB device shared by a Connpositor device (a phone or tablet) to
 * this computer through Linux's USB/IP virtual host controller (vhci-hcd).
 *
 *   connpositor-usbip attach <tcp-port> <speed> <devid>
 *       Connects to 127.0.0.1:<tcp-port> (connpositor-host, which relays the USB/IP stream to the
 *       device) and hands that connection to the kernel on a free virtual port. Prints the port.
 *       The kernel keeps the connection: when connpositor-host closes it, the device is unplugged.
 *   connpositor-usbip detach <port>
 *
 * Needs write access to /sys/devices/platform/vhci_hcd.0/{attach,detach}; scripts/usbip-setup.sh
 * gives it to the user once (a udev rule), so no root is needed here.
 */
#define _DEFAULT_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#define VHCI "/sys/devices/platform/vhci_hcd.0"

static int write_file(const char *path, const char *text) {
    int fd = open(path, O_WRONLY);
    if (fd < 0) return -errno;
    ssize_t n = write(fd, text, strlen(text));
    int err = n < 0 ? -errno : 0;
    close(fd);
    return err;
}

/* Free ports of the right hub ("hs" for USB 1/2, "ss" for USB 3), in order; returns how many. */
static int free_ports(int super, int *ports, int max) {
    int count = 0;
    char path[128];
    for (int hc = 0; hc < 16 && count < max; hc++) {
        if (hc == 0) snprintf(path, sizeof path, VHCI "/status");
        else snprintf(path, sizeof path, VHCI "/status.%d", hc);
        FILE *f = fopen(path, "r");
        if (!f) break;
        char line[256];
        if (!fgets(line, sizeof line, f)) { fclose(f); continue; } /* header */
        while (fgets(line, sizeof line, f) && count < max) {
            char hub[8];
            int port, sta;
            if (sscanf(line, "%7s %d %d", hub, &port, &sta) != 3) continue;
            if (sta == 4 /* VDEV_ST_NULL */ && strcmp(hub, super ? "ss" : "hs") == 0) ports[count++] = port;
        }
        fclose(f);
    }
    return count;
}

static int attach(int tcp_port, int speed, unsigned devid) {
    if (access(VHCI "/attach", F_OK) != 0) {
        fprintf(stderr, "USB/IP is not set up on this computer (vhci-hcd not loaded): run scripts/usbip-setup.sh once\n");
        return 2;
    }
    if (access(VHCI "/attach", W_OK) != 0) {
        fprintf(stderr, "no permission to attach USB devices: run scripts/usbip-setup.sh once\n");
        return 2;
    }
    int s = socket(AF_INET, SOCK_STREAM, 0);
    if (s < 0) { perror("socket"); return 1; }
    struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = htons(tcp_port) };
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(s, (struct sockaddr *)&a, sizeof a) < 0) { perror("connect"); return 1; }
    int one = 1;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);

    int ports[64];
    int n = free_ports(speed >= 5, ports, 64);
    for (int i = 0; i < n; i++) {
        char cmd[96];
        snprintf(cmd, sizeof cmd, "%d %d %u %d", ports[i], s, devid, speed);
        int err = write_file(VHCI "/attach", cmd);
        if (err == 0) {
            printf("%d\n", ports[i]);
            return 0;
        }
        if (err != -EBUSY) {
            fprintf(stderr, "attach failed: %s\n", strerror(-err));
            return 1;
        }
    }
    fprintf(stderr, "no free virtual USB port\n");
    return 1;
}

int main(int argc, char **argv) {
    if (argc == 5 && strcmp(argv[1], "attach") == 0)
        return attach(atoi(argv[2]), atoi(argv[3]), (unsigned)strtoul(argv[4], NULL, 0));
    if (argc == 3 && strcmp(argv[1], "detach") == 0) {
        int err = write_file(VHCI "/detach", argv[2]);
        if (err) { fprintf(stderr, "detach failed: %s\n", strerror(-err)); return 1; }
        return 0;
    }
    fprintf(stderr, "usage: %s attach <tcp-port> <speed> <devid> | detach <port>\n", argv[0]);
    return 2;
}
