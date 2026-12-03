# The Android keyboard and desktop text focus

The Android keyboard opens when a desktop application focuses a text field and closes when that
field loses focus. Nothing is tapped to make it happen, and it works the same on any Android device
because the whole chain is host-side: a guest sensor reports text focus, a watcher reads it, a pure
rule decides, and the X view asks Android for its own soft keyboard.

The chain in one line:

```
guest: omdroid-text-focus       (zwp_input_method_manager_v2 client)
       omdroid-text-focus-a11y  (AT-SPI object:state-changed:focused subscriber)
   -> $XDG_RUNTIME_DIR/omdroid-text-focus        ("1 <hint> <purpose>" or "0")
   -> $XDG_RUNTIME_DIR/omdroid-text-focus-a11y   (same shape, separate file)
host:  TextFocusWatcher -> TextFocusState (either file active) -> ImeFocusRule
   -> MainActivity.showKeyboard() -> the Android window resizes, the X root shrinks,
      the desktop dodges the keyboard
```

The Wayland sensor covers the clients that speak the text-input protocol; the accessibility watcher
covers the rest of the desktop, XWayland included. Either source holding a text field is enough.

## What changed in this round

The previous round measured "no installed application opts in" and concluded the automatic route
could not work; the keyboard was then summoned with a four-finger tap. **Both of those are gone.**
The measurement was taken while the sensor had died with its proot (its own restart loop did not
exist yet), so it was reading a state file nothing was writing. Re-measured on the tablet:

- Chromium 151 (Arch ARM build) binds `zwp_text_input_manager_v3` and creates `zwp_text_input_v3`
  objects.
- Launched with `--ozone-platform=wayland --enable-wayland-ime`, opening its window drove the
  sensor's record `0 -> 1 4 0` (hint 4 = auto-capitalisation, purpose normal), and clicking the
  page drove it back to `0`.
- The compositor's relay works, the sensor works, and the browser opts in **once the flag is set**
  — and we control how the browser is launched.

So the gesture is removed (the recogniser, its tests and its preference), the sensor ships, the
browser is given the flag, and `keyboard_follows_focus` defaults to **on**.

The text-input source then met its own limit: it only fires for clients that choose to speak
`zwp_text_input_v3`, and the requirement is OS-wide. This round adds the second source, the AT-SPI
watcher below, which covers every application whose toolkit publishes accessibility events,
XWayland included. Nothing about the sensor changes; the host reads both files and either one
holding a text field is enough.

## The sensor (guest side)

`omdroid-text-focus` — a passive Wayland client that binds `zwp_input_method_manager_v2`, takes the
default `wl_seat`, and writes one line to `$XDG_RUNTIME_DIR/omdroid-text-focus`. It never calls
`grab_keyboard`, so Hyprland keeps routing every key to the focused client, and it never commits a
string or a preedit: the only state it sends is empty. Records are replaced by temp file plus
`rename`, only when the content changes.

- Guest path `/run/user/1000/omdroid-text-focus`; host path
  `<prefix>/tmp/omarchy-runtime/omdroid-text-focus` — the guest's `XDG_RUNTIME_DIR`, which
  `ProotCommandBuilder.runtimeDir` names and `SessionPrep` deletes before every session, so no
  record survives a restart.
- Record: `1 <content_hint> <content_purpose>` when a text field takes focus, `0` when it loses it.
- Anything unreadable — missing file, empty or half-written record, unknown shape — parses to `0`.
  "No text field" is the only safe default: it can hide a keyboard that was not wanted, never leave
  one up over a desktop nobody is typing into.

Source `rootfs/text-focus/omdroid-text-focus.c`, built by `rootfs/build-text-focus.sh`, committed
binary in `rootfs/overlay/etc/phoshdroid/bin/`, supervisor
`rootfs/overlay/etc/phoshdroid/omdroid-text-focus-run.sh` started by `start.sh` before cage execs.
The supervisor finds the compositor itself (it probes every `wayland-*` socket, because
`WAYLAND_DISPLAY` in this session names a socket that does not exist), restarts the sensor on a lost
connection (exit 2/4) and stops on the fatal ones: 3 no `zwp_input_method_manager_v2`, 5 another
input method holds the seat, 6 no compositor offering the protocol. `--identify` and
`--list-globals` are the diagnostics. The state file is host/guest interface:
`docs/omarchy/launch-contract.md` section 15; the guest half is `docs/omarchy/ime-text-focus.md`.

## The OS-wide source: the accessibility bus

The sensor above sees exactly the clients that speak `zwp_text_input_v3`, and that excludes every
XWayland application, every terminal and anything that simply ignores the protocol. A per-app flag
cannot fix that ("it needs to be OS wide"). The toolkit-level answer is AT-SPI: GTK3/GTK4, Qt 5/6,
Chromium, Firefox, Electron and LibreOffice all publish "this accessible object took focus" as
`org.a11y.atspi.Event.Object` `StateChanged` with the `focused` detail on the accessibility bus. That
bus never touches the compositor, so it does not matter whether the application is Wayland-native or
an XWayland client.

### Turning accessibility on

`start.sh` used to disable it: `NO_AT_BRIDGE=1 QT_ACCESSIBILITY=0 GTK_A11Y=none`. Those three are
gone, `XWAYLAND_NO_GLAMOR=1` stays, and two variables replace them:

| variable | why |
|---|---|
| `QT_LINUX_ACCESSIBILITY_ALWAYS_ON=1` | Qt 6 builds its AT-SPI adapter only when accessibility is on, and this image has no desktop session to toggle it from. |
| `ACCESSIBILITY_ENABLED=1` | the switch Chromium and other toolkits read as "assistive technology is present". |

`GTK_MODULES=gail:atk-bridge` is deliberately **not** set. The image has no
`/usr/lib/gtk-3.0/modules/libatk-bridge.so`: gtk3 links the bridge itself
(`ldd /usr/lib/libgtk-3.so.0` lists `libatk-bridge-2.0.so.0` and `libatspi.so.0`), GTK4 has its own,
and `gail` has been inside gtk3 since 3.6. Setting `GTK_MODULES` would name modules the image does
not have. The host passes the same pair in `ProotCommandBuilder.buildEnvironment`, and
`GuestGpuScriptsTest` compares the host's map with the guest block so the two cannot drift.

### The bus, and the one line start.sh must add

The session bus in this guest is started by `start.sh` itself
(`dbus-run-session --config-file=/home/omarchy/.config/omarchy/proot-session-bus.conf`) and its
address is dynamic (`unix:path=/run/user/1000/dbus-*`). That config **curates its service
directory** (`<servicedir>` pointing at `~/.config/omarchy/dbus-services`) instead of the system
ones, so `org.a11y.Bus` — the D-Bus name every toolkit asks for the accessibility bus address — is
not activatable until its service file is in that directory. Hence, inside the same
`dbus-run-session` wrapper and before `cage` execs:

```bash
install -Dm644 /usr/share/dbus-1/services/org.a11y.Bus.service \
    "$HOME/.config/omarchy/dbus-services/org.a11y.Bus.service"
/usr/lib/at-spi-bus-launcher --launch-immediately &
```

The launcher then owns the private accessibility bus (`$XDG_RUNTIME_DIR/at-spi/bus`) and the
registry. The pinned AT-SPI 2.62.2 launcher rejects the former `--a11y=1` and
`--screen-reader=0` flags (its usage message still advertises them). Its
[argument parser and listener tracking](https://github.com/GNOME/at-spi2-core/blob/2.62.2/bus/at-spi-bus-launcher.c)
accept only `--launch-immediately` and enable accessibility when the focus watcher registers
its event listener. The old `ScreenReaderEnabled` property is also gone; the launcher
does not start a screen reader. `ATSPI_DBUS_IMPLEMENTATION=dbus-daemon` ensures
registry activation works without a systemd user manager, even in builds that prefer dbus-broker. The real private-bus test in
`tools/test_a11y_startup.py` checks bus startup and listener registration; on AT-SPI 2.62+
it also verifies the resulting `IsEnabled` property. The wrapper logs the session bus address; the watcher
resolves and logs the accessibility address asynchronously, so a device log says which bus the events
came from without a diagnostic query blocking compositor startup.

### The watcher (guest side)

`rootfs/text-focus-a11y/omdroid-text-focus-a11y.c`, built by `rootfs/build-text-focus-a11y.sh`
(guest image as an arm64 container, gcc and pkgconf installed into it on first use, `-Werror`, the
fresh binary's `--self-test` runs inside the image under qemu-user before it is committed).

- Subscribes to `object:state-changed:focused`, and filters on **role and `ATSPI_STATE_EDITABLE`**:
  a text role without the editable state (a read-only entry) or any other role (a button, a window)
  never moves the record. No exclusion for the shell's own surfaces: measured, the shell does not
  publish focus events for its layer surfaces (see the coverage matrix), so there is nothing to
  exclude.
- The record is the sensor's, byte for byte, in a second file: `1 <hint> <purpose>` or `0`, written
  through a temporary file plus `rename`, never rewritten when unchanged, `0` on start and on exit.
  The hint/purpose pair comes from the accessible role, because AT-SPI carries no content-type
  bitfield:

  | accessible role | record | meaning |
  |---|---|---|
  | entry, text, document text | `1 0 0` | normal text field |
  | terminal | `1 0 13` | purpose `terminal` |
  | password text | `1 192 8` | `hidden_text|sensitive_data`, purpose `password` |

  GTK3's `GtkEntry` reports role `text` and its password entry `password text`; GTK4 reports both as
  `text` (GTK4 has no password role), so a GTK4 password field reads as a normal field. That is a
  property of the toolkit, not of the watcher.
- **A defocus writes `0` after a 200 ms settle**, cancelled by a focus event inside that window, so
  tabbing from one field to the next never flashes `0` at the host. `state-changed:focused` for the
  old and the new object are not ordered.
- **A role lookup is retried** up to 4 times, 200 ms apart. GTK4 emits the first focus of a newly
  mapped window before its accessible object exists on the bus, and the first query fails with
  `Object does not exist at path ...`; see the limits below for what the retries do and do not
  recover.
- One instance per session: a non-blocking `flock` on
  `$XDG_RUNTIME_DIR/omdroid-text-focus-a11y.lock`, so a second copy exits `7` instead of doubling
  every record.
- Exit codes: `0` stop, `1` usage/self-test, `2` no accessibility bus (retried by the supervisor),
  `3` the registry refused the listener, `4` the accessibility bus went away (retried), `7` another
  instance holds the lock. `omdroid-text-focus-a11y-run.sh` supervises it inside the session bus,
  the same pattern as the sensor's supervisor, and stops on `0`, `3` and `7`.

## Making the browser opt in

The flag goes into Chromium's own flags file, not into our wrapper, because the desktop entry runs
`Exec=/usr/bin/chromium %U` by absolute path and `/usr/local/bin/chromium` (the `chromium-proot`
link that turns the sandbox off) cannot shadow an absolute path. That left the flags file as the one
place every launch path reads — dock, menu, `omarchy-launch-browser`, terminal.

How it was checked, from the image itself:

- `tar -tv` on `app/src/main/assets/rootfs.bin` lists `./usr/bin/chromium` as a 67,672-byte ELF: it
  is **Arch's Chromium launcher**, compiled rather than a shell script.
- `strings` on that binary prints its own help: `Chromium launcher %s -- for Chromium help, see
  'man %s'`, `Custom flags are read in order from the following files:` and the two paths it joins
  from `/etc` and `$XDG_CONFIG_HOME` (falling back to `$HOME/.config`) with the basename
  `chromium-flags.conf`.
- The image already ships `./home/omarchy/.config/chromium-flags.conf` (792 bytes: Omarchy's
  defaults, with the Android GPU path's `--use-gl=angle --use-angle=vulkan` additions) and
  `./usr/share/omarchy/config/chromium-flags.conf` (the upstream Omarchy copy).

`rootfs/overlay/etc/phoshdroid/complete/omdroid-chromium-flags.py` keeps a marked block in that
file (`apply` / `remove`, idempotent, reversible), and the complete hook's browser section runs it
once per session. `syncGuestOverlay` and the packager already carry `complete/**`, so it reaches an
installed APK on the next cold start without an image repack.

**The flag needs the Wayland platform to do anything.** The image's file pins
`--ozone-platform=x11`, and an X11 Chromium cannot reach `zwp_text_input_v3` at all: the image's
Xwayland has no text-input bridge (no `zwp_text_input_v3` in its strings, checked the same way). So
`OMDROID_CHROMIUM_WAYLAND=1` in `~/.config/omdroid/session.env` also parks those platform lines and
adds `--ozone-platform=wayland` — the configuration the tablet measurement used. It is **off by
default** because it changes how the browser renders (the image's ANGLE/Vulkan flags were tuned on
the XWayland path), and nobody has watched a Chromium window render that way on the device yet. With
it off, the browser is unchanged and the rest of the chain still works: the shell's own search field
is a Wayland client and opts in on its own.

## Watching the file (host side)

`app/src/main/kotlin/com/phoshdroid/app/ime/TextFocusWatcher.kt`, started and stopped by
`ProotService` with the session:

- `FileObserver` on the runtime dir for **either** file's `CREATE`, `MODIFY` and `MOVED_TO` (an
  atomic replace arrives as the last), plus one read of both at `start()` for a record written
  before the observer existed.
- Each event restarts a 200 ms timer and only the timer's expiry reads **both** files, so one
  write's burst of inotify events, and a focus bounce that settles within 200 ms, move the keyboard
  once — and a change in one file can never hide the other file's answer.
- `TextFocusState` (same package, pure) combines the two records: text focus is active when either
  holds a field, the reported record is the accessibility one when both are active (its purpose is
  role-derived and therefore more specific), and `source` is `im`, `a11y`, `both` or `none`. It has
  9 JVM cases in `TextFocusStateTest`: a11y only, im only, both, neither, each source deactivating
  while the other stays active, the last one deactivating, and an unreadable file not masking the
  other source.
- The callback runs on the main thread, where `InputMethodManager` and view focus belong.
- `stop()` on session end; safe twice.

## The rule

`app/src/main/kotlin/com/phoshdroid/app/ime/ImeFocusRule.kt`, pure, and the only place the decision
lives. In order:

| preference | docked | text field | hardware keyboard in use | action |
|------------|--------|------------|--------------------------|--------|
| off        | any    | any        | any                      | LEAVE  |
| on         | yes    | any        | any                      | LEAVE  |
| on         | no     | no         | any                      | HIDE   |
| on         | no     | yes        | yes, not allowed         | HIDE   |
| on         | no     | yes        | no, or allowed           | SHOW   |

The table did not change: it still takes one `TextFocus` record and answers SHOW/HIDE/LEAVE, and it
is still the only place the decision lives. What changed is what feeds it — `TextFocusState.focus`,
the combined answer, so a field reported by the accessibility watcher alone raises the keyboard
(`src=a11y`) and the sensor alone still does (`src=im`).

- **Docked leaves everything alone** rather than hiding: on a monitor the soft keyboard is not the
  natural input, and hiding on every focus change would fight the user's own toggle.
- **"allowed"** is Termux:X11's `showIMEWhileExternalConnected`; with it on, a hardware keyboard no
  longer blocks the soft one, which is exactly what `setExternalKeyboardConnected` already does
  inside the submodule. `MainActivity.showImeWhileExternalConnected()` exposes it so the host's
  decision and the submodule's own rule cannot disagree.
- The dock state is read live (`DockStatusReader`), so plugging a monitor in mid-session takes
  effect.

## Only when it is needed: a keyboard that has typed, not one that is attached

`app/src/main/kotlin/com/phoshdroid/app/ime/HardwareKeyboardUse.kt`, pure, 7 JVM cases in
`HardwareKeyboardUseTest`. The rule is *has a hardware keyboard produced a key recently*, not *is
one attached* — attachment is wrong in both directions on real hardware:

- **A foldable's pogo keyboard** can type while `Configuration.keyboard` keeps reporting no keys, so
  "nothing attached" would show a soft keyboard over hands already typing on it.
- **A stale Bluetooth pairing** stays reported as attached while it sits in a drawer, so "something
  attached" would deny the soft keyboard for a keyboard nobody is touching.

Where the key-down reading comes from: the keys the desktop itself receives.
`HardwareKeyWatch` (submodule, `com.termux.x11.utils`) records `SystemClock.uptimeMillis()` for an
accepted key-down and `MainActivity.lastHardwareKeyDownUptime()` is the reading the host uses. It is
fed from the two places every physical key passes — `LorieView.dispatchKeyEvent` for the focused
view and `MainActivity.handleKey` for the accessibility interceptor while docked — and accepts only
a first press of a real alphabetic, non-virtual keyboard (`DockedInput.isDesktopKeyboard`), so the
extra-keys bar's synthesized keys, an IME, volume and media buttons and a held key's repeats never
count. Its 5 JVM cases are `HardwareKeyWatchTest` in the submodule.

The window is 5 minutes (`HardwareKeyboardUse.RECENT_MS`) and the rule **fails open**: a keyboard
attached but not typed on since the session started does not keep the soft keyboard away. A soft
keyboard you did not want is one tap from gone; one that was suppressed cannot be reached.

## Raising and lowering the keyboard

`termux-x11` (`MainActivity`, `LorieView`), on top of `654ef17`:

- `showKeyboard()` / `hideKeyboard()`, idempotent statics: the host calls them per state record, so
  a state that has not changed must never toggle the keyboard the other way. `showKeyboard()`
  focuses the `LorieView` — which owns the activity's `InputConnection` and forwards composed text to
  the X server, unlike the extra-keys bar's text field, which only sends on its editor action — and
  then asks with `InputMethodManager.showSoftInput(view, 0)`. `hideKeyboard()` hides from the window
  token. `isImeVisible()` reads the window's IME insets
  (`ViewCompat.getRootWindowInsets(...).isVisible(Type.ime())`), which is what makes a second call a
  no-op.
- **`LorieView.onCheckIsTextEditor()` returns true**, which is what lets `showSoftInput` answer at
  all: `InputMethodManager` refuses a view that does not report itself as a text editor. That is the
  portable request — the platform's own text-focus path rather than a forced toggle. When it
  returns false (no window focus at that instant, an IME that declines), `showKeyboard()` falls back
  to `toggleSoftInput(SHOW_FORCED, ...)`, the call the extra-keys button has always used on this
  fork.
- The existing manual `toggleKeyboardVisibility()` is untouched: it is still the extra-keys bar's
  toggle and the way to the keyboard in a terminal.
- Hardware keyboard: `showKeyboard()` returns false and shows nothing when
  `externalKeyboardConnected && !showIMEWhileExternalConnected`.

## The desktop dodges the keyboard

The surface is the X root's size authority, and the window shrinks for the keyboard, so the root
shrinks with it and the desktop re-lays out above the keyboard instead of hiding behind it. (An
earlier round had it the other way — `adjustNothing`, keyboard over the desktop — on the assumption
that a live root change costs a session or shell restart. The guest has handled live root changes
since the dock round, so the product decision is the resize.) Host side, the chain:

- `AndroidManifest.xml`: `android:windowSoftInputMode="stateHidden|adjustResize"` — `stateHidden`
  still keeps the keyboard closed at launch — and `MainActivity` sets `SOFT_INPUT_ADJUST_RESIZE` in
  both places that choose an adjust mode (`toggleExtraKeys`, `onWindowFocusChanged`, which between
  them run on create, on focus and on every preference change). The stock `Reseed` preference stays
  in the submodule's settings screen and does not decide this.
- `LorieView.getDimensionsFromSettings()` takes the **measured view**, never the display metrics, so
  the surface the window manager sized *is* the root. On the half-resolution path (`scaled` with
  `displayScale=200`) it halves that measured size, so a software session's root is half the
  *resized* surface and the keyboard still clears the whole desktop.
- `FullscreenWorkaround` drives the resize at the **start** of the IME inset animation through
  `ImeResizePolicy`, pairing `ViewCompat.setWindowInsetsAnimationCallback` and
  `ViewCompat.setOnApplyWindowInsetsListener` for `WindowInsetsCompat.Type.ime()` on the root
  content view that owns `LorieView` and the extra-keys bar. On `onPrepare` -> end-state
  `onApplyWindowInsets` -> `onStart` (frame 0, before the ~250-300 ms keyboard slide runs), the
  root content view applies the animation's final bottom inset as bottom padding so `LorieView`
  re-measures and sends `sendWindowChange` immediately while the keyboard is still sliding.
  Per-frame `onProgress` ticks are ignored so the X root is never spammed mid-slide, and `onEnd`
  reconciles any cancelled or retargeted animation against the settled insets. On an OEM that does
  not animate (or never delivers `Type.ime()` insets), it fails open to settled
  `OnApplyWindowInsets` and then to the historical `OnGlobalLayoutListener` visible-frame check
  (`> rootHeight / 4`). Its gates hold in this app (`ADJUST_RESIZE`, `Reseed` defaults on,
  `fullscreen=true`) and it stays off under DeX.
- The extra-keys bar is an Android overlay in the same content view, anchored to its bottom; with
  the content view's bottom padding matching the keyboard inset it sits immediately above the
  keyboard, still overlaying the desktop's bottom row rather than shrinking it (`adjustHeightForEK`
  is false, as before). Keeping the content view `MATCH_PARENT` with bottom padding also keeps its
  black background behind the sliding IME and avoids stale fixed heights across rotations. Nothing
  in the guest pins it: the guest's own bar is Omarchy's, at the top, and sizes itself from the
  screen.
- Nothing else caches a size. `TouchInputHandler` re-reads both sizes from the same surface callback
  (`handleHostSizeChanged` / `handleClientSizeChanged`), and the launcher's `DisplayGeometry`
  prediction is only the start-time `XLORIE_*` / `OMARCHY_OUTPUT_*` hint — it is never re-sent.

Guest side, the root change is an ordinary live size change (contract section 3): `fit-x11.py`
resizes cage's window to the new even-rounded root within its 1 s poll, Hyprland follows its parent,
and `omarchy-watch.py` puts the monitor back on the root if a config reload restored the start-time
mode and keeps the shell's layers in step.

## What a keyboard toggle costs

Read from the guest code; the device test below is what settles the timing.

- **A relayout per toggle, not a session restart.** `omarchy-watch.py` sees the new root
  (`root != last_root`), queries Hyprland every tick for 10 s (`HOT_S`), and `mon_is_root` goes true
  as soon as cage's window and Hyprland's monitor agree. `fit_monitor` is not needed for that — it
  exists for a config reload that puts the start-time mode back.
- **The layers are the only thing that can blink.** The bar and background must match the new logical
  size (`layers_ok`). If Quickshell re-lays them out on the monitor resize, the pass ends with
  `the desktop at WxH is whole again` and nothing restarts. If they stay stale for `STABLE_S`
  (1.5 s), the watcher runs its shell-restart remedy — capped at 3 attempts per monitor size and
  rate-limited to 6 restarts a minute, `RECOVER_WAIT` 10 s — and logs `layers do not fit ...:
  attempt N/3` first. That is the r12 stale-layer path, not the normal one; a toggle that reaches it
  is a 2-3 s shell blink.
- The root itself changes within the fit poll (`fit-x11.py` POLL 1 s) plus one frame; the Android
  side resizes on the IME inset animation.

## Preference

One row, in the **Input** section of `omdroid_preferences.xml`: `keyboard_follows_focus`, default
**on** (`PhoshdroidPreferences.keyboardFollowsFocus`). It is the whole mechanism's switch: off means
LEAVE in both directions, and the keyboard then only moves when the extra-keys bar's button or
another Android app asks for it. Off is the right choice for a user who types mostly in terminals;
the summary says so. The default only applies where nothing was ever stored, so an install that
already toggled it keeps its choice.

## Evidence for the device pass

One line per settled record, tag `Phoshdroid`:

```
ime: focus=1 src=a11y hint=0 purpose=0 action=SHOW kbd=0 typed=-1s docked=0 ok=true
ime: focus=1 src=im hint=0 purpose=5 action=SHOW kbd=0 typed=-1s docked=0 ok=true
ime: focus=0 src=none hint= purpose= action=HIDE kbd=1 typed=12s docked=0 ok=true
```

`src` names the producer that held the field: `im` (the Wayland sensor), `a11y` (the accessibility
watcher) or `both`. `focus=` is the combined answer the rule acted on.

`kbd` is `HardwareKeyboardUse` (a keyboard in use, not merely attached) and `typed` is the age of
the last hardware key-down in seconds (`-1` when none has been seen this session), so one line
settles why the keyboard did or did not move. `ok` is the submodule's answer: for HIDE, whether the
keyboard ended up down; for SHOW, whether the show was requested at all (`showSoftInput` and the
toggle report nothing synchronously, so a show that the IME then ignores still reads `ok=true` — the
visible keyboard is the real check). `docked` is the live dock reading. With the preference off,
`action=LEAVE` and no `ok` field.

## Measured in the guest image (qemu-user)

The watcher was exercised inside the guest image, started the way `start.sh`
starts it: a session bus on the image's own config, `org.a11y.Bus.service`
installed into the curated service directory, `at-spi-bus-launcher --a11y=1`,
then one application at a time. Each probe printed the wall clock immediately
before a focus change and read the record back 700 ms later; the watcher logs the
clock of every record write, so the latency below is focus -> record.

| application | result | evidence |
|---|---|---|
| GTK3 probe (`GtkEntry`, password `GtkEntry`, button) | **PASS** | entry `1 0 0`, password `1 192 8`, button `0`; focus to record 16.7 ms, hide 211 ms (200 ms settle + 11 ms) |
| GTK4 probe (`GtkEntry`, obscured `GtkEntry`, button) | **PASS, with the map-time caveat** | password `1 0 0` in 9.5 ms, button `0` in 201 ms; the first focus of the freshly mapped window is lost, because its event names a path the application answers `Object does not exist` for, through 4 x 200 ms retries |
| Chromium, X11/Xwayland path | **NOT MEASURED, qemu-blocked** | the browser process starts, but every renderer/zygote child dies at once with `qemu: uncaught target signal 5 (Trace/breakpoint trap)`, so no page loads and no accessibility event can exist |
| Chromium, `--ozone-platform=wayland` under cage headless | **NOT MEASURED, same block** | 120 s with the record at `0`; the log shows the same SIGTRAP children |
| `foot` under cage headless | not measured (the probe script failed before that arm) | foot publishes no accessibility tree at all, so `0` is the expected answer |
| Quickshell shell search field | not measured | the shell's QML sets no `Accessible.` attached property anywhere (`grep` over `/usr/share/omarchy` returns 0), so Qt Quick exposes no text role for it |

Cost in the same run: the watcher's RSS was 22.9 MB and its CPU time 0 s after
about five minutes idle. That is the qemu process, so the device figure will be
lower; no Chromium RSS comparison was possible because Chromium never gets far
enough to have an accessibility tree.

## Not verified without a device

- **That `showSoftInput(view, 0)` is accepted on the tablet.** It is the portable request and the
  view now reports itself as a text editor, but only the device can say whether the IME raises the
  keyboard on the first call; the fallback's log line
  (`showKeyboard: showSoftInput declined, falling back to the toggle`) is what a failed first call
  leaves behind, and the visible keyboard is the check either way.
- That a keyboard toggle really shrinks the X root and the desktop dodges it: that the fullscreen
  window resizes at all (the `FullscreenWorkaround` path), that a software half-resolution session
  halves the *resized* surface, and that the desktop is fully clear of the keyboard once it settles.
- **What a toggle costs on the tablet** (see "What a keyboard toggle costs"): whether the layers
  re-fit by themselves — `the desktop at WxH is whole again` in `/tmp/omarchy-watch.log` — or the
  watcher restarts the shell (`layers do not fit ...: attempt 1/3`). Two toggles in quick succession
  are worth watching too: each root change resets the per-size attempt counter, and the restart is
  rate-limited to 6 a minute.
- **The browser half.** Whether a Chromium in this image renders correctly with
  `OMDROID_CHROMIUM_WAYLAND=1` (the flag is live only then), and whether the record follows its text
  fields. The shell's own search field is the client that needs no switch at all.
- **The accessibility source on the device** (this round; none of it could be measured in qemu):
  that `at-spi-bus-launcher` starts under the app's proot and creates
  `$XDG_RUNTIME_DIR/at-spi/bus`, that `org.a11y.Bus.service` in the curated directory is activatable
  there, and that a Chromium text field (X11 default flags, and again with
  `OMDROID_CHROMIUM_WAYLAND=1`) and a GTK4 entry raise the keyboard with `src=a11y` in the log.
  Chromium is the case this round exists for: every renderer child dies under qemu-user, so the
  emulator cannot answer it. A GTK4 window's *first* focus at map time is the known weak spot to
  watch (`src=a11y` only after a second focus change would confirm the caveat above).
- The docked path and the hardware-keyboard window: both need the hardware.

## Next round (deliberately not built)

The Hyprland-IPC active-window fallback: ask Hyprland for the focused window (`hyprctl -j
activewindow`) and consult a list of known text-entry apps, so terminals and applications that never
opt in get the keyboard too. It is a heuristic where this round is a signal, so it belongs on top of
a proven chain, not instead of one. The state file stays the source for any client that does opt in;
nothing here would need to change for the fallback to feed the same `ImeFocusRule`.
