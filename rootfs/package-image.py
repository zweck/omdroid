#!/usr/bin/env python3
"""Archive a disposable guest image without live state, preserving original modes."""
import argparse
import gzip
import os
from pathlib import Path
import shlex
import signal
import stat
import subprocess
import tarfile

RUNTIME = {"dev", "proc", "sys", "run", "tmp", "var/cache/pacman/pkg", "var/log"}


def write_tar(root, output):
    with tarfile.open(fileobj=output, mode="w|", format=tarfile.GNU_FORMAT) as archive:
        def add(path):
            relative = path.relative_to(root).as_posix()
            attributes = path.lstat()
            if stat.S_ISSOCK(attributes.st_mode):
                return
            if path.name.startswith("qemu_") and path.name.endswith(".core"):
                return
            info = archive.gettarinfo(path, arcname=relative)
            info.uid = info.gid = 0
            info.uname = info.gname = ""
            if info.isdir():
                archive.addfile(info)
                if relative in RUNTIME:
                    return
                mode = stat.S_IMODE(attributes.st_mode)
                try:
                    # Package hooks may make directories unreadable to a normal
                    # builder. The archive retains the mode recorded above.
                    path.chmod(mode | stat.S_IRUSR | stat.S_IXUSR)
                    for child in sorted(path.iterdir()):
                        add(child)
                finally:
                    path.chmod(mode)
            elif info.isfile():
                mode = stat.S_IMODE(attributes.st_mode)
                try:
                    if not mode & stat.S_IRUSR:
                        path.chmod(mode | stat.S_IRUSR)
                    with path.open("rb") as stream:
                        archive.addfile(info, stream)
                finally:
                    if not mode & stat.S_IRUSR:
                        path.chmod(mode)
            elif info.issym() or info.islnk():
                archive.addfile(info)
            else:
                raise ValueError("Unexpected persistent image member: " + relative)

        for path in sorted(root.iterdir()):
            add(path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--codec", choices=["zstd", "gzip"], default="zstd")
    parser.add_argument("--zstd-level", type=int, default=19)
    parser.add_argument("--zstd-extra", default="--long=26")
    args = parser.parse_args()
    def terminate(signum, _frame):
        # Unwind write_tar's permission changes and remove the partial archive.
        # A second TERM must not interrupt that cleanup.
        signal.signal(signum, signal.SIG_IGN)
        raise SystemExit(128 + signum)
    signal.signal(signal.SIGTERM, terminate)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    temporary = args.output.with_name(args.output.name + ".partial")
    try:
        if args.codec == "gzip":
            with temporary.open("wb") as raw, gzip.GzipFile(filename="", fileobj=raw, mode="wb", mtime=0) as output:
                write_tar(args.root, output)
        else:
            print(f"Compressing validated image with zstd level {args.zstd_level}...", flush=True)
            command = ["zstd", f"-{args.zstd_level}"] + shlex.split(args.zstd_extra) + ["-T8", "-q", "--force", "-o", str(temporary)]
            process = subprocess.Popen(command, stdin=subprocess.PIPE)
            try:
                with process.stdin as output:
                    write_tar(args.root, output)
                if process.wait() != 0:
                    raise RuntimeError("Image compression failed")
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait()
        os.replace(temporary, args.output)
        print(f"Wrote {args.output}: {args.output.stat().st_size} bytes", flush=True)
    finally:
        temporary.unlink(missing_ok=True)


if __name__ == "__main__":
    main()
