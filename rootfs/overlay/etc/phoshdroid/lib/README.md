# Android aquamarine candidate

`libaquamarine.so.15` is the local mainline catch-up candidate: aquamarine 0.16.0 with Omarchy's 0.16.0-1.2 patches and the rebased Android allocator, presentation, touch, damage and two-buffer changes.

This is an ABI change from the old `.so.13` overlay. It must ship with the rebuilt Hyprland and the complete refreshed runtime, not as an independent desktop.bin update. Device validation and production packaging are still in progress; build-aquamarine.sh delegates to the pinned source builder for this cohort.

- SHA256: `23b8a849b88cdfbdcfeb9da30a7087c0cc26b812ac36236f2e1b0695fdf2a001`
- Size: 1856208 bytes
- Upstream source: https://github.com/hyprwm/aquamarine/releases/tag/v0.16.0
- Omarchy package recipes: `ba8cd4d884193a187bcc4f695488c78b2d8e0fa3`
- Rebuild inputs and method: [graphics runtime](../../../../graphics-runtime/README.md)
- Build: Clang 23.1.5 targeting aarch64, libstdc++ 16.1.1 and the frozen current ARM dependency set.
- Validation: compiled with all Omarchy patches; attachments, output and commitThread tests pass under ARM emulation. The preceding build (`2908997d27d88af2dac182ca6d6722ed5b6c5f9b0c94fb4ce6ee3388f18ecbac`) passed APK15 nested KGSL presentation, touch-to-open quick settings and the exact live ELF hash check on the tablet. The current path-remapped rebuild passes those host tests, adds no dynamic-symbol requirements and contains no home-directory strings; device validation has not been repeated for this metadata-only change. Full gesture/performance checks remain open.

`AQ_WAYLAND_FULL_DAMAGE=1` restores whole-surface damage. `AQ_WAYLAND_SWAPCHAIN=3` restores the larger ring; the default is two buffers. `AQ_TRACE=1` enables tracing. These switches retain their prior meaning.

The APK overlay and `/opt/omarchy-android/aquamarine` contain the same rebuilt library. `start.sh` puts the overlay first in `LD_LIBRARY_PATH`. The licence is BSD-3-Clause; see LICENSE.
