# Inherit the compositor's XWayland display

The base image's `~/.config/hypr/looknfeel.lua` contains the standalone stock
line `hl.env("DISPLAY", ":0")`. Loading that line can overwrite the display
selected by Hyprland and route X11 applications to the outer Android X server.
The device diagnostic recorded `DISPLAY=:0` in a compositor-launched child
while the actual XWayland server was on `:2`.

`start.sh` now runs `bin/omdroid-migrate-xwayland.py` before UI setup and before
starting Hyprland. This removes only that exact standalone stock line. It
does not assign a replacement display number: Hyprland owns its XWayland
display and exports the selected value to applications. Config reloads no
longer reintroduce the stock override.

The migration preserves all other bytes, custom display values/expressions,
annotated overrides, Lua comments/strings, symlinks, and file permissions. It
backs up the original beside the resolved file as
`looknfeel.lua.before-xwayland-display-<sha256>` (using the target's basename for a symlink),
then replaces the file atomically. Repeated starts leave an already migrated
file unchanged. Missing configs are not created, failed writes keep the old
config, and startup logs failures for retry on the next session. A deliberate
outer-display override can be retained by annotating the line, for example
`hl.env("DISPLAY", ":0") -- intentional custom routing`.

Cage, the resize helpers, the outer-display watcher, and the Android clipboard
bridge still receive `DISPLAY=:0` from `start.sh`. `PHOSHDROID_XDISPLAY` still
identifies that outer server for the session child and cursor plugin. The
migration runs on both fresh and existing installations; `bin/**` and
`start.sh` are already included in both the rootfs and APK overlay.

Host checks:

```sh
python3 docs/omarchy/tools/test_xwayland_display.py -v
bash docs/omarchy/tools/run-guest-tests.sh
```

The regression suite includes real Lua execution with stubbed Hyprland
bindings: the original config resets the display to `:0`, while the migrated
config preserves `:1`, `:2`, and `:8` across repeated loads. It also checks
backups, no-op starts, custom settings, comments/strings, line endings,
permissions, symlinks, failure/retry, concurrent edits, and the startup call.
Lua is optional for standalone host runs and installed by CI for this check.

RC2 tablet validation passes with the Qt X11 fixture launched through the
compositor without a DISPLAY override. Its window appears in Hyprland's clients;
applications inherit the actual server on `:2`, including after three config
reloads. Cursor hide/show and app relaunches retain the same compositor without
new crashes. Unicode/multiline Android clipboard transfer, X11 paste/key input,
and normal/password/nontext focus checks pass.

Fresh extraction also needs the archive's group/other execute bits: this
Hyprland version uses the other-execute bit to discover XWayland. The APK
extractor now preserves those bits, with host archive tests and an Android
instrumentation check. See [the catch-up review](mainline-catchup-review.md)
for artifact identity, fixture preparation and remaining device gates.

Separately, PR #72 passed tablet validation on 2026-12-01 with main's Hyprland 0.56.1 and the
exact API 0.1 cursor plugin in a disposable guest. A direct X11 fixture launched
through Hyprland inherited `DISPLAY=:2`, appeared in its clients, accepted
Android-injected text, and repeated three cursor/config-reload/close-and-relaunch
cycles without a per-application display override or a compositor crash.
Text/nontext focus records also passed.

Actual Android↔Wayland Unicode/multiline clipboard transfer passed in both
directions. Portrait and landscape rotations kept the compositor dimensions
matched to the outer Android X root with the same compositor PID/start time.
Bidirectional shared-storage writes passed with a disposable test file. The
original clipboard, Android rotation settings and exact reference APK were
restored; all 634 original configuration files matched their pre-test hashes.

See [cursor validation](cursor-shm-bounds.md) for the tested APK and binary
identities, and the checksum-verified XWayland executable-mode preparation used
by the older-image fixture. The extraction fix in this branch is validated separately.
These results cover the display/cursor repair on the older runtime; no release
has been made.
