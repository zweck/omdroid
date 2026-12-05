# Pinned Omarchy Android adaptations

`../../desktop.lock.json` pins Omarchy **4.6.0**, resolved commit
`1b37ae97a9c2f52ed8ad156182f6b6505175d10e`, and its source archive checksum.
`package-desktop.py` applies these patches with `git apply --check`, copies the
maintained Android bridge from the overlay, and builds a deterministic payload.
Neither a moving branch nor `latest` selects the desktop source.

The patch retains the upstream UI and command behavior while adapting:

- Shell launch, application launch and IPC to a guest without user systemd.
- Plugin discovery to the prebuilt, length-framed index. First-party adapters
  live inside their original source directories, preserving upstream trust checks.
- Wi-Fi, Bluetooth and audio to the existing Android bridge, using native
  Omarchy panel components and retaining Android's permission/confirmation flow.
- Display controls to the nested output, and services without guest hardware.
- Codex launch to Omdroid's existing explicit consent wrapper.
- Version reporting and desktop updates to the APK's pinned release.
- Agent usage refresh after the startup cover finishes, with at most two
  collectors running concurrently under PRoot. Cached records remain visible;
  explicit refreshes and the normal periodic refresh are retained.
- On-demand bar-widget components: the built-in bar publishes all
  widget metadata, but imports a widget implementation only when configured in
  the layout. Native sessions retain upstream lazy loading; custom bars keep their eager catalogue.
- Cacheable shared QML modules: Commons and Ui retain their module identifiers
  while loading from the APK's fixed `/usr/share/omarchy` installation path.
- Initial wallpaper path reuse under PRoot: consume the launcher's resolved
  path once; later service creation and plugin reload resolve the current link.

The older runtime adaptations originate in BlackFireAlex/omarchy-android
v0.1.1 (MIT; see `LICENSE.android`). They are rebased here onto the selected current source rather than
applying the old patches with rejected hunks. Existing Omdroid Android controls
are likewise ported to the current upstream panels. The source tree retains
Omarchy's own license.

The package locks and owned graphics package select the current compatible
Hyprland, aquamarine, Mesa, Qt and Quickshell cohort. See
`../../guest-update/README.md` for signed full guest migration and user-package
preservation. The desktop payload alone does not upgrade guest packages.

Agent collection retains current Omarchy's two-worker limit on both native and
PRoot sessions. The Android adaptation waits directly on tracked child PIDs,
avoiding repeated jobs/wc subprocesses, and defers the initial automatic refresh
until desktop readiness. Provider filters, error status, manual refresh and
periodic refresh are covered by the packaged scheduler/QML tests.

Patch number 0006 is reserved for the startup-cover follow-up. Patch 0007
carries the landed icon-scan change. Package-provider and custom-launcher preservation use 0008 and
0009 so this series has no duplicate sequence numbers.

The final 4.6.0 port preserves upstream command discovery in `/usr/bin` and
uses the current effective bar configuration when deciding which widgets to
load. Custom bars retain access to the full widget catalogue.
