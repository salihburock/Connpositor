#!/usr/bin/env python3
"""Split a wincast record stream into a raw bitstream file and print its JSON events.

usage: wincast-demux.py <records-file> <out-bitstream>
"""
import json
import struct
import sys


def main() -> int:
    src, dst = sys.argv[1], sys.argv[2]
    frames = keys = size = 0
    sizes = set()
    with open(src, "rb") as f, open(dst, "wb") as out:
        while True:
            hdr = f.read(5)
            if len(hdr) < 5:
                break
            kind, length = hdr[0:1], struct.unpack(">I", hdr[1:5])[0]
            body = f.read(length)
            if kind == b"J":
                event = json.loads(body)
                if event.get("event") != "frame":
                    print(json.dumps(event))
            elif kind == b"V":
                _pts, flags, w, h = struct.unpack(">QBHH", body[:13])
                out.write(body[13:])
                frames += 1
                keys += flags & 1
                size += len(body) - 13
                sizes.add((w, h))
            else:
                print(f"unknown record {kind!r}", file=sys.stderr)
                return 1
    print(json.dumps({"video_packets": frames, "keyframes": keys, "bytes": size, "sizes": sorted(sizes)}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
