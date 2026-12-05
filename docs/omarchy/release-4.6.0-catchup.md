# Omarchy 4.6.0 final catch-up

Updated 2026-12-04. This updates PR #71 from RC3 to the final Omarchy release
and reconciles Omdroid main through `2abf5b2`. Desktop `0.0.37-alpha` (37)
and Agent `0.1.12-alpha` (41) retain main's versions; this is not an Omdroid
release or a release-signing operation.

## Release inputs and adaptations

The annotated upstream `v4.6.0` tag resolves to
`1b37ae97a9c2f52ed8ad156182f6b6505175d10e`. The source archive SHA-256 is
`f65bb176e97f19a16b51baef2befc68c68a13b76008497997e8d6aab8eb81bdc`.
`rootfs/desktop.lock.json` records that commit, archive and source timestamp.

All eight Android/startup patches apply to the final source. Two were adapted:

- The CLI router still resolves Omdroid's launcher symlink while preserving
  upstream discovery of commands installed in the system binary directory.
- Built-in bar widgets use upstream's effective configuration snapshot, so a
  configuration change is visible before the QML binding refreshes. Custom
  bars retain the full component catalogue. Regression checks exercise stale
  bindings, newly placed widgets, pending loads, removal and custom bars.

The final source also carries upstream weather-unit fixes, agent-usage changes
and desktop fixes. The newly added Secure Boot, AMD and Xbox packages are
native hardware/boot support; Android does not run those host migrations or
install those hardware packages.

## Stable signed package set

The lock now uses `pkgs.omarchy.org/stable/aarch64` and
`arm-stable-mirror.omarchy.org/aarch64/{core,extra}`. Repository databases,
package archives, signatures and exact dependencies are frozen together.
The core/extra database hashes match the RC3 snapshot; the Omarchy database
advances. Five of the 655 official package archives change:

| Package | RC3 lock | Final lock |
| --- | --- | --- |
| alsa-ucm-conf | 1.2.16.1.r45.gd260eed-10 | 1.2.16.1.r45.gd260eed-11 |
| expat | 2.10.0-1 | 2.11.0-1 |
| folio | 0.8.1-1 | 0.8.4-1 |
| omarchy-keyring | 20251027-1 | 20261203-1 |
| omasnap | 1.26.3-3 | 1.27.0-1 |

The owned Android graphics package remains `20261202-2`, for 656 total
packages. Expat still supplies its required `libexpat.so=1-64`; no graphics
dependency with an exact-version requirement changes. The new package target
and migration bundle identities are generated with the images, so an installed
RC3 guest requires the normal staged package migration before adopting the
new desktop. A source-version edit alone cannot bypass that check.

## Main reconciliation

Main's llama.cpp backend, Unix-socket transport, model catalogue and asset gate
are retained. Both the model selection and engine selection file are written
under `GuestRuntimeAccess.withWritableRoot` into the selected confirmed guest.
The runtime mutation gate, installed-root preservation, IME bridge and both
native executable-mode repairs remain intact.

The new asset gate's former 50 MB bootstrap floor rejected this branch's
legitimate 22 MB compressed prefix. Its floor is now 20 MB, with exact byte
count and SHA-256 validation against `host-prefix.properties`. The signed
migration archive receives the same check against `guest-update.properties`.
Desktop payload checks and the Agent image verifier remain enabled.

## Dependency recheck

Both dependencies are still open and required as of this update:

| Dependency | Parent pin | Upstream integration branch |
| --- | --- | --- |
| [termux-app #1](https://github.com/zweck/termux-app/pull/1) | `c8e3f7a8fa531399e34d6579d58120b6a361f4e1` | `3e3b93a5b004dc366a5496926474221e1147f634` |
| [termux-x11 #2](https://github.com/zweck/termux-x11/pull/2) | `10bbe3b32720c378a54524b1b7af751066c92ca3` | `8f0f02e68f60fa881a4e9d20789596906e79c137` |

Omdroid main still pins the old integration commits. The terminal update
provides the current embedded modules and AGP 9 build compatibility. The old
X11 tree has `app/`, not the required `lorie/` layout, and lacks both
`CmdEntryPoint.startEmbedded` and the `ImeEditSink` composition interface.
Omarchy 4.6.0 does not supply these Android interfaces. Land both dependency
PRs before #71, and recheck gitlinks if they are squashed or rebased.

## Validation scope

- Both flavors pass lint and 626 unit tests each (one conditional skip per
  flavor). X11 passes 63 tests; the terminal emulator passes 145.
- Both debug APK assemblies pass with the complete rebuilt images and the
  asset/image verifiers enabled. Every packaged asset matches its rebuilt
  source, and all 154 overlay-manifest entries verify in each APK.

- The desktop payload builds twice with identical bytes and SHA-256
  `7d738e87fae0fe20e9a11feeeb85d00a29d857141091a6e9d1c3a068dcee85ec`.
- Both production image builds complete the signed 656-package transaction.
  The full archive contains the exact final source, runtime target and all
  locked versions. Agent pruning and its image verifier pass.
- All guest/integration commands used by CI pass, including the 15 guest
  harnesses, cursor ASan/UBSan checks and accessibility D-Bus startup. The
  pinned Quickshell scanner harness passes. The packaged CLI, current-config
  bar regression and upstream weather/bar tests pass.
- The llama.cpp integration suite passes 23 tests with its optional real-model
  test skipped. Its fixture now follows the private Python environment instead
  of allowing a newly created real venv to bypass the recording shim; it
  explicitly verifies which interpreter starts the proxy.
- The asset gate accepts the rebuilt desktop. Negative controls change one
  staged bootstrap byte and remove the staged migration manifest: both are
  rejected, then clean staging passes again.

## Review follow-up

The complete review history through the approval at `de6039e` was audited,
including non-blocking notes. Four remaining code changes are included:

| Review note | Resolution and regression coverage |
| --- | --- |
| Curated-package opt-out loses an image launcher stored in `/usr/bin` | Restore that launcher when the Omarchy-bin alternative is absent. The full completeness-hook harness exercises adoption and restoration from both locations and preserves a custom launcher. |
| UWSM adoption has no way back to the image launcher | Save the known original as `uwsm-app.real`. `OMDROID_COMPLETE_UWSM=0` or `OMDROID_COMPLETE=0` restores it across sessions; older installations without a backup expose `/usr/bin/uwsm-app`. Startup reads `session.env` first. Tests cover both switches, repeated starts, re-enabling, custom files/links, unrelated backups and interrupted staging. |
| Attached short UWSM properties are unsupported | Accept `-pOOMPolicy=continue`, including repeated properties with spaces, while preserving child arguments and status. |
| Missing `sha256sum` could silently skip bwrap installation | Only accept equality after both checksum commands succeed. Missing/failing-tool fixtures prove installation still proceeds and preserves the original executable. |

Earlier notes retain their reviewed resolutions: upstream-owned submodule URLs;
main's version numbers; unique patch numbering; no builder paths in shipped
graphics; accessibility-bus startup coverage; build-chain failure diagnostics;
offline Agent Python bootstrap; image-extraction interruption coverage; and the
Settings view-host repair. The PRoot signal-timing concern was withdrawn after
reviewing the pinned handler, and bounded `/proc` scan pacing was accepted.

The Agent image build first stages the pinned desktop source for package
migrations, then prunes it; it therefore needs the desktop source cache/download
and incurs that staging time even though the final Agent archive is headless.
The Android toolchain change remains Gradle 9.5.0, AGP 9.3.3, built-in Kotlin
2.4.21 and compileSdk 37.2, with host NDK 27.2 and embedded X11 NDK 29;
targetSdk remains 35.

The Settings and Android IME instrumentation notes explicitly requested no new
framework in this PR. Their device regressions remain necessary; protocol and
host tests alone do not replace them. The cold-Settings `lateinit` observation
does not introduce a read of unbound launcher views. Historical shared commit
subjects, including the feature-titled merge, are retained without rewriting
published ancestry; subsequent fixes use the documented commit scopes. Both
dependency PRs still need to land first, as recorded above.

## Artifact identities

| Image | SHA-256 |
| --- | --- |
| Desktop | `52cde07865894edf4def0968f405d61051decce744ca52701a415bf155d75305` |
| Agent | `274d3d458ec0eff1be22fb3a40ae1978004d3588d7a1433cff48fd53db047b3f` |

The runtime target is
`13d85b9d3228e8ddfc683377f0c248b2802907ac77bcddd9c4e2fa88f46ac115`.
The migration bundle was regenerated with the production bundle builder after
the tablet findings, using the unchanged signed image inputs. Its cohort is
`4c160ce079f1653dfe65396b7408bf83a012eae0421c1fed905e2cd4669dd396`,
archive SHA-256 `e22de41fc95b5fa838abff1a3bc4fb322f52546f93ab66d1dedb514155399ab1`.
The updater-only graphics fix does not change the runtime-target identity;
the later launcher-adapter review fixes are also included in the rebuilt images.

## Regression audit and USB tablet testing

The audit against the previously reviewed `de17ce0` finds the launcher/Settings,
extraction, selected-root access, cancellation/tracee cleanup, host runtime,
IME bridge, completion shims, graphics inputs and both submodule pins intact.
The Agent integration keeps model/engine writes under the selected-root guard;
its private Python bootstrap and native executable repair regressions pass.

The first final-release tablet candidate reproduced a migration failure during
storage sizing: PRoot had left mode-000 Android storage placeholders at
`~/Phone` and `/sdcard`. `walkFileTree` tried to open them before reaching its
directory callback. Migration stopped before creating a clone; the 634 original
configuration hashes and 3,082 RC3 test-home/package-database hashes still matched.

The fix in `34eb594` handles these placeholders in both sizing and copying,
recreates their modes in the clone and never changes source permissions.
Readable directories and symlinks at those paths still preserve user files;
unreadable ordinary directories still reject migration. Three regressions cover
these distinctions, with all 20 root-update tests passing in both flavors.

The next run passed copy and package-install cancellation, stopped all workers,
preserved the source and required explicit retry. The successful transaction
path then exposed a second issue: `--needed` skipped the unchanged graphics
package, so strict validation rejected file modes/timestamps left by earlier
Android extraction and overlay sync. The fix in `32087ce` explicitly reinstalls
an already-current graphics package using the same signature-required config.
It does not waive integrity checks or downgrade newer versions. A diagnostic on
the rejected clone passes the signed reinstall and validates all 701 regular
files and 53 symlinks; that diagnostic did not publish the rejected clone.
Two additional updater-policy regressions pass.

The migration-test APK at `32087ce` uses the existing disposable guest selector
and its previous development signing key. All 190 assets/native libraries match the
normal build, and all 154 overlay entries verify. Its SHA-256 is
`9eb630be17f93450c6e6d4297f0ca4adb57c060e4b11559ff5e47b1fd0093b15`.
The production restart gate passes before and after the fix: an app restart
cannot substitute for an Android restart. The corrected migration passes: both
copy and installation cancellation stop all workers, preserve the source and
require explicit retry; the final retry validates the signed package set and
confirms the replacement desktop. The 3,082 source-home/package-database files
remain unchanged.

On that APK, the final source pin, 656 locked versions, graphics hashes,
providers/defaults, guest DNS/TLS/HTTPS and PRoot process tests pass. Real GTK
Papers rendering, Chromium WebGL1/2, Omaview, Android window-close input, quick
settings and terminal input pass with the same main shell process throughout.
All 64 real Android InputConnection cases pass across Qt/X11 and native Wayland:
Chinese composition, prediction, emoji deletion, navigation, password metadata,
stale focus, long commits and receiver recovery. The temporary keyboard is
removed and the original Android keyboard restored. Cold and warm Settings,
reset-dialog cancellation and both desktop-return paths pass without changing
the selected root or image stamp.

A reported black screen was a preserved, locally installed OpenDisplay receiver
fullscreen on workspace 2, with no incoming video frames. Hyprland and Quickshell
remained alive; switching to workspace 1 restored the desktop without changing
its autostart configuration. It runs inside the migrated 4.6.0 guest and is not
part of the release package set.

The review-fix APK at `c7ebf7c` was rebuilt from the verified images above and
installed with SHA-256
`ca1f0342847b3da5523641fb5d6fecc73d3bea2adcf80c01b0a441901a313d23`
(1,201,559,885 bytes). Its 190 assets/native libraries match the normal desktop
APK, and the runtime target and migration bundle are byte-identical to the
migration-test APK. The full image also contains the saved original UWSM shim;
its checksum matches the reviewed legacy shim. The compatible overlay update
boots without another Android restart, root migration or image re-extraction,
with the confirmed selection and image stamp unchanged. All five changed
installed scripts match the APK sources. The seven UWSM and two bwrap tests
pass against real guest utilities in isolated scratch roots, including both
opt-out switches, restoration, repeated starts, attached properties and missing
or failing checksums.

Runtime/package checks, the rendering/input application sequence, all 64 IME
cases and cold/warm Settings pass again on this final APK. The main shell stays
alive through the application sequence; the original keyboard is restored and
the temporary IME uninstalled. The completed package-migration/cancellation
results retain their `32087ce` identity because that transaction was not repeated
for this compatible overlay update. Its updater/runtime inputs are unchanged.
All four GitHub checks pass at the functional source commit `c7ebf7c`.

Prior RC3 device tests in [the review report](mainline-catchup-review.md) and
[IME report](ime-bridge-validation.md) retain their original artifact identity.
They do not establish Android device validation of this final-release build.

The graphics package and APKs use development validation keys, not production
release signing. This run does not claim physical Bluetooth/dock/audio checks,
a new factory-reset extraction, standalone Agent installation/migration, or
real-model inference. Reset was opened and cancelled; the original guest and
source guest remain preserved.

The five failed/cancelled clones created by this round were removed after
confirming no process referenced them. All 634 original configuration hashes
and all 3,082 RC3 source-home/package-database hashes still match afterwards.

Local APK identities (debug builds, not release artifacts):

| Flavor | Bytes | SHA-256 |
| --- | ---: | --- |
| omdroid | 1201432283 | `d8491cf40fee1aebf4d0c8772a5879b01c60a498ab29bfe3a01b59ec02027ca6` |
| tensorfold | 516667789 | `13fc0421fdc1269adf6027f3a92c253146a6f61a014fea16cc8be8dbfc0a2ecb` |
