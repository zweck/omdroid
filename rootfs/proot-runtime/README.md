# Current PRoot compatibility build

`lock.json` pins Termux PRoot5.1.107.102 at commit
`52d65a4dc140ca554d241a1438ddd4f6b00c9813`, its source archive checksum,
patch checksums and Android NDK27.2.12479018. The host runtime packager builds
this source against the libtalloc/libandroid-shmem headers and libraries from
the verified `host-runtime.lock.json` packages. It records the source build
separately from those base package inputs in `assets/host-runtime.json`.

The patches address two reproduced Android failures:

- `0001`: convert the emulated proc root's host path back into the caller's
  guest namespace before canonicalization. Without this, even opening
  `/proc/self/root` fails and the current desktop portal rejects caller identity.
  The patch preserves readlink output and the portal's authentication policy.
- `0002`: initialize the guest-path argument used by the ordinary chroot exit
  handler. Otherwise a nested chroot can abort PRoot in a path comparison.
- `0003`: include the string-function declarations used by the ashmem adapter,
  allowing the pinned compiler to build it without implicit declarations.

Build the complete host runtime using the normal entry point:

```sh
ANDROID_NDK_HOME=/path/to/android-ndk-r27c \
TERMUX_PKG_CACHE=/path/to/package-cache \
PATCHELF=/path/to/patchelf ./rootfs/build-bootstrap.sh
```

For a staged native-only build, run `rootfs/package-host-runtime.py` with
`--ndk`, `--cache`, `--patchelf`, `--output` and `--manifest`. The build rejects
an unexpected NDK or patch checksum. It retains upstream optimization flags,
maps build paths before stripping and checks the packaged dependency closure
and16KB segment alignment. Two clean builds have produced identical native
files and provenance manifests; the final APK still needs Android validation.

The managed prefix retains base package inventory and copyright notices.
The actual executable and loader used by the app are the paired files in
Android's native library directory; `PROOT_LOADER` explicitly selects that
loader. The source-build manifest identifies their override of the original
package binaries. The matching source license is in `COPYING`.

Device regressions are in `docs/omarchy/tools/proot-root-check.sh` and
`proot-lifecycle-check.sh`. Run the root check inside a disposable Android guest
with emulated UID0 and `/proc` bound; its nested chroot requires that identity.
Run the lifecycle check with the normal guest UID. The tests cover root inode
identity, relative openat access, link/no-follow behavior, child exit, nested
chroot, fork/exec, thread exec, signals and pipelines. They create temporary
fixtures and do not require Android root or a tablet reboot. Linux-host results
alone do not establish Android compatibility.
