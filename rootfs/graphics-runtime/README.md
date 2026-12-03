# Android graphics package

`omdroid-graphics-runtime` registers the Android Hyprland, aquamarine, Mesa,
cursor and titlebar builds with pacman. The payload's source revisions and
critical ELF hashes are in `payload.json`; dependency evidence is in
`abi-dependencies.json` and travels inside the package.

The session must select all three custom Mesa search paths: the library root
through `LD_LIBRARY_PATH`, its `dri` directory through `LIBGL_DRIVERS_PATH`,
and its `gbm` directory through `GBM_BACKENDS_PATH`. GBM loads its backend
separately. Leaving that path unset loads the stock `/usr/lib/gbm/dri_gbm.so`
and its Gallium library into a process already using the custom Mesa build.
Chromium GPU loader traces reproduced this mixed-library failure.

Build the package with `makepkg --config makepkg-aarch64.conf` from a directory
containing the PKGBUILD and its checksum-pinned payload. `--ignorearch` alone
does not set the package architecture on an x86 builder. Sign the resulting
package with a reviewed key and provide the package, public key and fingerprint
to `package-omarchy-rootfs.sh`. The local validation artifact uses a workspace
test key; this is not a release-signing arrangement.

The current package declares 55 dependency constraints. Official versioned
SONAME provides permit compatible updates while rejecting an ABI change.
Fifteen upstream packages do not provide the needed SONAME metadata, so those
use the tested **current** versions until a new graphics build revalidates them:
abseil-cpp, glslang, spirv-tools, libdrm, lua, muparser, libx11, libxcb,
libxcursor, libxext, libxshmfence, libxxf86vm, xcb-util-errors, xcb-util-keysyms,
and xcb-util-wm. These are explicit rebuild requirements, not old-version pins.

A signed, print-only solver test accepted a same-ABI Hyprutils update and rejected
an ABI-14 replacement because this package requires ABI 13. Neither fixture was
installed. This proves dependency enforcement for declared ABI changes; it does
not prove compatibility for an upstream change that preserves a SONAME while
breaking its ABI.

The prebuilt payload is checksum-pinned. `build.py` rebuilds the current source
cohort; the PKGBUILD then registers a reviewed payload. A rebuilt payload needs
its own manifest, ABI checks, package checksum, signature and device validation.
The source build does not silently replace the already tested APK inputs.

Generated packages advertise the bundled titlebars version as a provider of
`omarchy-hyprland-titlebars` and conflict with the stock package that owns the
same plugin path. The Android desktop's package helpers recognize providers;
native Omarchy retains its exact-package checks. Package 20261130-4 validates
this metadata with the same binary payload as rebuilt package 3. APK15 validated this rebuilt payload on Android: all 15 ELF hashes, nested desktop presentation, touch-to-open quick settings, terminal input, Folio/Chromium launch and titlebars provider checks passed. Broader gesture/performance checks remain; this is not a release.


The current source changes are now included as reviewable patches in `patches/`.
`sources.json` pins their source archives and checksums. Applying all three
patches to clean release archives reproduces the source bytes used by the tested
builds. `hyprland-android.bundle` carries the exact local 7cbca81 commit on the
official 11cbc6c release prerequisite, preserving its compositor/plugin ABI
identity without needing to publish a branch before review. The bundle and
patches describe the same changes. Mesa uses the pinned Android branch without
an additional local source patch.

Use `build.py` for the current cohort. Its clean aquamarine, Hyprland, titlebar
and Mesa builds have been exercised separately. `rootfs/build-aquamarine.sh` delegates to the same builder with
`--component aquamarine`; it no longer builds the obsolete 0.14 cohort.

## Rebuild from the pinned source

Use an x86_64 Linux host with Clang/LLVM 23.1.5, CMake, pkgconf, Git, Python
3.14 and static aarch64 QEMU. `host-tools.lock.json` records the four extracted
host packages used by the validated build (ninja, meson, tqdm and lld). Verify
their checksums and Arch signatures before extracting into a workspace prefix;
no host package replacement is needed.

Prepare both directories from the reviewed runtime image and locked packages:

```sh
python3 rootfs/graphics-runtime/prepare.py \
  --runtime-image /path/to/reviewed-rootfs.bin \
  --image-sha256 REVIEWED_IMAGE_SHA256 \
  --sysroot /path/to/new-arm-build-root \
  --host-tools /path/to/new-host-tools \
  --cache /path/to/package-cache
```

The default host verification keyring is
`/usr/share/pacman/keyrings/archlinux.gpg`; `--arch-keyring` accepts a separately
reviewed Arch keyring. Preparation verifies the image checksum and all locked
runtime versions, verifies host-tool signatures before extraction, and installs
the 45 ARM development packages through signed pacman. It requires user
namespaces and static QEMU, and refuses existing output directories. Development
packages are not installed on the Android guest. Build metadata is stored beside
the sysroot because its package-managed root directory is mode 0555. Host service
and ownership hooks can report unsupported operations in this unbooted user
namespace; package dependency checks and subsequent builds remain required.

`build.py` installs newly built aquamarine and Hyprland headers/libraries into
this disposable sysroot for downstream consumers, so never pass a live/user root.

```sh
python3 rootfs/graphics-runtime/build.py \
  --sysroot /path/to/disposable-arm-build-root \
  --host-tools /path/to/extracted-host-tools \
  --cache /path/to/source-archives \
  --work /path/to/new-graphics-build --jobs 6
```

The script verifies source archive and patch hashes, fetches the exact Hyprland
prerequisite and local bundle, initializes the parent-pinned submodules, and
builds aquamarine → Hyprland → titlebars → cursor → Android Mesa.
`--component` selects one component when its build dependencies are already in
the sysroot. `--prepare-only` fetches/verifies sources without compiling.

Outputs are in `stage/`, with Mesa isolated under
`opt/omarchy-android/mesa/root`, package license files, and a build record per
invocation. Cursor self-tests and the exact compositor ABI probe run under QEMU.
The other runtime and device gates remain required after generating a new
payload. Source-identical builds from different directories can have different
binary hashes; no byte-identical-build claim is made.

Assemble a new package input directory after the builds finish:

```sh
python3 rootfs/graphics-runtime/package.py \
  --stage /path/to/new-graphics-build/stage \
  --sysroot /path/to/locked-runtime-root \
  --output /path/to/new-package --version 20261202 --release 1
cd /path/to/new-package
makepkg --config makepkg-aarch64.conf --nodeps --nocheck
```

`--stage` can be repeated for separate component builds. Assembly checks the
five required components, all ARM ELF headers, internal symlinks and licenses;
derives dependency requirements from the installed runtime package metadata;
and records the rebuilt ELF hashes in the payload. It refuses conflicting files
or an existing output directory. The output is unsigned until the reviewed
signing step. `--nodeps` avoids asking the x86 build host to install ARM runtime
libraries; a signed ARM pacman transaction must validate the resulting package.

All five separately rebuilt components assemble into a package with the same
55 dependency constraints as the tablet-tested build. Package 20261130-4 corrected titlebars provider metadata without changing the
binary payload. Package 20261130-6 adds the bounds-checked cursor
plugin rebuilt against the RC2 ABI; the other 14 ELF payloads remain identical.
Its signed host installation, full ARM self-test and ABI probe pass. See the
[catch-up review](../../docs/omarchy/mainline-catchup-review.md) for device evidence.

Review package `20261202-1` rebuilds aquamarine and the RC2 cursor from the
same sources with `-ffile-prefix-map` and `-fmacro-prefix-map`. Source, build,
sysroot and toolchain paths map to neutral names. Both aquamarine copies and
the cursor contain no home-directory strings and add no dynamic-symbol
requirements; the other 12 ELF files are unchanged. The three aquamarine
unit tests and cursor full self-test/API/ABI probe pass under ARM emulation.
Earlier device results belong to the preceding package; this metadata-only
rebuild has not repeated them. New package and migration hashes are recorded
in `payload.json` and the APK runtime/update properties. A distribution APK
still requires regeneration of the full image and package inputs together.

Package `20261202-2` retains all 15 ELF files from that rebuild and adds the
session's Vulkan descriptor to the signed payload. Mesa installs its original
descriptor below the relocated `/opt` tree but names `/usr/lib` inside it;
`package.py` derives `freedreno_icd.json` with the actual bundled library path.
The configuration checksum is included in the graphics manifest, so the runtime
target changes with it and installed guests receive the same correction through
the signed migration transaction. The Agent image verifier checks the descriptor
as well as the driver and its dependencies.
