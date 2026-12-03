#!/usr/bin/env python3
"""Apply a frozen, signed package cohort to a disposable image-build root.

This is a build tool, not an in-place updater for an installed user guest.
Pacman owns every installed package; signatures stay required. The caller
supplies the custom graphics package and its public build-signing key.
"""
import argparse
import base64
import concurrent.futures
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import urllib.request

sys.path.insert(0, str(Path(__file__).resolve().parent / 'guest-update'))
from plan import runtime_target_id, provider_replacements
from desktop_defaults import folio_defaults
from gtk_defaults import apply as gtk_defaults
from browser_defaults import apply as browser_defaults


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def download(url, target, expected=None):
    if target.is_file() and (expected is None or sha256(target) == expected):
        return
    temporary = target.with_name(target.name + ".partial")
    try:
        with urllib.request.urlopen(url, timeout=120) as response, temporary.open("wb") as output:
            shutil.copyfileobj(response, output, 1024 * 1024)
        if expected and sha256(temporary) != expected:
            raise RuntimeError("Package checksum mismatch: " + target.name)
        temporary.replace(target)
    finally:
        temporary.unlink(missing_ok=True)


def fetch_packages(lock, cache):
    cache.mkdir(parents=True, exist_ok=True)
    repositories = cache / "repositories"
    repositories.mkdir(exist_ok=True)
    for name, record in lock["repositories"].items():
        if name not in {"omarchy", "core", "extra"}:
            raise ValueError("Unexpected image repository name")
        download(record["url"], repositories / (name + ".db"), record["sha256"])

    def fetch(package):
        name = package["filename"]
        if Path(name).name != name:
            raise ValueError("Invalid package filename")
        target = cache / name
        download(package["url"], target, package["sha256"])
        signature = target.with_name(name + ".sig")
        if package.get("signature"):
            signature.write_bytes(base64.b64decode(package["signature"], validate=True))
        else:
            download(package["url"] + ".sig", signature)
        return name

    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
        for count, _ in enumerate(pool.map(fetch, lock["packages"]), 1):
            if count % 50 == 0 or count == len(lock["packages"]):
                print(f"Verified downloads: {count}/{len(lock['packages'])}", flush=True)


def db_fields(path):
    return {block.splitlines()[0].strip("%"): block.splitlines()[1:]
            for block in path.read_text().strip().split("\n\n") if block.strip()}


def configure_repositories(lock, guest, cache):
    """New-image defaults only; installed user repository preferences need migration."""
    config = guest / "etc/pacman.conf"
    lines = []
    for line in config.read_text().splitlines():
        if line.strip().startswith("[") and line.strip() != "[options]":
            break
        lines.append(line)
    options = "\n".join(lines).rstrip()
    if "[options]" not in options:
        raise ValueError("Unexpected base-image pacman configuration")
    sections = []
    for name, record in lock["repositories"].items():
        database = cache / "repositories" / (name + ".db")
        if sha256(database) != record["sha256"]:
            raise RuntimeError("Frozen repository checksum mismatch: " + name)
        sync = guest / "var/lib/pacman/sync"
        sync.mkdir(parents=True, exist_ok=True)
        shutil.copy2(database, sync / database.name)
        sections.append(f"[{name}]\nServer = {record['url'].rsplit('/', 1)[0]}\n")
    config.write_text(options + "\n\n# Omdroid: mainline Omarchy ARM repositories.\n" + "\n".join(sections))


def unowned_overwrites(guest, package):
    owners = {}
    for entry in (guest / "var/lib/pacman/local").glob("*/files"):
        for name in db_fields(entry).get("FILES", []):
            if not name.endswith("/"):
                owners[name] = entry.parent.name
    members = subprocess.check_output(["bsdtar", "-tf", str(package)], text=True).splitlines()
    result = []
    for name in members:
        if name.startswith(".") or name.endswith("/"):
            continue
        if os.path.lexists(guest / name) and name not in owners:
            result.extend(["--overwrite", name])
    return result


def apply(lock, guest, cache, graphics, key, fingerprint):
    if guest == Path("/") or not (guest / "var/lib/pacman/local").is_dir():
        raise ValueError("Expected a disposable extracted image with a pacman database")
    if not graphics.is_file() or not graphics.with_name(graphics.name + ".sig").is_file():
        raise ValueError("The graphics package and detached signature are required")
    metadata = subprocess.check_output(["bsdtar", "-xOf", str(graphics), ".PKGINFO"], text=True)
    if "\npkgname = omdroid-graphics-runtime\n" not in "\n" + metadata or "\narch = aarch64\n" not in "\n" + metadata:
        raise ValueError("Expected the aarch64 omdroid-graphics-runtime package")
    if len(fingerprint) != 40 or any(c not in "0123456789ABCDEF" for c in fingerprint):
        raise ValueError("An explicit public-key fingerprint is required")

    with tempfile.TemporaryDirectory(prefix="omdroid-guest-build-") as temp:
        work = Path(temp)
        shutil.copy2(key, work / "graphics-key.asc")
        # The official keyring package is SHA-pinned in the reviewed lock. Only
        # its public trust material is bootstrapped before normal verification.
        for keyring_name in ["archlinuxarm-keyring", "omarchy-keyring"]:
            keyring = next(p for p in lock["packages"] if p["name"] == keyring_name)
            subprocess.run(["bsdtar", "-xf", str(cache / keyring["filename"]), "-C", str(guest),
                            "usr/share/pacman/keyrings/"], check=True)
        (work / "pacman.conf").write_text("""[options]
Architecture = aarch64
SigLevel = Required DatabaseOptional
LocalFileSigLevel = Required
DisableSandboxSyscalls
DisableSandboxFilesystem
DownloadUser = root
""")
        base = ["bwrap", "--unshare-user", "--uid", "0", "--gid", "0", "--unshare-pid", "--die-with-parent",
                "--bind", str(guest), "/", "--dev", "/dev", "--proc", "/proc", "--tmpfs", "/tmp",
                "--bind", str(cache), "/packages", "--ro-bind", str(work), "/build-inputs",
                "--ro-bind", str(graphics.parent), "/graphics-inputs",
                "--ro-bind", "/usr/bin/qemu-aarch64-static", "/tmp/qemu-aarch64",
                "--clearenv", "--setenv", "HOME", "/root", "--setenv", "PATH", "/usr/bin:/bin",
                "--setenv", "LANG", "C.UTF-8", "--chdir", "/", "--", "/tmp/qemu-aarch64", "/usr/bin/bash", "-c"]

        def run(argv, capture=False):
            # Positional arguments avoid shell interpolation of paths/metadata.
            result = subprocess.run(base + ['exec "$@"', "omdroid-guest-build"] + argv,
                                    capture_output=capture, text=True, timeout=30 if capture else None)
            if result.returncode:
                if capture:
                    print(result.stderr, file=sys.stderr)
                raise RuntimeError(f"Guest {argv[0]} failed with status {result.returncode}; see command output")
            return result

        run(["pacman-key", "--populate", "archlinuxarm", "omarchy"])
        run(["pacman-key", "--add", "/build-inputs/graphics-key.asc"])
        run(["pacman-key", "--lsign-key", fingerprint])
        pacman = ["pacman", "--config", "/build-inputs/pacman.conf", "--cachedir", "/packages"]
        before = {db_fields(p)["NAME"][0] for p in (guest / "var/lib/pacman/local").glob("*/desc")}
        alternatives = provider_replacements(before, {p['name'] for p in lock['packages']}, set())
        conflict_answers = ["--ask=4"] if alternatives['replace'] else []
        # Folio is the selected mainline file manager. This replacement belongs
        # only to image construction; user installs require a separate migration.
        if any((guest / "var/lib/pacman/local").glob("nautilus-*/desc")):
            run(pacman + ["-R", "--noconfirm", "nautilus"])
        overwrite = []
        for p in lock["packages"]:
            if p["name"] in {"cage", "wlroots0.20", "libliftoff", "omarchy-keyring", "archlinuxarm-keyring"}:
                overwrite += unowned_overwrites(guest, cache / p["filename"])
        run(pacman + conflict_answers + ["-U", "--noconfirm"] + overwrite + ["/packages/" + p["filename"] for p in lock["packages"]])
        # These are the base image's unregistered Android build trees. Keep
        # unrelated /opt content; replace this known payload before registration.
        for name in ["hyprland", "aquamarine", "mesa"]:
            target = guest / "opt/omarchy-android" / name
            if target.is_symlink():
                raise ValueError("Unexpected graphics staging symlink")
            shutil.rmtree(target, ignore_errors=False)
        (guest / "etc/phoshdroid/lib/libaquamarine.so.13").unlink(missing_ok=True)
        run(pacman + ["-U", "--noconfirm"] + unowned_overwrites(guest, graphics) + ["/graphics-inputs/" + graphics.name])
        run(["pacman", "-Dk"])
        run(["pacman", "-Qkk", "omdroid-graphics-runtime"])
        configure_repositories(lock, guest, cache)
        actual = {}
        for desc in (guest / "var/lib/pacman/local").glob("*/desc"):
            fields = db_fields(desc)
            actual[fields["NAME"][0]] = fields["VERSION"][0]
        for package in lock["packages"]:
            if actual.get(package["name"]) != package["version"]:
                raise RuntimeError("Installed version mismatch: " + package["name"])
        removed = before - actual.keys() - {'nautilus'} - alternatives['replace'].keys()
        if removed:
            raise RuntimeError("Unexpected removed image packages: " + ', '.join(sorted(removed)))
        print('File-manager defaults: ' + json.dumps(folio_defaults(guest, actual)), flush=True)
        print('Browser defaults: ' + json.dumps(browser_defaults(guest, actual)), flush=True)
        print('GTK defaults: ' + json.dumps(gtk_defaults(guest, lambda argv: run(argv, capture=True).stdout)), flush=True)
        # This allowlisted migration changes only HEY/Zoom launcher metadata.
        # Fresh images must match the same correction applied to existing-user
        # clones by GuestWebappMigration; do not run native host migrations here.
        run(["/usr/bin/env", "HOME=/home/omarchy", "OMARCHY_PATH=/usr/share/omarchy",
             "PATH=/usr/share/omarchy/bin:/usr/bin:/bin", "/usr/bin/bash",
             "/usr/share/omarchy/migrations/1795961905.sh"])
        manifest = guest / "usr/share/omdroid/guest-packages.json"
        manifest.parent.mkdir(parents=True, exist_ok=True)
        manifest.write_text(json.dumps(actual, indent=2, sort_keys=True) + "\n")
        print(f"Validated {len(actual)} registered packages", flush=True)
        version = actual["omdroid-graphics-runtime"]
        manifest_hash = sha256(guest / "usr/share/omdroid/graphics-runtime.json")
        target_id = runtime_target_id(lock, version, manifest_hash)
        (guest / "usr/share/omdroid/runtime-target").write_text(target_id + "\n")
        return version, manifest_hash


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lock", type=Path, default=Path(__file__).with_name("guest-packages.lock.json"))
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--download-only", action="store_true")
    parser.add_argument("--root", type=Path)
    parser.add_argument("--graphics-package", type=Path)
    parser.add_argument("--graphics-key", type=Path)
    parser.add_argument("--graphics-fingerprint")
    parser.add_argument("--manifest-out", type=Path)
    args = parser.parse_args()
    lock = json.loads(args.lock.read_text())
    if lock["format"] != 1:
        parser.error("Unsupported package lock")
    fetch_packages(lock, args.cache.resolve())
    if not args.download_only:
        if not all([args.root, args.graphics_package, args.graphics_key, args.graphics_fingerprint]):
            parser.error("Image construction requires root, graphics package, key and fingerprint")
        version, manifest_hash = apply(lock, args.root.resolve(), args.cache.resolve(), args.graphics_package.resolve(),
              args.graphics_key.resolve(), args.graphics_fingerprint.upper())
        if args.manifest_out:
            target_id = runtime_target_id(lock, version, manifest_hash)
            args.manifest_out.write_text(f"format=1\ngraphics_version={version}\ngraphics_manifest_sha256={manifest_hash}\ntarget_id={target_id}\n")


if __name__ == "__main__":
    main()
