# Cursor SHM stride and bounds

The cursor-focus plugin used the third return value of `beginDataPtr()` as
the row stride. That value is the mapped byte length. For a 24×24 ARGB8888
cursor, it advanced 2,304 bytes per row instead of 96, reading outside the
image on the second row and potentially crashing Hyprland.

`cursor_buffer_access.hpp` now reads `shm().stride`, rejects invalid dimensions
and strides, and checks that every pixel fits inside the returned byte length
before invoking the classifier. The check uses subtraction and division to
avoid overflow; it permits padding between rows without requiring padding
after the final row. An RAII guard pairs every successful `beginDataPtr()` call
with `endDataPtr()`, including early returns and consumer exceptions. Rejected
mappings do not enter the focus tracker.

Run the host regression suite with:

```sh
bash rootfs/test-text-focus-cursor.sh
```

CI runs this suite with AddressSanitizer and UndefinedBehaviorSanitizer. It
covers the reported 24×24 layout, padded and unaligned rows, missing final-row
padding, truncated mappings, null pointers, invalid strides and dimensions,
overflow, maximum dimensions, transparency, and mapping cleanup. The same
tests run in the existing guest builder's full `--self-test` mode.

Validated locally on 2026-11-30:

- Original length-as-stride reproducer: ASan reports heap-buffer-overflow.
- Fixed host bounds suite and full cursor/theme/focus self-test: pass with
  ASan/UBSan. Leak detection was disabled because the execution environment
  uses tracing, which LeakSanitizer does not support.
- AArch64 build and full self-test under QEMU: pass against main's Hyprland
  0.56.1 headers and runtime. Plugin API 0.1 and the full ABI string match
  `Hyprland --version`; all 101 required dynamic symbols resolve, and required
  GLIBC/GLIBCXX symbol versions are present.
- Separate AArch64 build against the RC2 branch's Hyprland 0.57.2: full self-test
  and API 0.2/full ABI probe pass. Only the generated RC2 probe's expected API
  version was adjusted, matching that branch's existing self-test.

The integrated RC2 overlay binary targets Hyprland 0.57.2, patched commit
`7cbca81a6eb5f81c0867d29ed59886b50e82b584`, with plugin API 0.2. It was
cross-built with Clang 23.1.5 and the matching RC2 headers and runtime. SHA-256:

```text
4990c168a57229576cd9152fb18245fb2de4284e68954966f2b057c3a9b9a8dd
```

It is registered in graphics package `20261202-1`. Aquamarine is also rebuilt with neutral diagnostic paths; the other 12 graphics
ELFs match package `20261130-6`. The package, image and APK overlay must all
contain this binary and matching runtime requirements. PR #72 carries a separate
API 0.1 build for main's Hyprland 0.56.1; merge it first, then this ABI update.
Its path-remapped review rebuild is `a4a8866aa7c35e47b78f8591d7ff6cc70a368aa02857d8c703f7abcf6ab9f8c0`;
the tablet result below belongs to the preceding artifact. The standard container
builder now maps source and build paths to neutral names.

Rebuild the RC2 plugin with `rootfs/graphics-runtime/build.py --component cursor`
and its locked RC2 sysroot. The builder runs full ARM self-tests and the exact
compositor ABI probe. `rootfs/build-text-focus-cursor.sh` remains the guest
container rebuild path for the runtime installed in that container.

Integrated tablet validation is recorded in
[the catch-up review](mainline-catchup-review.md). Host and QEMU results alone
do not establish device compositor stability.

The preceding RC2 binary (`d03bd792732d6ab6e82ee75d97fc495648d62bbf6b01f948e2f1f252196a60cd`) passed the integrated tablet regression: three text/hidden/arrow/default
cursor cycles, application relaunches and configuration reloads. Hyprland keeps
the same PID and start time, and no new crash report appears. X11 paste/key
input and normal/password/nontext focus also pass. This validates the API 0.2
RC2 binary. The current path-remapped artifact passes full QEMU self-tests and
API/ABI probing with no new dynamic-symbol requirements or home-directory strings.
Its device run has not been repeated for this metadata-only rebuild. PR #72's separate API 0.1 binary retains its own validation scope.

Separately, PR #72 passed tablet validation on 2026-12-01 in a newly
extracted disposable guest using its Hyprland 0.56.1/API 0.1 binary
(SHA-256 `7388b2fe6e84dc4bc48bf24d8571d9d106a7f4a78f820cdafc1727611d895686`). A compositor-launched X11 fixture
mapped on Hyprland's selected `:2` without a display override. Three cycles of
text/arrow theme cursors, explicit 24×24 ARGB and transparent cursors, text
input, config reload and close/relaunch retained the same compositor PID and
start time with no new crash report. The loaded plugin hash and full compositor
ABI were checked on the device. A separate run also verified text/nontext
focus records, actual Android/Wayland clipboard transfer and rotation; see
[display routing validation](xwayland-display-routing.md).

The local test APK was built from `33e447a370c4c152f7e63f42287fbabcf4979cb6`;
its only source adjustment selected an isolated guest name. APK SHA-256:

```text
39f5742ddb446f3ea106efe3129077b166c322fa275a9adb53dcf17fd2b7c67c
```

The old image's two XWayland executables were checksum-verified against the
image and given their declared execute bits (0700 → 0711) before the test.
Their contents were unchanged. This fixture preparation does not establish
fresh-extraction permission correctness; The extractor fix in this branch is validated separately.
The exact reference APK was restored afterward, and all 634 original
configuration files matched their pre-test hashes. No release has been made.
