#!/usr/bin/env python3
"""Package the locked Termux Bash/PRoot ELF closure for Android's executable directory.

Android extracts lib*.so from the APK but will not execute downloaded files in app
data. Versioned library names therefore need a consistent SONAME/NEEDED rename;
the actual library bytes still come from the same verified package, never a
different ABI hidden behind a symlink. PRoot and its loader are rebuilt from
the pinned current source with the reviewed proc-root/chroot compatibility fixes.
"""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import os
import re
import shutil
import subprocess
import tempfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent
FILES = {
    "bin/bash": "libbash.so",
    "bin/proot": "libproot.so",
    "libexec/proot/loader": "libproot-loader.so",
    "lib/libandroid-support.so": "libandroid-support.so",
    "lib/libandroid-shmem.so": "libandroid-shmem.so",
    "lib/libiconv.so": "libiconv.so",
    "lib/libncursesw.so.6": "libncursesw.so",
    "lib/libreadline.so.8": "libreadline.so",
    "lib/libtalloc.so.2": "libtalloc.so",
}
RENAMES = {Path(p).name: n for p, n in FILES.items() if p.startswith("lib/")}
SYSTEM = {"libc.so", "libdl.so", "libm.so", "liblog.so"}


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def output(*args):
    return subprocess.check_output(args, text=True).strip()


def dynamic(path):
    return output("readelf", "-dW", str(path))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lock", type=Path, default=ROOT / "host-runtime.lock.json")
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--output", type=Path, default=ROOT.parent / "app/src/main/jniLibs/arm64-v8a")
    parser.add_argument("--manifest", type=Path, default=ROOT.parent / "app/src/main/assets/host-runtime.json")
    parser.add_argument("--patchelf", default="patchelf")
    parser.add_argument("--ndk", type=Path, default=os.environ.get("ANDROID_NDK_HOME") or os.environ.get("ANDROID_NDK_ROOT"),
                        help="Pinned Android NDK; also accepts ANDROID_NDK_HOME/ANDROID_NDK_ROOT")
    args = parser.parse_args()
    lock = json.loads(args.lock.read_text())
    assert lock["format"] == 1 and lock["architecture"] == "aarch64"
    if args.ndk is None:
        parser.error("Provide --ndk or ANDROID_NDK_HOME for the pinned PRoot source build")
    if shutil.which(args.patchelf) is None:
        parser.error("patchelf is unavailable; provide --patchelf with its executable path")
    spec = importlib.util.spec_from_file_location("termux_fetch", ROOT / "fetch-termux-packages.py")
    fetch = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(fetch)
    args.cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="omdroid-host-") as tmp:
        stage = Path(tmp)
        prefix = stage / "prefix"
        native = stage / "native"
        prefix.mkdir()
        native.mkdir()
        for package in lock["packages"]:
            archive = args.cache / Path(package["url"]).name
            if not archive.exists() or sha(archive) != package["sha256"]:
                partial = archive.with_suffix(archive.suffix + ".part")
                with urllib.request.urlopen(package["url"], timeout=120) as response, partial.open("wb") as target:
                    shutil.copyfileobj(response, target)
                if sha(partial) != package["sha256"]:
                    raise RuntimeError(f"Checksum mismatch: {package['package']}")
                partial.replace(archive)
            fetch.extract_deb(str(archive), str(prefix))
        proot_spec = importlib.util.spec_from_file_location("proot_build", ROOT / "proot-runtime/build.py")
        proot_build = importlib.util.module_from_spec(proot_spec)
        proot_spec.loader.exec_module(proot_build)
        proot_provenance = proot_build.build(prefix, args.cache, args.ndk, lock["packages"])
        records = []
        for source_name, target_name in FILES.items():
            source = prefix / source_name
            target = native / target_name
            shutil.copyfile(source, target)
            target.chmod(0o755)
            before = dynamic(target)
            if "Dynamic section" in before:
                command = [args.patchelf, "--page-size", "16384", "--set-rpath", "$ORIGIN"]
                for old, new in RENAMES.items():
                    if old != new and f"[{old}]" in before:
                        command += ["--replace-needed", old, new]
                if "(SONAME)" in before:
                    command += ["--set-soname", target_name]
                subprocess.run(command + [str(target)], check=True)
            after = dynamic(target)
            needed = re.findall(r"\(NEEDED\).*?\[(.*?)\]", after)
            unresolved = set(needed) - set(FILES.values()) - SYSTEM
            if unresolved:
                raise RuntimeError(f"{target_name}: unresolved {sorted(unresolved)}")
            headers = output("readelf", "-lW", str(target))
            for line in headers.splitlines():
                fields = line.split()
                if fields and fields[0] == "LOAD" and int(fields[-1], 16) < 16384:
                    raise RuntimeError(f"{target_name}: LOAD alignment below 16 KB")
            records.append({"source": source_name, "file": target_name,
                            "source_sha256": sha(source), "sha256": sha(target), "needed": needed})
        args.output.mkdir(parents=True, exist_ok=True)
        for path in native.iterdir():
            shutil.copy2(path, args.output / path.name)
        args.manifest.parent.mkdir(parents=True, exist_ok=True)
        args.manifest.write_text(json.dumps({"format": 1, "lock_sha256": sha(args.lock),
                                            "packager_sha256": sha(Path(__file__)),
                                            "patchelf_version": output(args.patchelf, "--version"),
                                            "packages": lock["packages"], "files": records,
                                            "source_builds": {"proot": proot_provenance}}, indent=2) + "\n")
        print(f"Packaged {len(records)} native files; dependency and 16 KB alignment checks passed")


if __name__ == "__main__":
    main()
