#!/usr/bin/env python3
"""Check the committed ELF binaries against their pinned sha256 values.

Two sources pin the binaries the build never regenerates:

  * app/src/main/assets/host-runtime.json, files[].sha256, for the nine
    app/src/main/jniLibs/arm64-v8a libraries
  * rootfs/elf-pins.json, files{}, for everything else that is ELF

The check also fails when a tracked ELF binary has no pin at all, so a swapped
or new binary cannot land without the same commit updating a manifest.
"""
import hashlib
import json
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
ELF_MAGIC = b"\x7fELF"


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def expected_pins():
    pins = {}
    host = json.loads((ROOT / "app/src/main/assets/host-runtime.json").read_text())
    for entry in host.get("files", []):
        name = entry.get("file")
        digest = entry.get("sha256")
        if not name or not digest:
            continue
        pins[f"app/src/main/jniLibs/arm64-v8a/{name}"] = digest
    manifest = json.loads((ROOT / "rootfs/elf-pins.json").read_text())
    for name, digest in manifest.get("files", {}).items():
        if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
            raise SystemExit(f"elf-pins: {name}: not a sha256: {digest!r}")
        pins[name] = digest
    return pins


def tracked_elf_files():
    listed = subprocess.run(
        ["git", "-C", str(ROOT), "ls-files", "-z"], capture_output=True, check=True
    ).stdout.split(b"\0")
    for raw in listed:
        if not raw:
            continue
        relative = raw.decode()
        path = ROOT / relative
        if not path.is_file() or path.is_symlink():
            continue
        with path.open("rb") as stream:
            if stream.read(4) == ELF_MAGIC:
                yield relative


def main():
    pins = expected_pins()
    failures = []

    for relative, wanted in sorted(pins.items()):
        path = ROOT / relative
        if not path.is_file():
            failures.append(f"{relative}: pinned but missing")
            continue
        actual = sha256(path)
        if actual != wanted:
            failures.append(f"{relative}: sha256 {actual} does not match pin {wanted}")

    for relative in sorted(tracked_elf_files()):
        if relative not in pins:
            failures.append(
                f"{relative}: committed ELF binary is not pinned; add its sha256 to "
                "rootfs/elf-pins.json (or host-runtime.json for a jniLibs library)"
            )

    if failures:
        print("Committed ELF pins: FAIL")
        for line in failures:
            print(f"  {line}")
        return 1
    print(f"Committed ELF pins: PASS ({len(pins)} binaries)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
