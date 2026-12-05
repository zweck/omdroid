# Startup performance and ownership

Measured on 2026-11-29 on the ARM64 tablet running the pinned Omarchy 4.6.0-rc1
development APK, in desktop mode at 2800×1752 and scale 2 with the KGSL backend.

## Where the changes belong

These fixes belong to **Omdroid**. They change the Android guest's setup scripts,
which upstream Omarchy does not execute:

| Change | Owner and reason |
| --- | --- |
| Read clipboard process arguments with Bash `mapfile` instead of spawning `tr` per process | Omdroid owns this Android/X11/Wayland clipboard bridge and its lifecycle. |
| Write hook status to both logs with built-in `printf` | Omdroid owns the completeness hook; extra process creation is expensive under PRoot. |
| Remove the blocking diagnostic `gdbus GetAddress` call | Omdroid starts its own accessibility bus without systemd. Its existing focus watcher already resolves the address asynchronously, subscribes to focus events, and retries if necessary. |
| Timestamp the existing startup trace and add a log-based benchmark | Omdroid owns the Android launch/readiness contract and device tooling. |

Clipboard cleanup deliberately matches the exact configured bridge script path
as the Python process's second argument. An argument that merely mentions the
path is never sufficient. Orphans launched from an older or different script
path are consequently left alone; a moved bridge is not inferred by its basename.

Both `start.sh` and `complete/session-start.sh` are delivered to existing installs
through the APK guest overlay (`complete/**` is included by `syncGuestOverlay`).
Repacking the rootfs keeps fresh installs consistent; it is not required to replace
an existing install's guest image to receive these hook changes. The final-APK
manifest verifier checks that the completeness hook is actually packaged.

The shared shell is a separate profiling target. A defect in its QML, plugin
loading, or generic launch scripts would belong to Omarchy after reproduction
and validation there. A bottleneck inside Qt, Quickshell, Hyprland or PRoot may
instead belong to that dependency. Slow execution under PRoot alone does not
establish a bug in Omarchy.

The current upstream input watcher already uses NUL-aware Bash `mapfile` for its
process scan, so it does not need this particular fix. Checked against upstream
`quattro` commit `02aa81bf412f76e83a961cb17f3f11fe7ae5b373`:
[InputDevices.qml](https://github.com/omacom/omarchy/blob/02aa81bf412f76e83a961cb17f3f11fe7ae5b373/shell/Commons/InputDevices.qml).
No shared Omarchy source patch is part of this performance change.

## Measurement

The baseline spent approximately 0.5 seconds in Android preparation and the
remainder starting the guest. Timestamped tracing located 1.3–2.0 seconds before
the session bus/compositor launch; the completeness hook accounted for
0.7–1.2 seconds of that setup time. The unchanged desktop payload check took
only a few milliseconds, so replacing it with weaker update checks is unwarranted.

`startup-benchmark.py` reads the existing launcher timestamps from a continuous
logcat stream. It measures from `LauncherActivity` creation to successful display
handover, retaining the drawn-desktop readiness requirement. It does not poll
guest processes or run display probes during the timed interval. Guest traces
are collected afterwards. Unlike `coldstart.sh`, these phase measurements do
not have the approximately two-second resolution of repeated display probes.

```sh
TABLET_SERIAL=<serial> python3 docs/omarchy/tools/startup-benchmark.py \
  --runs 5 --output /tmp/omdroid-startup-results
```

Every run force-stops and opens Omdroid. This is an app-process cold start with
filesystem caches retained, not a device reboot or first-time image extraction.
Raw logs stay outside the repository. The performance patch can be applied
independently of the pinned-desktop upgrade; device validation uses both together.

## Results

Five original-build samples, including a return to the original APK between
candidate runs, compared with five final-build samples on the same tablet:

| Build | Handover samples (ms) | Median |
| --- | --- | --- |
| Original | 5914, 5890, 5337, 5533, 5930 | 5890 ms |
| Optimized | 5517, 5116, 5315, 5357, 5478 | 5357 ms |

The median improved by **533 ms (9.0%)**. The ranges overlap; this is a modest
device-specific gain, not a promise for all Android devices or native Omarchy.
An intermediate candidate reached 4506 ms once, but that best run is not used
as the claimed improvement.

Validation: all five final starts reached the ready marker and display handover;
the post-run geometry probe passed. The accessibility watcher subscribed to
focus events in all five runs, and the final clipboard bridge was alive.
The hook regression suite passed, including cleanup of an orphaned bridge whose
path contains spaces and preservation of unrelated/reused PIDs. App lint had
zero errors and 41 warnings; both JVM variants passed 348 tests with one existing
asset-dependent skip each on the combined 4.6 development build. The fresh
rootfs was repacked from the same overlay before building the tested APK.

## Incremental preparation and immediate handover

The next pass keeps the drawn-desktop contract and the pinned payload intact:

- Gradle generates `guest-overlay.manifest` from the exact packaged overlay.
  Startup hashes every installed target, opening/decompressing an APK asset only
  when repairing a missing or changed file. Same-size edits with unchanged mtime
  are detected; replacement bytes must match the manifest before atomic rename.
- `complete/setup-cache.py` caches successful persistent compatibility setup for
  pinned desktop images. Every call hashes
  the relevant small configuration/state/helper files and checks managed links,
  switches, command availability and the platform marker. Changed inputs or
  outputs rerun the original setup. Failures are never cached. Legacy images and
  mobile UI discovery keep their full setup path. `OMDROID_SETUP_CACHE=0` opts out.
- Desktop UI preparation skips JSON/Lua rewriting when no mobile state needs
  restoring. User edits are preserved; escaped JSON still takes the full parser path.
- Clipboard cleanup/start and all keyboard sensors still run every session.
  The plugin index is still rebuilt in the cleared runtime directory.
- Android reuses the service's existing runtime-directory observer for ready-marker
  notifications. It keeps the old polling fallback without making keyboard focus
  and readiness compete for the same native watch.

Mobile mode updates its marked `looknfeel.lua` block in place and leaves an
unchanged file untouched. Moving that block to the end on every launch made
the completeness helper move its own block afterward, invalidating the
content-based setup cache on every mobile start. User rules retain their
position relative to the mobile block; animation changes replace only that
block, and desktop mode removes it. The regression suite exercises the real
UI and completeness scripts together, including user edits and mode changes.

Regression checks: `test_setup_cache.py`, `complete-hook-test.sh`,
`mobile-ui-test.sh <looknfeel.lua>`, `GuestOverlayTest`, and the existing readiness
decision tests. `python3 docs/omarchy/tools/verify-overlay-apk.py <apk>` verifies
manifest coverage and every packaged asset checksum before installation. The local
build-chain script runs this check too.

### Tablet results, second pass

Same SM-X800 tablet and pinned 4.6 payload, force-stopping the app between runs.
These times start at `LauncherActivity` creation and end at display handover;
filesystem caches remain warm. The baseline already includes the first pass above.

| Build | Handover samples (ms) | Median |
| --- | --- | --- |
| Before this pass | 5299, 5906, 5114, 5291, 5738 | 5299 ms |
| Final APK, repeat starts | 4345, 5031, 4220, 4836, 4312 | 4345 ms |

This pass saves **954 ms (18.0%)** at the median on this tablet. Do not add the
percentages from the two passes: they used separate baseline samples.

| Phase, median | Before | Final |
| --- | --- | --- |
| Overlay verification | 304 ms | 77 ms |
| Guest setup before session-bus/compositor launch | 1836 ms | 952 ms |
| Compatibility hook (included in guest setup) | 1041 ms | 315 ms |
| Desktop UI preparation (included in guest setup) | 227 ms | 181 ms |
| Ready log to host detection | 55 ms | about 0 ms |

The final five ready-log deltas were 0, 0, 1, 0 and 1 ms. These are timestamps
around the marker write, not a precise measurement of inotify delivery latency.
The old 200 ms polling fallback remains for missed events and session death.

The cache-populating launch on the preceding candidate took 5742 ms; the first
launch after installing the final APK took 4659 ms with that cache already valid.
Both are excluded from their repeat-start sets. Updates, changed settings and
repairs still pay for setup once. The preceding candidate's five repeat starts
had a 4517 ms median, illustrating normal run-to-run variation.

All final starts reached the ready marker and handover. The display geometry
probe passed; atomic cursor-focus changes still reached the shared host observer
after handover, and the clipboard process remained alive. The 22 sampled Android
preferences and Hyprland/Omdroid/shell configuration files matched the pre-update
backup byte for byte. The pinned desktop payload SHA-256 stayed
`f6dc4da4992fd6df14fd8952c068e680b05975802a30b926ee4d79bef19d4422`.
The final APK SHA-256 is
`785d0eec1ab1231e8b4958082f7f8fd0d94dba8cd251bfec5c3b3bc1877c02f3`.

Validation: seven setup-cache/UI cases, the complete-hook and mobile-UI suites,
all 113 packaged overlay checksums, JVM tests (352 passed, one existing skip per
variant), and app lint (zero errors, 41 warnings). The guest rootfs was repacked
before building the final APK; existing app data was retained.

## Queued: shell initialization and first-frame profiling

Status: queued at the user's request; separate from the preparation changes.

- [ ] Timestamp Quickshell launch, configuration loaded, first correctly sized
  bar/background, ready marker and Android handover in the same run. Avoid
  process polling that distorts startup under PRoot.
- [ ] Profile always-loaded services and probes for unavailable Linux services
  (UPower, PowerProfiles, NetworkManager, PipeWire and polkit). Warnings in the
  existing trace are leads, not evidence that a particular probe blocks startup.
- [ ] Check QML disk-cache reuse and the pinned Quickshell's handling of
  `OmarchyLoadPatch` (the recorded binary reports an unrecognized pragma).
- [ ] Inspect work before the first frame and the already-lazy panel loaders;
  defer only work whose dependencies permit it. The shell currently uses Qt's
  software renderer even when Hyprland uses KGSL; changing that requires a
  separate compatibility experiment, not an unverified default change.
- [ ] Compare repeated cold starts and panel first-open latency; verify keyboard,
  clipboard, scale, rotation, menus and shell recovery. Publish medians/ranges.
- [ ] Keep Android adaptation in Omdroid. Propose generic shell improvements to
  Omarchy only after reproducing and validating them on native Omarchy.
