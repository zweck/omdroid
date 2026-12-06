# Startup regression: scheduler evidence and optimization queue

Measured 2026-12-02 on the same tablet and retained disposable guests used for
the [whole-stack comparison](mainline-startup-comparison.md). The earlier
untraced comparison measured 13.720 s versus 20.681 s median handover. The
scheduler traces below locate most of the additional work in main-shell startup;
they do not identify a particular C++ function as its cause.

## Controlled capture

The order was older/RC2/RC2/older, one trace per block, with a discarded warmup
after each APK change. Both stacks used mobile UI, 2800×1752, scale 2, warm
filesystem caches, and process-cold launches. Every launch reached the actual
ready marker; none migrated a guest or used timeout handover. Android thermal
status was 0 before and after every capture. No Android reboot was involved.
APK hashes and source revisions are in the whole-stack comparison above. This
measures those artifacts, not a new APK built from the subsequent PR feedback
changes.

Perfetto recorded scheduler switches/wakeups, process creation/exit, CPU
frequency/idle, process metadata and Android logs for 35 seconds, starting two
seconds before launch. The 256 MiB ring buffer retained the complete window in
all four accepted captures. The SQL checks data-loss counters **and** overwritten
and discarded buffers: Perfetto reports some overwrites at informational severity.
Earlier 64 MiB captures lost the beginning of RC2 startup and were excluded.
A separate native sampling attempt produced no usable callstacks and did not
reach real desktop readiness; it was excluded too.

The window begins at the launcher's elapsed-time origin and ends at its first
real ready-marker log. Process birth timestamps divide that window at Cage,
Hyprland and the main Quickshell process. These are chronological intervals,
not a complete dependency graph. Scheduler CPU time is clipped to each interval
and includes only the app UID. CPU sums across cores can exceed elapsed time.

| Interval | Older mean wall (s) | RC2 mean wall (s) | Difference (s) |
|---|---:|---:|---:|
| Host and guest preparation | 1.962 | 2.296 | +0.334 |
| Cage start to Hyprland start | 0.344 | 0.433 | +0.088 |
| Hyprland start to main shell start | 0.825 | 1.668 | +0.843 |
| Main shell start to ready | 9.611 | 17.169 | +7.558 |
| Total | 12.743 | 21.567 | +8.824 |

The four traced totals were 13.228, 21.053, 22.080 and 12.258 s. These two
samples per stack locate work; the earlier six untraced samples per stack remain
the handover benchmark. Instrumentation and run-to-run variation prevent treating
these two sets of totals as interchangeable.

Within main-shell startup, total app CPU increased from 15.746 to 28.294 CPU-s,
and PRoot alone increased from 6.447 to 12.911 CPU-s. The main Quickshell thread
had a mean 63,002 traced-stop intervals on the older stack and 149,950 on RC2
(2.38×). State `t` is a tracing stop, not disk I/O; interval counts are a proxy
for tracing activity, not an exact syscall count. The main thread spent only
about 30–35 ms in state `D` in these captures. More work through PRoot is a
stronger lead than a claim that startup is mostly blocked on disk.

RC2 also starts a separate animated cover and scans the system icon tree three
times before readiness. The cover used 0.362–0.382 CPU-s and the three system
icon `find` processes used 0.453–0.485 CPU-s per capture, excluding their share
of PRoot and shell work. Neither observation alone proves a wall-time saving.

## Optimization queue

Each runtime change belongs in a separate follow-up PR and needs an isolated
same-APK comparison. Do not infer gains by adding CPU durations to wall time.

| Order | Change | Evidence and acceptance criteria |
|---|---|---|
| 1 | [Skip the separate guest startup cover on Android](https://github.com/zweck/omdroid/pull/83) | Android already keeps its launcher visible until the desktop is ready. Remove this extra process and its socket wait, preserving media, bar/plugin and two-frame readiness. Compare actual handover and scheduler traces; retain native cover behavior. |
| 2 | [Coalesce icon refresh requests](https://github.com/zweck/omdroid/pull/84) | Three full system icon scans occur during startup. Route initial loading, app-list notifications and consumer requests through the existing debounce. Changes during a scan must queue a later pass; installs, removals and theme changes must still appear live. Measure scan count as well as handover. |
| 3 | Reduce QML loader filesystem work | Highest-priority lead for the remaining regression. The pinned Quickshell load patch scans the parent directory of every intercepted local QML file; its scanner checks a vector of `QDir` values. Measure filesystem operations and test a path-cache fast path while preserving directory aliases, reload behavior and dynamic plugins. The diagnostic below isolates the compatibility-loading mode; the native fast path now has a matched ARM comparison in [PR #85](https://github.com/zweck/omdroid/pull/85); package activation remains pending. |
| 4 | Consolidate nonessential package queries | Several `pacman` processes overlap shell startup. Identify consumers and cache invalidation first; preserve correct versions after upgrades and avoid delaying useful app behavior merely to improve the ready timestamp. |
| 5 | Isolate the compositor interval | About 0.84 s of traced regression precedes the main shell. Compare the graphics and host-runtime changes independently without mixing ABI cohorts. |

For the loader investigation, the pinned
[Quickshell packaging patch](https://github.com/omacom/omarchy-pkgs/blob/ba8cd4d884193a187bcc4f695488c78b2d8e0fa3/pkgbuilds/quickshell/load_qtquick_611.patch)
rewrites unversioned QtQuick imports to 6.11 to avoid the new `Color` singleton
collision. Removing its pragma is not a compatible fix: dynamic user plugins
still require that behavior. Prefer a corrected upstream package when available.

## Loader isolation: diagnostic, not a shippable workaround

A second same-APK experiment changed only the root QML file by removing
`//@ pragma OmarchyLoadPatch` in the disposable guest. All other desktop files,
including the cover and icon-scan behavior, stayed at control. This is safe only
as a controlled diagnostic: the bundled imports are already versioned, but
arbitrary dynamic user plugins may still need the compatibility rewrite.

The order was control/diagnostic/diagnostic/control, with an excluded warmup
following each switch, one untraced launch and one 256 MiB scheduler capture per
block. All four launches reached the real ready marker at the fixed geometry;
all four traces passed the complete-window/loss checks. Thermal status was 0 at
all block and trace checkpoints. Screenshots retained the expected mobile
wallpaper, status bar and dock; no QML TypeError or ReferenceError appeared in the
diagnostic shell logs. This is not validation of arbitrary plugins or interactions.

| Mode | Untraced handover (s) | Traced main-shell phase (s) | Main-thread traced-stop intervals |
|---|---|---|---|
| Compatibility loading enabled | 20.771, 20.630 | 17.510, 16.356 | 149892, 149866 |
| Diagnostic: compatibility loading disabled | 11.709, 11.594 | 7.494, 7.523 | 24356, 24451 |

The observed untraced difference is about 9.05 s (43.7%), with only two samples
per mode. Main-shell PRoot CPU averaged 12.793 versus 5.676 CPU-s. This isolates
a large cost to the compatibility-loading mode on this guest, rather than
proving that the entire cost is in one function. The pragma was restored; it
must remain enabled in a compatible fix. [Per-run measurements](startup-loader-isolation-metrics.json)
include trace identities. The reference APK and all 634 original configuration
hashes were verified after restoration.

A local probe of the actual pinned scanner, with the compatibility patch applied,
provides a narrower lead. For 4,000 directory-scan requests over 100 directories,
the original lookup made 414,400 `statx` calls on host Qt 6.12.1. Trying an
identical-path match before the existing filesystem-aware `QDir` equality
fallback reduced this to 10,400. Both variants passed the same harness for aliases,
name filters, fresh-generation reload and QtQuick import rewriting; the changed
scanner also passed that harness under AArch64 emulation. These synthetic counts
are not Android startup measurements. [PR #85](https://github.com/zweck/omdroid/pull/85) now includes the narrower fix,
a pinned builder, six untraced samples per rebuilt ARM variant, and four
scheduler-only captures (one after each ABBA block, two per variant). With the
compatibility mode enabled in both, median handover was 20.583 s for control and
12.767 s with the fix (38.0% lower). Its separate report identifies the exact
binaries and confirms fewer tracing stops and lower PRoot CPU time. Package
integration and complete APK validation remain gates; the native fix is not yet
activated in the runtime. The upstream
[contribution policy](https://github.com/quickshell-mirror/quickshell/blob/master/CONTRIBUTING.md)
requires a responsible human to submit the change with a human-authored description;
no automated upstream submission has been made.

## Reproduce the analysis

Use the checked-in [Perfetto config](tools/startup-perfetto.pftxt) with
`record_android_trace`, start the intended APK after two seconds, and retain its
launch/readiness logs and before/after thermal status. Capture only a disposable
guest with a known artifact identity and a restoration plan. The config does not
install an APK, alter a guest or reboot a device.

With Perfetto trace processor v59.1:

```bash
trace_processor query --no-agent -f docs/omarchy/tools/startup-perfetto.sql startup.pftrace > scheduling.csv
```

Reject captures with missing or multiple start/ready markers, an ambiguous app
UID, any `trace_loss` row, or incomplete phase coverage. The accepted
[aggregate measurements](startup-perfetto-metrics.json) include trace SHA-256
identities, per-phase wall/CPU time and main-thread states. Raw traces and logs
remain local because they contain device paths and unrelated process metadata.

After each experiment, the exact reference APK and rotation settings were
restored and all 634 original configuration file hashes verified. This is one
tablet; no cross-device performance claim follows from these samples.
