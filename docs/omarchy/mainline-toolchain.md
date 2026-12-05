# Android toolchain and dependency update

The catch-up changes the embedded X11 module from its former `app` layout to
upstream `lorie`, and updates the embedded terminal modules. Their build files
require the newer Android plugin APIs. The parent therefore moves Gradle
8.11.1 to 9.5.0, AGP to 9.3.3, and Kotlin to AGP’s built-in 2.4.21 integration;
Java remains 17. All Android subprojects use compileSdk 37.2. The parent keeps
its NDK 27.2.12479018; X11 uses NDK 29. Target SDK remains 35 and minimum SDK 31.
This is a coordinated toolchain update, not an incidental consequence of the
rootfs changes. AGENTS.md records these requirements, the current module
layout and the distinction between host tests and a bootable APK.

The merge of current main preserves versionCode 37 / versionName
0.0.37-alpha (standalone Omdroid Agent keeps versionCode 41 / 0.1.12-alpha) and both `omdroid` and `tensorfold` product flavors. This feature
branch does not allocate a release version. `:app:lintDebug` checks both flavors;
`:app:test` currently exposes debug unit tests only, so stale release XML is
not evidence of release validation.

The submodule changes have their own upstream reviews:

- [Embedded terminal update](https://github.com/zweck/termux-app/pull/1),
  pinned at `c8e3f7a8fa531399e34d6579d58120b6a361f4e1`.
- [Embedded X11 update and IME coalescing](https://github.com/zweck/termux-x11/pull/2),
  pinned at `10bbe3b32720c378a54524b1b7af751066c92ca3`.

Both exact commits were fetched successfully from empty repositories using
only the upstream `zweck` URLs. `.gitmodules` retains those upstream URLs and
`phoshdroid-integration` branch names. The commits are available through the
upstream reviews, but **maintainer review and landing on the upstream branches
remain required before merging the parent PR**. Recheck the pins if those
reviews are rebased or squashed. No personal fork is the permanent dependency.

Rechecked against Omarchy 4.6.0 and Omdroid main `2abf5b2` on 2026-12-04:
**both dependencies remain necessary and both PRs are still open/unmerged**.
The upstream terminal branch remains at `3e3b93a5b004dc366a5496926474221e1147f634`;
its old Gradle configuration lacks the AGP 9 adaptations in the pinned update.
The upstream X11 branch remains at `8f0f02e68f60fa881a4e9d20789596906e79c137`;
it has the old `app/` layout, no `CmdEntryPoint.startEmbedded`, and no
`ImeEditSink` consumed by Omdroid's composition bridge. Omarchy's desktop
release does not replace these Android libraries. The parent gitlinks remain
at the reviewed heads above; neither dependency was dropped or silently rebased.


For the RC3 implementation and subsequent Settings repair, host validation passes for both application
flavors (560 tests each, one skip each), X11 (54 tests, including the 20 IME
policy tests), and the terminal emulator (145 tests), with no failures or errors.
Both flavors pass lint. The local build includes the generated desktop payload;
a checkout without it has a second conditional skip. These checks do not validate
a standalone X11 or Termux APK, nor replace physical IME checks for the latest
X11 lifecycle port.

TensorFold uses the selected guest root and separately versioned host runtime.
It refuses an old or unconfirmed root before writing an overlay or preparing
models. Fresh and confirmed compatible roots are supported. An old standalone
TensorFold installation does not yet have its own migration UI; it fails closed
with an update message. The standalone package has separate app storage, so
the desktop launcher cannot migrate its guest. A dedicated standalone migration flow remains
follow-up work; an incompatible standalone guest is not silently modified.
RC3 Agent APK67 passes first-download extraction, exact image stamping,
complete model download and native Python/TLS/Vulkan/root-broker checks on
Android. The real engine and proxy start on Adreno 730 and return `OK` for
a bounded synthetic completion. Startup bootstraps pip offline into a private
Python environment, preserving Arch's externally managed system Python. The
running proxy and its shell tool both use that environment, with pip 26.2.2
and Git 2.56.1 verified. UI Stop succeeds and the fresh test app is removed,
with the reference APK, fresh desktop readiness and all 634 original
configuration hashes verified afterward.

The first standalone Agent device test exposed a startup crash before its
activity opened: the shared X11 library tried to create a context for the
build's default desktop package. `LorieApp` now uses the installed application's
identity, keeping each flavor's preferences private. A real application-startup
regression fails with the original `NameNotFoundException` and passes with the
fix. Parent CI now runs both embedded-module test suites explicitly.
