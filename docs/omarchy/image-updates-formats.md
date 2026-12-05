# Image update formats (contract)

The packager emits these, the installer consumes them. Both sides are written against this file; a change
to a field here is a change to both. Design and rationale: `image-updates.md`.

## 1. Manifest (`manifest.txt`, per staged tree)

Plain text, UTF-8, LF, **sorted byte-wise by path**, one entry per line, exactly six **tab-separated**
fields (a tab separator, because 40 paths in the desktop image contain a space — `Disk Usage.desktop`):

```
<type>\t<mode>\t<size>\t<sha256>\t<path>\t<target>
```

A path containing a tab or newline cannot be expressed; the manifest generator refuses it by name.

- `type`: `f` regular file, `d` directory, `l` symlink, `h` hard link.
- `mode`: four octal digits, no prefix (`0755`, `0644`, `1777`).
- `size`: bytes, decimal. `0` for `d`. For `l` it is the length of the target string.
- `sha256`: lowercase hex. For `f` and `h` it is the content hash (a hard link's content is its target's).
  For `l` it is the hash of the target string. For `d` it is a single `-`.
- `path`: tar-member form, `./`-prefixed, no trailing slash on directories (`./usr/bin`, `./usr/bin/bwrap`).
- `target`: empty (`-`) unless the type is `l` or `h`. For `l` the link's target exactly as stored; for `h`
  the `./`-prefixed path of the entry it links to.

The manifest describes the tree completely enough to re-create it: type, mode, content hash, link targets.
Ownership is not recorded — the image is extracted as one uid and proot maps it.

## 2. Overlay (`rootfs-<versionCode>.tar.zst`)

A zstd-compressed tar, extracted into the guest tree root. It contains:

1. `./.omdroid/remove.txt` — **always present**, may be empty. One guest-absolute path per line, no `./`
   prefix, no trailing slash (`/usr/lib/vapoursynth`). Sorted. The installer deletes each one after the
   archive's members are written, skipping anything under `/home/omarchy`.
2. Every entry that is **added or changed** between the base manifest and this one, under its real path,
   with the same link forms the full image uses (regular files, directories whose mode changed, symlinks,
   hard links with their target).

It does **not** contain `.extraction_complete`; the installer writes the stamp.

An entry counts as changed when any of type, mode, content hash or link target differs from the base
manifest. Removed entries go to `remove.txt` and nowhere else.

## 3. Stamp (`.extraction_complete` in the guest tree root)

`key=value` per line, written atomically, unknown keys ignored by older builds:

```
versionCode=<the APK's versionCode at the last full extract>
asset=<the base asset's name, e.g. rootfs.bin>
sha256=<sha256 of the base asset>
base=<sha256 of the base asset this tree was extracted from>
overlays=<comma-separated versionCodes applied, ascending, may be empty>
```

`sha256` is kept for the existing "same asset, new versionCode" fast path. `base` is what the overlay
chain is validated against: an overlay is only applied when `base` equals the digest of the base asset the
running APK ships. When they differ, the installer requires a staged runtime update and leaves
the installed tree and its marker unchanged. Empty/legacy markers also identify installed
guests; they must never trigger an in-place full extraction. Only a tree without a marker
can take a first extraction. A signed package migration does not fabricate a new base-image
digest: a delta targeting a different base is refused on its private clone as well.

## 4. Applying an overlay (installer contract)

1. Read the overlay's `./.omdroid/remove.txt` first (streaming tar: it is the first member).
2. Write the archive's members into the tree with the existing extractor rules, including `keepGuestHome`
   so a user's file under `/home/omarchy` still wins.
3. Delete every path in `remove.txt` that is not under `/home/omarchy`; ignore paths that do not exist.
4. Append the overlay's versionCode to `overlays=` and write the stamp atomically.

The app applies same-base deltas with its mutation gate held and guest processes stopped.
Document/model/settings writers and new sessions cannot enter while an overlay remains pending.
On a package migration, any applicable deltas are applied only to its private clone before
readiness can confirm that clone. A launch with no shipped deltas skips this path entirely,
including base-image hashing and stamp rewrites.

An apply interrupted at any point leaves the overlay absent from `overlays=`, so the next launch re-applies
it. Every step above is idempotent: writing the same bytes again changes nothing, deleting an absent path
is a no-op, and the stamp is only written after both finish.

Free space: an overlay needs its uncompressed size plus 20%, not the full extraction requirement
(`GUEST_IMAGE_REQUIRED_BYTES` still governs a full extract).

## 5. Packager gate: reconstruction

For every release that ships overlays, the packager must prove:

```
extract(base image) → apply(overlay 36) → apply(overlay 37) … → manifest == shipped manifest
```

Byte-for-byte on every field of every line, with the tree's `.extraction_complete`, `.omdroid/remove.txt`
and any backup directory excluded. A release that fails this gate does not get an asset.
