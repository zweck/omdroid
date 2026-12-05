# Whole-stack startup comparison

Measured 2026-12-01 on one Android tablet. The RC2 candidate was slower in this
controlled run: median launcher-to-desktop handover was **20.681 s**,
compared with **13.720 s** for the older stack, an increase of
**6.962 s (50.7%)**.
These results do not support a full-stack speedup claim.

| Stack | Samples | Median (s) | Mean (s) | Range (s) |
|---|---:|---:|---:|---:|
| Older stack + PR #72 | 6 | 13.720 | 13.763 | 13.261–14.574 |
| PR #71 RC2 candidate | 6 | 20.681 | 20.802 | 20.334–21.758 |

## Method

Both APKs used separate, newly extracted disposable guests, fixed mobile UI,
2800×1752 outer geometry and scale 2. Each measured launch force-stopped the
Android application, then used the launcher's phase logs through `handover done`.
Every sample reached the real ready marker with matching geometry; none used a
timeout handover or performed migration. Android thermal status was 0 at each
block's before/after checkpoint.

The order was older/candidate/candidate/older, three samples per block. A warmup
launch was excluded before the first block and after each APK switch. Filesystem
and runtime caches were warm. These are process-cold measurements from activity
creation, not icon-tap latency, Android cold boots, first extraction or migration.
The included [startup benchmark](tools/startup-benchmark.py) collects the phase
and guest logs without guest polling during launch.

| Block | Stack | Handover samples (s) |
|---:|---|---|
| 1 | Older stack | 13.894, 13.408, 13.261 |
| 2 | RC2 candidate | 20.843, 20.876, 20.334 |
| 3 | RC2 candidate | 20.478, 21.758, 20.520 |
| 4 | Older stack | 13.550, 14.574, 13.889 |

The older APK was built from `33e447a370c4c152f7e63f42287fbabcf4979cb6`
(Hyprland 0.56.1/API 0.1); the candidate was built from
`ee60bc8bd41fd84ca9d04c7827d210604a1e9f69` (Hyprland 0.57.2/API 0.2).
Only the test guest names differ from those source trees. The older image's two
XWayland executables had their declared execute bits restored after verifying
their bytes against the archive. The candidate used the production extractor's
permissions without manual repair. APK identities:

- Older: `39f5742ddb446f3ea106efe3129077b166c322fa275a9adb53dcf17fd2b7c67c`
- Candidate: `b72079551fef473ac04baa808073789bdf35614d8c232017e3731b9050f6a4d4`

## Interpretation

The Android host started each guest in under one second. The additional elapsed
time occurred between session start and desktop readiness. The logs show the
watcher waiting for shell layers; they do not isolate a particular library,
compositor, shell component or PRoot change as the cause. Earlier same-stack
hook optimizations remain narrower evidence and do not explain this comparison.

This is one tablet and six samples per stack, with no general performance claim.
The slowdown is a known limitation for review. The exact reference APK and
original rotation settings were restored after the run; all 634 original
configuration files matched their pre-test hashes.
