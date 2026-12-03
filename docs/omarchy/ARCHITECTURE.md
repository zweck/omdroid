# Omarchy on Android: architecture decision

Status: proposal, 2026-11-23. Supersedes the pmOS + Phosh guest.

## Goal

Swap the guest from postmarketOS + Phosh to Arch Linux ARM + Omarchy 4 (Hyprland,
omarchy-shell/Quickshell, omarchy themes and commands), keeping this project's
Android host (single APK, embedded Termux prefix, embedded X server, proot,
display-shift restart, settings).

## Why "native" is not available

- Hyprland's backend library (aquamarine) has four backends: DRM, Wayland
  (nested), headless, null. **There is no X11 backend.** Hyprland refuses to
  start on an X11 display, so it cannot replace Phoc in the current stack.
- Android's app sandbox gives no `/dev/dri`; DRM/GBM allocation is impossible
  inside proot. Unpatched Hyprland therefore cannot start in an Arch proot
  container at all.
- Consequence: Omarchy on Android is only possible as a **nested** compositor,
  and only with patches that carry its buffers over the nested Wayland path.

## The working chain

```
Android Surface
  Termux:X11 / Xlorie (in-process X server, DISPLAY=:0)      [host, bionic]
    weston -B x11 --shell=kiosk --renderer=pixman|gl        [host, Termux prefix]
      Hyprland (aquamarine WAYLAND backend, SHM/dma-buf)    [guest, Arch ARM proot]
        omarchy-shell (Quickshell), hyprlock/hypridle/hyprsunset, apps
```

Input path is the reverse: Android touch/key → Xlorie → weston → Hyprland.
Audio: Termux PulseAudio with `module-aaudio-sink`, published on
`tcp:127.0.0.1:4715` (proot cannot pass the credential-bearing unix handshake);
guest gets `PULSE_SERVER=tcp:127.0.0.1:4715`.

## Precedent (proven, MIT)

`BlackFireAlex/omarchy-android` v0.1.1 (MIT) runs exactly this chain, rootless,
as a Termux script bundle: patched aquamarine + Hyprland (Android KGSL/SHM
present path), patched weston x11 backend (XRandR refresh timing), patched
omarchy-shell (proot compatibility), Arch Linux ARM rootfs, 555-package closure.
Validated on Adreno 840. Its release bundle is a viable first guest payload; we
own the build later.

Our device (adb `Samsung foldable`): Android 17, Snapdragon 8 Elite Gen 5 ("canoe"),
`ro.hardware.egl=adreno`, Adreno 840, `/dev/kgsl-3d0` mode `crw-rw-rw-`,
`persist.sys.fflag.override.settings_enable_monitor_phantom_procs=false`
(phantom-process limit already disabled), 142 GB free. That is the reference
class for the accelerated path.

## What Omarchy loses without systemd

proot cannot run systemd (no PID 1, no cgroup delegation). Therefore:

- Hyprland is exec'd directly (`Hyprland --config ~/.config/hypr/hyprland.lua`)
  under `dbus-run-session` with a restricted session bus config.
- omarchy's systemd **user units** (quickshell/omarchy-shell, hypridle, hyprlock,
  hyprsunset, xdg-desktop-portal-hyprland) are started by our session script
  instead of `systemctl --user`.
- Any omarchy command that calls `systemctl` fails or is replaced; upstream's
  own roadmap lists "extend Android replacements for Omarchy features that
  assume systemd".

## Refactor surface (file ownership)

| Area | Change |
| --- | --- |
| `rootfs/build-rootfs.sh` | pmbootstrap → Omarchy payload builder (consume upstream bundle; own pins later) |
| `rootfs/package-rootfs.sh` | stage Omarchy rootfs + overlay; no pmOS chroot path |
| `rootfs/overlay/etc/phoshdroid/start.sh` | guest session: fake-proc/resolv prep → `dbus-run-session` → Hyprland + omarchy supervisor; no phoc/phosh, no `su` (use proot `-i 1000:1000`) |
| `app/.../proot/ProotCommandBuilder.kt` | `-i 1000:1000`, bind runtime dir (wayland socket), AQ_*/HYPRLAND_* env, drop pmroot/bwrap-shim relics |
| `app/.../proot/ProotService.kt` | also own host-side `weston` (+ optional `virgl_test_server_android`) process lifecycle and socket wait; stop both on exit |
| `app/.../LauncherActivity.kt` | readiness probe on `$XDG_RUNTIME_DIR/hypr/*` instead of the phosh log line; drop phoc.ini/phosh gsettings; keep display-shift restart and gaps |
| `app/.../settings/*` | GPU mode (kgsl/virgl), scale, refresh, audio; drop Phosh-only keys |
| `app/.../extraction/AssetExtractor.kt` | add XZ support (upstream guest ships `rootfs.tar.xz`) |
| assets | `rootfs.bin` = Omarchy desktop guest, `rootfs-agent.bin` = headless agent guest (both from `rootfs/package-omarchy-rootfs.sh`; see "Guest images"), `bootstrap.bin` = Termux prefix |
| naming | keep `com.phoshdroid.app` until the stack boots; rename is a separate, upgrade-breaking change |

## Guest images: desktop and agent

One packager builds both guest images from the same pinned bundle and overlay
(`rootfs/package-omarchy-rootfs.sh`, `--variant full|agent`):

| Image | Built with | Ships in | Contains |
|---|---|---|---|
| `rootfs.bin` (~920 MB zstd, ~3.4 GB extracted, 72,575 members) | `--variant full` (default) | `omdroid` flavour | the Omarchy desktop guest: cage + wlroots + libliftoff, Hyprland, Quickshell and the Omarchy shell, Chromium, fonts, GTK/Qt and the desktop userland |
| `rootfs-agent.bin` (~194 MB zstd, ~978 MB extracted, 24,773 members) | `--variant agent` | `tensorfold` flavour (Omdroid Agent) | the headless TensorFold guest: bash, coreutils, Python 3, the bundled `vulkan_tf` engine, the Vulkan loader plus the patched freedreno ICD under `/opt/omarchy-android/mesa`, and `/etc/phoshdroid/{ai,fake-proc}` |

The agent image exists because the agent session never loads most of the desktop
image. It is `/etc/phoshdroid/ai/omdroid-ai.sh` under proot: no compositor, no
shell, no browser, and no font at all in the guest, because the chat UI is HTML
drawn by Android's WebView on the host side and the inference engine is headless.
`AGENT_EXCLUDE_PATHS` in the packager is the explicit list of what the agent
image leaves out (desktop compositor and shell, browsers, fonts, GTK/Qt and GIR
data, documents and media, build-time headers and static libraries, systemd/udev,
and the guest distro's software GL/LLVM stack).

`rootfs/verify-agent-image.sh` asserts both halves of the contract: python3, the
`ai` tree, the fake `/proc` files, the Vulkan loader and the freedreno ICD (with
every one of its 24 shared-library dependencies resolved inside the image) are
present, and no `cage`, `Hyprland`, `quickshell`, `chromium` or `noto-cjk` path
survives. The packager runs it before it reports success and
`:app:assembleTensorfoldDebug` runs it before it merges assets, so a missing or
wrong image fails the build instead of the phone.

Each APK carries exactly one image. `app/build.gradle.kts` stages the assets each
flavour ships — `rootfs.bin` for `omdroid`, `rootfs-agent.bin` for `tensorfold`
(the agent APK also leaves `desktop.bin`/`desktop.properties` out, because only
`LauncherActivity` installs them and the tensorfold manifest removes that
activity) — and the launchers read the name from `BuildConfig.GUEST_IMAGE_ASSET`,
with `GUEST_IMAGE_REQUIRED_BYTES` as the matching free-space precheck.
`AssetExtractor` sniffs zstd/gzip from the stream and returns the asset's
sha256 as it extracts. A completed first extraction records that image in
`.extraction_complete` (`versionCode`, `asset`, `sha256`). Production calls the
first-install entry point, which refuses every existing marker before opening
an asset. Existing roots are selected and validated through `GuestRuntimeAccess`;
a runtime change uses the signed sibling-copy migration, and managed desktop
or overlay changes use their existing update paths. The image stamp is provenance,
not permission to overwrite an installed guest on an APK-version change. The
legacy prefix retains guest roots; host binaries update in a separate versioned
directory. Both flavors share this policy, and interrupted first extractions
retry while excluding model writers, migration and reset.

## Milestones

- **M0 de-risk (device):** run the upstream Termux installer on the phone, boot
  Omarchy, record frame cadence, input latency, GPU mode actually used. Gate for
  everything else.
- **M1 payload:** verified bundle, guest repacked for the app, host weston
  relocatable into our prefix, findings recorded.
- **M2 app wiring:** builder + Kotlin + session script; `./gradlew :app:test`
  and `:app:assembleDebug` green.
- **M3 device bring-up:** GPU mode fallback chain kgsl → virgl → pixman,
  scaling/orientation/fold, audio, input edge cases.
- **M4 UX:** settings, notification, splash copy, docs, optional rename.

## Risks

- Android 17 / 8 Elite Gen 5 kernel differences from the validated Adreno 840
  reference (KGSL buffer path is the sensitive part).
- APK size ~1.6 GB (sideload only; Play is already out of scope for this size).
- Patched third-party compositor stack: we inherit their pins and must track
  upstream Hyprland changes.
- omarchy-shell under proot is the least proven layer (frequent QML child
  processes; phantom-process limit already disabled on our device).
