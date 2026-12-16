#!/usr/bin/env python3
"""Build the pinned, Android-adapted Omarchy payload for fresh and existing installs."""
import argparse
import gzip
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def prepare_qtquick_imports(tree, qml_directory="shell"):
    """Apply Omarchy's Qt 6.11 import semantics before shipping bundled QML.

    Keep OmarchyLoadPatch in root files: the official Quickshell package still
    needs it for user plugins and dynamically loaded QML outside this payload.
    Explicit imports avoid its in-memory rewrite for our packaged files and
    allow Qt's normal file cache to serve them.
    """
    unversioned = re.compile(r"^([ \t]*import[ \t]+QtQuick)(?=[ \t]*(?:as[ \t]|;|//|/\*|$))")
    changed = []
    for path in sorted((tree / qml_directory).rglob("*.qml")):
        source = path.read_text()
        lines = source.splitlines(keepends=True)
        in_comment = False
        for index, line in enumerate(lines):
            # Only the QML header can contain imports. Leave JS strings and
            # comments in the component body byte-for-byte intact.
            stripped = line.strip()
            if in_comment:
                if "*/" in stripped:
                    in_comment = False
                continue
            if stripped.startswith("/*"):
                in_comment = "*/" not in stripped[2:]
                continue
            if not stripped or stripped.startswith("//"):
                continue
            if stripped.startswith("pragma "):
                continue
            if not re.match(r"import\s", stripped):
                break
            lines[index] = unversioned.sub(r"\1 6.11", line)
        prepared = "".join(lines)
        if prepared != source:
            path.write_text(prepared)
            changed.append(str(path.relative_to(tree)))
    return changed


def prepare_overlay(tree):
    """Prepare only bundled plugins in the generated overlay, never user files."""
    return prepare_qtquick_imports(tree, "etc/phoshdroid/omamobile/plugins")


def build(cache, output, install_to=None):
    rootfs = Path(__file__).resolve().parent
    lock = json.loads((rootfs / "desktop.lock.json").read_text())
    cache.mkdir(parents=True, exist_ok=True)
    source = cache / f"omarchy-{lock['commit']}.tar.gz"
    if not source.exists():
        partial = source.with_suffix(".partial")
        subprocess.run(["curl", "--fail", "--location", "--retry", "3", lock["source_url"], "-o", str(partial)], check=True)
        partial.replace(source)
    if sha256(source) != lock["source_sha256"]:
        raise ValueError("Omarchy source checksum mismatch")
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="omdroid-desktop-", dir=cache) as work:
        work = Path(work)
        with tarfile.open(source) as archive:
            archive.extractall(work, filter="data")
        tree = work / f"omarchy-{lock['commit']}"
        for patch in sorted((rootfs / "patches/omarchy").glob("*.patch")):
            subprocess.run(["git", "apply", "--check", str(patch)], cwd=tree, check=True)
            subprocess.run(["git", "apply", str(patch)], cwd=tree, check=True)
        # Shared with the legacy runtime adapters, so Android's protocol has
        # one maintained implementation across both desktop generations.
        shutil.copytree(rootfs / "overlay/etc/phoshdroid/omamobile/plugins/omdroid.android",
                        tree / "shell/Android", ignore=shutil.ignore_patterns("__pycache__", "*.pyc"))
        prepared = prepare_qtquick_imports(tree)
        (tree / "omdroid-qml-imports.json").write_text(json.dumps({
            "format": 1, "qtquick_version": "6.11", "files": prepared,
            "dynamic_compatibility": "official OmarchyLoadPatch retained",
        }, indent=2) + "\n")
        (tree / "omdroid-platform").write_text("2\n")
        (tree / "omdroid-release.json").write_text(json.dumps(lock, indent=2) + "\n")
        payload = output / "desktop.bin"
        partial = payload.with_suffix(".partial")
        # Stable ordering, ownership, timestamps and gzip header make the
        # payload identity reproducible; any source/patch/bridge change updates it.
        expanded_bytes = 0
        with partial.open("wb") as raw, gzip.GzipFile(fileobj=raw, filename="", mode="wb", mtime=0) as compressed:
            with tarfile.open(fileobj=compressed, mode="w", format=tarfile.GNU_FORMAT) as archive:
                for path in sorted(tree.rglob("*")):
                    info = archive.gettarinfo(str(path), arcname=str(path.relative_to(tree)))
                    info.uid = info.gid = 0
                    info.uname = info.gname = ""
                    info.mtime = lock["source_date_epoch"]
                    if info.isfile():
                        expanded_bytes += info.size
                        with path.open("rb") as stream:
                            archive.addfile(info, stream)
                    else:
                        archive.addfile(info)
        partial.replace(payload)
        archive_bytes = payload.stat().st_size
        digest = sha256(payload)
        manifest = (
            f"format=1\nversion={lock['version']}\ncommit={lock['commit']}\n"
            f"sha256={digest}\nbytes={archive_bytes}\nexpanded_bytes={expanded_bytes}\n"
        )
        (output / "desktop.properties").write_text(manifest)
        if install_to is not None:
            destination = install_to / "usr/share/omarchy"
            if destination.exists():
                shutil.rmtree(destination)
            shutil.copytree(tree, destination, symlinks=True)
            (destination / ".omdroid-desktop-id").write_text(digest + "\n")
        print(f"Omarchy {lock['version']} ({lock['commit']})\n{digest}  {payload}")
        return digest


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, default=Path.home() / "omarchy-payload")
    parser.add_argument("--output", type=Path, default=Path(__file__).resolve().parents[1] / "app/src/main/assets")
    parser.add_argument("--install-to", type=Path)
    parser.add_argument("--prepare-overlay", type=Path,
                        help="prepare bundled plugin imports in an already copied overlay")
    args = parser.parse_args()
    if args.prepare_overlay is not None:
        changed = prepare_overlay(args.prepare_overlay)
        print(f"Prepared {len(changed)} bundled plugin QML files")
    else:
        build(args.cache, args.output, args.install_to)
