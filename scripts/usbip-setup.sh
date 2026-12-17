#!/bin/sh
# One-time setup for sharing a phone's or tablet's USB devices with this computer (Connpositor's
# USB passthrough, through Linux's USB/IP). Run as root:  sudo scripts/usbip-setup.sh
#
#  - loads vhci-hcd (the virtual USB host controller) now and at every boot;
#  - lets USER (the one who ran sudo) attach and detach devices on it, so connpositor-host needs no
#    root. Attaching a device is like plugging one in: only give this to the computer's own user.
#  - keeps ModemManager away from attached boards (its probing upsets bootloaders).
set -eu
user="${1:-${SUDO_USER:-}}"
if [ "$(id -u)" -ne 0 ] || [ -z "$user" ]; then
    echo "usage: sudo $0   (or as root: $0 <user>)" >&2
    exit 2
fi
id "$user" >/dev/null
echo vhci-hcd > /etc/modules-load.d/connpositor-usbip.conf
cat > /etc/udev/rules.d/70-connpositor-usbip.rules <<RULES
# Connpositor USB passthrough (scripts/usbip-setup.sh)
ACTION=="add", SUBSYSTEM=="platform", KERNEL=="vhci_hcd.0", RUN+="/bin/chown $user /sys%p/attach /sys%p/detach"
DEVPATH=="*/vhci_hcd.0/*", ENV{ID_MM_DEVICE_IGNORE}="1"
RULES
udevadm control --reload
modprobe vhci-hcd
# Already loaded before the rule existed: apply it now.
chown "$user" /sys/devices/platform/vhci_hcd.0/attach /sys/devices/platform/vhci_hcd.0/detach
echo "USB passthrough ready for $user."
