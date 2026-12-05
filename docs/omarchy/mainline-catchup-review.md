# Mainline catch-up: review evidence

Updated 2026-12-04. The desktop source now targets final Omarchy **4.6.0**.
The final-release changes and current host/build evidence are recorded in
[the 4.6.0 update report](release-4.6.0-catchup.md). RC2/RC3 device results below
remain evidence for those exact older artifacts; they are not final-release
device results. Both Termux dependency PRs remain open and required.
PR #72 is merged; the changes from #84 and #85 have landed on main.

## What changes

The frozen Android guest moves to a locked, signed full package transaction
with 656 packages (655 official packages plus the owned Android graphics
runtime). The selected Omarchy release is **4.6.0**, source
`1b37ae97a9c2f52ed8ad156182f6b6505175d10e`.
The cohort includes Qt 6.12.1, current Quickshell, FFmpeg 9.1, mpv 0.42,
VapourSynth R81, Hyprland 0.57.2, aquamarine 0.16, and Android Mesa 27/LLVM 23.

The graphics package records its library requirements in pacman. Its Android
KGSL/nested-display adaptations remain necessary; compatible official library
upgrades are allowed through SONAME dependencies. Libraries without suitable
SONAME metadata have explicit current-version rebuild requirements. These are
not reasons to keep the older frozen versions.

The Termux prefix and native executable closure are locked and updated, and
embedded Termux sources and Android build dependencies are refreshed. Production
PRoot is updated with tested proc-root/chroot path fixes. PRoot-next was rejected
after Android signal, UID and path-compatibility failures. Android targetSDK stays
35 pending a separately validated behavior change; compileSDK is 37.2.

Existing incompatible guests are copied to distinct sibling roots before
replacement. Signature, checksum, package-policy and dependency validation run
before publication. Launcher, service, dock and document provider share root
selection. Actual desktop readiness confirms the new root. A required Android
restart closes document handles held by other apps before migration. The old
root remains recoverable; failed updates are not silently retried.

Stock desktop defaults move to Folio/current GTK/browser settings with explicit
preservation of customized files, links, modes and package protection. Browser
window composition uses software while FD730 WebGL remains hardware-backed.
The candidate also fixes portal activation order, transient shell-layer recovery,
Settings return, mode-000 reset traversal, and repeated mobile setup-cache churn.
Image extraction now retains each permission class's execute bit, including
on hard-link copies. Hyprland checks the other-execute bit when discovering
XWayland; the former owner-only extraction left fresh guests without a server.
Read/write permissions and private Android parent directories are unchanged.

Launcher and Settings controls now respect Android system bars and display
cutouts. Long startup errors can scroll, and retry restores the progress label.
The device test exposed a retry tap landing on Samsung's taskbar instead of the
button; a separate Settings row had the same overlap. The final Android test
scrolls an 80-line error, verifies the whole retry button is above the taskbar,
and confirms an actual touch reaches the retry handler. This is a layout repair;
the migration retry policy is unchanged.

86 additional eligible default packages and two font/JACK provider transitions
were tested in a separate 869-package guest. Those optional applications are not
all included in the core image or claimed to work on Android.

## RC3 update

The source archive is pinned by commit and SHA-256. All eight Android and
startup patches apply; only the terminal launcher needs adaptation. Native
launches retain upstream `OOMPolicy=continue`, while PRoot launches use
`setsid` without requiring a systemd user session. Behavioral checks exercise
both launch routes, including quoted paths and argument fallback.

RC3 includes the new automatic dock background, dock/bar/notification changes,
and upstream terminal handling. Its package-list changes concern native HP
audio and legacy NVIDIA hardware. The current RC repositories also advance
12 of the 655 official packages: bat, btop, Chromium, Folio, Hyprland,
libwacom, mbedtls3, Noto fonts, both OpenSSL packages, SDL3 and uv. Their
archive hashes, signatures and exact package dependencies are pinned; the
installed count remains 656 including the Android graphics package. None of
the graphics package's ABI providers changes. Host boot and hardware
migrations are not replayed on Android;
existing customized desktop configuration continues through the preservation
rules. Device validation must exercise both migrated and freshly reset RC3
roots, including the dock.

The current main merge retains desktop version 36 / `0.0.36-alpha` and Agent
version 40 / `0.1.11-alpha`. It also incorporates the landed icon-scan and
Quickshell-loader follow-ups. The loader work remains build preparation;
this branch does not activate an unvalidated native loader.

Review of the extraction-marker concern confirmed that `AssetExtractor`
never writes a bare completion marker. A regression interrupts extraction
at its final progress callback, verifies that no marker was published, then
retries and checks the full image stamp. Legacy installed roots are never
restamped as if they came from the current APK. The Agent startup harness
now distinguishes short pip module probes from its long-running proxy stub;
it verifies one-time offline bootstrap and continued startup on bootstrap
failure.

RC3 production images pass archive and native-overlay validation. The desktop
and Agent APKs both pass lint and 560 unit tests each (one existing skip each).
These local runs include the generated desktop payload; a checkout without
that payload skips its integration test too and reports two skips per flavor.
The Agent image removes a leftover VapourSynth fish hook; its verifier checks
the pip 26.2.2 wheel actually bundled by locked Python 3.14.10.

The RC3 migration test passed its restart boundary and copy cancellation/retry,
then timed out waiting for package cancellation. A bounded Android reproduction
identified an orphaned `gpg-agent` after force-killing PRoot; PRoot's `SIGQUIT`
cleanup stopped both the transaction and the detached helper when launched
from a shell. The full launcher retry exposed ART inheriting a blocked SIGQUIT
mask into PRoot. An `app_process` probe reproduced the timeout through the actual
APK method and confirmed that killing its kernel-reported tracees stops both
workers. Cancellation now also identifies those tracees by `TracerPid`, including
reparented helpers, and waits for exit before releasing the mutation gate. Host
regressions cover supervised-child cleanup, detached-worker selection, blocked
signals, repeated cancellation and timeout.
APK69 then passes the actual Android restart boundary, cancellation during
copying and package installation, and the explicit retry to a confirmed
656-package desktop. No package/signing workers remain after either cancellation;
the source home and package database hashes are unchanged. An existing persisted
document URI saves into the newly selected root while both old copies retain
their original document. A force-stop/relaunch keeps the confirmed selection
and saved contents. The launcher also waits for foreground before starting the
desktop after the long upgrade. Production Settings reset then removes the
disposable base and retained clones, preserves other guest directories, and
extracts the exact current image with its version 32 stamp. Runtime, provider,
default and application checks pass on the fresh root. GTK/Papers, PRoot,
Chromium WebGL1/2 and close, terminal input, Omaview and application launches
retain the same main shell process throughout the sequence.

The fresh RC3 image also passes three XWayland cursor hide/show, config-reload
and application-relaunch cycles with the same compositor and no new crash.
Actual Android/Wayland clipboard transfers pass in both directions with Unicode
and newlines; X11 paste/key input and normal/password/nontext focus pass.
The original clipboard is restored. Later physical checks are recorded below. Each completed
migration/reset device run restores the exact reference APK and verifies all 634 original
configuration files unchanged.

The reset harness initially could not reach a control below the Settings
viewport in Samsung desktop mode. Scrolling the actual preference panel
completes the production reset. For application touch tests, the harness checks
the display surface's real origin and dimensions: Samsung can still label a
maximized window `freeform`. This is test navigation, not a changed reset path.

The same inspection exposed loading artwork beneath the transparent Settings
fragment. Settings now uses an empty host. Desktop APK70 passes cold and warm
Settings checks on the tablet: launcher controls are absent, the reset dialog
opens and cancels without changing image provenance, and both return paths
reach the desktop. The exact reference APK and all 634 configuration hashes
are verified afterward.

The initial RC3 Agent passed fresh extraction, exact image stamping, model download,
Python/TLS/Vulkan/Git checks and engine/proxy readiness. Its pip probe exposed
Arch rejecting bootstrap into externally managed system Python. Startup now
creates and reuses a private environment from the bundled wheel, with a retained
failure log and nonfatal fallback. Offline ARM validation passes with system
Python read-only. Agent APK67 then passes fresh extraction, full model download,
native runtime checks, engine/proxy readiness, and a real synthetic completion
returning `OK` on Android. The running proxy and its actual shell tool use the
private environment; pip 26.2.2 and Git 2.56.1 work while the system Python
`EXTERNALLY-MANAGED` marker remains intact. UI Stop succeeds and the fresh
test app is removed. The exact reference APK, fresh desktop readiness and all
634 original configuration hashes are verified afterward.

### RC3 artifact identity

Desktop APK69 and Agent APK67 were built from implementation head
`4897d436361bf979f24647233bf8ef38292f4f92`. Later evidence-only documentation
edits do not change those artifacts. Both use disposable guest selectors;
the complete images were generated by the production signed-package pipeline.
Archive checks verify the image overlays and all 142 APK overlay manifest
entries, with the correct assets and native libraries for each flavor.

| Artifact | SHA-256 |
|---|---|
| Desktop image | `86bb016dd37df832e5648e3982877b2b39573af971b493f84b26be6472a39d0e` |
| Agent image | `f9364512646771b3925ea57a78712bcafcd731a8defa40054e6b9f9b376454cf` |
| Desktop test APK69 | `f9c83af474e20722fab1dbb093371fbb3e2e7694878ef0bde9c5db639f546793` |
| Agent test APK67 | `3404fe84cc10cd42214627feb57134f41383a3167d1d85a55794632b6744138b` |
| Settings follow-up APK70 | `98b494a8ed0137b3f6d5f63603fd1fff526964c03acf12933abc79fd995fb85b` |

APK70 was built from `4723967b9ed6e73372cdfb1bc1c713c51c57ead6` and passes
lint and 560 desktop tests (one conditional skip). The only functional source
change since APK69 is the Settings view host. Comparing every APK member finds
changes only in two DEX files and signing metadata; runtime images, assets,
native libraries, Android manifest and resources are identical. The migration,
reset and runtime results above therefore retain their explicit APK69 identity;
APK70 adds the focused Settings validation without another reboot or reset.

The tested runtime target is
`56deb7bae64e6df075a38b04b6611408ee2441aae9d6677093afde90be9d255c`,
with update cohort
`5b1f4f02a52aa7633e1405eec53c02c600151d0f2e97aee275ccfdab31b45981`.
The archive and APK digests identify local review artifacts, not published
distribution builds.

## RC2 update (historical)

The desktop advances 51 upstream commits from the preceding `fa3c833` pin.
The RC ARM repositories replace the earlier edge snapshot; all unchanged
packages match the RC snapshot by both version and archive checksum. Five
packages advance: alsa-ucm-conf `1.2.16.1.r45.gd260eed-10`, aquamarine
`0.16.0-1.3`, Folio `0.7.6-1`, Hyprland `0.57.2-11`, and Omawrite `0.7.9-1`.
RC2's new `maplemono-nf-cn-basic` default font is included without changing
user font selection. The initial RC2 device baseline used graphics package `20261130-6`, including
the cursor fix rebuilt against Hyprland 0.57.2. The current reviewed package is
`20261202-2`; the rebuild and descriptor changes are described below.

Only the startup-cover hunk of the Android runtime patch needed a rebase;
it preserves RC2's setup-cover image handoff and Omdroid's shared rendering
and portal environment. The remaining Android/performance patches apply
cleanly, including RC2's idle-priority collector work. Clipboard, dock,
Game Vibes Studio and battery changes are included in the pinned payload.

Native boot, NVIDIA, power-profile and browser-prewarm systemd migrations do
not run in the Android guest. Existing browser choices, app launchers, dock
placement and user autostarts remain preserved. This update does not claim
Android browser prewarming or native first-login provisioning. New source
commands and shell behavior are included; APK updates do not blindly replay
native home/config migrations.

### Cursor findings from RC1 to RC2

RC2 itself does **not** fix the Omdroid cursor-plugin crash. The Omarchy
shell pointer fixes since RC1 were already in our previous `fa3c833` pin.
The official aquamarine package now deduplicates DRM plane modifiers, fixing
hardware cursors on pre-Vega AMD GPUs with Linux 7.3. That code is outside
Omdroid's nested Android display path; the owned aquamarine binary retains its
previously tested Android source. Hyprland's `-11` is a dependency rebuild
without a new source patch. The separate Omdroid repairs are now included from
[PR #72](https://github.com/zweck/omdroid/pull/72), with an ABI-matched RC2 plugin.

Sources: [Aquamarine package change](https://github.com/omacom/omarchy-pkgs/commit/43d59acb9b5c3d59ff9cfeda4ac19e88864a728f),
[DRM modifier fix](https://github.com/hyprwm/aquamarine/commit/d2aca076f2b1938347bb42ed972b01e3e24ce5d3),
[Hyprland rebuild](https://github.com/omacom/omarchy-pkgs/commit/153dbe20789dffb73ae1760613a4c280d4f3eb5c).

## Regression assessment against Omdroid

Omdroid main `eca53e5437bc91429d934f729d4fa2140f0ceaf5` is reconciled into
this branch. Desktop 0.0.32, Agent 0.1.10, both product flavors and IME resize
coalescing are retained; physical hardware validation remains separate.
Both parent histories are retained, including the X11 fixes
ported into the newer `lorie/` module layout.

| Existing mainline fix | Reconciled behavior and regression coverage |
|---|---|
| X11 touchpad wheel routing (`87e9b93`) | Imported routing/gesture policy and tests; preserved newer coordinate transforms, batched motion and legacy finger-mouse taps |
| Active-surface key filter (`8214e9c`) | Imported lifecycle/focus policy and tests; direct input now observes the new LorieView; preferences/PiP cleanup and newer server watchdog retained |
| Keyboard/pointer-driven desktop UI (`fe1d95e`, `a86c0d7`) | InputManager listeners and built-in keyboard-case recognition retained alongside migrated-root selection |
| Wallpaper recovery (`40dccb2`) | Helper and fallback assets included in both image and APK-overlay packaging; recovery harness passes |
| Terminal query (`50c6b59`) | Query-safe shim, setup links and collector behavior retained; completeness harness passes |
| Chromium menu flags (`a34d232`) | Managed helper includes sandbox flags while stock-default preservation policy remains; browser/default suites pass |
| Start-path caches (`37b2323`, `268da74`, `42d39f4`) | Both cache test sets retained, stable managed-block ordering, socket connectability and cached overlay verification; new test proves cached executable-mode repair without hashing |
| CI/security | Guest-script job, performance tests and security workflow retained |

The older performance patches are rebased onto the newer Omarchy source, not
applied blindly. Current Omarchy's lazy built-in widgets and two-worker collector
limit remain in effect for native sessions too. Custom bars retain access to
all widget components. PRoot defers automatic agent refresh until the cover
finishes; manual and periodic refresh remain functional. Shared QML module
caching and one-use startup wallpaper handoff are retained. Actual packaged
JavaScript, collector-process and offscreen QML tests cover these behaviors.

Existing Android controls, timezone/rotation policy, scale preservation, sharing,
audio state and IME focus logic have passing source-level regression checks.
That is narrower than complete device coverage. APK32 passed GTK/PRoot/browser
and application checks; APK36 passed actual Android text clipboard transfer and
GTK/Qt native Wayland focus/input. APK43 additionally passes X11 input, Android
keyboard visibility/dismissal, shared storage, portrait/landscape rotation and
the broader application regression. Docking, touchpad gestures, actual IME
composition, audio audibility and radio join/pair behavior
still need the full upgraded-stack device checks.

## Integrated cursor and XWayland repairs

- **X11 display routing:** startup removes only the standalone stock
  `hl.env("DISPLAY", ":0")` override, preserving customized settings and a
  content-addressed backup. Applications inherit Hyprland's selected display;
  the outer Android server remains available to cage and the clipboard bridge.
  See [display migration](xwayland-display-routing.md).
- **Cursor shared-memory reads:** use `shm().stride` and validate every read
  against the mapped byte length. The 24×24 reproducer, invalid/truncated
  mappings, padded rows and cleanup paths pass ASan/UBSan. The rebuilt AArch64
  plugin passes full self-tests and the Hyprland 0.57.2 API/ABI probe.
  See [cursor bounds](cursor-shm-bounds.md).

Both fixes predate the RC2 upgrade as defects. The integrated package replaces
only the cursor binary; the remaining graphics payload is unchanged. Device
validation uses compositor-launched X11 applications without a DISPLAY override.
The extraction repair is independently exercised on Android through the actual
APK's `AssetExtractor`, including executable hard-link copies and a private
executable that must not gain group or other execute permission.

## Historical validation before the review follow-up

Integrated checks pass: lint, 437 app tests (one existing skip), all 32 combined
guest CI commands, and focused upstream clipboard, dock, Game Vibes Studio
and battery suites. The prior reconciliation additionally passed 145 terminal
and 41 X11 tests; those host sources are unchanged by this RC2 update.
The guest command set includes ten script harnesses and the actual packaged
widget, agent-refresh and wallpaper tests. New tests cover a verified-cache mode
repair and preservation of legacy finger-mouse taps alongside classified scrolls.
The CI pipeline does not build the large APK or prove a boot.

The final input audit checks all 655 official package pins, 74 bootstrap
package pins, the native-host package pins, graphics/PRoot patch hashes, and
the updater's exact target/cohort identity. Of the official packages, 644 have
signatures embedded in the locked repository metadata; the remaining 11
detached signatures verify against the official public keyrings. The signed
graphics package verifies with its declared public test key. All 21 updater
bundle files, both archived symlinks, the prepared APK's assets, and all 133
packaged overlay manifest entries verify. This completes the input-consistency
review; maintainers still need to select the distribution signing key and
regenerate release inputs before publication.

| Artifact/test | Evidence established | Limits |
|---|---|---|
| PR #72 older-runtime device checks | Exact Hyprland 0.56.1/API 0.1 plugin loads; direct X11 fixture maps on the compositor-selected display; 24×24/transparent/theme cursor cycles, config reload/relaunch, text/nontext focus, actual Android↔Wayland clipboard, shared storage and rotation pass with a stable compositor | Independently built older-runtime APK; two old-image XWayland execute modes aligned after byte-hash verification; [artifact details](cursor-shm-bounds.md) |
| Full-stack startup comparison | Six samples per stack in older/candidate/candidate/older order; same geometry, real readiness and thermal status 0 at block checkpoints; median 13.720 s older → 20.682 s RC2 | RC2 is 50.7% slower in this run; see [method, samples and limitations](mainline-startup-comparison.md); no full-stack speedup claim |
| APK48 fresh cursor/input | After production reset and full extraction, Qt X11 maps without a DISPLAY override; three cursor hide/show, reload and relaunch cycles retain the same compositor with no new crash; Android↔Wayland Unicode/multiline clipboard, paste/key input and normal/password/nontext focus pass | Actual IME composition and physical input remain separate; the original clipboard and reference APK were restored, with all 634 original configurations unchanged |
| APK48 launcher and fresh reset | Actual launcher scroll/insets/touch regression passes; production Settings confirmation resets only the new disposable guest; the complete final image re-extracts and boots; exact package/provider checks pass and other guest directories are unchanged; both XWayland executables retain their image execute bits without manual repair | Reset of an already migrated guest and its retained old versions remains a separate lifecycle gate |
| APK47 full fresh image and applications | Complete final image extracts and boots; exact 656-package/hash/provider and defaults checks, GTK/Papers, PRoot, browser WebGL1/2 and close, terminal, Omaview and app checks pass; same shell process throughout the app sequence; desktop and shader captures reviewed | APK48 changes only Android inset placement; guest image, overlay, native libraries and updater inputs are identical |
| Integrated APK43 cursor/input | Qt 6.12.1 X11 maps inside Hyprland on its selected `:2`, without a per-app DISPLAY override; three cursor hide/show, relaunch and config-reload cycles retain the same compositor and create no crash report; Android↔Wayland Unicode/multiline clipboard, X11 paste/key input, normal/password/nontext focus pass | Existing disposable RC2 guest; actual IME composition and physical input remain separate |
| Integrated APK43 applications | Exact 656-package/hash/provider checks, stock GTK portals/Papers rendering and close, PRoot paths/lifecycle, browser WebGL1/2 shaders and close, terminal input, Omaview and application launches pass; shell PID remains stable; Android keyboard is visible and Back dismisses it, restoring the usable viewport | Existing disposable guest; keyboard composition and physical hardware remain separate |
| Integrated APK43 platform | Bidirectional guest/Android shared-storage writes pass; portrait and landscape compositor dimensions follow the outer Android X root while preserving compositor PID/start time; original rotation settings restored | Existing disposable guest; dock, pointing hardware and physical sensor behavior remain separate |
| Android extractor probe | Actual APK43 `AssetExtractor` preserves archive execute classes and executable hard-link copies, keeps private executables private, and writes completion marker | Small archive fixture; the later APK47/48 runs establish full-image extraction separately |
| Final-bundle migration APK44/46 | Existing document URI acquired; incompatible-root document access rejected; restart gate survives an app force-stop/relaunch; after real Android reboot, cancelling the copy durably rejects the clone, stops workers, preserves source hashes and prevents automatic retry | The run stopped at the retry UI automation. Package-install cancellation, successful migration retry, the persisted-URI save and migrated-version reset are still unverified for this final bundle |
| RC2 signed host migration | Old-image fixture upgrades from 556 to 656 packages; dependency/graphics/user-ELF checks, browser/GTK defaults and user-file preservation pass | Emulated fixture; normal Android RC2 migration and lifecycle gates remain |
| APK38 RC2 fresh image | New isolated guest extracts and boots; exact 656-package/hash/provider checks, GTK, PRoot, WebGL1/2 and close, terminal, Omaview and apps pass; shell PID stable throughout | Normal Android migration/cancellation/reset and physical input gates remain; fresh launch is not a benchmark |
| APK37 reconciled build | Existing disposable guest boots; 655-package/hash/provider checks, GTK settings/render/close, PRoot, browser WebGL1/2 and close, terminal, Omaview and applications pass; shell PID remains stable | Fresh extraction, migration and physical input coverage remain separate; this launch is not a benchmark |
| APK36 | Android ClipboardManager ↔ Wayland Unicode/multiline; GTK and Qt 6.12.1 Wayland paste/key input and normal/password/button focus | Earlier artifact; actual IME composition/visibility untested, XWayland crash subsequently repaired |
| APK36 mobile startup | Same-guest ABBA mean 19.774 → 17.546 s; complete hook 1.576 → 0.365 s | About 1.2 s directly attributable; remaining observed difference not credited without more samples; not an old/new full-stack comparison |
| APK32 integrated suite | GTK settings/render/close, PRoot lifecycle/root paths, browser WebGL1/2 and close, terminal/Omaview/app checks; stable shell PID | Earlier artifact than APK36 |
| APK25 fresh install | Isolated extraction and desktop, browser first-page WebGL and titlebar close | Earlier image; final-image evidence is in APK47/48 above |
| APK24 normal migration | Signed 556 → 655 upgrade after real boot boundary; confirmed desktop, preserved documents/autostarts and unchanged source home/package DB; subsequent relaunch | Latest bundle/host needs final lifecycle test |
| Host migration fixtures | Protected packages/providers, user files/ELFs and staged failure recovery | Not a substitute for Android cancellation/reset/document-handle tests |

APK43 SHA256:
`14b7e0796bc278a807fd6d4d4826b0578108b639b48ad868784874f38cd72c0e`.
Integrated image SHA256:
`c7936a230f4f102d38d2be58eacc18656ed71aca94846c7319e8eb63fe3f7644`.

APK48 SHA256:
`b72079551fef473ac04baa808073789bdf35614d8c232017e3731b9050f6a4d4`.
APK47 SHA256:
`0cad479aa236bf6f924647d3033aa80c7d32fb436d5649f49db54a7ac7850601`.
These local review APKs use an isolated guest name. Both carry the integrated
image above and the same nine verified payload assets as the migration-test
APK46 (`2ce10498c9d117f7d846c37633d1b6fa6df214a7cbbd0ce61a6be627476de7b2`).
The fresh-image and reset runs each restored the exact reference APK and
verified all 634 original configuration files unchanged.

APK49 was superseded without a device migration run. APK63 was the later RC2
migration candidate, built from the same complete images as APK62; RC3
superseded it before installation. Their historical identities are below.

The retained RC2 fixture was originally extracted by the old code. Its two
XWayland executables were checksum-verified and given the execute bits produced
by the newly tested extractor; their contents were unchanged. This preparation
is distinct from a new full-image extraction. The actual Android extractor was
verified separately using an instrumentation probe against the installed APK.
The cursor/input run restored the original clipboard. The cursor/input,
application and platform runs each restored the exact reference APK; all 634
checked original configuration files were unchanged. Desktop, browser and application captures
were reviewed. The platform run also verified guest-to-Android and Android-to-guest
shared-storage writes with a uniquely named disposable text file and both
portrait/landscape geometries. Original Android rotation settings were restored.

APK38 SHA256:
`6bdae52f9e72fffe98911abc67422e87872de92abb8af988149ec888df7e65df`.
Image11 SHA256:
`45aa03dfafc3b902aae9a1507f94a3e1ee302d8da4716f756b64b315dfe85381`.
After APK38, the exact reference APK reached fresh readiness and all 634
checked original configurations were unchanged. Desktop and browser screenshots
were reviewed. This test used a new isolated guest and did not reboot the tablet.

APK37 SHA256:
`24c31fc1989d7394061eb40b390aef6e20ff856706d3e2a36ce6ab2118c9edfc`.
After APK37, the exact reference APK was restored and reached fresh readiness;
all 634 checked original configuration files were unchanged. Desktop and browser
screenshots were reviewed. No tablet reboot was performed for this reconciliation.

APK36 SHA256:
`b4b7b1d2a5676f56435f399e3a1f39df5a12b58e4b1f29c105719edd4e3ba18a`.
It is an isolated test-distro APK, not a distribution build. Normal migration24
took 578.155 s through readiness (556.645 s migration + 21.510 s launch).
After the final test36e failure, the exact reference APK and original text
clipboard were restored; all 634 checked original config files were unchanged.

## Composed input follow-up

The input bridge now passes the real Android InputConnection suite in XWayland
and native Wayland, including Chinese/predictive preedit, emoji deletion,
password flags, native caret movement, stale-focus rejection, receiver recovery,
long Unicode batches and Ctrl+A. The user confirmed Chinese candidate selection
and English predictions in Samsung Keyboard, plus Bluetooth keyboard/mouse use. See [exact artifact identities and validation limits](ime-bridge-validation.md).

## Review order and merge conditions

[PR #72](https://github.com/zweck/omdroid/pull/72) has merged. Review and land
[Termux app #1](https://github.com/zweck/termux-app/pull/1) and
[Termux X11 #2](https://github.com/zweck/termux-x11/pull/2) before this PR, then
the startup-cover follow-up #83. The changes from #84 and #85 have already
landed on main and those PRs are closed. Both dependency PRs are open for review. All
checks must pass on each final head. The December 3 reconciliation includes
main's keyboard/panel layout policy, layout pin and image delta overlays.
Unknown or changed image bases require staged migration and cannot overwrite an
installed guest. Same-base deltas use the exclusive runtime gate and block new
writers until complete. No delta assets are shipped by this RC3 candidate.
The bwrap shim reaches both fresh images and APK-updated guests through a shared
installer; uv remains supplied by the signed package cohort.

Both app flavors pass lint and 597 unit tests each (one conditional payload
skip); embedded X11 passes 63 tests and all 15 guest harnesses pass. The
reconciled APK75 repeats all 64 Android composition cases. The actual Settings
layout control writes all three modes to the selected test root and restores
its original pin; the extraction stamp and original configurations are preserved.
Guest bwrap execution, uv 0.13.12, DNS/TLS/HTTPS and Wi-Fi association pass.
The device test caught the absent `cmp` utility in the new bwrap installer;
APK76 uses the already-available SHA-256 tool instead. Both APK76 flavors build
and verify all 146 packaged overlay entries. The installed desktop APK76 boots
without a reboot, preserves the original image stamp and all 634 checked
original configurations, and passes two idempotent packaged-installer calls
while retaining the real bwrap binary. Samsung Keyboard is selected and the
temporary input method has been removed. The candidate remains installed in
the separate test guest.

The Install > AI follow-up reproduced a second RC3 launcher path:
`omarchy-launch-floating-terminal-with-presentation` passes
`-p OOMPolicy=continue` to `uwsm-app`. The base image shim treated `-p` as the
executable and failed before opening a terminal. The APK-managed shim now
consumes unit properties under PRoot and preserves child arguments/status;
native UWSM receives its original arguments. Fresh-image packaging and session
startup share an installer that adopts only the exact known image shim or its
owned link, preserving custom launchers. Four regression tests cover arguments,
errors, child status, and conservative/idempotent adoption.

Both APK77 flavors pass lint, 597 unit tests each (one conditional skip), and
verification of all 148 overlay entries. They were built from
`5a585c2e5724a53eb99ed54a10a1672ed824bd3e`:

| Artifact | SHA-256 |
|---|---|
| Desktop APK77 | `e038a03ced1e48552d42788b46a7d5ae4e3a643b3a315ba64c202571fea45cd0` |
| Agent APK77 | `a8a26fbb514ed85b61a655d48377e07738291e2b032df62bf7b46bcad9d136f3` |

The installed desktop APK77 preserves the active RC3 guest, image stamp and
all 634 original configuration hashes without an Android reboot. Its actual
floating presentation terminal runs as the desktop user with a TTY; both AI
installers reach `sudo pacman` with their expected package names. The probe
intercepts package installation, so this validates menu-to-installer routing,
not completed Codex/ChatGPT installation or account sign-in. Repeated shim
adoption preserves the link. The guest images and native libraries match APK76;
the active RC3 guest remains installed at the user's request.

The agent-picker follow-up exercises a different route: its install progress
runner attaches a PTY to stdout but supplies `/dev/null` on stdin. That selects
native `pkexec`, which fails with `pkexec must be setuid root` under Android
PRoot. The managed curated-package wrapper now calls Omarchy's normal installer
and existing guest broker. It preserves package verification, deferred queues
and failure status; native sessions still use the original helper. Managed-link
adoption, custom-launcher preservation, cache invalidation and opt-out restoration
are covered alongside the exact PTY/null-stdin combination.

Both APK78 flavors pass lint, 597 unit tests each (one conditional skip), and
all 149 overlay entries are verified. Source: `a07a7f20010142f65c9fca8d79b0372f5d8c279a`.

| Artifact | SHA-256 |
|---|---|
| Desktop APK78 | `7d106bac16d68a6e9ab4f5d7835ab30416b2bf0c3d18537e6b189cb44a699955` |
| Agent APK78 | `74ca3f037566bf1d5e49e880cdfe524c95cda5ca7d092c54055fc4a611f47193` |

On the tablet, the actual upstream picker install function successfully installs
`openai-codex 0.173.0-1` in 11.9 seconds, and the native CLI reports
`codex-cli 0.173.0`. The package-presence check passes; no other package changes.
The harness stops before account sign-in and the execution-consent marker is
unchanged. ChatGPT's actual presentation installer still reaches its expected
package command with installation intercepted. The APK/overlay identities,
active RC3 guest, image stamp, stable compositor and all 634 original
configuration hashes are verified; Android was not rebooted. APK78 remains
installed with Codex available. Full ChatGPT installation is not claimed.

The user confirmed Samsung predictive/Chinese input and Bluetooth keyboard/mouse
use on APK74, then external-display output, docked input, return after undocking,
and audible speaker output on APK75. The dock test retained the same compositor
PID/start time with no crash. These are physical observations, not inferred from
injected keys or source tests. APK76 changes only installer idempotence, with
identical executable input behavior and native libraries; see
[artifact comparison and input evidence](ime-bridge-validation.md).

The code and hardware gates are complete. Maintainers must review/land both
submodule PRs, preserve or refresh their exact pins, and require green checks on
the final parent head before merging. All three PRs are open for review.

The controlled full-stack comparison is complete and exposes a startup
regression: median 13.720 → 20.682 s (50.7% slower). This remains a known
limitation for review. Follow-up Perfetto measurements locate most additional
work in compatibility-directory loading; the measured native fix in #85 is
preparation tooling and is not activated in this APK. The independent cover
and icon results in #83/#84 must not be added together.
See [the full method and samples](mainline-startup-comparison.md).

Input consistency and final full-image extraction/fresh-guest reset are now
verified. Review the implementation in the
[graphics build](../../rootfs/graphics-runtime/README.md),
[PRoot build](../../rootfs/proot-runtime/README.md), and
[migration design](../../rootfs/guest-update/README.md).
Production signing-key selection and regenerated distribution inputs remain
release requirements; the local test key is not a distribution approval.

Large generated rootfs/bootstrap/desktop/update archives and local signing keys
are not in Git. Rebuild with the documented package/image tools and reviewed
signed graphics inputs. Checked-in manifests identify the tested local inputs;
they do not distribute the local review APK or authorize a production signing
key. Raw tablet traces, clipboard contents and user configuration are not
published with this review.

The parent uses project-owned `zweck/termux-app` and `zweck/termux-x11` URLs,
with pins `c8e3f7a8fa531399e34d6579d58120b6a361f4e1` and
`10bbe3b32720c378a54524b1b7af751066c92ca3`. Fresh-repository fetches verify
both exact pins from those URLs. Maintainer review and landing of the two
dependency PRs remain prerequisites.

## Review follow-up

See [toolchain and dependency review](mainline-toolchain.md) for the explicit
Gradle/AGP/Kotlin/NDK update, upstream submodule PRs and their remaining landing
gate. The RC2 application flavors passed lint and 554 tests each (one skip
each). At the RC3 implementation head `4897d436`, both application flavors
pass lint and 560 unit tests each (one existing skip in the local payload
build), with 54 X11 tests and 145 terminal tests passing. Both production
images and APKs have been rebuilt and validated. All 39 Agent startup harness
groups pass, including offline bootstrap, reuse, partial-environment retry
and nonfatal bootstrap failure.

The AT-SPI launcher uses its supported `--launch-immediately` argument and
explicitly selects dbus-daemon so registry activation does not require systemd.
A real private-bus test verifies registration enables accessibility on AT-SPI
2.62.2. Removed flags and the obsolete screen-reader property are documented in
[the accessibility startup contract](ime-text-focus-host.md).

Graphics package `20261202-1` removes personal source paths from aquamarine
and the RC2 cursor without changing their source behavior. The latest hashes
are in the graphics manifest and runtime properties; the package `20261130-6`
and APK identities above remain the historical device-tested artifacts.
Full host/QEMU tests and API/ABI probes pass for the rebuilt binaries.
APK62 now validates the rebuilt desktop package on Android, as recorded below.
The headless integration fails closed for incompatible/unconfirmed roots;
standalone Agent migration has no independent UI yet.

Complete-image validation found two additional integration faults. The native
overlay now merges directory contents into the signed package's existing
`bin`/`lib` trees, checking that shared native binaries match first. Package
`20261202-2` adds the relocated Vulkan descriptor without changing the 15 ELF
payloads. Agent pruning removes desktop hooks and editor theme examples while
retaining license notices. Both image variants first build the pinned desktop
payload because package migrations read its scripts; Agent builds therefore
need the desktop source cache and incur that packaging step before pruning.
Regression checks cover these actual packaging paths.

A first model download now extracts and validates a fresh guest before writing
model files. Both launchers share that initialization gate; another extraction,
model writer, migration or reset cannot enter concurrently. Interrupted fresh
extraction can retry, while an installed incompatible or unconfirmed guest
still requires migration. Five new unit tests cover these cases. The local
build and install helpers also use the product-flavor APK path and report both
flavors' test results, failing instead of accepting missing reports.


## RC2 complete-artifact validation (historical)

Those RC2 APKs preserve then-current main's Omdroid version 31 / `0.0.31-alpha` and Agent version
33 / `0.1.4-alpha`, including the root-tool approval UI and image stamps from main at `94c6510`.
These test APKs were built from `f00d230`; later evidence-only edits do not
change their source or artifact identity.
The local test builds change only the guest selector to isolate all writes.
Both full images were generated through the production signed-package pipeline;
all 142 APK overlay manifest files and flavor-specific assets were checked.
The final AI-only desktop image repack preserved every other member's bytes,
modes and links, and the headless verifier resolves the bundled Vulkan driver
and its dependencies while rejecting desktop programs.

| Artifact | SHA-256 |
|---|---|
| Desktop image | `fecf390938688feead220ced462e39f2d5bfde93b4c1733dbf9d81fa3a034818` |
| Agent image | `57c96249c2fa836716bd117db23bd4b3b7e490493c48bb39e4be143ef5b34b3a` |
| Desktop test APK62 | `78109ed36dfc7dedb4a5658dc0a8a686d4eed0f6dc63dc7f24f4d267bd278102` |
| Agent test APK62 | `6f209f95be7e14345b8a0c90c86357a6b80078eb355352d3bdec428500d2876c` |
| Migration test APK63 | `7b19ce32e08da92595d74d58d505e72ac545b6a19731fdc3fe45c6fc0ad0271e` |

Desktop APK62 passes on a fresh disposable guest and again after the production
factory reset: exact 656-package, signed-runtime, provider and default checks;
GTK/Papers rendering and close; browser WebGL1/2 and close; terminal input,
Omaview and application launches. The main shell process remained unchanged
through the application sequence. The launcher scroll/insets/retry touch test
also passes. Desktop and browser captures were reviewed. The production reset
records versionCode 31, asset `rootfs.bin` and the exact image digest in its
extraction marker. The prior APK58 run separately verified Android Back
dismissed the keyboard and restored the browser viewport.

The reset image in APK62 passes three XWayland cursor hide/show, config-reload and
application-relaunch cycles without changing compositor PID/start time or
creating a crash report. Android-to-Wayland and Wayland-to-Android Unicode and
multiline clipboard transfers, X11 paste and key input, normal/password/nontext
focus, and password purpose all pass. XWayland execute bits match the image
without repairs. The updated helper verifies version 31. The successful run
restored the original clipboard.

Samsung on-screen keyboard taps (including Backspace correction and space)
produce the exact expected text. Android reports the input view started while
typing and stopped after Back. Some captures show a black key area while a
later settled capture shows the keys; physical appearance still needs an
on-device check. This does not validate predictive or non-Latin composition.
Bidirectional shared-storage writes and portrait/landscape resizing pass with
the same compositor PID/start time; original rotation settings were restored.

The exact reference APK, a fresh desktop ready marker and all 634 original
configuration hashes were verified after the complete APK62 desktop/reset,
clipboard/cursor and both keyboard/platform runs. No Android reboot was
performed for these checks.

The RC2 migration APK63 was built and signed but superseded before installation by RC3. Earlier read-only preflight
confirmed the retained disposable migration ledger and source documents; free
space must be rechecked after the latest fresh-image tests.
Final-cohort cancellation/retry, persisted document saves and migrated-root
reset still require the separately approved boot boundary; they are not covered
by fresh-guest reset. Predictive/non-Latin IME composition and physical keyboard
visibility, physical peripherals, audible audio and radio join/pair behavior
remain separate checks.

Main's image-stamp integration records provenance for first extraction and
staged host runtimes. Production refuses an existing marker before opening an
image asset; installed guests retain signed staged migration and managed
overlay updates rather than in-place archive replacement. Fifteen additional
tests cover image stamps, existing-root protection and interrupted extraction.

Agent APK62 starts successfully after the X11 context-identity fix, extracts
its fresh headless image on the first model download, records the exact image
stamp and completes a 2B model download. Native Python/TLS, Vulkan loader and
ICD, root-broker and sudo-link checks pass under Android PRoot. The download
finished before the cancellation control was exercised, so this does not
validate download cancellation. The fresh test app was removed and the exact
reference APK/configuration hashes verified afterward. A second fresh Agent
run also starts the real engine on the Turnip Adreno 730 device, reaches both
engine and proxy readiness, and returns `OK` for a bounded synthetic completion.
The UI Stop action succeeds; test-only forwarding and the fresh app are
removed, then the exact reference APK, fresh desktop readiness and all 634
configuration hashes are verified.

Build-chain failure-path checks verify assemble/test failures preserve their
exit status and diagnostics, missing optional log matches do not abort a
successful build, and missing flavor reports fail explicitly. A combined local
merge of #71 and #83–#85 builds the patched desktop payload and passes cover,
icon, wallpaper, portal and native-overlay checks; this is not a combined-device
performance claim.
