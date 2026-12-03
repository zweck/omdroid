# Android startup cover follow-up

The Android launcher normally covers the guest until desktop readiness. Starting
a second Quickshell solely for the guest's animated startup cover duplicates
that work. On `OMARCHY_PROOT=1`, the launcher now starts only the main shell and
BackgroundIntro completes its reveal without waiting for a nonexistent cover
socket. Media readiness, plugin/bar readiness and the two rendered-frame gates
remain in place. Native sessions keep the separate cover and its reveal handshake;
theme transitions are unchanged.

This does not alter the Android host's readiness policy, including its existing
legacy fallback and hard timeout. It does not write an earlier ready marker.

## Isolated device comparison

Measured 2026-12-02 using the exact RC2 APK from the
[whole-stack comparison](mainline-startup-comparison.md), on its disposable guest.
Only `bin/omarchy-launch-shell` and `shell/services/BackgroundIntro.qml` changed.
Their contents were checked after every block to reject launcher overwrite of the
experiment. The desktop payload SHA-256 was
`d166065c082e7556c20042e3ae380c74ea812626495c1cbc01b7a180b6785588`.

Order: control/change/change/control, three untraced launches per block, with a
discarded warmup after each variant switch. Both variants used mobile UI,
2800×1752, scale 2, warm caches and process-cold launches. Every sample reached
the real ready marker without migration or timeout. Thermal status was 0 at
every before/after checkpoint.

| Variant | Handover samples (s) | Median (s) | Mean (s) |
|---|---|---:|---:|
| Control | 20.614, 20.591, 20.472, 20.446, 20.552, 20.923 | 20.572 | 20.600 |
| Android cover omitted | 20.664, 20.039, 20.385, 20.479, 20.323, 20.358 | 20.372 | 20.375 |

The twelve untraced samples are also recorded in
[startup-cover-metrics.json](startup-cover-metrics.json), preserving block order
so the medians and means can be recomputed.

The observed median difference was **0.200 s (1.0%)** with overlapping ranges.
This is a small single-device observation, not evidence that the main regression
is resolved or a general speedup guarantee.

One scheduler-only Perfetto capture followed each block. All four retained the
complete window with no data-loss, discarded-buffer or overwrite counters.
The cover process consumed 0.379 and 0.417 CPU-s in the controls and was absent
in both changed captures. Main-shell phase wall times were 17.165/16.844 s for
the controls and 17.542/17.076 s for the change: the traced wall-time measurements
do **not** demonstrate a total startup improvement. The concrete benefit is
eliminating a redundant process and its socket retries while preserving real
readiness. The [investigation and optimization queue](startup-perfetto-investigation.md)
cover the larger remaining regression.

The test guest's original files and modes were restored. The exact reference APK,
rotation settings and all 634 original configuration hashes were verified after
the experiment. Post-readiness screenshots showed the wallpaper, status bar and
dock. This was a direct payload-file experiment, not a newly assembled release
APK or a physical interaction/audio test.

## Automated checks

The packaged launcher test checks Android/native first launch and same-session
restart. The packaged BackgroundIntro functions are exercised for blocked
media/bar/frame readiness, Android completion and native socket handshakes.
The existing background startup, startup widget and agent refresh suites pass.
Android lint and unit tests pass on the unchanged parent Android sources.

```bash
python3 rootfs/package-desktop.py
python3 docs/omarchy/tools/test_android_startup_cover.py
```
