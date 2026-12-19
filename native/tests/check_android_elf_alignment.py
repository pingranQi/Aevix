#!/usr/bin/env python3
"""Verify 16 KiB PT_LOAD alignment of packaged arm64 Android shared objects."""

from __future__ import annotations

import argparse
import io
import lzma
import re
import subprocess
import tempfile
import zipfile
from pathlib import Path


MIN_ALIGNMENT = 0x4000


def check_elf(label: str, payload: bytes, readelf: str) -> None:
    with tempfile.NamedTemporaryFile(prefix="aevix-elf-", suffix=".so") as elf:
        elf.write(payload)
        elf.flush()
        result = subprocess.run(
            [readelf, "-lW", elf.name],
            check=True,
            capture_output=True,
            text=True,
        )

    loads = []
    for line in result.stdout.splitlines():
        fields = line.split()
        if fields and fields[0] == "LOAD":
            try:
                loads.append(int(fields[-1], 0))
            except ValueError as error:
                raise RuntimeError(f"{label}: cannot parse PT_LOAD alignment: {line}") from error

    if not loads:
        raise RuntimeError(f"{label}: ELF has no PT_LOAD segments")
    invalid = [alignment for alignment in loads if alignment < MIN_ALIGNMENT]
    if invalid:
        rendered = ", ".join(hex(value) for value in loads)
        raise RuntimeError(
            f"{label}: PT_LOAD alignment below 0x4000 (found: {rendered})"
        )
    print(f"PASS {label}: {len(loads)} PT_LOAD segments, minimum alignment 0x4000")


def check_apk(label: str, payload: bytes, readelf: str) -> int:
    checked = 0
    with zipfile.ZipFile(io.BytesIO(payload)) as archive:
        for item in archive.infolist():
            normalized = item.filename.replace("\\", "/")
            if "lib/arm64-v8a/" not in normalized or not normalized.endswith(".so"):
                continue
            check_elf(f"{label}!/{normalized}", archive.read(item), readelf)
            checked += 1
    return checked


def check_package(root: Path, readelf: str) -> int:
    if not root.is_dir():
        raise RuntimeError(f"package directory does not exist: {root}")

    checked = 0
    for path in sorted(root.rglob("*")):
        if not path.is_file():
            continue
        relative = path.relative_to(root).as_posix()
        if "arm64-v8a" not in relative:
            if path.name.endswith(".apk.xz") or path.suffix == ".apk":
                apk = lzma.decompress(path.read_bytes()) if path.name.endswith(".xz") else path.read_bytes()
                checked += check_apk(f"{root.name}/{relative}", apk, readelf)
            continue

        if path.name.endswith(".so.xz"):
            check_elf(f"{root.name}/{relative}", lzma.decompress(path.read_bytes()), readelf)
            checked += 1
        elif path.suffix == ".so":
            check_elf(f"{root.name}/{relative}", path.read_bytes(), readelf)
            checked += 1

    if checked == 0:
        raise RuntimeError(f"{root}: no arm64-v8a shared objects found to verify")
    print(f"{root}: verified {checked} arm64 shared object(s)")
    return checked


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--readelf", required=True, help="NDK llvm-readelf executable")
    parser.add_argument("packages", nargs="+", type=Path)
    args = parser.parse_args()

    total = sum(check_package(root, args.readelf) for root in args.packages)
    print(f"PASS: verified {total} packaged arm64 shared object(s) at 16 KiB alignment")


if __name__ == "__main__":
    main()
