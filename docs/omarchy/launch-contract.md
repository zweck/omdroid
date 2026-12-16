# Launch and geometry contract (host app <-> guest session)

## 1. Who knows the screen size

**The X root is the truth.** Xlorie sizes its root to the Android surface it is shown on, so the
only number that is always right is the root size at that moment.

- The host predicts the X size before the surface exists and exports it as `XLORIE_WIDTH` /
  `XLORIE_HEIGHT` (the X server's initial root) and `OMARCHY_OUTPUT_WIDTH` /
  `OMARCHY_OUTPUT_HEIGHT` (guest env). Both are HINTS. The host passes the two `OMARCHY_OUTPUT_*`
  variables only when both are greater than 0.
- The guest never trusts the hint over the root: cage's window is kept equal to the root
  (`fit-x11.py`), Hyprland follows its parent, the shell's layers follow the monitor.
- Parity is the guest's job: an odd root width or height is rounded DOWN to an even number for
  cage's window (odd sizes are normal: a cutout inset can make either side odd), so the logical size is
  integral at scale 2. The spare pixel row stays black. The host does not round anything.
- The host makes its prediction exact for the normal full-screen case, so that no resize happens
  at hand-over: X width = window width minus the left and right display-cutout insets; X height
  = window height minus the top and bottom display-cutout insets. The host reserves no bottom
  gap (r12): the Termux:X11 extra-key bar starts hidden in every session and, with
  `adjustHeightForEK` off, it is drawn over the X view when summoned instead of shrinking it.
  There is no top gap either: Termux:X11 runs with `hideCutout=false`, so Android itself keeps
  the window clear of a cutout in every rotation.

## 2. Ready marker

File: `$XDG_RUNTIME_DIR/omarchy-ready` in the guest = `<prefix>/tmp/omarchy-runtime/omarchy-ready`
on the host (`<prefix>` = `/data/data/com.phoshdroid.app/files/usr`).

- Written by the guest, atomically (write a temp name, then `mv`), when ALL of these hold:
  Hyprland's IPC answers, it has one enabled monitor whose size equals the X root, the layers
  `omarchy-bar` and `omarchy-background` exist and fit the monitor's logical size, and in the mobile
  UI (`~/.config/omdroid/ui` = `mobile`) its bottom layer is mapped too: `omamobile-dock` on an
  empty workspace, or `omamobile-home-strip` under an app. The desktop UI has no bottom layer of
  ours, so nothing extra is asked there.
- Content, one line: `ready <unix-seconds> <width>x<height> scale=<scale>` (monitor pixels).
- The guest removes a stale marker at session start, before cage starts. The host removes it
  too, before it starts the session.
- The marker means "the desktop was fully drawn once in this session". The guest does not
  remove it on a later resize.
- Host wait rule: hand over when the marker exists. Fallback for a guest image without the
  marker writer: hand over once a `hypr/<instance>` directory has existed for 25 s. Hard cap
  120 s. Give up at once if the session process has died.
- The service arms its runtime-directory `FileObserver` before starting the guest.
  The same observer handles keyboard-focus files and signals marker creation/changes
  to wake the launcher immediately. Sharing avoids Android observers replacing one
  another for the same path. The existing 200 ms poll remains as a fallback and for
  session death; elapsed deadlines use the monotonic clock. Events only wake the
  check: they never bypass the readiness decision above.

## 3. Live size changes

Rotation, fold/unfold, multi-window and the Android software keyboard (the host resizes its window
for it, so the root shrinks and the desktop dodges the keyboard instead of hiding behind it) can
change the X root while the session runs; the extra-key bar cannot, because it is an overlay that
starts hidden. Required end state, with no user action
and no session restart: within 15 s of the root
changing, `docs/omarchy/tools/probe.sh` prints `VERDICT: PASS` and the windows that were open are
still open. The host does not kill or restart the session because the display size changed.

The watcher's destructive layer-recovery path requires both a stable monitor
and a continuously observed layer fault for five seconds. A healthy sample,
missing observation, or change of monitor/shell/UI/fault resets the fault grace.
Suspected faults temporarily trigger fresh layer samples on each poll. A brief
mobile dock/home-strip handoff during app mapping therefore cannot restart the
shell merely because the monitor has been stable for a long time. Persistent
faults retain the existing bounded restart/recovery rules.

## 4. Scale

`OMARCHY_SCALE` is `1` or `2` (integers). The host picks it from the display density unless the
user chose one. Fractional scales are out of scope until the guest round reports which values
this Hyprland build accepts.

**The live scale (R11)** is a separate host-owned file; see section 12.

## 5. Session start, in order

1. Host: wipe `<prefix>/tmp/omarchy-runtime/` (it is `XDG_RUNTIME_DIR`: nothing in it is meant to
   survive a session) and stale `<prefix>/tmp/proot-*` entries; keep the logs in `<prefix>/tmp`.
2. Host: start the X server, synchronize the guest time zone from Android (section 14), write
   `/etc/resolv.conf` from the default network's own IPv4 resolvers (the VPN's list while one is
   up, public fallbacks after them; `docs/omarchy/guest-dns.md`), then
   start the proot guest with `/etc/phoshdroid/start.sh` (its environment
   carries the GPU mode, section 9), and alongside it the fake-root broker proot (section 7). No host-side Wayland compositor is started (weston
   is gone; cage inside the guest is the parent).
3. Guest `start.sh`: repair the hosts line and the pacman mirrorlist from the APK overlay
   (`bin/omdroid-net-prep.py`), migrate the inherited stock `DISPLAY=:0` override in `looknfeel.lua`
   before UI setup, build the plugin index, remove a stale ready marker, start the resize helper,
   the ready/resize watcher and the text-focus sensor (section 15), exec
   `dbus-run-session ... cage -- session-child.sh`.
4. Guest `session-child.sh`: wait (bounded, no fixed sleep) until cage's window equals the X root,
   then exec Hyprland. Hyprland's own config starts the shell.
5. Guest watcher: write the ready marker; afterwards keep the layers in step with the monitor.
6. Host: on the marker (or the fallback), bring `com.termux.x11.MainActivity` forward with the
   same padding it used for the prediction (extras `phoshdroid_top_padding_px` = 0,
   `phoshdroid_bottom_padding_px` = 0). The X view fills the window.

## 6. Logs both sides can rely on

- Guest: `/tmp/omarchy-session.log` (session), `/tmp/fit-x11.log`, `/tmp/omarchy-watch.log`
  (watcher: one line per state change, with a timestamp). Guest `/tmp` = `<prefix>/tmp`.
  The startup shell trace includes Bash's `EPOCHREALTIME` before each command,
  without spawning a timestamp process. This trace ends when `start.sh` execs
  `dbus-run-session`; neither `PS4` nor `SHELLOPTS` is exported to the child shell.
  Child processes keep writing ordinary stdout/stderr to the session log, so
  runtime logs can still grow; timestamping adds no ongoing tracing loop.
- Host: logcat tag `Phoshdroid`, lines starting `launch:` carry the phase name and milliseconds
  since launcher activity creation. Lines starting `gpu:` carry the GPU decision (section 9).
  `tools/startup-benchmark.py` measures cold starts from those phases; see
  [startup-performance.md](startup-performance.md) for the method and ownership analysis.

## 7. Fake root (`sudo`)

The desktop stays as it is: uid 1000 (`-i 1000:1000`), so files the session writes belong to
`omarchy` and git/ssh/ownership checks keep working. The image has no `sudo` package (setuid does
not work under proot) and `su`/`run0`/`pkexec` cannot help, but 70 of Omarchy's scripts in
`/usr/share/omarchy/bin` call `sudo` — `omarchy-pkg-add`, `omarchy-pkg-remove`,
`omarchy-refresh-pacman`, timezone, and the `sudo pacman|tee|sed|rm|cp|mkdir|env` uses inside them.

- **Host**: `ProotService` starts a SECOND proot as part of the session: the login command with
  exactly three differences — `-0` (fake root) instead of `-i 1000:1000`, `-w /root`, and
  `/usr/bin/python3 /etc/phoshdroid/omdroid-rootd.py` as the program. Same rootfs, same binds,
  same `--kill-on-exit`, so both proots see `<prefix>/tmp` as `/tmp`. It stops with the session.
  The headless agent session (`ai/omdroid-ai.sh`) gets the same broker, started the same way
  before its guest: its command differs from the headless command by the same three things, its
  environment is the headless session's, and it stops when that session stops, is replaced or
  ends on its own.
  Logs: `session: root-broker started` and `session: root-broker exited <code>` under logcat tag
  `ProotService`; the broker's own output is mirrored to `<prefix>/tmp/root-broker.log`.
  A broker that is missing or dies changes nothing else: the desktop and the session lifecycle
  never depend on it.
- **Socket**: `/tmp/omdroid-root/sock` in the guest (directory 0700, socket 0600), one request per
  connection, concurrent connections allowed. One line per request in
  `/tmp/omdroid-root/rootd.log`: time, `argv[0]`, exit code. It is outside the runtime dir, so the
  host removes a leftover socket before every session (`SessionPrep`, the log stays); a broker
  that is told to end removes its own socket while the path is still its own, and a new broker
  unlinks the path before it binds. Peers other than the app's own uid are refused.
- **Guest**: `/etc/phoshdroid/sudo` is linked to `/usr/local/bin/sudo` at image time (both image
  variants), and again every session by `start.sh` (desktop) or `ai/omdroid-ai.sh` (agent) so an
  updated install picks it up. It sends argv, cwd, a whitelisted
  environment and either the caller's terminal (a pty, so Ctrl+C/Z and window size behave) or
  plain pipes with stdin streamed. It never asks for a password.
- **Two more clients of the same broker** (same socket, same request format, so nothing above
  changes): `/etc/phoshdroid/fakeroot`, linked as `/usr/local/bin/fakeroot`, runs its command as
  the target user with the FULL environment (plus `FAKEROOTKEY`, which makepkg's `-F` re-entry
  checks) because that is what makepkg calls for its package step; and `/etc/phoshdroid/yay`,
  linked as `/usr/local/bin/yay`, which is not a broker client itself but installs `yay-bin` on
  first use through `makepkg` and `sudo`. Both links are made by the packager and remade by
  `start.sh`, and `/usr/local/bin` comes first in the session `PATH` so the fakeroot shim wins
  over the real package.
- **What it is**: fake root only. Everything still runs as the Android app's own uid inside its
  private storage, so `sudo` grants no privilege it did not already have. `systemctl` still does
  not work (there is no systemd in this guest).

The headless Agent prepares `~/.local/share/omdroid/python` with `python3 -m venv`
on first startup. The bundled ensurepip wheel supplies pip without network access;
Arch system Python stays externally managed. The Agent exports that environment
as `VIRTUAL_ENV` and puts its executables first on `PATH`, so the proxy and its
unprivileged shell tools share the same package installation. Later starts reuse
a working environment or retry an incomplete one. Bootstrap errors are retained
in `~/.local/state/omdroid/python-bootstrap.log` and do not block inference.

## 8. Docking (monitor, keyboard, mouse)

A monitor appearing is a dock; it going away is an undock. Neither is a reason to restart the
session (section 3 keeps a live size change alive too), and neither is a reason to lose an open
window.

**Who decides.** The host: `app/src/main/kotlin/com/phoshdroid/app/launch/DockState.kt` is the
pure dock rule — an external, non-default display docks the device, presentation displays first,
public before private — and that rule alone places the desktop. Android's `UI_MODE_TYPE_DESK` is
reported in the `dock:` log line but never docks on its own (a charging stand sets it, and flipping
the phone to the desktop layout with no monitor attached would be a regression).

**The UI mode file.** The host owns `~/.config/omdroid/ui` in the guest
(`<rootfs>/home/omarchy/.config/omdroid/ui`) and writes `desktop` only while a physical alphabetic
keyboard is attached AND the built-in panel measures at least the threshold
(`UiModePolicy`, default 6.5", a settings choice of 6.0-8.0"). The measurement is the built-in
display's real pixels and its own `xdpi`/`ydpi`; a density that cannot be used is replaced by the
logical `densityDpi`, and an unmeasurable panel stays `mobile`. A docked monitor with no keyboard
therefore stays `mobile`: docking alone no longer changes the UI mode, so a foldable's cover panel
cannot land in the desktop layout when the fold reports it as a second display. The host writes at
two moments: before a session starts (before `start.sh` runs `omdroid-ui.sh`) and on a keyboard,
fold or dock change while one runs. It writes nothing when the file already holds that mode, and
the `dock: ui` log line carries `kb=`, `in=` (one decimal) and `thr=` so the measurement the rule
used is visible from a device log.

**The pin.** `~/.config/omdroid/ui-pin`, in the same directory, holds the user's choice: `auto`
(the default when the file is missing or unreadable), `mobile` or `desktop`. While it names a mode
the host never writes `ui` at all, so a hand-chosen mode survives every dock and undock:

```bash
echo desktop > ~/.config/omdroid/ui-pin   # keep the stock desktop UI, even on the phone
echo mobile  > ~/.config/omdroid/ui-pin   # keep the phone UI, even on the monitor
echo auto    > ~/.config/omdroid/ui-pin   # follow the dock again
```

The guest applies the pin itself: `omdroid-ui.sh` and `omarchy-watch.py` use `ui-pin` while it
names a mode and `ui` otherwise. (Until the r7 device round the guest read only `ui`, so a desktop
pin written while `ui` said `mobile` changed nothing.)

**The live switch.** `omarchy-watch.py` polls `ui-pin` and `ui` (every 0.25 s). On a change of
the mode they give it runs `omdroid-ui.sh`, rebuilds the plugin index the shell reads at start, puts
the Hyprland monitor back on the even-rounded X root if a config reload moved it, restarts only the
shell (the same rate-limited path a size change uses; a restart the limit refuses is queued, never
dropped) and runs `hyprctl reload config-only` for the `looknfeel.lua` half. A full reload is never
used: `monitors.lua` builds its mode from the session-start size, so any full reload - including
the one Hyprland does by itself when `omdroid-ui.sh` edits `looknfeel.lua` - puts that size back.
After `ready` the watcher therefore keeps the monitor equal to the X root with a runtime rule
(`hyprctl eval 'hl.monitor({ output = "", mode = "<W>x<H>@<Hz>", position = "auto", scale = <current>,
transform = 0 })'`) whenever the two differ for 1.5 s. Windows survive; the session, the X server
and their PIDs are untouched. An older guest image applies a mode change at the next session start
instead — same file, one start later.

**Where the desktop is drawn.** Docked, the host starts `com.termux.x11.MainActivity` with
`ActivityOptions.setLaunchDisplayId(target)`. A private target display, a device without
`FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS`, or any refusal falls back to the plain launch, and the
user then opens Omdroid from the monitor itself — the activity runs on the display it is opened on,
which is research route 1 and always works. If a monitor appears while a session is already
running, the host re-launches the same `singleTask` activity with that display id; no second X
activity can be created, and the X root follows the surface the view lands on.

**Keyboard, mouse, bar.** The extra-key bar is hidden in every session until the user summons it
with Termux:X11's floating keyboard button, bottom-right (r12): the bar is an overlay drawn over the
X view, so it never changes the X root and no display reserves space for it. Docked, the X activity
asks for Android 16.1's keyboard capture — `<uses-permission android:name="android.permission.CAPTURE_KEYBOARD"/>`
plus `LayoutParams.setKeyboardCaptureEnabled(true)` by reflection, because neither is in the
compileSdk 35 SDK — so Meta reaches Hyprland instead of opening the system's own shortcut. On a
platform without it the reflection logs once and Termux:X11's accessibility `KeyInterceptor` stays
the key path. The X view fills the window on every display (the launcher passes
`phoshdroid_top_padding_px` = `phoshdroid_bottom_padding_px` = 0) and on a monitor the view is the
monitor, so the X root equals it.

**Input while docked.** Android keeps keyboard focus and its mouse pointer on the built-in display
(no desktop mode on HyperOS: the pointer cannot reach the monitor and the monitor never gets focus),
so the keyboard capture above never applies there. The host's accessibility `KeyInterceptor` therefore
owns the dock's input while the X activity is alive, started, on a non-default display, connected to
the X server, the keyguard is down and Samsung DeX is off (`DockedInput.captureWanted` in the
`termux-x11` submodule; DeX is excluded because its pointer and focus reach the monitor by
themselves). Then every key of a physical alphabetic keyboard (the tablet's keyboard cover too) and
of a mouse's side buttons goes to X through `MainActivity.handleKey`, whatever Android has focused,
with a release always following its press; power, sleep, volume, media, brightness, camera and call
keys stay Android's. Mice and touchpads are taken with
`AccessibilityServiceInfo.setMotionEventSources(SOURCE_MOUSE | SOURCE_TOUCHPAD)` (API 34; Android
then delivers those events only to the service) and reach X as relative motion, buttons 1-3, wheel
clicks and two-finger scroll (`DockedPointer`). The touchscreen, the stylus and the on-screen
keyboard stay Android's. Android's own arrow keeps moving on the built-in screen but clicks nothing.
Any change of the rule (undock, the activity stopping or dying, the keyguard) drops the pointer
sources at once; a crash or force-stop takes the service with the process, so Android has its input
back immediately. The guest needs nothing for this: the keys and pointer arrive as ordinary X input.

**Surviving the unplug.** The `termux-x11` submodule manifest sets
`com.samsung.android.multidisplay.keep_process_alive=true`: the in-process X server and the proot
session live in our process, so a Samsung teardown on unplug would take the whole desktop with it.
Unplugged, Android migrates the window to the built-in display, the guest switches back to
`mobile`, and the same session is there when Omdroid is next opened. Not yet proven on a device.

**Logs.** `adb logcat -s Phoshdroid:* | grep dock:` — one line per change:
`dock: docked display=2 1920x1080@213 kbd=1 mouse=1` (a private target adds ` private`; `kbd` and
`mouse` are 1 when Android sees a physical keyboard/mouse), and `dock: undocked`. A dock change
that writes the mode file also logs `dock: ui desktop written (docked)`, and a launch that goes to
a monitor logs `launch: handover done display=2 on-target=true`. A display move logs
`x-view margins top=0 bottom=0 (display 2)` (and `... (built-in display)` on the way back). Input
capture logs under the `KeyInterceptor` tag, one line per change:
`input: docked capture on display=2 kbd=2 pointer=3` (`kbd`/`pointer` count the physical keyboards
and pointing devices Android lists, the keyboard cover's included) and `input: capture off`. Guest
side, `/tmp/omarchy-watch.log` gets `ui mode mobile -> desktop` and
`ui switch: omdroid-ui rc=0; plugin-index rc=0; …`, plus `monitor fit <W>x<H> rc=0` when a config
reload had moved the monitor.

## 9. GPU path (KGSL or software)

The session has two GPU paths and the host chooses between them. Both run the same patched Mesa
(`/opt/omarchy-android/mesa`) and the same nested Wayland buffer path; they differ only in which
Mesa driver Hyprland's EGL context uses.

| Mode | Driver | Needs | Speed |
|---|---|---|---|
| `kgsl` | the patched Mesa's `kgsl` Gallium driver (freedreno on the Adreno through `/dev/kgsl-3d0`) | a Qualcomm Adreno phone | GPU |
| `software` | the same Mesa's `llvmpipe` (`swrast`) on the CPU | nothing; any phone | slow, measured per device |

**Software mode renders at half resolution.** When the GPU path resolves to `software`, the host also
halves the X root and asks Xlorie to upscale: Termux:X11's `displayResolutionMode=scaled` with
`displayScale=200`, the guest at `OMARCHY_SCALE=1` and the same value in the ui-scale file, so the
logical desktop is unchanged while the CPU rasterises a quarter of the pixels. Measured on the tablet
(R11 phase 6, before the host wired it): typing CPU 455 % to 147 %, Hyprland PSS -254 MB, session PSS
944 to 545 MB. The rule lives in `launch/SoftwareResolution.kt` and is deliberately narrow: `software`
plus scale 2 plus undocked. A docked session stays native at scale 1, and a scale-1 session has
nothing to halve.

**The Xlorie renderer path.** `rendererTestCapabilities()` (`termux-x11/.../lorie/renderer.c`) picks
between the zero-copy `AHardwareBuffer` + `EGLImageKHR` path and the ashmem upload path. It runs from
`InitOutput`, before `rendererInit()` has initialised the display, so it now calls `eglInitialize`
itself and prints one greppable line: `lorie: renderer path AHardwareBuffer+EGLImageKHR[, flipped]`
or `lorie: renderer path legacy (<reason>)`. The legacy path uploads the whole framebuffer with
`glTexSubImage2D` on every damaged frame and keeps a duplicate `LorieBuffer`, so a `legacy` line in
logcat means a 24 MiB per-frame cost on a 3200x1970 panel.

**Who decides.** The host: `launch/GpuMode.kt`, `GpuModeRule.resolve(preference, kgslUsable)`. The
preference is Settings -> Graphics (`gpu_mode` in the `phoshdroid_prefs` store): `auto` (default and
the value of anything unknown), `kgsl` or `software`. `auto` picks `kgsl` when `/dev/kgsl-3d0`
exists and this app can read and write it, else `software`. An explicit `kgsl` or `software` is
honoured even when that probe disagrees. The decision is made once per session start by
`ProotService` and passed to the guest, and to the root broker, as environment:

| Variable | Values | Meaning |
|---|---|---|
| `OMDROID_GPU` | `kgsl`, `software` | the resolved mode |
| `OMDROID_GPU_SOURCE` | `auto`, `setting` | `auto`: the host chose from the device, so the guest may fall back once (below). `setting`: the user chose, nothing overrides it |

**The per-mode variables** (everything else in the guest environment is identical in both):

In both modes, `start.sh` selects the owned Mesa library directory through
`LD_LIBRARY_PATH`, `/opt/omarchy-android/mesa/root/usr/lib/dri` through
`LIBGL_DRIVERS_PATH`, and `/opt/omarchy-android/mesa/root/usr/lib/gbm` through
`GBM_BACKENDS_PATH`. GBM discovers its backend independently of the other two
paths; falling back to the stock backend mixes incompatible Mesa builds.

The stock Chromium preset uses native Wayland windows and ANGLE/OpenGL with
this same owned Mesa backend. Chromium's Wayland compositor requires a DRM
render node that Android does not expose here. Select software window
compositing at browser startup (`--disable-gpu-compositing`) to avoid its late
fallback invalidating the first page's WebGL contexts. WebGL continues to use
FD730 rendering with readback; WebGL 1/2 shader, texture and animation checks
pass on the tablet. Hardware window composition is not claimed.

| Variable | `kgsl` | `software` |
|---|---|---|
| `OMARCHY_GPU_MODE` | `kgsl` | `software` (the only reader, `omarchy-launch-shell`, treats every non-`kgsl` value alike) |
| `MESA_LOADER_DRIVER_OVERRIDE` | `kgsl` | `swrast` |
| `LIBGL_ALWAYS_SOFTWARE` | unset | `1` |
| `GALLIUM_DRIVER` | unset | `llvmpipe` (the patched Mesa has no softpipe) |
| `VK_ICD_FILENAMES` | `/opt/omarchy-android/mesa/freedreno_icd.json` | unset (the image has no lavapipe) |
| `FD_KGSL_ENABLE_DMABUF` | `1` | unset |
| `HYPRLAND_ANDROID_DMABUF` | `1` | unset (no dma-buf producer; clients use `wl_shm`) |

`ProotCommandBuilderTest` pins the `kgsl` environment to the literal list 0.0.17 passed, and
`GuestGpuScriptsTest` runs the guest's `start.sh` block in bash and compares it with what the host
passes, so the two sides cannot drift.

**The guest.** The GPU block of `start.sh` honours `OMDROID_GPU`. When it is missing or not one of the
two values (a manual launch from a shell, `bash /etc/phoshdroid/start.sh`), the block probes
`/dev/kgsl-3d0` itself the same way, sets the source to `auto`, and exports the matching variables;
it also `unset`s the other mode's variables, so a stale shell cannot leak them. `OMDROID_GPU=software
bash /etc/phoshdroid/start.sh` forces the software mode by hand. One line goes to
`/tmp/omarchy-session.log`: `gpu: mode=<mode> source=<source> from=<host|probe|marker>`.

**The fallback.** When the mode is `kgsl` and the source is `auto`, `session-child.sh` runs Hyprland as
a child instead of `exec`ing it. If Hyprland exits non-zero within 15 s of starting
(`OMDROID_GPU_FALLBACK_WINDOW`) and nobody asked it to stop, the script logs
`gpu: Hyprland exited <rc> after <n>s in kgsl mode; ...`, removes the failed start's `hypr/` instance
dir and shell launch lock, switches to the software block and starts Hyprland once more (`exec`).
It also leaves `$XDG_RUNTIME_DIR/omdroid-gpu-fallback`: the host wipes the runtime dir before every
launch, so the marker lives for this launch only, and a host retry of the whole session (next
paragraph) finds it in `start.sh` and starts in software mode at once (`from=marker`). The fallback
is off when the user chose a mode (`source=setting`), and `OMDROID_GPU_FALLBACK=0` (for example in
`~/.config/omdroid/session.env`) turns it off for an auto session. Every other start still `exec`s
Hyprland exactly as before.

**With the host's retry.** `SessionExit.shouldRetry` restarts a guest that exits non-zero inside its
first 30 s, once. The two retries do not stack on the same failure: the guest's own fallback runs
inside the first attempt (up to 15 s lost), and if the software start fails too, the session exits with
that second Hyprland's code, so the host's one retry (if the 30 s have not passed) starts straight in
software through the marker rather than trying KGSL a third time. A software failure that also happens
in the retry shows the session-ended screen as before.

**Logs.** Host, logcat tag `Phoshdroid`: `gpu: preference=auto kgsl-usable=false -> software
source=auto`. Guest: the `gpu:` lines above in `/tmp/omarchy-session.log`.

**Not shipped.** virgl (the image has no `virpipe` driver and there is no host-side virgl server) and
ANGLE on the host are not options, and neither is a Mali, Xclipse or PowerVR hardware path: those
drivers need a DRM render node the app sandbox does not expose.

## 10. Shared storage (host <-> guest)

Two directions, one switch.

**Android -> Omarchy (`~/Phone`).** With sharing on, the host binds `/sdcard` at
`/home/omarchy/Phone` and at `/sdcard` and exports `OMARCHY_SHARE=storage`; with it off, neither bind
is added and the variable is unset. Guest scripts key on `OMARCHY_SHARE` alone, never on whether
`~/Phone` happens to exist: with it set, `/etc/phoshdroid/share/session-start.sh` adds one Nautilus
bookmark (`file:///home/omarchy/Phone`, label `Omdroid Phone`, in `~/.config/gtk-3.0/bookmarks` - the
file GTK3 and GTK4 both read) and records it under `~/.local/state/omdroid/share/`; without it, the
same hook removes that line only while it still equals the recorded text. A line the user edited is
left alone and logged.

**The default is `on`** (preference `bind_sdcard_mode`): a fresh install mounts `/sdcard` at
`~/Phone` out of the box, and `docs/omarchy/tools/install.sh` grants `MANAGE_EXTERNAL_STORAGE`
over adb (`appops set com.phoshdroid.app MANAGE_EXTERNAL_STORAGE allow`, falling back to
`appops set --uid` when a prior deny left a blocking uid mode) so the full phone storage is
readable. Without that app-op, the manifest's `READ_EXTERNAL_STORAGE` is ignored from Android 13
(at targetSdk 35, with no `READ_MEDIA_*` declared): mode `on` still binds `/sdcard`, leaving the
guest with only the app's own directories plus the `Android/data` and `Android/obb` names, which
do not open, until the owner grants all-files access in Settings -> Storage. `auto` (share only
while the app holds `MANAGE_EXTERNAL_STORAGE`) and `off` remain explicit choices, and the old
boolean `bind_sdcard` is folded into the tri-state on first read. Because an absent preference now
resolves to `on`, an update flips an existing install that never stored a mode from no bind to a
bind, while an explicitly stored `auto` or `off` is preserved. Host log line:
`share: mode=<mode> all-files=<bool> -> bind=<bool>` (logcat tag `Phoshdroid`).

Measured on the tablet (R10 integration APK, both arms in the same minute): with the bind on,
`/home/omarchy/Phone` is the phone's storage, 35 top-level entries; a file written from the guest
lands as uid 10298 (the app's own uid), group 1023 (`media_rw`), mode 0660, directories 2770; a cold
start costs nothing measurable (10.3 s off, 10.6-11.2 s on). With the bind off `~/Phone` does not
exist at all. A picture written from the guest is NOT in Android's media store until something scans
it (`MEDIA_SCANNER_SCAN_FILE`), so gallery apps do not see it by themselves.

**Omarchy -> Android (a DocumentsProvider).** `com.phoshdroid.app.storage.OmdroidDocumentsProvider`,
authority `com.phoshdroid.app.documents`: one root, "Omdroid", whose documents are the files under
the guest's `/home/omarchy`. It is independent of `OMARCHY_SHARE` - it serves the guest home, not
`/sdcard`. Path rules, all in `GuestTree`:
- document ids are `root` and `doc:<path relative to the home>`; anything else is refused;
- `..` is refused anywhere, in a request and in a link target; an absolute id is refused;
- a symlink is resolved in GUEST space: an absolute target is rebased on the guest rootfs, a
  relative one on the link's own directory, at most 16 hops;
- a path that resolves outside `/home/omarchy` is refused;
- nothing is served while `<rootfs>/.extraction_complete` is absent.

Read, write, create, delete and rename are supported; MIME types come from the file extension. The
manifest declaration follows the platform's custom-provider page
(`developer.android.com/guide/topics/providers/create-document-provider`): `exported="true"`,
`grantUriPermissions="true"`, `android:permission="android.permission.MANAGE_DOCUMENTS"` and the
`android.content.action.DOCUMENTS_PROVIDER` intent filter.

## 11. Session requests (guest -> host)

The guest cannot end, restart or leave its own session in a way the host understands, and it cannot
reach Android at all, so Omarchy's Logout, Reboot, Shutdown, Suspend and Lock (all of which need
systemd or `uwsm`, absent here) are mapped onto one request channel.

- **Request.** `omdroid-session <stop|restart|shutdown|home>` (guest `/etc/phoshdroid/complete/bin`,
  linked as `/usr/local/bin/omdroid-session`) writes one line, `<action> <unix-seconds>`, to
  `/tmp/omdroid-host/request` (host `<prefix>/tmp/omdroid-host/request`) by temp name plus rename. For
  `stop`, `restart` and `shutdown` it first closes the windows (`omarchy-hyprland-window-close-all`, as
  Omarchy does) and shows an OSD.
- **Host.** `ProotService` watches the directory (`FileObserver`, no polling), reads the file, deletes it
  (the guest waits up to 4 s for that: the acknowledgement; when it stays, the guest posts a critical
  notification and exits 1, so nothing fails silently) and acts. `SessionRequest.parse` drops an unknown
  action and any stamp more than 30 s from the host clock, so a leftover file cannot end a new session.
  A request is ignored when no session is running.
- **Actions.** `stop` (Logout): end the guest, show the session-ended screen (exit 0). `restart`
  (Reboot): end the guest, then the launcher starts a fresh session (`session_restart` extra, the START
  path of `LaunchDecision`). `shutdown`: end the guest and remove the app's tasks and process (the X
  server lives in it). `home` (Suspend, Lock): the Android home screen comes up, the session keeps
  running; Android owns locking and sleeping. None of them retries (`SessionExit.shouldRetry` is not
  consulted for a requested end). The guest ends itself once the host has acknowledged: `omdroid-session` calls Hyprland's exit dispatcher (`hyprctl dispatch 'hl.dsp.exit()'`; the orderly path; SIGTERM only when that fails. Hyprland also segfaults at exit now and then on either path, which the launcher reports as exit 139 on an exit from inside, see `r11-completeness.md`) and tells the fake-root broker's python program to end, and proot exits by itself. The host waits 10 s for the guest process to die, and only then signals it (SIGTERM, then SIGKILL, 3 s each): on the device a signal to the session proot did not end the guest, and the broker proot outlived SIGKILL. A request is finished exactly once, by the monitor thread or by the request thread, whichever sees the exit first. `OMDROID_SESSION_END=term` (session.env) skips the dispatcher. Log lines (tag `Phoshdroid`): `session: request <ACTION>`,
  `session: request <ACTION>: guest process ended by itself|after SIGTERM|after SIGKILL`, `session: root-broker stopped (<outcome>)` or `session: root-broker still alive after SIGKILL`, `launch: session ended by request
  <ACTION>`, `launch: restart requested by the guest`; guest `/tmp/omdroid-session.log`: time, action,
  acknowledgement delay, taken yes/no.
- **Wrappers.** `/usr/local/bin/omarchy-system-{lock,logout,reboot,shutdown}` and `systemctl`
  (`suspend|hibernate` -> home, `poweroff|halt` -> shutdown, `reboot` -> restart; every other verb goes to
  `/usr/bin/systemctl`) are linked by `complete/session-start.sh` every session start.
- **Menu.** The hook writes a marked block into `~/.config/omarchy/extensions/omarchy-menu.jsonc`: System
  shows Back to Android, Logout, Restart, Shutdown; Lock, Screensaver and Hibernate are hidden (the menu
  skips `when:` guards under proot, so a row can only be removed by giving it no action).
- **Idle.** Android owns locking and the screen timeout: the hook creates Omarchy's own stay-awake flag
  once (`~/.local/state/omarchy/indicators/stay-awake`, recorded in `~/.local/state/omdroid/complete`).
- **Switches** (`~/.config/omdroid/session.env`): `OMDROID_COMPLETE=0` (everything off), `_POWER=0`,
  `_IDLE=guest`, `_MENU=0`, `_TERMINAL=0`, `_EDITOR=0`, `_BANNERS=0`, `_CLIPBOARD=0`,
  `_BROWSER=0`, `_AGENTS=0` (all abbreviated names use the `OMDROID_COMPLETE` prefix).

## 12. The live UI scale (host -> guest)

`OMARCHY_SCALE` is the scale at session start only. The scale for the
display the desktop is on now is the host-owned file `~/.config/omdroid/ui-scale` in the guest
(`<rootfs>/home/omarchy/.config/omdroid/ui-scale`): one line, `1` or `2`, written atomically next to
the `ui` mode file. The host resolves it the same way as the start-time value, for the TARGET display
(`UiScale.forDisplay`: the user's `ui_scale` setting wins, else `auto` from that display's own density
and shorter edge) and writes it before every session start and on every dock change, before the mode
file. An explicit numeric `local omarchy_monitor_scale = ...` saved by the desktop Display panel
in `~/.config/hypr/monitors.lua` takes precedence over this automatic host value. The watcher reads
only that literal (1 through 4, including fractional choices); it never evaluates Lua. The default
environment-based declaration keeps following the host. This lets the panel's selected scale
survive a config reload, rotation and session restart instead of being forced back to the host's
1x/2x choice. `OMDROID_SCALE_FOLLOW=0` disables both paths.

`omarchy-watch.py` reads the wanted scale every poll; while the monitor's scale differs it applies the
value with the runtime `hl.monitor` rule it already uses for the size, and the layer remedy
restarts only the shell. Automatic host scaling also updates `GDK_SCALE`; an explicit panel
selection leaves the GTK environment from `monitors.lua` alone rather than rounding its monitor
scale. Every size fit carries the wanted scale: a config reload puts
the start-time scale back (`monitors.lua`), and a fit that kept the reverted scale would leave the
docked desktop at scale 2 until the next poll. Without an explicit panel selection, a missing host
file, or any value other than `1` or `2`, changes nothing (an older host keeps the start-time scale).
The restart itself is the stock `omarchy-restart-shell`, called from
`act()` with a rate limit (6 per rolling minute, 2 s apart); S1 measured that calling it twice from
a live session can leave a black screen on both builds, so the watcher does not amplify it: after a
restart the layers that are missing altogether, or no Quickshell process, mean the restart LOST the
shell (`act: shell restart FAILED (...): not retrying`), which writes
`~/.local/state/omdroid/shell-restart-failed` and ends the retry budget for that monitor size
(one attempt; a later size change is a new attempt). Only layers that exist and do not fit yet keep
the retry budget (3 actions per size, then `giving up`). Log lines: guest `ui-scale <a> -> <b>`,
`monitor scale <s> != ui-scale <w>: monitor fit ... scale <w>`; host `dock: ui-scale <n> written
display=<id> <w>x<h>@<dpi>` and `launch: ui-scale <n> written|kept`.

## 13. Android settings bridge (host -> guest, guest -> host)

Android owns Wi-Fi, Bluetooth, the display and the battery. A proot guest has no NetworkManager,
BlueZ adapter, UPower battery or physical backlight to control, so while a session runs
`ProotService` starts `AndroidControls`, which publishes Android's readings to
`<prefix>/tmp/omdroid-android/state.json`; the guest sees the same file at
`/tmp/omdroid-android/state.json` through its tmp bind. The mobile bar and quick settings read it
through the shared `omdroid.android/AndroidState.qml` and use it only with `OMARCHY_PROOT=1`;
every other environment keeps its Linux backends. `omdroid-ui.sh` links that module beside the
five vendored plugins.

**The snapshot.** One JSON object, written by temp name plus rename, and the temp file is opened
exclusively (`CREATE_NEW` after a delete), so a link planted in the guest's `/tmp` cannot point
the write at another file. Schema version 2:

| Field | Type | Unit | Meaning |
|---|---|---|---|
| `schema` | integer | - | `2`. The guest drops any other value |
| `timestamp` | integer | milliseconds since the Unix epoch | when the host wrote this file |
| `observed` | object: field name -> integer | milliseconds since the Unix epoch | when the host last observed that field |
| `wifiEnabled` | boolean | - | the Wi-Fi radio is on (`WifiManager.isWifiEnabled`) |
| `wifiConnected` | boolean | - | a Wi-Fi network is up (a `NetworkCallback`, not a scan) |
| `wifiName` | string | SSID display text | connected network name, only with precise location permission and Location enabled; null when redacted or ambiguous |
| `wifiNamePermission`, `wifiLocationEnabled` | boolean | - | whether Android's two prerequisites for reading the name are satisfied |
| `wifiAddress`, `wifiGateway`, `wifiDns` | string | IP literals | current Wi-Fi address, default gateway and up to four DNS servers; IPv4 preferred, IPv6 supported |
| `wifiIpv4`, `wifiIpv6` | string | IP literals | up to four assigned addresses per family; excludes loopback and link-local addresses; older privacy addresses may remain assigned |
| `wifiSignalDbm`, `wifiSignalPercent` | integer | dBm, percent | current Wi-Fi RSSI and Android's signal level mapped to 0-100 |
| `wifiFrequencyMhz`, `wifiLinkSpeedMbps` | integer | MHz, Mbps | current Wi-Fi frequency and negotiated link speed |
| `bluetoothEnabled` | boolean | - | `Settings.Global.BLUETOOTH_ON`: the OS radio state, not the paired-device list |
| `airplaneMode` | boolean | - | `Settings.Global.AIRPLANE_MODE_ON` |
| `rotationLocked` | boolean | - | the auto-rotate switch (`Settings.System.ACCELEROMETER_ROTATION`) is off, or the embedded activity holds a fixed `forceOrientation` preference; both false is false, an unreadable switch or unavailable activity is null |
| `torchAvailable` | boolean | - | a camera flash LED is available through `CameraManager.TorchCallback` (false when absent or occupied by another app, null before first callback) |
| `torchEnabled` | boolean | - | Android's torch LED is on (observed through `CameraManager.TorchCallback`, null while unavailable or unknown) |
| `powerSave` | boolean | - | `PowerManager.isPowerSaveMode` |
| `batteryPercent` | integer | percent, 0-100 | `level / scale` of the battery broadcast |
| `charging` | boolean | - | the battery is plugged in |
| `full` | boolean | - | the battery reports `BATTERY_STATUS_FULL` |
| `mediaVolume` | integer | percent, 0-100 | Android STREAM_MUSIC volume as a percentage of its maximum step |
| `mediaMuted` | boolean | - | Android STREAM_MUSIC mute state |
| `mediaVolumeFixed` | boolean | - | Android reports fixed-volume policy; guest controls are unavailable |

A field whose read failed is `null`, and a field missing from `observed` is never trusted. No
access-point hardware address (BSSID) or paired-device name is exported. Current-link IP addresses and
measurements are read through ConnectivityManager/WifiInfo without scans or location permission.
The optional SSID needs precise location permission plus Android Location enabled. It is read
fresh with `WifiManager.getConnectionInfo`, and omitted on concurrent Wi-Fi links rather than
attaching the primary link's name to an ambiguous connection. These current-link readings do not
scan; the desktop widget's separate on-demand scan interface is described below. No
location-coordinate API is used. Every optional field ages independently; a lost link clears its
details.
**Liveness.** A field is known only while `now - observed[field] < 10 000 ms`, where `now` is the
guest's own clock (`Date.now()`); a snapshot stamped in the future is dropped. The host
re-confirms every reading on each 8 s periodic tick, including fields changed between ticks,
so a value that has not changed stays known, and it writes the
file only when a value changes or a reading is re-confirmed. An idle desktop therefore costs one
write every 8 s instead of one every 2 s, and a host that stops publishing expires field by field
inside 10 s without the file being touched again. The guest's 3 s timer only advances `now`; the
file's own watch does the reloading.

**Requests.** A tap runs `android-control.py`, which renames a unique request into
`/tmp/omdroid-android/requests/<uuid>.request`. The host watches that directory (`FileObserver`,
no polling) and accepts only `wifi`, `wifi-name`, `bluetooth`, `display`, `rotation`, `rotation-lock`,
`rotation-auto`, `torch-on`, `torch-off`, `keyboard`, `volume`, `airplane`, `battery` and `settings`: at most one per event,
never the same action twice inside 500 ms, and any
other file in the directory is deleted unread. Requests are limited to 32 bytes, expire after 30
s, are consumed once, are cleared at session start, and are opened without following a link. The
page is started on the display the desktop is on (`DisplayLaunch`, contract section 8), so a
docked desktop raises it on the monitor rather than out of sight on the built-in screen. The
interface accepts no arbitrary intent, command, argument or URL. It also accepts
`media-volume:N` with a canonical integer N in 0..100, `media-mute` and
`media-unmute`. These operate only on STREAM_MUSIC using AudioManager. The host
reads back the actual platform step and publishes it; a refused write does not
claim success. Volume/mute/device broadcasts trigger reads, with a Settings
observer and the normal eight-second refresh as fallbacks. Both the desktop audio
panel and the mobile quick-settings sheet drive Android's media volume slider
through `omarchy-proot-audio`, with the mobile sheet falling back to the native
`volume` button when fixed-volume policy or unavailable state applies.

**Torch and soft keyboard.** `torch-on` and `torch-off` call `CameraManager.setTorchMode`
on the preferred flash camera (rear camera with flash first, else any camera with flash;
requires no camera permission on Android 12+). State is observed only through
`CameraManager.TorchCallback`; a busy camera or refusal leaves the tile on the observed
state after its two-second confirmation window. `keyboard` calls `MainActivity.showKeyboard()`
after the quick-settings sheet dismisses itself, honouring the existing hardware-keyboard
suppression rule.

**Audio output.** ProotService owns one native PulseAudio child, started through
Android's linker with the bundled AAudio sink and a native protocol listener on
127.0.0.1:4715. It stays in the foreground of that child process and is terminated
with the session; a missing payload or failed bind is logged without stopping the
desktop. Runtime, state and logs live in the app-private `files/audio` directory,
outside the guest's shared tmp. The prefix payload must include PulseAudio and its
AAudio/native-protocol modules; the bootstrap builder requests that package.

The guest exports PULSE_SERVER and installs `omarchy-proot-audio` on the shell's
PATH. The desktop panel's existing status/volume/mute calls read Android's fresh
snapshot and send media requests. PulseAudio starts at unity gain; it is a
transport, while the master slider and hardware buttons both control Android.
The panel refreshes its indicator at its existing two-second interval. A slider
drag atomically replaces one `media-volume.request`, keeping the latest position
instead of queuing obsolete volume steps. Expired or unavailable host state and
a missing PulseAudio sink report the control as unavailable.

The bundled panel has a legacy slider guard that requires a PipeWire sink even
in proot mode. The plugin index points that panel at a runtime copy with the
guard based on `prootAudioAvailable`. Its id, IPC and sibling resources are
preserved; packaged Omarchy files and user configuration are unchanged. Updated
or unrecognized panels are used directly instead of applying a guessed patch.

**Desktop network widget.** The plugin index adapts a runtime copy of the known
bundled Omarchy network panel. Its original ListView, NetworkRow, password form,
keyboard navigation, IPC, native metric rows, InfoLabel and DetailValue components
remain in use. Android supplies primitives in place of NetworkManager objects;
QObject signal connections are disabled for those primitive rows. Unrecognized
widget versions are left unchanged. Packaged Omarchy files are never edited.

Opening the panel requests a scan through `wifi-requests/*.request` (JSON, at most
2048 bytes, 30-second lifetime, regular files only). The bridge requires precise
location permission and Android Location; neither is requested on startup.
`wifi.json` contains at most 32 unique visible SSIDs, their security and signal,
and original scan times. Results older than two minutes disappear; throttled scans
keep recent results. Raw credentials never appear in snapshots or logs. Names
remain literal PlainText in the native header/list; the speed-test payload
neutralizes markup before entering its shared title component.

The native password form sends `connect` with an opaque request ID, SSID, supported
security type and password over a private stdin/file mailbox (0600, consumed once).
A non-exported activity presents Android's `ACTION_WIFI_ADD_NETWORKS` confirmation.
Saved, cancelled, invalid and failed responses are distinct from the observed
connected state. WPA2/WPA3 Personal, open and OWE networks are supported; enterprise
and legacy configurations use Android's controls. Existing saved passwords and
profiles are not exported. The native radio switch opens Android's Wi-Fi sheet;
it always displays the observed radio state, never an optimistic toggle.

The native ping/loss and traffic rows use Android's ping and UID traffic counters.
An `observe` request grants a 15-second sampling lease, renewed every 10 seconds
only while the panel is open. Samples run at 1.5 seconds and stop when the lease
expires; scan requests are separately limited to one per 30 seconds. Traffic
counts cover Omdroid's UID (including its guest apps), rather than other Android
apps. The original speed-test panel and traffic workers remain unchanged; a
checked helper adapter replaces inaccessible Linux interface counters with these
Android measurements and computes rates from their actual timestamps.

Assigned IP and DNS addresses use the native detail components, one address per
row, IPv4 before IPv6 and numeric sorting within each family. Optional fields
expire independently. DNS and band settings without an Android action remain
hidden; no Linux NetworkManager writes are attempted under proot.
**Desktop Bluetooth widget.** Under proot the plugin index adapts a runtime copy
of the bundled Omarchy Bluetooth panel. Its header, DeviceRow, connected/paired/
available sections, scroll list, keyboard cursor and IPC remain native. Android
supplies device observations and actions; unknown widget versions stay unchanged.

The optional `BLUETOOTH_CONNECT` and `BLUETOOTH_SCAN` runtime permissions are
requested from the panel, never on startup. Scans assert `neverForLocation` and
do not require Location access.
`bluetooth.json` is a bounded schema-1 snapshot: radio/permission state, scan state,
up to 64 devices, and the last pairing result. Device names are bounded plain text.
Session-local opaque IDs identify devices; no hardware addresses or pairing keys
are exported. A paired device is not reported connected until Android observes a
connection. Public profile queries cover audio, while a best-effort platform HID
profile query (ID 4, through the public BluetoothProfile interface) covers keyboard
and mouse connections where the OEM exposes it. Unsupported queries are ignored;
ACL events also update live connections. No hidden connect/disconnect API is used.

Requests in `bluetooth-requests/*.request` are regular files limited to 512 bytes
and 30 seconds of age, atomically written with mode 0600 and consumed once. The
allowed actions are observe, stop, scan, access, power, pair and manage. Pairing
accepts only an ID from the current recent discovery list. Each open panel renews
its own 15-second observation lease every 10 seconds; closing one monitor's panel
does not stop another monitor's lease. Saved devices and profile connections are
also reconfirmed on the shared eight-second state tick, without discovery, so the
bar stays current while the panel is closed and after a session restart. Classic
and connectable BLE discovery run for at most 12 seconds per request, at most once
per 30 seconds, and stop when no
panel needs them. Only discovery started by Omdroid is cancelled. Unpaired results
expire after two minutes; all displayed readings expire after 15 seconds without
a snapshot. Repeated discovery callbacks coalesce before publishing.

Selecting an available device starts `BluetoothDevice.createBond`; Android owns
PIN/passkey confirmation. Successful bonding is labelled paired, independently
of connection state. On supported tablet Android versions, connect/disconnect and
forget operations for arbitrary profiles remain Android-managed: paired rows and
their gear action open Android's Bluetooth settings. The power control requests
Android's enable confirmation when off, or opens settings when on. The scan button
and R key explicitly repeat discovery; B opens the power/access control. Unsupported
battery data is omitted, and audio routing remains Android-owned.
**Omdroid rotation lock.** The rotation tile sends `rotation-lock` to freeze rotation, or
`rotation-auto` to follow Android's rotation policy again. It keeps the sheet open, ignores
additional taps while a request is pending, and waits for the published state to acknowledge the
change. After two seconds without that acknowledgement it drops the in-flight indication and
allows another tap; unknown or expired state stays unavailable. The requests are explicit
directions: repeating a lock does not unlock or recapture another orientation.

The host writes Android's own auto-rotate switch: `Settings.System.ACCELEROMETER_ROTATION` (and
`USER_ROTATION`, pinned to the quarter turn on screen, before it freezes) for `rotation-lock`, and
the same switch back to `1` for `rotation-auto`. Every write is read back, and only a matching
read-back is a success; a refused write (`SecurityException`, no `WRITE_SETTINGS`) or one Android
ignores leaves the switch where it was, logs `rotation lock refused: wanted=… read=… canWrite=…`
with the exception, and the snapshot keeps the confirmed value, so the tile shows what happened
rather than the intent. After the switch is confirmed the host also sets the activity orientation
and saves Termux:X11's `forceOrientation` preference, which its activity reapplies on focus and
after restart. Preference and settings changes and activity resume/destruction refresh the
snapshot; the eight-second refresh and ten-second expiry rule still apply. The preference listener
follows the active display's preference store and is removed when the bridge stops.
Android/OEM multi-window and external-display policies can override an activity's requested
orientation; the snapshot describes the switch and the saved app preference.
The older `rotation` request remains available for native Android rotation-settings navigation,
but the tile uses the two app-specific requests.

**Permissions.** `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` and `WRITE_SETTINGS` are added.
`WRITE_SETTINGS` is app-op protected: the app only writes `ACCELEROMETER_ROTATION` and
`USER_ROTATION`, and the write needs the app-op granted, which `docs/omarchy/tools/install.sh`
does over adb (`appops set com.phoshdroid.app WRITE_SETTINGS allow`) or the owner does by hand in
Settings, Apps, Omdroid, Special access, Modify system settings. Without it every other field is
unaffected and the rotation tile stays on the confirmed state. The base state/control bridge needs
no secure-settings grant, location permission, nearby-device permission, root or accessibility
service. The optional desktop Bluetooth widget requests Nearby devices access only from its panel.
An Android/OEM restriction on a read leaves that field unknown; a missing settings activity reports
an error. Stopping the session unregisters the listeners and removes the snapshot.

## 14. Guest time zone (host -> guest)

Before starting the broker or desktop, `ProotService` synchronizes the guest's
`/etc/localtime` with Android's named time zone through `GuestTimezone`. The relative
symlink points to `../usr/share/zoneinfo/<zoneId>` inside the guest's installed tzdata,
so the clock, calendar and applications share local time and daylight-saving rules.
The host replaces the link atomically without writing through an existing link.
An already-correct link is left unchanged; missing or invalid zone data preserves
the previous configuration. An I/O failure is logged and does not prevent startup.

A host time-zone change takes effect when the next guest session starts. The guest
uses its own installed tzdata rules; this does not update that database, change the
system clock, or start a time daemon. No additional Android permission is needed.

### Image-delta updates and root selection

Same-base image deltas from main run through `GuestRuntimeAccess` with the root
mutation gate held and guest processes stopped. Pending deltas block external
writers and new sessions; an interrupted overlay can retry using its backup and
unstamped version. A different or unrecognized base returns `RequiresMigration`
and leaves the installed tree and marker untouched. Full first extraction remains
exclusive to a missing marker; an APK version change never replaces an installed
image in place. Package migration applies any compatible deltas to its private
clone before desktop readiness. No shipped deltas means no base-asset read or
stamp rewrite on this path. See [the image update contract](image-updates-formats.md).

UI pin settings use the selected, confirmed root and the same writer gate. Main's
keyboard-plus-built-in-panel-size policy is retained independently of display
selection. The desktop packager and session start share the bwrap adapter installer,
so glycin sees the same shim after a fresh extraction or an APK overlay update.
The signed official cohort supplies uv; no second unregistered download shadows it.

The managed `uwsm-app` shim consumes UWSM unit properties such as
`-p OOMPolicy=continue` and `-pOOMPolicy=continue` before launching the child
directly under PRoot. All property forms require `Name=value`, with an uppercase
ASCII initial and alphanumeric name; values may be empty, contain spaces or
additional equals signs. Malformed forms such as `-pOOM` and `-property=X`
fail before any child starts. It
preserves child arguments and exit status, rejects malformed/unsupported launcher
options, and delegates unchanged outside PRoot. The packager and session startup
install the same APK-synced helper. Adoption replaces only the exact known base
image shim or our existing link; custom launchers are preserved. Before adoption,
the original shim is saved as `/usr/local/bin/uwsm-app.real` without overwriting
an unrelated backup. Set `OMDROID_COMPLETE_UWSM=0` (or `OMDROID_COMPLETE=0`) in
`~/.config/omdroid/session.env` to restore it; the installer runs after that file
is read and keeps the opt-out across sessions. For earlier installs without a
backup, opt-out removes only our link, exposing `/usr/bin/uwsm-app` instead.
Curated-package opt-out restores the Omarchy-bin launcher, falling back to the
image launcher in `/usr/bin` when present. The bwrap installer falls back to
installing if its checksum utility is absent or fails, retaining the real binary.
The UWSM shim also supports the floating presentation terminals used by
Install > AI, which otherwise fail before showing a window. This change does
not grant Codex execution consent.

Curated package installation under PRoot delegates to Omarchy's normal package
installer and the existing guest `sudo` broker, including when the agent panel
supplies `/dev/null` on stdin. Native sessions retain the polkit route. The
managed link preserves custom launchers and is removed/restored when completeness
setup is disabled. Package checks, signature verification and installer failures
remain enforced; installing an agent does not enable its execution consent.

## 15. Text-input focus (guest -> host)

The host cannot see whether anything inside the guest wants text input, so the guest publishes
exactly that in one small file. It is the only text-input signal in the contract, and the host's
keyboard controller is its only reader (`docs/omarchy/ime-text-focus.md` has the details).

- **File.** Guest `/run/user/1000/omdroid-text-focus` = host
  `<prefix>/tmp/omarchy-runtime/omdroid-text-focus`, through the `XDG_RUNTIME_DIR` bind mount
  (`ProotCommandBuilder.runtimeDir`). The host wipes that directory before every session
  (section 5), so the file never survives one.
- **Writer.** `/etc/phoshdroid/bin/omdroid-text-focus`, started by `start.sh` through
  `omdroid-text-focus-run.sh`, binds `zwp_input_method_manager_v2` on the session compositor and
  writes one line per focus change: `1 <content_hint> <content_purpose>\n` while a text field has
  focus, `0\n` when nothing does. Both numbers are decimal `zwp_text_input_v3` values (content-hint
  bitfield and content-purpose enum). Writes are atomic (temporary file plus `rename`) and
  idempotent (an identical record is not rewritten), and the sensor writes `0` when it starts and
  when it exits.
- **Which compositor.** The sensor does not trust `WAYLAND_DISPLAY`: in this session it names no
  socket (cage owns `wayland-0`, Hyprland `wayland-1`). It probes every `wayland-*` socket in
  `XDG_RUNTIME_DIR` and keeps the one that offers `zwp_input_method_manager_v2`, up to 60 s while the
  session is still starting; `--display` overrides. The supervisor holds no display name.
- **Passive by construction.** The sensor never calls `grab_keyboard` and never sends
  `commit_string`, `set_preedit_string` or `delete_surrounding_text`; the only request it sends is
  an empty `commit` after `done`, which applies no text. Keys keep reaching the focused client, so
  the contract adds a signal without changing input behaviour.
- **Host rules.** A missing or unreadable file means `0`. Only whole lines are read; a line that
  does not parse leaves the previous state. Because unchanged records are not rewritten, a
  `FileObserver` or a poll sees one event per real change.
- **Second file, same shape and the OS-wide producer.** Guest
  `/run/user/1000/omdroid-text-focus-a11y` = host `<prefix>/tmp/omarchy-runtime/omdroid-text-focus-a11y`
  is written by `/etc/phoshdroid/bin/omdroid-text-focus-a11y` (started by `start.sh` inside the
  session bus through `omdroid-text-focus-a11y-run.sh`), which subscribes to AT-SPI
  `object:state-changed:focused`. It sees every application whose toolkit publishes accessibility
  events — GTK3/GTK4, Qt, Chromium, Electron — whatever the display backend, so XWayland
  applications are covered where `zwp_text_input_v3` never reaches. The record uses the same
  `1 <content_hint> <content_purpose>` / `0` shape, the same atomic and idempotent rules, and its
  hint/purpose come from the accessible role (`1 0 0` entry/text/document text, `1 0 13` terminal,
  `1 192 8` password text).
- **Host rule for two files.** Text focus is active when either file says so, and the keyboard rule
  acts on the combined answer: one producer losing focus while the other holds a field does not hide
  the keyboard, and the last one losing it does. The reported record prefers the accessibility file
  when both are active.
- **Failure.** The sensor stops and leaves `0` when the compositor does not offer the protocol, when
  another input method already holds the seat (one IME per seat, so a guest with `fcitx5` disables
  the sensor), or when the session ends. A lost display connection is retried in place, and the
  supervisor restarts the sensor if it dies, so a stale `1` lasts no longer than one restart delay.
- **Not in the contract.** No text, preedit, cursor geometry, window identity or keyboard contents:
  only whether text input has focus and the client's own content hints.

Clients that do not speak `zwp_text_input_v3` (terminals such as foot, and every XWayland
application) are invisible to the sensor; GTK3/GTK4 entries, Qt 6 Wayland widgets and Chromium
text fields are. The accessibility file covers the XWayland side of that gap; a client with no
accessibility tree at all (foot is one) stays invisible to both.


### Composed input (host -> guest)

`ImeBridge` is active only for a desktop session. The `LorieView` input connection
accepts Android preedit/commit calls and sends ordered replacement edits to the
inner desktop. Physical keyboard input retains the native scancode path. Preedit
is displayed by minimal replacement, with Unicode code-point deletion rather than
UTF-16-unit deletion; committing unchanged preedit does not type it twice.

- The host publishes a random abstract Unix socket name in
  `omdroid-ime-endpoint` under the session runtime directory. It accepts only its
  own Android UID through kernel peer credentials. `start.sh` starts the guest
  receiver as a Hyprland child, so its display variables name the inner servers.
- The receiver sends the `OIM1` handshake. Each request is a big-endian four-byte
  length followed by bounded UTF-8 JSON (version 1, edit/control-key operation,
  opaque focus generation). A one-byte reply acknowledges acceptance. The host
  serializes requests, limits the queue, discards stale focus generations, and
  never replays edits after a transport failure. Ending the session closes the
  connection and removes its endpoint and focus marker. An idle peer disconnect
  is detected without waiting for a keystroke; a guest supervisor restarts a
  failed receiver while the session endpoint exists. A disconnect also clears
  Android composition so the next candidate cannot replace an unacknowledged edit.
- Only the opaque focus generation is written to `omdroid-ime-focus`. Input and
  preedit text stay in process memory and socket/pipe buffers; neither is logged,
  stored on disk, passed in command arguments, or put on the clipboard. The guest
  never reads field contents. X11 delivery additionally checks the focused
  window's owning process against the compositor's active client.
- Native Wayland input uses the owned `omdroid-ime-type` helper. It submits a
  bounded virtual-keyboard map with literal text on printable physical keycodes.
  XWayland input uses its own XTEST keyboard and temporary Unicode mappings,
  updating all keys in a batch with one map notification and restoring the
  borrowed mappings after each edit. Both routes preserve ordered
  replacement/deletion. The passive focus sensor remains passive.
- A password/PIN focus report selects a password Android editor; normal fields
  allow composition and predictions. All bridged fields disable personalized
  learning. Changing password purpose restarts the Android input connection.
  Physical key presses clear the preceding software composition so a candidate
  cannot replace text at a caret or field changed through the native key path.
- Native helper build instructions are in `rootfs/text-input/README.md`. Host
  protocol and composition tests do not replace Android IME/device validation.

## 16. Versioned desktop payload

Before syncing guest-overlay or starting any guest process, the launcher reads
`desktop.properties`, verifies `desktop.bin`, and uses `DesktopUpdate` to install
the pinned `/usr/share/omarchy` tree. The payload SHA is its identity, recorded in
`.omdroid-desktop-id`; unchanged payloads are skipped. Home directories, Android
preferences and the guest package database are not part of the replacement.

A sibling staging directory, previous directory and transaction marker protect
the directory swap. Until `omarchy-ready` confirms the desktop has drawn, a cold
start records the attempted payload SHA in `.omdroid-desktop-rejected`, restores
the previous tree and boots it. That rejected SHA is skipped on later starts;
a different payload remains eligible. The normal
25-second compositor-only fallback cannot confirm an update. The launcher keeps
waiting up to the existing 120-second cap, then reports a failed launch.

The 4.6 registry reads a length-framed plugin index. Android adapters are built
into their first-party source directories, since runtime copies outside the
Omarchy tree no longer qualify as trusted first-party plugins. See
[pinned-desktop-updates.md](pinned-desktop-updates.md) for build and recovery details.

## Mainline runtime link storage

The host creates `<rootfs>/.l2s` before starting either PRoot session and passes
its canonical host-root path as `PROOT_L2S_DIR` to both the uid-1000 desktop and the
fake-root broker. This directory contains durable file data for emulated hard
links. It must survive session cleanup, application updates and user-state
migration. A symlink or regular file at this path is rejected without removing
it. Guest package operations otherwise left hidden backing files in application
directories, making recursive removal fail. The behavior reproduces on both the
reference and current Termux PRoot; setting the upstream storage convention fixes
the cleanup matrix.

PRoot canonicalizes its root binding but stores the link-directory environment
value literally. On Android, mixing `/data/user/0` with `/data/data` makes newly
created emulated hard links unreadable inside the guest, including GPG keyring
locks. Migration uses the same canonical prefix for new and copied backing
chains. Canonicalization does not bypass the rejection of a symlink at `.l2s`.

The embedded X server starts through `CmdEntryPoint.startEmbedded(context, args)`.
It uses the host application context for connection broadcasts and loads Xlorie
through the APK class loader. The standalone command-line entry point remains
separate; its synthetic context and hidden-API broadcast fallback are not the
embedded application's initialization contract.

## Managed Android host runtime

`rootfs/bootstrap.lock.json` pins the Termux prefix packages by version, URL and
SHA-256. `package-bootstrap.py` builds `bootstrap.bin` and
`host-prefix.properties` deterministically. `package-host-runtime.py` separately
packages the locked Bash/PRoot ELF closure into Android's native executable
directory. PRoot and its loader are rebuilt using the pinned source, NDK and
compatibility patches in `rootfs/proot-runtime/`; `host-runtime.json` records
that source override, dependency inputs and final ELF hashes. The native pair
is selected explicitly by the launcher and `PROOT_LOADER`. Building the host
runtime now requires `ANDROID_NDK_HOME` (or `--ndk` for the native packager).
The prefix does not claim to be a dpkg-managed Termux installation.

The launcher prepares `files/host-runtime/<archive-sha256>` before starting the
service. It verifies the compressed payload before extraction and again as it is
unpacked (the payload is read from the APK twice and never copied), publishes the
completed directory by rename, and reuses it on subsequent launches. Interrupted
staging is discarded without following symlinks. The audio server uses this
versioned runtime; its state stays under `files/audio`. Older runtimes are retained
for recovery. The existing `files/usr` prefix, including every nested guest root,
is never overwritten by this host-runtime update.

This does not implement migration of an existing guest's pacman packages or
custom graphics. Those require the separate full guest update transaction.

### Session portals

Before creating the curated session bus, `start.sh` exposes the installed
official Desktop, GTK backend and PermissionStore activation entries through
`omdroid-session-portals.py`. Existing user service files and links are preserved;
the helper creates only absent entries and starts no daemons. Before starting
either Quickshell client, `omarchy-launch-shell` publishes its compositor
Wayland/display/session variables to D-Bus without a systemd call. This also
covers inherited user configs that replace the default autostart module and lets
GTK discover and activate the current settings portal when it is needed.

The paired PRoot fixes are required for portal caller-root identification.
Settings and GTK window controls have passed isolated Android checks; this
does not establish document-FUSE, screencast or other portal interface support.
Those interfaces retain their separate Android feature gates.


### Guest dependency cohort

Before DesktopUpdate or GuestOverlay can modify an extracted guest, the launcher
checks `guest-runtime.properties` against the registered aarch64
`omdroid-graphics-runtime` package and its build-manifest checksum. The separate package target marker also detects required Qt/media/provider updates. An incompatible guest requires staged migration before desktop or native overlay replacement; the original remains untouched.

The image builder installs the frozen official packages through pacman, then
installs the signed custom graphics package. Pacman owns the custom binaries and
enforces their SONAME dependencies. Fifteen dependencies lacking upstream
SONAME provides currently use the tested package versions; they must be
revalidated with a newer graphics package when those versions change. The root
broker allows normal full upgrades once this package is registered; its legacy
protection remains for older unregistered images. The yay shim delegates to the
official ARM package rather than bootstrapping an AUR binary or partially
refreshing package databases.

The development branch also builds `guest-update.bin` and
`guest-update.properties`: checksum-pinned repository snapshots, public keyrings,
the signed Android graphics package, and the migration code share one cohort
identity. `GuestUpdateBundle` verifies the archive before bounded extraction.
`GuestPackageTransaction` accepts a distinct sibling clone, uses private runtime
directories and durable PRoot link storage, and requires a matching successful
receipt. It never publishes an active root. The transaction retains user package
pins/custom repositories and Nautilus-dependent apps, and validates the complete
package and graphics cohort. A payload-free metapackage is a valid package DB
entry. Storage sizing and cloning omit runtime mount contents. Cloned directories,
including empty runtime directories, retain their full Unix mode (sticky, setgid
and setuid bits as well as rwx permissions). Timestamps are restored before the
mode, after copying persistent children. Mode-000
`/sdcard` and `~/Phone` directories created by PRoot are copied as empty
placeholders with their original permissions, without opening them or changing
the source guest. Readable directories and symlinks at those paths retain their
ordinary copy behavior; unreadable persistent directories still reject the
upgrade rather than silently losing files.
An already-current graphics package is reinstalled on the clone through the
same signature-required configuration before strict integrity validation,
restoring file metadata changed by extraction/overlay sync. Changed graphics
versions remain part of the full dependency solve; integrity checks are not
relaxed for file permissions, timestamps, links or contents.

The full old-image transaction and normal-launch migration pass on the
tablet, including the actual Android restart boundary and confirmed migrated
boot. The RC3 Android lifecycle test also passes cancellation during copying
and package installation, explicit retry, existing-document-URI writes into the
confirmed new root, and reset of that migrated guest with retained old versions.

Fresh images and unpublished upgrade clones share `browser_defaults.py`.
It updates only the exact shipped Chromium flags (with its optional managed IME
block), preserving custom flags, explicit Chromium session overrides and linked
configuration. For that validated preset it applies mainline system-titlebar
defaults only where no explicit frame preference exists. Other browser families
are preserved. The upgrade receipt records the configuration decision.

`GuestRuntimeAccess` is the shared selector for launcher, ProotService, dock and
Android document access. Initial recovery rejects a copying/unconfirmed root.
Legacy raw document descriptors require an Android restart after the current APK
first observes a mismatched target; the proof is bound to this APK installation.
A process restart or elapsed time is insufficient. New document writers remain
blocked until the migrated desktop emits an actual ready marker and the root is
confirmed. The former root and failed candidates remain available for recovery.
A failed cohort requires the explicit Start again action, not lifecycle resume.

Package migration runs behind a `dataSync` foreground service started from a
visible launcher. Cancel/timeout interrupts copy/upgrade and leaves the old root
selected. Package cancellation sends PRoot `SIGQUIT`, whose handler immediately
sends `SIGKILL` to all tracees, including detached signing helpers, then drains
their exit events. The caller waits up to five seconds for the tracer to exit.
Android ART can leave that signal blocked in the spawned
process. While waiting, cancellation therefore also reads `/proc/*/status` and
kills only workers whose `TracerPid` identifies this PRoot. It rescans while exit
events drain and force-stops the tracer only after that scan is empty. This
includes GPG helpers reparented to init; a descendant-only walk misses them.
Repeated cancellation cannot interrupt cleanup. Killing only the tracer was
reproduced on Android leaving an orphaned `gpg-agent`. If cleanup times out, the mutation gate stays closed until the app
restarts, preventing reset or retry against a still-running package worker.
A ready-marker failure stops actual tracked guest/broker processes
before recovery. Factory reset, after its existing confirmation, stops and waits
for these processes, then removes only this distribution's base/runtime roots,
without following symlinks. An interrupted reset resumes before root selection.
Package directories can have no owner permissions. Reset repairs owner access
on an inaccessible directory and retries only when its permission bits changed;
other access failures still stop deletion and retain the reset request.
Settings and launcher views share a singleTask activity. Settings uses an empty
view host so the transparent preference fragment cannot expose loading artwork
or progress controls beneath it. Returning from Settings
(including after reset) removes its fragment and binds launcher views before any
launch decision. Settings intents work on both cold and existing activities;
onResume does not forward over a displayed settings screen.
The launcher waits until resumed before starting a desktop after a long update.

The launcher and update notification show the current stage and one monotonic
elapsed timer for the whole migration. Host stages cover preparation, storage
checks, copying and desktop payload installation. The guest atomically replaces
`/var/lib/omdroid/updates/<cohort>/progress.properties` with `format=1` and a fixed
stage name (`checking_packages`, `downloading`, `installing`, `verifying`, or
`settings`). The host polls this small record while waiting interruptibly for
the transaction. Missing, malformed or unknown records leave the current stage
unchanged. Progress is informational: only the validation receipt and subsequent
desktop readiness can publish and confirm the new root. No percentage or ETA is
inferred from package counts. The launcher refreshes each second; notification
refreshes follow stage changes or five elapsed seconds without repeated alerts.

The foreground-service type and timeout handling follow Android's
[data-sync service contract](https://developer.android.com/develop/background-work/services/fgs/service-types#data-sync)
and [timeout requirements](https://developer.android.com/develop/background-work/services/fgs/timeout).

### Current Android dependency cohort

The host compiles against Android SDK 37.2 while retaining target SDK 35 for
this dependency trial. `finalizeDsl` aligns embedded modules after their own
upstream build scripts run. Android runtime policy changes from a target-SDK
bump require a separate device trial. The version catalog owns app libraries
and constraints for the embedded Termux runtime graph; its Android-before-8
Commons IO restriction does not apply to this API-31-minimum application.
Markwon 4.6.2, Preference 1.2.1 and JUnit 4.13.2 remain current in their upstream
release lines. The empty `listenablefuture` artifact prevents duplicate classes
and is intentionally retained with the current Android Guava variant.

### Agent integration after the package upgrade

Both image variants prepare the same signed package cohort. The standalone
Agent image then removes desktop programs while retaining the graphics cohort
manifest, target identity and only that package's descriptor for host
compatibility checks. Its archive verifier accepts both supported tar member
layouts. The desktop and Agent APKs retain their separate image assets and
upstream release versions.

Model downloads, deletion and staging cleanup use the selected, confirmed root.
Before the first model download on a fresh install, the foreground download
worker extracts and validates the flavor's guest image. Both launchers use the
same initialization gate, so extraction excludes another extraction, model
writer, migration or reset. Interrupted first extractions can retry; an already
extracted incompatible or unconfirmed root still requires explicit migration.
An active model-file operation prevents migration or reset; an update or reset
rejects new model writers. A failed operation releases its access gate. Session
switching keeps upstream's generation checks, with live child tracking and a
bounded stop before copying or deleting roots. Existing standalone Agent roots
still fail closed when incompatible; this change does not add a standalone
migration UI. Full image and device validation remain required for release.

### First-image stamps and staged updates

A successful first extraction writes `.extraction_complete` with the running
version code, flavor asset name and SHA-256 of the full compressed image. The
fresh-install entry refuses any existing completion marker before opening an
asset; an old bare marker is still an installed root. `GuestRuntimeAccess`
checks the selected signed cohort before permitting writes. A changed APK or
image therefore cannot re-extract over a user's package database: incompatible
guests use the signed staged-copy transaction, and compatible guests retain
managed desktop/overlay updates. The legacy prefix is also preserved; host
runtime images are extracted only into new versioned staging directories.
Interrupted first extraction has no marker and remains retryable under the
same mutation gate used by model downloads and reset.
## 17. Agent engine backend (host -> guest)

`~/.config/omdroid/ai-engine` selects the agent session's engine (`docs/omarchy/llamacpp-backend.md`).

- `TensorFoldActivity` writes it atomically under `GuestRuntimeAccess.withWritableRoot` in the selected,
  confirmed guest before `ProotService.startHeadless` for a `backend: "llamacpp"` catalogue
  entry, and deletes it for a TensorFold entry. A missing file means `vulkan_tf serve` on 8080, exactly as before the
  file existed.
- `ai/omdroid-ai.sh` reads it line by line and never sources it:
  - `backend=llamacpp`;
  - `port=<n>`, the explicit TCP fallback port (`OMDROID_AI_ENGINE_TRANSPORT=tcp`);
  - `env=GGML_MOE_<KEY>=<value>` (only `GGML_MOE_*` keys are exported);
  - `arg=<one llama-server argument>`, in order.
- The guest refuses to start when:
  - the page size is not 4096;
  - the arguments lack `-lm mmap -nr`;
  - the `-m` file is missing;
  - (`unix` transport, the default) `--host` is not an absolute socket path, or a `--port` argument is present.
- Transport: `--host <path>` is the engine socket and the proxy is started with `--engine unix:<path>`;
  `port=<n>` is only the explicit desktop fallback (`OMDROID_AI_ENGINE_TRANSPORT=tcp`, which rewrites the launch to
  `--host 127.0.0.1 --port <n>`). The proxy also listens on `$XDG_RUNTIME_DIR/omdroid-proxy.sock` (default
  `/run/user/1000/omdroid-proxy.sock`) because loopback TCP to a guest listener hangs on the phone
  ([llamacpp-unix-socket.md](llamacpp-unix-socket.md)).
- Readiness for this backend is the proxy's `GET http://127.0.0.1:8081/api/status == 200` (bounded at 300 s); the app
  cannot poll a unix socket with `HttpURLConnection`, so the proxy is the engine signal. It answers 200 when the
  engine's `/v1/models` does **and** the prefix warm-up has finished, 503 while the model loads, and 200 with
  `engine_state: cold` after the idle release described in `docs/omarchy/llamacpp-backend.md` ("Warm engine") — the
  chat is usable then, and the next message relaunches the engine. The proxy on 8081 is probed as before.
- The format is pinned by `docs/omarchy/tools/fixtures/ai-engine.golden`, rendered by `LlamaServerLaunchTest` and
  consumed by `test_llamacpp_backend.py`.
- The guest adds one argument the host does not write: `--slot-save-path ~/.cache/omdroid/engine-kv/`, where the
  proxy keeps the KV state of the agent system prefix and of the idle conversation between starts
  (`docs/omarchy/llamacpp-backend.md`, "Prefix state on disk" and "Conversation state on disk"). A launch file that
  names its own `--slot-save-path` is used as written. The directory is guest data the host never reads; removing it
  costs one prefill on the next start and nothing else. `OMDROID_AI_CONVERSATION_IDLE_S` (whole seconds, `0` for never)
  overrides how long the engine must be quiet before the conversation is written.
- The Agent APK carries a baked prefix state (its asset `guest-prefix-seed/`, installed as
  `~/.cache/omdroid/engine-kv-seed/<catalogue path>/` once per seed version) so the FIRST engine start of an
  install loads the system prompt instead of prefilling it. The guest links it into the state directory only when
  the key it computes matches the seed manifest; any mismatch, and every other APK, prefills as before
  (`docs/omarchy/llamacpp-backend.md`, "The baked prefix seed").

## 18. Guest-script overlay source (host -> guest)

`/etc/phoshdroid/**` is written by the host at every cold start (`GuestOverlay.sync`, section 16) from one of two
sources, whichever resolves: the APK's assets, or a **signed overlay bundle** the app downloaded and verified
earlier ([overlay-ota.md](overlay-ota.md)). Overlays are ordered by a **generation** number alone (never by
`versionCode`, which differs between the two APK flavours); the bundle is used only while its generation is above
the generation the APK carries, so the guest can rely on:

- the tree is complete and has the same layout either way; the guest cannot tell which source wrote it except
  from the host's `overlay-source=` log field, and must not try to;
- a bundle writes **only** under `etc/phoshdroid/` (the APK's overlay may name any path under the guest root);
- guest scripts can therefore be **newer than the APK that is running them**, never older than its baseline, and
  never older than a generation the device has already had (the host refuses a lower one and remembers the highest
  across bundle removal, app updates and guest re-extraction; the memory is kept per signing key and forgets a key
  the running APK no longer trusts, so rotating a leaked key frees the channel). A script that needs a host behaviour introduced after
  the baseline must have `--min-app` set in its bundle (a floor on the installed app's `versionCode`), and must still
  run when an install has not taken the update (the APK baseline is what a fresh install and every failed update use);
- nothing is deleted: a file dropped from the overlay stays in the guest, as before;
- the host never rewrites the tree while a session runs: a downloaded bundle is applied at the next cold start.

## 19. Low-memory and non-Adreno desktop tuning (host <-> guest)

Desktop sessions adapt automatically to 4–6 GB RAM devices (`DeviceMemory`: `lowMemory` at
`<= 6.5 GB` total RAM or `ActivityManager.isLowRamDevice`, `tightMemory` at `<= 4.5 GB`) and
non-Adreno software-GPU sessions (`OMDROID_GPU=software`), while 8 GB+ Adreno devices keep their
prior defaults:

- **Refresh rate (`RefreshRate`)**: `refresh_mhz` defaults to `auto`, matching the target display's
  reported refresh rate (snapped to 30 / 60 / 90 / 120 Hz) and capping `auto` at `60000` mHz in
  `software` mode or on `lowMemory` devices. Explicit user choices (`30000`..`120000`) always win.
  When `session-child.sh` falls back from KGSL to software, it also caps `AQ_WAYLAND_REFRESH_MHZ`
  above `60000` down to `60000`.
- **Display resolution (`SoftwareResolution`, `display_resolution`)**: `auto` enables Xlorie
  half-resolution (`displayResolutionMode=scaled`, `displayScale=200`, guest scale 1) for undocked
  scale-2 sessions on `software` GPU or `tightMemory` (`<= 4 GB`) devices; `half` opts any undocked
  scale-2 device (including 6 GB budget Snapdragon) into Performance half-resolution; `native`
  keeps full resolution. Docked displays and scale-1 sessions remain native.
- **Guest environment (`OMDROID_LOW_MEM=1`, `OMDROID_TEXT_FOCUS=0`)**:
  - When `OMDROID_LOW_MEM=1`, `start.sh` tightens `MESA_SHADER_CACHE_MAX_SIZE=32M` and defaults
    `OMDROID_WATCH_HEARTBEAT=4.0` before sourcing `~/.config/omdroid/session.env` (which can override
    either).
  - When `keyboard_follows_focus` is off in Settings, the host passes `OMDROID_TEXT_FOCUS=0` and
    drops `QT_LINUX_ACCESSIBILITY_ALWAYS_ON` / `ACCESSIBILITY_ENABLED`; `start.sh` skips
    `at-spi-bus-launcher` and the three text-focus sensors.
- **Browser flags (`omdroid-chromium-flags.py`, `omdroid-brave-flags.py`)**: in `software` mode
  (`OMDROID_GPU=software`, override `OMDROID_BROWSER_SOFTWARE_GPU=0`), `setup.sh` passes
  `--software-gpu`, which parks `--use-gl=angle` / `--use-angle=vulkan` reversibly and adds
  `--disable-gpu` and `--disable-gpu-compositing`. In `OMDROID_LOW_MEM=1` (override
  `OMDROID_BROWSER_LOW_MEM=0`), `setup.sh` passes `--low-mem` (`--renderer-process-limit=2`,
  bounded disk/media caches, and a 512 MB V8 heap cap).
- **On-demand and reclaimable root broker (`RootBrokerPolicy`)**:
  - `ProotService` watches `<prefix>/tmp/omdroid-root/` and writes `<prefix>/tmp/omdroid-root/watcher`
    while a desktop session is active. On `lowMemory` desktop sessions, the broker is not started at
    boot; on the first `sudo`/`fakeroot` call, `omdroid_root.py` detects `watcher`, writes `wake`,
    and waits for `sock`. Without `watcher`, `omdroid_root.py` fails fast as before.
  - On `lowMemory` desktop sessions the broker also receives `OMDROID_ROOTD_IDLE_TIMEOUT=300` (exit
    cleanly after 5 minutes idle), and on `onTrimMemory(>= TRIM_MEMORY_RUNNING_LOW)` or `onLowMemory`
    the host writes `reclaim`. `omdroid-rootd.py` checks `reclaim` and idle timeout only when zero
    requests are active, so an in-flight `pacman` or `makepkg` command is never interrupted.
