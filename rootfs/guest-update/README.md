# Existing guest package migration

This is development work. The signed transaction passes old-image fixtures
under ARM emulation and on Android. APK24 passes the normal launcher upgrade
from 556 to 655 packages after the required Android restart, confirms the
migrated desktop, and relaunches without repeating migration. Cancellation,
reset/recovery and existing document-URI writes remain Android release gates.

`bundle.py` creates `guest-update.bin` and `guest-update.properties`. The bundle
contains the reviewed frozen repository databases, current public keyrings,
signed Android graphics package, package lock, and updater code. Its manifest
hash identifies the cohort. The APK properties also pin the entire compressed
archive and its compressed/expanded sizes. The rootfs packager generates these
assets using the same graphics inputs as the fresh image.

To generate inputs independently:

```bash
python3 rootfs/guest-update/bundle.py \
  --cache /path/to/package-cache \
  --output /path/to/new-output-directory \
  --graphics-package /path/to/signed-graphics.pkg.tar.zst \
  --graphics-key /path/to/public-signing-key.asc \
  --graphics-fingerprint REVIEWED_PUBLIC_KEY_FINGERPRINT
```

The graphics package must match `app/src/main/assets/guest-runtime.properties`.
The builder verifies its detached signature and key fingerprint, and verifies
the locked official metadata/keyring inputs. It normalizes generated repository
archive timestamps so identical inputs produce the same cohort. Private keys
are never included. Workspace test keys are not release-signing approval.

The Android host must:

1. Stop guest processes and exclude concurrent writes, including outstanding
   writable document-provider descriptors.
2. Verify/extract inputs with `GuestUpdateBundle` and clone the full existing
   guest with `GuestRootUpdate`, keeping the original and durable PRoot links.
3. Run `GuestPackageTransaction` on the distinct sibling clone. It uses private
   temporary files and a staged-root marker, and requires a matching receipt.
4. Apply compatible desktop/overlay updates, validate the resulting cohort, and
   publish the pending root consistently to every service/provider/settings
   accessor. Confirm only after an actual desktop-ready marker.
5. Recover an interrupted or unconfirmed attempt to the previous root. Retain
   failed roots and logs for recovery; do not silently retry a rejected cohort.

The normal lifecycle now uses `GuestRuntimeAccess` for all app root access. Its
`GuestMigrationBootGate` requires a later Android boot after first observing an
incompatible target, tied to this APK installation. This drains raw file
descriptors exported by older APKs; the file provider blocks new writers until
the migrated desktop reports readiness. `GuestUpdateService` runs as a data-sync
foreground service during download/copy/upgrade, with cancellation and timeout
handling. Interrupted/unconfirmed roots require an explicit retry. The debug
`GuestMigrationProbe` exercises the transaction and unpublished-root recovery
using an explicitly named old-image fixture. It does not migrate real guests.

`upgrade.py` requires the staged-root marker and exact cohort. It preserves user
repositories and package pins, enforces effective signature requirements even
through included configs, and solves the official libraries and custom graphics
package in one full system transaction. Additional repository-installed user
apps participate in the solve. Foreign/AUR apps remain installed; any unresolved
dependency stops the clone rather than forcing package removal. Custom repository
snapshots and foreign application ABI/behavior still need explicit validation.

Before and after replacement, `user_elf.py` inspects declared library names in
extra package files (at any install path) and unowned programs under `/usr`,
`/opt`, `/home`, `/root`, `/srv` and `/app`. A newly unresolved DT_NEEDED library
rejects the clone and records its path, owner and library name; pre-existing
unresolved cases are recorded without being attributed to this update. This
scan never executes inspected programs. Rebuild affected foreign plugins against
the current libraries and retry from the original root; do not fake compatibility
with SONAME symlinks. The scan does not prove symbol compatibility, dynamic
`dlopen` use, application behavior or programs outside its stated scope.

The Nautilus-to-Folio replacement is conditional: installed dependents or a user
pin retain Nautilus. The Android file launcher prefers Folio and falls back to
Nautilus. Known unregistered file collisions are backed up on the clone; broad
`--overwrite` is not used. Package versions, dependency consistency and graphics
ownership are checked before the successful receipt is written. Installation
success alone does not validate all user applications.

Graphics validation compares every regular file and symlink with the verified
signed package. When its version is already current, the updater explicitly
reinstalls that package through the same signature-required transaction config:
`--needed` alone would retain file metadata changed by Android extraction or
overlay sync and fail the strict check. Changed versions stay in the full
dependency solve; the refresh never downgrades a newer installed version.
Pacman preserves existing directory modes; the old Android
extractor did not reproduce archive modes. The updater records directory modes
before replacement and accepts a Qkk permissions warning only for an unchanged
directory that the guest owner can still read and traverse. File-mode, content,
link, missing-member and unclassified integrity failures still reject the clone.
Both the inherited modes and final content-check result are retained with its
transaction evidence. This preserves user directory permissions instead of
silently resetting shared paths such as `/usr` or `/etc`.

The isolated Android diagnostic must run while its debug fixture activity is
foreground. On the tested tablet, a standalone app_process under a stopped UID
is blocked by Android's APP_BACKGROUND network policy. Reference and current
PRoot both resolve/download successfully when the same UID is foreground.

Focused policy tests:

```bash
python3 docs/omarchy/tools/test_guest_update_plan.py
python3 docs/omarchy/tools/test_user_elf_migration.py
./gradlew :app:lintDebug :app:test
```

The real `pacman-conf` include-policy check skips where the parser is absent;
it is also exercised in the full ARM guest migration.

A separate `target_id` hashes the selected package versions and graphics identity.
The image builder and clone validator stamp `/usr/share/omdroid/runtime-target`
only after successful validation; Kotlin verifies it before starting a session.
Unlike the updater-code cohort, this ID does not change for a code-only updater
revision. It records the last accepted distribution target, including explicit
retention policy, rather than policing every later user package installation.

The two reviewed provider transitions are static → variable CJK fonts and JACK2
→ PipeWire JACK. Explicit IgnorePkg/IgnoreGroup/HoldPkg protection retains the
old provider and omits the replacement. Other unexpected removals reject the clone.
Full host fixtures validate both paths, including a retained Nautilus-dependent
user application.

After package validation and desktop installation, `GuestWebappMigration` applies
the reviewed HEY/Zoom launcher identity migration on the clone before publication.
It requires the stage marker and distinct sibling roots, skips linked launcher
paths, preserves explicit user classes/custom handlers and file permissions, and
writes keys only in the Desktop Entry section. Outcomes are saved under
`var/lib/omdroid/webapp-migration.properties`. This is not a general runner for
upstream host migrations. Fresh-image construction runs the corresponding patched
script. APK25 fresh Android validation and APK24 normal Android clone lifecycle
validation pass, including the HEY/Zoom identities and preserved user fixtures.

The shared `desktop_defaults.py` repair runs after package validation in both
fresh-image and clone construction. If Nautilus was retained, defaults remain
unchanged. Otherwise it retires only the exact frozen stock Nautilus launcher
and changes single-choice directory associations to `folio.desktop`. Custom or
linked launchers, alternate/multiple app choices and file permissions survive.
The real ARM `xdg-mime` fallback already chose Folio with the stale default;
this repair removes the stale launch target and makes the selected default
explicit. Seven regression checks cover the preservation and repeat paths.

`browser_defaults.py` and `browser_frames.py` are shared by fresh-image and clone
construction. They adopt the reviewed stock Chromium flags and system frame
choice while preserving custom flags, explicit frame choices, symlinks and file
modes. Chromium uses software window composition with hardware FD730 WebGL;
this avoids the first-page context loss observed when Wayland composition falls
back after startup. Signed host migration12 and APK25 fresh-device tests pass,
including first-page WebGL1/2 shader/texture rendering and Android titlebar close.
The complete normal Android migration gate was last run with APK24, before
these browser defaults were added; host migration and fresh-device results do
not substitute for repeating that gate on the final artifact.
