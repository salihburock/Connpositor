# Security: pairing and encryption

Connpositor shows your desktop on another device and lets that device type, click and run
programs on your computer. Anyone who can connect can do everything you can, so the host only
accepts devices you paired yourself, and everything travels encrypted.

The design follows KDE Connect and Moonlight/Sunshine, which solve the same problem, and avoids the
weaknesses found in both (see [Compared with](#compared-with)).

## In short

- **Encryption:** every connection is TLS 1.3 (1.2 as a fallback), with an AES-GCM cipher suite
  chosen by TLS. That covers video, terminal output, typed text, the clipboard and files alike;
  there is no plaintext channel and no unencrypted mode.
- **Identity:** each device has its own key, an EC P-256 key with a self-signed certificate. The
  laptop's key is in `~/.config/connpositor/host.key`, created on first start. The app's key is in
  its private storage and is excluded from backups, so a restored backup on another device does
  not become the same device.
- **Trust:** a device is recognised only by the SHA-256 fingerprint of the public key it proves it
  holds during the TLS handshake. Names, addresses and anything else a device says about itself
  are never used to decide trust (a confusion of that kind was KDE Connect's critical
  CVE-2025-66270).
- **Pairing:** both screens show the same 6-digit code, which you compare. You then accept on the
  computer and tap "Same code" on the device. An attacker sitting between the two devices gets one
  guess in a million, not an offline brute force (details below).
- **After pairing:** each side pins the other's key. The app refuses a computer that presents a
  different key ("presented a different key than when you paired"), and the host refuses unknown
  devices.

## Pairing in detail

1. The device connects with TLS. While pairing it accepts any host certificate, because the code
   comparison is what authenticates the host. It sends `ClientHello(pair = true)`.
2. The host picks a random 32-byte nonce `Nh` and sends a commitment `C = SHA-256("connpositor-pair-commit-v1" ‖ Nh)`.
3. The device sends its own random nonce `Nc`. It only does this after receiving `C`.
4. The host reveals `Nh`. The device checks it against `C`.
5. Both compute the code over the public keys each one saw in the handshake:
   `code = SHA-256("connpositor-pair-code-v1" ‖ hostKey ‖ deviceKey ‖ Nc ‖ Nh)`, whose first 32
   bits, mod 10⁶, become six digits. Each field is length-prefixed, and the keys are the DER
   SubjectPublicKeyInfo.
6. The host shows a Plasma notification with the device's name, its address and the code, with
   Accept and Reject buttons. The device shows the code with "Same code" and "Cancel".
7. Pairing completes only when both people accept. The device sends its confirmation only after
   the host's acceptance, so the host waits for exactly one answer and a cancel or disconnect
   withdraws the notification at once. Only then does the host add the device's key to
   `~/.config/connpositor/devices.conf`, and only after the session starts does the device pin the
   host's key.

**Why a device in the middle cannot win.** An attacker relaying between the device and the computer
holds two TLS sessions with two different key pairs, so the two codes are computed over different
keys. To make them equal, the attacker would have to choose its nonce after seeing the other
side's nonce. The commitment prevents that on the host side, and the device reveals its nonce only
after the commitment arrives. That leaves one blind guess per attempt (1 in 10⁶), and every attempt
puts a visible notification on the computer. This is the "numeric comparison" scheme of Bluetooth
Secure Simple Pairing.

**Limits on pairing requests.** Only one request can be open at a time, there are at least 2 s
between requests, and each request times out after 2 minutes. Requests can be turned off entirely
with `pairing=false` in `host.conf`. Before a device is trusted, the host accepts frames of at most
64 KiB and at most 16 unauthenticated connections at once.

## Managing devices

```sh
connpositor-host devices           # list paired devices with their key fingerprints
connpositor-host unpair "POCO X3"  # by name, or by the start of the key; --all for every device
```

Unpairing takes effect on the running host within about 2 seconds, and a connected device is
disconnected. In the app, **Forget** removes a computer from the device's own list. On the laptop,
`connpositor-probe` and the integration tests run as your user and add their own keys, named
"(this computer)". Unpair those whenever you like.

## Discovery

The host announces `_connpositor._tcp` through Avahi with its name, port and the first 16 hex
digits of its key fingerprint, and the app lists what it finds. Discovery is only a convenience:
a computer found this way is trusted only after pairing, by its full key. A paired computer that
changes address is still recognised by its key. Turn announcing off with `discovery=false`.

## Drawn windows

Qt applications with the Connpositor Qt plugin ([drawn-windows.md](drawn-windows.md)) listen on a
Unix socket in `$XDG_RUNTIME_DIR/connpositor/`, which only your user can open, and the plugin also
checks that the connecting process belongs to your user (`SO_PEERCRED`). What they draw reaches the
device inside the same TLS connection as everything else. The host serves a device the font files
those windows use, and only files under the system and user font directories.

## Threat model

**Protected against:**
- Eavesdropping on the network.
- Impersonating the computer to a paired device, or a paired device to the computer.
- Pairing through a device in the middle, unless you accept codes that differ.
- Unpaired devices sending input.
- Floods of pairing requests and oversized frames before authentication.
- An outdated app talking plaintext; it is told to update instead.

**Not protected against:**
- **Someone with your user account on the computer.** They can read `host.key` and edit
  `devices.conf`. That is no worse than what that account can already do.
- **Someone who has the unlocked paired device in hand.** Use the device's own lock screen, and
  `connpositor-host unpair` if a device is lost.
- **Accepting a pairing request without comparing the code.**

**Not covered by Connpositor's encryption:**
- **Web UIs that VS Code windows point to** (`--code-server-url`). The tablet opens those addresses
  directly; secure them separately.

## Compared with

- **KDE Connect**
  - Similar: self-signed certificates on both sides, with trust on first use followed by a pinned
    certificate.
  - Its code is 8 hex characters over both keys plus a timestamp; the timestamp was added after
    CVE-2025-32898, a brute-force attack on the earlier code. It relies on roughly synchronised
    clocks, and it once decided between trust-everything and pinned TLS from a device id sent in
    plaintext (CVE-2025-66270).
  - Connpositor uses a commitment instead of a timestamp, and decides trust only from the key.
- **Sunshine / Moonlight**
  - The client shows a 4-digit PIN that is entered in the host's web UI. Part of the exchange runs
    over plain HTTP and uses AES-ECB.
  - The host reveals its secret before the client has proven it knows the PIN, so anyone who
    observes an exchange can test all 10,000 PINs offline in milliseconds.
  - Video encryption is off by default on the LAN.
  - Connpositor has no PIN to brute-force, and everything runs inside one TLS session.
