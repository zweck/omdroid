# Shipping guest image updates without losing the guest

> Historical design/implementation report. The RC3 integration supersedes its
> installed-guest re-extraction behavior: an existing marker with an unknown or
> different base requires staged migration; it never permits in-place image
> extraction. See [the current contract](image-updates-formats.md) and
> [runtime gating](launch-contract.md#image-delta-updates-and-root-selection).

Status: proposal. Written after the 0.0.35 round, where a one-file change (the bwrap shim) required a
965 MB image inside a 1.06 GB APK, and where the obvious-looking workaround — uninstall and reinstall —
would have deleted the owner's whole guest.

## What happens today, verified

- `pm install -r` keeps app data; the image is extracted only when the tree's marker is missing, names a
  different asset, or names a different version with different bytes
  (`GuestImageInstaller.ensure`, `extraction/GuestImageStamp.kt:113-168`).
- Re-extraction is **additive**: image members replace their own paths, members the image does not carry
  are left alone (`AssetExtractor.kt:56-66`), and `keepGuestHome` lets the user's copy of a file win under
  `/home/omarchy` (`GuestImageStamp.kt:170-176`).
- So an image update already preserves the home, the pacman database and every file the user's packages
  added. Nothing about a normal update is destructive.

## What is actually broken

1. **Deletions never land.** The extractor only writes. When the image drops a file — `vapoursynth` in
   0.1.9 — the guest keeps it forever, and its pacman entry keeps pointing at it. That is where the
   `duplicated database entry 'vapoursynth'` warnings come from.
2. **Every release carries the whole image.** 965 MB in the asset, 1.06 GB in the APK, for a change that
   was 8 KB. The download is the update's dominant cost, and each one costs a full re-extraction.
3. **No rollback.** If an image is bad, the only route back is installing an older APK, which re-extracts
   over the tree without removing files the new image added.
4. **Drift when a user upgrades a package the image also carries.** The image's copy overwrites the user's
   files while the pacman database still claims the newer version — a half-upgraded package.
5. **The free-space gate is sized for a fresh install** (`GUEST_IMAGE_REQUIRED_BYTES`, 6.5 GB), so an
   update that needs a few MB of headroom can be refused.

## Proposal: a base image plus a chain of delta overlays

The APK carries the base image **once**, then only the changed bytes for each later release. A fresh
install extracts the base and applies the chain in order; an existing tree applies only the overlays it
has not seen. Both end in the same tree.

### Artifacts

| artifact | size | contents |
| --- | --- | --- |
| `rootfs.bin` (base) | ~965 MB, shipped rarely | the full tree at a **base version** |
| `rootfs-<vc>.tar.zst` (overlay) | usually KB to a few MB | changed and added members, under their real paths |
| `remove-<vc>.txt` (inside the overlay) | bytes | paths the base or a previous overlay carried and this one must delete |
| `manifest-<vc>.txt.zst` | ~1 MB | every path with mode, size and sha256; the delta's input and the verifier's evidence |

The packager already stages a complete tree, so it emits the manifest for free at the point it tars.
The delta generator diffs two manifests — no need to keep old images, which is what makes this practical.

### Stamp

`/var/lib/proot-distro/installed-rootfs/omarchy/.extraction_complete` gains two keys:

```
versionCode=35
asset=rootfs.bin
sha256=<base sha256>
overlays=3,4,5            # applied in this order; empty or absent means the base only
```

`GuestImageInstaller` reads `overlays`, applies every overlay whose version is not listed (in ascending
order), appends it to the key, and writes the stamp atomically after each one. An interrupted apply
leaves the overlay unlisted, so the next launch re-applies it — overlays are idempotent by construction
(same bytes written again, deletions repeated).

### Application rules

- **Write:** stream the overlay into the tree exactly as the extractor does today, including symlinks and
  hard links, and honour `keepGuestHome` so a user's file still wins.
- **Delete:** after writing, remove every path in the overlay's removal list, skipping anything under
  `/home/omarchy`.
- **Free space:** an overlay needs its own uncompressed size plus a small margin, not the 6.5 GB a full
  extract requires. A full extract keeps the existing gate.
- **Rollback:** before overwriting a member, copy the current file to
  `<tree>/.omdroid/backup/<overlay vc>/<path>`. The directory is pruned when the session next reaches its
  ready marker, so it costs the size of one release's changes for a few minutes of uptime, and a bad
  update has a one-command restore.

### Re-base rule

Keep the chain while it is cheap: when the sum of pending overlay sizes exceeds ~25% of the base, or
after ten releases, cut a **new base** and ship no overlays with it. Trees stamped with an older base
take one full additive extract (home and user packages survive, per the rules above); trees on the new
base use overlays from then on. A re-base is a normal release, not a migration event.

### What this buys

- An ordinary release ships kilobytes to a few megabytes instead of 965, so the APK stays near the size
  of the app and a fix can be pushed in a download that finishes over a phone connection.
- An update applies in seconds — no 965 MB re-extraction, no minutes of "Extracting…" on first launch.
- Deletions become expressible, which is what keeps the guest's files and pacman database honest
  (gap 1), and gives rollback a place to live (gap 3).

## Gates

1. **Reconstruction is exact:** for a given release, `base + overlays in order` must equal the full staged
   tree, file for file, by sha256 and mode. The packager asserts this before it writes the asset, and the
   harness re-checks it against the shipped files.
2. **Idempotence:** applying the same overlay twice leaves the tree unchanged (hash the tree before and
   after the second apply).
3. **Interruption:** a kill during an overlay apply leaves the overlay unlisted in the stamp and the next
   apply completes the tree; a deliberately corrupt overlay fails without listing itself.
4. **Preservation:** a fixture home and a fixture user-installed file survive base extraction, every
   overlay, and a re-base.
5. **Deletion:** a path in the removal list is gone after the apply, and a path under `/home/omarchy` is
   untouched.

## Migration

The first release that ships this carries a base **equal to the image already installed** for current
users, so their trees match the base sha256 and only overlays apply. A tree whose base does not match
(the user is on an older release) takes one full additive extract, which preserves their home and
packages. No release may change the base without bumping it in the stamp.

## Open questions

- Should overlays live in the APK asset, or download on demand from the release? In-Asset keeps the APK
  self-contained and offline-installable; on-demand keeps the APK tiny but adds a first-run network
  dependency. This proposal assumes in-asset.
- Do we want a user-facing "restore previous system files" action, or is the backup directory enough for
  diagnosis?
