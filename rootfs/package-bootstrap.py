#!/usr/bin/env python3
"""Build the managed Termux prefix from verified packages, without floating inputs.

This prefix is an APK payload, not an independently installed Termux system.
Its package provenance is recorded separately from the guest's pacman database.
Bash/PRoot executables and their Android-native dependency closure are packaged
by package-host-runtime.py; the launcher creates the prefix's executable links.
"""
from __future__ import annotations

import argparse
import gzip
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import tarfile
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parent


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def archive_tree(prefix, output):
    """Deterministic ownership/timestamps; preserve executable modes and links."""
    partial = output.with_suffix(output.suffix + ".partial")
    output.parent.mkdir(parents=True, exist_ok=True)
    with partial.open("wb") as raw, gzip.GzipFile(filename="", fileobj=raw, mode="wb", mtime=0) as zipped:
        with tarfile.open(fileobj=zipped, mode="w|", format=tarfile.GNU_FORMAT) as archive:
            for path in sorted(prefix.rglob("*")):
                relative = path.relative_to(prefix).as_posix()
                info = archive.gettarinfo(path, arcname=relative)
                info.uid = info.gid = info.mtime = 0
                info.uname = info.gname = ""
                if info.isfile():
                    with path.open("rb") as stream:
                        archive.addfile(info, stream)
                elif info.isdir() or info.issym() or info.islnk():
                    archive.addfile(info)
                else:
                    raise RuntimeError("Unexpected bootstrap member: " + relative)
    os.replace(partial, output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lock", type=Path, default=ROOT / "bootstrap.lock.json")
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--output", type=Path, default=ROOT.parent / "app/src/main/assets/bootstrap.bin")
    parser.add_argument("--manifest", type=Path, help="Defaults to host-prefix.properties beside the output")
    args = parser.parse_args()
    lock = json.loads(args.lock.read_text())
    if lock.get("format") != 1 or lock.get("architecture") != "aarch64":
        raise ValueError("Unsupported bootstrap lock")
    spec = importlib.util.spec_from_file_location("termux_fetch", ROOT / "fetch-termux-packages.py")
    fetch = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(fetch)
    args.cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="omdroid-bootstrap-") as temporary:
        prefix = Path(temporary) / "prefix"
        prefix.mkdir()
        for package in lock["packages"]:
            archive = args.cache / Path(package["url"]).name
            if not archive.exists() or digest(archive) != package["sha256"]:
                partial = archive.with_suffix(archive.suffix + ".part")
                with urllib.request.urlopen(package["url"], timeout=120) as source, partial.open("wb") as target:
                    shutil.copyfileobj(source, target)
                if digest(partial) != package["sha256"]:
                    raise RuntimeError("Package checksum mismatch: " + package["package"])
                partial.replace(archive)
            fetch.extract_deb(str(archive), str(prefix))
        for executable in ("bash", "proot"):
            (prefix / "bin" / executable).unlink(missing_ok=True)
        for directory in ("include", "share/man", "share/info"):
            shutil.rmtree(prefix / directory, ignore_errors=True)
        # Keep package copyright/license files instead of deleting share/doc.
        for directory in ("tmp", "var/lib/proot-distro/installed-rootfs", "etc"):
            (prefix / directory).mkdir(parents=True, exist_ok=True)
        manifest = prefix / "etc/omdroid-host-packages.json"
        manifest.write_text(json.dumps({"format": 1, "lock_sha256": digest(args.lock),
                                       "packages": lock["packages"]}, indent=2) + "\n")
        for required in ("bin/pulseaudio", "lib/pulseaudio/modules/module-aaudio-sink.so"):
            if not (prefix / required).is_file():
                raise RuntimeError("Missing native audio payload: " + required)
        archive_tree(prefix, args.output)
        expanded = sum(p.stat().st_size for p in prefix.rglob("*") if p.is_file() and not p.is_symlink())
    manifest_path = args.manifest or args.output.with_name("host-prefix.properties")
    manifest_path.parent.mkdir(parents=True, exist_ok=True)
    manifest_path.write_text(f"format=1\nsha256={digest(args.output)}\nbytes={args.output.stat().st_size}\nexpanded_bytes={expanded}\n")
    print(f"{args.output}: {args.output.stat().st_size} bytes, sha256={digest(args.output)}")


if __name__ == "__main__":
    main()
