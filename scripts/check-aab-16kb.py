#!/usr/bin/env python3
"""Fail if any .so in an AAB/APK zip has a PT_LOAD segment aligned < 16 KiB.
Usage: check-aab-16kb.py <file.aab|file.apk> [...]
No Android SDK / readelf needed: parses ELF program headers directly.
"""
import struct, sys, zipfile

def load_aligns(data):
    if data[:4] != b"\x7fELF":
        return None
    cls, endian = data[4], "<" if data[5] == 1 else ">"
    aligns = []
    if cls == 2:  # 64-bit
        phoff = struct.unpack(endian + "Q", data[32:40])[0]
        entsize, num = struct.unpack(endian + "HH", data[54:58])
        for i in range(num):
            o = phoff + i * entsize
            if struct.unpack(endian + "I", data[o:o+4])[0] == 1:  # PT_LOAD
                aligns.append(struct.unpack(endian + "Q", data[o+48:o+56])[0])
    elif cls == 1:  # 32-bit
        phoff = struct.unpack(endian + "I", data[28:32])[0]
        entsize, num = struct.unpack(endian + "HH", data[42:46])
        for i in range(num):
            o = phoff + i * entsize
            if struct.unpack(endian + "I", data[o:o+4])[0] == 1:
                aligns.append(struct.unpack(endian + "I", data[o+28:o+32])[0])
    return aligns

def main(paths):
    bad = seen = 0
    for path in paths:
        with zipfile.ZipFile(path) as z:
            for name in z.namelist():
                if not name.endswith(".so"):
                    continue
                seen += 1
                aligns = load_aligns(z.read(name))
                ok = aligns and min(aligns) >= 16384
                print(f"{'OK  ' if ok else 'FAIL'} {path}!{name} LOAD aligns={[hex(a) for a in (aligns or [])]}")
                bad += 0 if ok else 1
    if seen == 0:
        print("FAIL: no .so found - wrong artifact?"); return 1
    print(f"{seen} native libs scanned, {bad} failing 16 KiB alignment")
    return 1 if bad else 0

if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]) if len(sys.argv) > 1 else (print(__doc__), 2)[1])
