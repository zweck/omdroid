#!/usr/bin/env python3
"""Make the image's Chromium a text-input client, from the user's own flags file.

Chromium only speaks the compositor's text-input protocol (`zwp_text_input_v3`) as a Wayland
client started with `--enable-wayland-ime`; that is the signal the session's sensor turns into
the `omdroid-text-focus` record the host reads (docs/omarchy/ime-text-focus-host.md).

Where the flags go. The current packaged `/usr/bin/chromium` is a shell launcher that reads
`$XDG_CONFIG_HOME/chromium-flags.conf` (or `$HOME/.config/chromium-flags.conf`) before its
command-line arguments. The desktop entry runs an absolute
`Exec=/usr/bin/chromium %U`, which `/usr/local/bin/chromium` (our `chromium-proot` link) cannot
shadow, so the user's flags file is the one place that reaches every launch path — dock, menu,
`omarchy-launch-browser` and a terminal alike.

The image's file pins `--ozone-platform=x11`, and an X11 Chromium cannot reach the compositor's
text-input protocol at all: the image's Xwayland has no text-input bridge (no
`zwp_text_input_v3` in its strings). So the ozone platform has to move for the flag to do
anything, and that is a rendering change — hence `--wayland`, which is off unless the caller
asks for it. Turning it on comments the platform lines out so the file has only one active
`--ozone-platform` selection, independent of duplicate-switch precedence.

Usage: omdroid-chromium-flags.py apply [--wayland] | remove | show
Every mode is idempotent and only ever touches its own marked lines. The file is written as
text, so it ends with a newline even where the image's copy did not — the launcher splits on
whitespace, and a missing final newline is not part of what it reads.
"""

import argparse
import os
import pathlib
import re
import sys

BEGIN = "# >>> omdroid: text focus drives the Android keyboard (ime-text-focus-host.md)"
END = "# <<< omdroid"

# The platform switches the image's own part of the file sets, and the prefix that parks them
# while --wayland is on. Both are matched as whole lines so nothing else is touched.
X11_LINES = ("--ozone-platform=x11", "--ozone-platform-hint=x11")
PARKED = "# omdroid parked: "


def flags_path() -> pathlib.Path:
    home = os.environ.get("HOME") or str(pathlib.Path.home())
    config = os.environ.get("XDG_CONFIG_HOME") or os.path.join(home, ".config")
    return pathlib.Path(config) / "chromium-flags.conf"


def block(wayland: bool) -> list[str]:
    lines = [
        BEGIN,
        "# Chromium reaches the compositor's text-input protocol only this way.",
        "--enable-wayland-ime",
        # Under proot no Chromium-family browser can sandbox itself: the helper must be
        # root-owned mode 4755 and the zygote needs user namespaces, neither of which exists
        # here. `/usr/local/bin/chromium` carries these flags, but a desktop entry runs
        # `Exec=/usr/bin/chromium` by absolute path and cannot be shadowed from that link —
        # the same reason setup.sh gives for Brave, whose flags script already writes them.
        # This file is the one channel that reaches every launch path.
        "--no-sandbox",
        "--disable-dev-shm-usage",
        "--password-store=basic",
    ]
    if wayland:
        lines.insert(1, "# --ozone-platform=wayland: this file's x11 lines are parked below.")
        lines.append("--ozone-platform=wayland")
    lines.append(END)
    return lines


def strip_block(lines: list[str]) -> list[str]:
    out: list[str] = []
    inside = False
    for line in lines:
        if line.strip() == BEGIN:
            inside = True
            continue
        if line.strip() == END:
            inside = False
            continue
        if not inside:
            out.append(line)
    return out


def unpark(lines: list[str]) -> list[str]:
    return [line[len(PARKED):] if line.startswith(PARKED) else line for line in lines]


def park(lines: list[str]) -> list[str]:
    return [PARKED + line if line.strip() in X11_LINES else line for line in lines]


def trailing(text: str) -> str:
    """The text as it should end: one newline and no blank run before it."""
    stripped = text.rstrip("\n")
    return stripped + "\n" if stripped.strip() else ""


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Chromium text-input flags for the guest session")
    parser.add_argument("mode", choices=("apply", "remove", "show"))
    parser.add_argument("--wayland", action="store_true", help="also move the ozone platform to wayland")
    args = parser.parse_args(argv)

    path = flags_path()
    existed = path.is_file()
    original = path.read_text() if existed else ""

    lines = unpark(trailing(original or "").splitlines()) if original.strip() else []
    lines = strip_block(lines)

    if args.mode == "show":
        print("\n".join(block(args.wayland)))
        return 0

    if args.mode == "apply":
        if args.wayland:
            lines = park(lines)
        elif any(line.startswith(PARKED) for line in lines):
            # A previous session parked them; --wayland is off now.
            lines = unpark(lines)
        lines += block(args.wayland)
    elif args.mode == "remove":
        lines = unpark(lines)

    text = trailing("\n".join(lines)) if lines else ""
    if text == original:
        print(f"chromium-flags: unchanged ({path})")
        return 0

    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    what = "applied" if args.mode == "apply" else "removed"
    extra = " (ozone platform moved to wayland)" if args.mode == "apply" and args.wayland else ""
    print(f"chromium-flags: {what}{extra} in {path}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
