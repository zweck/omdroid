# Image overlays: the app half

> Historical design/implementation report. The RC3 integration supersedes its
> installed-guest re-extraction behavior: an existing marker with an unknown or
> different base requires staged migration; it never permits in-place image
> extraction. See [the current contract](image-updates-formats.md) and
> [runtime gating](launch-contract.md#image-delta-updates-and-root-selection).

Branch `feat/image-overlays` (worktree `/home/phil/Development/personal/proot-post-overlay`), cut
from `origin/main` at `e3ff7e1`. Brief: `~/.hermes/cache/scratch/omdroid-ime/brief-overlays-app.md`,
plus the parent's amendment (a pre-overlay stamp with a matching `sha256` and no `base=` is adopted,
not re-extracted). Contract: `image-updates-formats.md`. Design: `image-updates.md`. Not pushed, no
PR, no version bump, no device touched.

## Status

| step | state | proof |
| --- | --- | --- |
| 1. stamp `base` + `overlays` | PASS (unit) | `GuestImageInstallerTest` 15/15 |
| 2. `OverlayApplier` + `OverlayBackup` | PASS (unit) | `OverlayApplierTest` 6/6 |
| 3. chain logic (`GuestImageInstaller.ensureChain`) | PASS (unit) | `OverlayChainTest` 8/8; extraction package 44 run, 0 failed, 1 skipped (the real-image test, `OMDROID_IMAGE` unset) |
| 4. assets + `GUEST_IMAGE_OVERLAYS` | PASS (build) | dummies `rootfs-{36,37,100}.tar.zst` + `manifest-36.txt.zst` + `rootfs-agent-36.tar.zst`: synced exactly the three, omdroid `GUEST_IMAGE_OVERLAYS="rootfs-36.tar.zst,rootfs-37.tar.zst,rootfs-100.tar.zst"`, tensorfold `""`; directory removed: sync deletes its old output, field `""`, build green |
| 5. wiring (both launchers, prune at ready) | PASS (build) | compiles and assembles in the gate below; not run on a device |
| gate `:app:test :app:assembleOmdroidDebug` | PASS | `BUILD SUCCESSFUL in 54s`, exit 0; 4 unit-test variants x 522 tests, 0 failed, 2 skipped each; `app-omdroid-debug.apk` 53,990,000 bytes |

Commits, in step order: `38fe3a5` (1), `18f947d` (2), `63d15b7` (3), `f0f11cd` (4), then step 5
(`feat(launcher): install the guest image through the overlay chain`) and this report.

## Against the contract

### 1. Manifest

Not read by the app. The manifest is the packager's diff input and the reconstruction gate's
evidence; nothing on the device needs it.

### 2. Overlay

- Asset name `rootfs-<versionCode>.tar.zst`; the versionCode is parsed from the name
  (`GuestImageOverlay.parseList`, regex `-(\d+)\.tar\.zst$`). The stream is decoded by the same
  magic-sniffing decompressor as the base image (zstd, or gzip).
- `./.omdroid/remove.txt` is required: an archive without it is refused as "not an overlay" in
  pass 1, before the tree is touched. Lines are trimmed of `\r`, blanks skipped, and a leading `/`
  or `./` normalised away.
- Members are written through the full image's loop (`AssetExtractor.extract`, via a new
  internal `MemberHooks` seam that the full extract runs as a no-op): symlinks through the
  `LinkCreator`, hard links as copies of their target with its exec bit, regular files with the exec
  bit from the member mode, `keepGuestHome` for `/home/omarchy`.
- Members under `.omdroid/` (the removal list, a directory entry for it) and a stray
  `.extraction_complete` are never extracted.

### 3. Stamp

`GuestImageStamp(versionCode, asset, sha256, base = null, overlays = emptyList())`.

- `encode()` writes `base=` when it is set and `overlays=` whenever `base` is set (empty value when
  none, `overlays=36,38` otherwise: distinct, ascending). A stamp outside the chain (the Termux
  prefix) writes neither, so its marker is byte-for-byte what it was.
- `parse()` keeps its tolerance: unknown keys, blank lines, spaces and case are ignored; a missing
  `base`/`overlays` reads `null`/`[]`, so a 0.0.35 marker parses as before; non-numeric `overlays`
  entries are dropped (that overlay is then applied again, which is harmless).
- `write()` is unchanged: temp file plus atomic rename.
- In every stamp the chain writes, `sha256` and `base` are the same digest (the shipped base), so
  an older APK reading it still takes its own `sha256` fast path.

### 4. Applying an overlay

`OverlayApplier.apply` does the contract's four steps, with pass 1 split out as the brief asks:

1. **Pass 1** streams the archive once: reads `remove.txt` fully, sums the regular members' sizes
   and hashes each member. `availableBytes < ceil(sum * 1.2)` returns `NoSpace(required,
   available)` without touching the tree; an undecodable archive or one without a removal list is
   `Failed` at this point, also untouched.
2. **Pass 2** re-opens the asset and writes the members (above).
3. **Deletions**: the removal list, sorted descending so children come before their parents.
   Skipped: anything at or under `/home/omarchy`, `.omdroid/...`, `.extraction_complete`, any line
   with an empty, `.` or `..` segment, and a path whose parent resolves outside the tree (a
   guest-absolute symlink points into the host). Absent paths are a no-op. A directory goes only
   when it is empty; otherwise it is kept and a log line says so.
4. **Stamp**: done by the chain after `Applied` (below), atomically.

Free space: the overlay's own `sum * 1.2`, rounded up (`OverlayApplier.requiredBytes`), checked
against a fresh `StatFs` reading per overlay; `GUEST_IMAGE_REQUIRED_BYTES` still gates the full
extract only.

Idempotence and interruption: an apply that is killed or fails leaves the overlay unlisted, and
the next apply converges. The second apply of the same overlay changes nothing at all (asserted by
hashing every entry of the tree, backups included): see "Backups" below for the two rules that
make that exact.

### Chain (`GuestImageInstaller.ensureChain`)

| tree state | action |
| --- | --- |
| no stamp, another asset, or a base other than the shipped one | full additive extract (gated on `GUEST_IMAGE_REQUIRED_BYTES`), stamp `base=<sha>`, `overlays=`, then every shipped overlay |
| stamp on the shipped base (`base=`, or a pre-chain `sha256=` that matches) | apply the overlays it does not list, ascending, stamping after each |
| on the shipped base, every overlay listed | nothing |

The decision is the pure `OverlayChain.plan`. A failed or space-starved overlay stops the chain:
it and every later one stay out of `overlays=`, so the next launch resumes there.

### 5. Packager gate

Packager side; nothing here. One note for it: the device apply carries only what the extractor
carries (the exec bit, not the full mode; no directory modes; hard links become copies), so the
reconstruction gate should keep comparing manifests of staged trees rather than a tree produced by
this code.

## API

```kotlin
// GuestImageStamp.kt
data class GuestImageStamp(val versionCode: Long, val asset: String, val sha256: String?,
                           val base: String? = null, val overlays: List<Long> = emptyList())

// OverlayChain.kt
data class GuestImageOverlay(val versionCode: Long, val asset: String) {
    companion object { fun parseList(names: String): List<GuestImageOverlay> }
}
sealed interface GuestImageChainOutcome {
    data class Ready(val extractedSha: String?, val applied: List<Long>)
    data class NoSpace(val requiredBytes: Long, val availableBytes: Long, val overlay: Long?)
    data class Failed(val cause: Throwable, val overlay: Long?)
}
fun GuestImageInstaller.ensureChain(
    targetDir: File, image: GuestImage, openAsset: () -> InputStream,
    overlays: List<GuestImageOverlay>, openOverlay: (GuestImageOverlay) -> InputStream,
    requiredBytes: Long = 0L, availableBytes: () -> Long = { Long.MAX_VALUE },
    extractor: AssetExtractor = AssetExtractor(), keepExisting: (String) -> Boolean = { false },
    onWillExtract: () -> Unit = {}, onWillApply: (GuestImageOverlay) -> Unit = {},
    onProgress: (Int) -> Unit = {}, log: (String) -> Unit = {},
    applyOverlay: (GuestImageOverlay, Long) -> OverlayApplier.Outcome = /* the real applier */,
): GuestImageChainOutcome
internal object OverlayChain { fun plan(stamp, image, overlays, shippedSha: () -> String): Plan }

// OverlayApplier.kt
class OverlayApplier internal constructor(extractor: AssetExtractor) {
    constructor()
    sealed interface Outcome { data object Applied; data class NoSpace(requiredBytes, availableBytes); data class Failed(cause: Throwable) }
    fun apply(open: () -> InputStream, treeDir: File, versionCode: Long,
              keepExisting: (String) -> Boolean, availableBytes: Long,
              onProgress: (Int) -> Unit, log: (String) -> Unit = {}): Outcome   // never throws
}
object OverlayBackup {
    const val ROOT = ".omdroid/backup"
    fun dir(treeDir: File, versionCode: Long): File
    fun prune(treeDir: File, keep: Set<Long>): List<Long>   // versions removed
    fun newestApplied(treeDir: File): Set<Long>
}

// AssetExtractor.kt (internal seam; the public extract() is unchanged and passes MemberHooks.NONE)
internal enum class MemberKind { DIRECTORY, SYMLINK, HARD_LINK, FILE }
internal interface MemberHooks { fun skip(name: String): Boolean
                                 fun beforeWrite(entry: TarArchiveEntry, file: File, kind: MemberKind): Boolean }
```

Build: `BuildConfig.GUEST_IMAGE_OVERLAYS` (String): the omdroid flavour lists
`rootfs/overlays/rootfs-<vc>.tar.zst` names, ascending by versionCode, comma-separated; tensorfold
is `""`. `syncGuestImageOverlays` copies the same names into `build/generated/guestImageOverlays`,
an asset root of the omdroid flavour, so the APK carries `assets/rootfs-<vc>.tar.zst`. A missing or
empty `rootfs/overlays` gives an empty list and no assets. `GUEST_IMAGE_ASSET` is untouched.

Wiring: `LauncherActivity.bootstrap()` and `TensorFoldActivity.prepareGuestEnvironment()` call
`ensureChain` where they called `ensure` for the rootfs (the Termux prefix keeps `ensure`), with
`GUEST_IMAGE_REQUIRED_BYTES`, a fresh `StatFs` reading per step, the existing progress UI (new
strings `applying_image_update`, `tf_progress_applying_update`) and the existing error screens
(`error_no_space` with the failing step's own numbers; new `error_image_update` for a failed
overlay). The log keeps `launch: rootfs-extracted sha=…|skipped` and adds
`launch: rootfs-overlays applied=36,37` and `launch: rootfs-chain …` lines. `OverlayBackup.prune`
runs off the main thread after the desktop's ready marker (`ReadyReason.MARKER`, next to
`desktopUpdate.confirmBoot()`) and when TensorFold's engine first answers (`Ready`).

## Tests

| test | result |
| --- | --- |
| `GuestImageInstallerTest` › a stamp round-trips base and overlays and an old marker parses with none | PASS |
| `GuestImageInstallerTest` › a version bump with the same asset keeps the chain the tree records | PASS |
| `OverlayChainTest` › the chain applies only the unseen overlays in ascending order | PASS |
| `OverlayChainTest` › a full extract resets overlays and sets base | PASS |
| `OverlayChainTest` › a fresh tree extracts the base and then applies every overlay | PASS |
| `OverlayChainTest` › a legacy stamp without base and a matching sha256 applies the unseen overlay and ends with base set (amendment) | PASS |
| `OverlayChainTest` › a legacy stamp whose sha256 differs takes the full extract | PASS |
| `OverlayChainTest` › a Failed apply leaves the stamp unchanged so the next launch retries it (NoSpace and Failed, then the retry) | PASS |
| `OverlayChainTest` › an up-to-date tree reads nothing and writes nothing | PASS |
| `OverlayChainTest` › overlay asset names parse to ascending versionCodes | PASS |
| `OverlayApplierTest` › the removal list deletes a file and a directory and leaves the guest home alone | PASS |
| `OverlayApplierTest` › applying the same overlay twice leaves the tree identical | PASS |
| `OverlayApplierTest` › NoSpace touches nothing | PASS |
| `OverlayApplierTest` › backup keeps an overwritten file and prune keeps only the listed version | PASS |
| `OverlayApplierTest` › a changed type replaces the old entry without writing through it | PASS |
| `OverlayApplierTest` › an archive that is not an overlay fails before touching the tree | PASS |

Fixture overlays are built in the tests (`OverlayFixtures.overlayTar`: zstd tar, removal list
first, regular files with modes, directories, symlinks, hard links); nothing depends on the
packager's files. The old extractor and installer tests run unchanged against the hooked loop.

The first run caught one real bug: after a directory became a file, the deletion pass stat-ed one
of its old children and got `ENOTDIR` (a plain `FileSystemException`), which failed the apply. A
path under a parent that is not a directory now counts as absent.

## Gate

Run at the step-5 tree (`2026-12-03T18:14:12Z`, log `~/.hermes/cache/scratch/omdroid-overlays/gate.log`),
with the brief's environment and `flock` on `omarchy/r10/gradle.lock`:

```
./gradlew -Dorg.gradle.jvmargs='-Xmx4g -XX:MaxMetaspaceSize=1g -Dfile.encoding=UTF-8' :app:test :app:assembleOmdroidDebug
BUILD SUCCESSFUL in 54s
```

| variant | tests | failed | skipped | ours (tests/failed/skipped) |
| --- | --- | --- | --- | --- |
| `testOmdroidDebugUnitTest` | 522 | 0 | 2 | GuestImageInstaller 15/0/0, OverlayChain 8/0/0, OverlayApplier 6/0/0, AssetExtractor 15/0/1 |
| `testOmdroidReleaseUnitTest` | 522 | 0 | 2 | same |
| `testTensorfoldDebugUnitTest` | 522 | 0 | 2 | same |
| `testTensorfoldReleaseUnitTest` | 522 | 0 | 2 | same |

The skipped extractor test is the real-image one (`OMDROID_IMAGE` unset). The APK is
`app/build/outputs/apk/omdroid/debug/app-omdroid-debug.apk`, 53,990,000 bytes: this worktree has no
`rootfs.bin` (gitignored) and no `rootfs/overlays`, so `GUEST_IMAGE_OVERLAYS = ""` in its
BuildConfig. `:app:lintDebug` was not run (not in the brief's gate).

## Interpretations (contract or brief ambiguities)

1. **`versionCode=` records the APK that last proved the tree**, not literally "the APK's
   versionCode at the last full extract". The existing fast path already rewrites it on a
   same-bytes version bump, and the contract keeps that path; the literal reading would hash the
   965 MB asset on every launch of every APK after the extract.
2. **A stamp written under the running versionCode is trusted without hashing** (its `base`, or a
   pre-chain `sha256`): the rule `ensure` already relies on (same versionCode and asset name, same
   bytes). Only a stamp from another versionCode costs one hash. The blind spot is the one the
   fast path already has: a dev rebuild that changes `rootfs.bin` without a version bump.
3. **The full extract and the chain run in one launch**: row 1 of the brief's table leaves
   `overlays=` empty and the same call then applies every shipped overlay, so a fresh install and
   an updated tree end on the same chain (design doc: "Both end in the same tree").
4. **Amendment**: a stamp with no `base=` whose `sha256` equals the shipped base digest is adopted
   (`base=<sha>` written before any overlay); a different `sha256`, no `sha256`, another asset, or
   no stamp takes the full extract.
5. **Backups move rather than copy.** The brief says copy the file before overwriting it; a rename
   into `.omdroid/backup/<vc>/<path>` leaves the same backup at no I/O or space cost, and the member
   is then written as a fresh file (so a mode that lost its exec bit really loses it). Two more rules
   keep the second apply exact: **the first backup of a path wins** (a retry after a kill mid-write
   does not overwrite the original with a half-written file), and **a member whose bytes and exec
   bit (or link target, or hard-link target bytes) already match is not written at all** (otherwise
   a re-apply would back up the overlay's own files).
6. **The removal list and replaced symlinks also go to the backup** (moved, not deleted), so a
   restore has every path the overlay took away. Directories are never backed up; only empty ones
   are removed.
7. **What `prune` keeps**: the launchers pass `OverlayBackup.newestApplied(tree)`, the newest
   overlay in the stamp. The session coming up proves the older backups are not needed, and the
   newest is the one release a restore would go back to; passing `emptySet()` at both call sites
   would instead drop everything at ready, as the design doc's first sketch had it.
8. **Where "ready" is**: the desktop prunes only on `ReadyReason.MARKER` (not the 25 s fallback);
   TensorFold mode has no marker, so the engine's first `Ready` stands in.
9. **Type changes** (the contract lists them as changed entries): an old symlink is moved aside
   before a file, hard link or directory is written there, so the write never goes through it; an
   old file where a directory goes is moved aside. An old directory where a file or link goes
   first loses the removal list's entries under it (the only removals done before the writes),
   then is removed; if it still holds unlisted files it is kept, the member is skipped and a log
   line says so.
10. **Missing `remove.txt` fails** the overlay (the contract says it is always present); it can only
   mean a wrong or truncated asset.
11. **Space**: hard links in the overlay are copies on the device but count 0 bytes (tar size);
   the 20% margin covers them. Backups need no space (renames).
12. **A failed or space-starved overlay blocks the launch** with the existing error screen and
   Start again, as a failed full extract does; the tree stays bootable for the retry, but the
   session does not start on a half-applied overlay.
13. **The agent flavour ships no overlays.** The contract names only `rootfs-<vc>.tar.zst`, built
   against `rootfs.bin`; an agent chain would need its own name (e.g. `rootfs-agent-<vc>.tar.zst`)
   in the contract first. The Gradle filter already ignores such names.
14. `rootfs/overlays/` is not in `.gitignore`; whether overlays are committed is the packager
   half's call.

## Not verified

- Nothing ran on a device: the wiring is compile-checked and the logic is unit-tested on the JVM
  (Linux allows what Android may refuse; the renames stay inside app data, so no new syscall class
  is involved).
- No real overlay from the packager has been applied; the fixtures follow the contract's layout.
- The new progress and error strings have not been seen on screen.
