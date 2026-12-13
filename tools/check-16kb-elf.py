#!/usr/bin/env python3
"""Verify every arm64-v8a ELF .so inside an APK (or directory) has PT_LOAD p_align >= 16 KB (0x4000)
and confirm zero forbidden binaries (libech_dsp.so, *.onnx)."""

import os
import struct
import sys
import zipfile

MIN_ALIGN = 0x4000  # 16 KiB
PT_LOAD = 1
FORBIDDEN_SO = {"libech_dsp.so", "libgsv_qnn.so"}


def parse_elf64_load_aligns(data: bytes) -> list[int]:
    if len(data) < 64 or data[:4] != b"\x7fELF":
        raise ValueError("not an ELF binary")
    ei_class = data[4]
    ei_data = data[5]
    if ei_class != 2 or ei_data != 1:
        raise ValueError(f"expected ELF64 little-endian, got class={ei_class} data={ei_data}")
    e_phoff, = struct.unpack_from("<Q", data, 32)
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
    if e_phentsize < 56:
        raise ValueError(f"invalid ELF64 phentsize={e_phentsize}")
    aligns: list[int] = []
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        if off + 56 > len(data):
            raise ValueError("truncated ELF64 program header table")
        p_type, = struct.unpack_from("<I", data, off)
        if p_type == PT_LOAD:
            p_align, = struct.unpack_from("<Q", data, off + 48)
            aligns.append(p_align)
    if not aligns:
        raise ValueError("no PT_LOAD program headers")
    return aligns


def check_target(path: str) -> int:
    entries: list[tuple[str, bytes]] = []
    forbidden_hits: list[str] = []
    if os.path.isdir(path):
        for fn in sorted(os.listdir(path)):
            full = os.path.join(path, fn)
            if fn.endswith(".onnx") or fn in FORBIDDEN_SO:
                forbidden_hits.append(fn)
            elif fn.endswith(".so") and os.path.isfile(full):
                entries.append((fn, open(full, "rb").read()))
    else:
        with zipfile.ZipFile(path, "r") as z:
            for name in sorted(z.namelist()):
                base = os.path.basename(name)
                if name.endswith(".onnx") or base in FORBIDDEN_SO:
                    forbidden_hits.append(name)
                elif name.startswith("lib/arm64-v8a/") and name.endswith(".so"):
                    entries.append((base, z.read(name)))

    if not entries:
        print(f"FAIL: no arm64-v8a .so files found in {path}")
        return 1

    passed = 0
    failed = 0
    print(f"Checking 16KB ELF alignment for {path} ({len(entries)} arm64-v8a .so):")
    for name, data in entries:
        aligns = parse_elf64_load_aligns(data)
        ok = all(a >= MIN_ALIGN for a in aligns)
        status = "PASS" if ok else "FAIL"
        uniq = sorted(set(aligns))
        align_str = ",".join(f"0x{a:x}" for a in uniq)
        print(f"  [{status}] {name:32s} PT_LOAD={len(aligns)} p_align={align_str}")
        if ok:
            passed += 1
        else:
            failed += 1

    if forbidden_hits:
        print(f"FAIL: forbidden assets found: {forbidden_hits}")
        return 1
    print(f"Summary: {passed}/{len(entries)} PASS, {failed} FAIL (0 forbidden assets)")
    return 0 if failed == 0 else 1


def main() -> int:
    if len(sys.argv) < 2:
        print("Usage: check-16kb-elf.py <apk-or-dir> [...]")
        return 2
    rc = 0
    for target in sys.argv[1:]:
        rc |= check_target(target)
    return rc


if __name__ == "__main__":
    sys.exit(main())
