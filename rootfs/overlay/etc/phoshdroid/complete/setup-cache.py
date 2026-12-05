#!/usr/bin/env python3
"""Reuse successful persistent setup only while its inputs AND outputs match.

Small configuration files are hashed on every call, including user edits that
keep a file's size/mtime. Symlink identities and executable availability are
checked too. No process lifecycle, runtime socket or plugin index is cached.
OMDROID_SETUP_CACHE=0 restores the uncached path for comparisons/recovery.
"""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile

CACHE_VERSION = 2
MAX_MISS_ENTRIES = 8
HEX_DIGEST = re.compile(r"^[0-9a-f]{64}$")
MOBILE_UI_BEGIN = "-- >>> omdroid mobile ui >>>"
MOBILE_UI_END = "-- <<< omdroid mobile ui <<<"
COMPLETE_MARKERS = ("-- >>> omdroid complete >>>", "-- <<< omdroid complete <<<")


def strip_mobile_ui_block(raw):
    """Strip well-formed omdroid-ui.sh mobile blocks so UI mode switches do not invalidate complete."""
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError:
        return raw
    lines = text.splitlines(keepends=True)
    out = []
    i = 0
    while i < len(lines):
        if lines[i].rstrip("\r\n") == MOBILE_UI_BEGIN:
            j = i + 1
            has_complete = False
            found_end = False
            while j < len(lines):
                stripped = lines[j].rstrip("\r\n")
                if stripped in COMPLETE_MARKERS:
                    has_complete = True
                if stripped == MOBILE_UI_END:
                    found_end = True
                    break
                j += 1
            if found_end and not has_complete:
                i = j + 1
                continue
        out.append(lines[i])
        i += 1
    return "".join(out).encode("utf-8")


def record(path, content=True, transform=None):
    path = Path(path)
    try:
        info = path.lstat()
    except FileNotFoundError:
        return [str(path), "missing"]
    if stat.S_ISLNK(info.st_mode):
        if content and path.is_file():
            raw = path.read_bytes()
            target = hashlib.sha256(transform(raw) if transform else raw).hexdigest()
        else:
            target = None
        return [str(path), "link", os.readlink(path), path.exists(), os.access(path, os.X_OK), target]
    if stat.S_ISREG(info.st_mode):
        if content:
            raw = path.read_bytes()
            value = hashlib.sha256(transform(raw) if transform else raw).hexdigest()
        else:
            value = [info.st_size, info.st_mtime_ns]
        return [str(path), "file", stat.S_IMODE(info.st_mode), value]
    return [str(path), "other", info.st_mode]


def _short(value, limit=48):
    if value is None:
        return "missing"
    text = str(value)
    if len(text) <= limit:
        return text
    return text[: limit - 1] + "…"


def _fmt_record(entry):
    if entry is None:
        return "untracked"
    kind = entry[0]
    if kind == "missing":
        return "missing"
    if kind == "file" and len(entry) >= 3:
        mode, val = entry[1], entry[2]
        if isinstance(val, str):
            return f"file:{mode:04o}:sha={val[:8]}"
        if isinstance(val, list) and len(val) == 2:
            return f"file:{mode:04o}:size={val[0]},mtime={val[1]}"
        return f"file:{mode:04o}:{_short(val, 24)}"
    if kind == "link" and len(entry) >= 5:
        target, exists, xok, sha = entry[1], entry[2], entry[3], entry[4]
        desc = f"link->{_short(target, 32)}:exists={int(bool(exists))}:x={int(bool(xok))}"
        if sha:
            desc += f":sha={sha[:8]}"
        return desc
    if kind == "other" and len(entry) >= 2:
        return f"other:{entry[1]:o}"
    return _short(entry, 32)


def diff_snapshots(old, new):
    """Return bounded list of human-readable '<key> (was ..., now ...)' strings."""
    if not (isinstance(old, list) and isinstance(new, list) and len(old) == 5 and len(new) == 5):
        return ["snapshot (was incompatible, now current)"]
    diffs = []
    if old[0] != new[0]:
        diffs.append(f"schema (was {old[0]}, now {new[0]})")
    old_sw = old[1] if isinstance(old[1], dict) else {}
    new_sw = new[1] if isinstance(new[1], dict) else {}
    for key in sorted(set(old_sw) | set(new_sw)):
        if old_sw.get(key) != new_sw.get(key):
            diffs.append(f"env:{key} (was {_short(old_sw.get(key))}, now {_short(new_sw.get(key))})")
    old_res = {item[0]: item[1] for item in old[2] if isinstance(item, (list, tuple)) and len(item) == 2}
    new_res = {item[0]: item[1] for item in new[2] if isinstance(item, (list, tuple)) and len(item) == 2}
    for cmd in sorted(set(old_res) | set(new_res)):
        if old_res.get(cmd) != new_res.get(cmd):
            diffs.append(f"cmd:{cmd} (was {_short(old_res.get(cmd))}, now {_short(new_res.get(cmd))})")
    for idx in (3, 4):
        old_map = {rec[0]: rec[1:] for rec in old[idx] if isinstance(rec, list) and rec}
        new_map = {rec[0]: rec[1:] for rec in new[idx] if isinstance(rec, list) and rec}
        for path in sorted(set(old_map) | set(new_map)):
            if old_map.get(path) != new_map.get(path):
                diffs.append(f"{path} (was {_fmt_record(old_map.get(path))}, now {_fmt_record(new_map.get(path))})")
    return diffs


def format_miss(kind, diffs, limit=MAX_MISS_ENTRIES):
    shown = diffs[:limit]
    extra = len(diffs) - len(shown)
    body = "; ".join(shown)
    if extra > 0:
        body += f"; +{extra} more"
    return f"setup: {kind} miss: {body}"


def read_cache(cache):
    """Return (status, digest, snapshot): status in {'missing', 'v2', 'legacy', 'corrupt'}."""
    if not cache.is_file():
        return "missing", None, None
    raw = cache.read_text()
    stripped = raw.strip()
    if HEX_DIGEST.match(stripped):
        return "legacy", stripped, None
    try:
        data = json.loads(raw)
    except ValueError:
        return "corrupt", None, None
    if not (
        isinstance(data, dict)
        and data.get("version") == CACHE_VERSION
        and isinstance(data.get("digest"), str)
        and HEX_DIGEST.match(data["digest"])
        and isinstance(data.get("snapshot"), list)
        and len(data["snapshot"]) == 5
    ):
        return "corrupt", None, None
    expected = hashlib.sha256(json.dumps(data["snapshot"], sort_keys=True).encode()).hexdigest()
    if expected != data["digest"]:
        return "corrupt", None, None
    return "v2", data["digest"], data["snapshot"]


def context(kind, script):
    env = os.environ
    home = Path(env.get("HOME", "/home/omarchy"))
    config = home / ".config"
    state = home / ".local/state/omdroid"
    files = {script, Path(__file__).resolve()}
    links = set()
    commands = []
    eligible = env.get("OMDROID_SETUP_CACHE", "1") != "0"
    directory = Path(env.get("OMDROID_COMPLETE_DIR", str(script.parent)))
    binary = Path(env.get("OMDROID_COMPLETE_BIN", "/usr/local/bin"))
    usrbin = Path(env.get("OMDROID_COMPLETE_USRBIN", "/usr/bin"))
    omarchy_bin = Path(env.get("OMDROID_COMPLETE_OMARCHY_BIN", "/usr/share/omarchy/bin"))
    marker = omarchy_bin.parent / "omdroid-platform"
    eligible = eligible and marker.is_file()
    files.add(marker)
    files.update(directory.glob("*.py"))
    files.update(directory.glob("*.sh"))
    files.update(directory.joinpath("bin").glob("*"))
    looknfeel = config / "hypr/looknfeel.lua"
    files.update(config / p for p in ("hypr/looknfeel.lua", "omarchy/extensions/omarchy-menu.jsonc", "brave-flags.conf"))
    flags_dir = Path(env.get("XDG_CONFIG_HOME") or str(config))
    files.update(flags_dir / p for p in ("brave-flags.conf", "chromium-flags.conf"))
    files.update(state / "complete" / p for p in ("stay-awake.ours", "editor.ours"))
    files.update(home / ".local/state/omarchy" / p for p in ("indicators/stay-awake", "defaults/editor"))
    browsers = ("brave", "chromium", "google-chrome-stable", "microsoft-edge-stable", "vivaldi-stable", "opera")
    links.update(usrbin / name for name in browsers)
    links.update(binary / name for name in (*browsers, "omarchy-system-lock", "omarchy-system-logout",
                 "omarchy-system-reboot", "omarchy-system-shutdown", "systemctl", "omdroid-session",
                 "xdg-terminal-exec", "omarchy-default-terminal", "omdroid-codex", "omarchy-pkg-add-curated"))
    links.add(omarchy_bin / "omarchy-pkg-add-curated")
    links.add(omarchy_bin / "omarchy-default-terminal")
    links.add(Path(env.get("OMDROID_COMPLETE_REAL_XTE", "/usr/bin/xdg-terminal-exec")))
    commands = [env.get("OMDROID_COMPLETE_NVIM", "nvim"), env.get("OMDROID_COMPLETE_NANO", "nano"), "brave", "bash"]
    # Capture both command resolution and executable permissions, including a
    # package installed later or a PATH override used by a test/developer.
    resolved = [[command, shutil.which(command)] for command in commands]
    links.update(Path(path) for _, path in resolved if path)
    switches = {key: value for key, value in env.items()
                if key.startswith("OMDROID_") and key != "OMDROID_SESSION_ENV_READ"}
    switches.update({key: env.get(key, "") for key in ("HOME", "PATH", "OMARCHY_PATH", "XDG_CONFIG_HOME")})
    file_records = [
        record(path, transform=strip_mobile_ui_block if path == looknfeel else None)
        for path in sorted(files)
    ]
    snapshot = [1, switches, resolved, file_records,
                [record(path, False) for path in sorted(links)]]
    digest = hashlib.sha256(json.dumps(snapshot, sort_keys=True).encode()).hexdigest()
    return eligible, state / ("setup-" + kind + ".sha256"), digest, snapshot


def main():
    kind, script_arg = sys.argv[1:]
    if kind != "complete":
        raise ValueError("unknown setup kind")
    script = Path(script_arg).resolve()
    cache = None
    try:
        eligible, cache, before, before_snapshot = context(kind, script)
        if eligible:
            status, saved_digest, saved_snapshot = read_cache(cache)
            if status == "v2" and saved_digest == before:
                print("setup: " + kind + " unchanged", flush=True)
                return 0
            if status == "v2":
                diffs = diff_snapshots(saved_snapshot, before_snapshot)
                if not diffs:
                    diffs = [f"digest (was {saved_digest[:12]}, now {before[:12]})"]
                print(format_miss(kind, diffs), flush=True)
            elif status == "legacy":
                print(format_miss(kind, [f"{cache} (was digest-only:{saved_digest[:12]}, now snapshot)"]), flush=True)
            elif status == "corrupt":
                print(format_miss(kind, [f"{cache} (was corrupt, now snapshot)"]), flush=True)
            else:
                print(format_miss(kind, [f"{cache} (was missing, now {before[:12]})"]), flush=True)
    except (OSError, ValueError) as error:
        eligible = False
        print("setup: checking " + kind + " failed; running setup: " + str(error), flush=True)
    result = subprocess.run(["bash", str(script)]).returncode
    if result == 0 and eligible:
        try:
            _, cache, after, after_snapshot = context(kind, script)
            cache.parent.mkdir(parents=True, exist_ok=True)
            payload = {"version": CACHE_VERSION, "digest": after, "snapshot": after_snapshot}
            fd, temporary = tempfile.mkstemp(prefix=".setup-", dir=cache.parent)
            try:
                with os.fdopen(fd, "w") as output:
                    json.dump(payload, output, sort_keys=True)
                    output.write("\n")
                os.replace(temporary, cache)
            finally:
                if os.path.exists(temporary):
                    os.unlink(temporary)
        except OSError as error:
            print("setup: cannot cache " + kind + ": " + str(error), flush=True)
    elif cache is not None:
        try:
            cache.unlink(missing_ok=True)
        except OSError:
            pass
    return result


if __name__ == "__main__":
    sys.exit(main())
