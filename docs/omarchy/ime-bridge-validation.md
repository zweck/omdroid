# Composed keyboard input on RC3

Omdroid previously requested raw Android key events and disabled predictive/Chinese
composition. Enabling composition alone exposed a second limitation: the nested
Xlorie → cage → Hyprland keyboard path carries physical keycodes without the
Unicode mapping created by the outer X server. This predates the RC3 upgrade.

The desktop now accepts Android composition through an optional embedded-X11 hook
and an app-UID-restricted local socket. The guest routes edits to a native Wayland
virtual keyboard or the focused inner XWayland keyboard. Text stays in memory;
the bridge never uses the clipboard or reads guest field contents. Password/PIN
focus selects a password editor, and every bridged editor disables personalized
learning. Standalone Termux:X11 retains its existing input route.

The Android side computes minimal preedit replacements, avoids duplicating an
unchanged commit, converts known UTF-16 suffix deletion to code points, and clears
composition after physical caret movement or transport loss. Focus generations
reject obsolete edits. A supervisor and an idle-disconnect reader recover the
receiver without consuming the first subsequent keystroke.

XWayland requires one keymap update per batch. The initial implementation changed
individual keys; 40–150-character probes lost their entire commit while the client
processed map notifications. Batched updates pass the same probes at 1, 2, 10,
40, 100, 120, 121 and 150 distinct characters. Borrowed mappings are restored after
each edit. Native Wayland sends literal characters on printable keycodes, with
bounded maps and UTF-8 supplied through standard input.

## Tested artifacts

Embedded X11 is `10bbe3b32720c378a54524b1b7af751066c92ca3` throughout.
The guest images and signed package cohort are unchanged from the RC3
migration/reset tests. The integrated APKs verify all 146 overlay entries.

| APK | Parent source | SHA-256 | Coverage |
|---|---|---|---|
| 74 | `f13c71aa1356a3c7dd41797c7d7a53a5d320e337` | `eb7e38f5d7edecf9c5e3ab7c24b6dcb8779c25826857acd606b080cff4089f1d` | Automated composition and actual Samsung/Bluetooth input |
| 75 | `47b69d60b74084f8d805f1111e63e25f54d1d8c9` | `7b56bfa020643bc307a7251bebe7fd40b4d0e6510e2a4d963c83fc2b05943532` | Main reconciliation, repeated 64-case input suite, Settings, network, dock/display and audio |
| 76 | `d1d726b55f268f56dfef713aaa9fc7c3dc84c5e6` | `c812c5892d01fb60b34b2077fa6f0e3428ee7c6919b5873a0f2eca28dd4299c8` | Final bwrap installer compatibility fix |

The only functional change from APK75 to APK76 is the bwrap installer's
unchanged-file check: the locked guest has `sha256sum`, but no `cmp`.
SHA-256 comparison of every APK member finds only that helper, its manifest,
signing metadata and the embedded X11 build identity changed. Normalized DEX
comparison confirms the latter is commit/version metadata; executable input
behavior and native libraries are unchanged. The installed APK76 then passes
its packaged-installer probe: two invocations preserve the shim's modification
time and the saved real binary. Its boot preserves the image stamp, all 634
checked original configurations and Samsung Keyboard, without an Android reboot.

## Android validation — December 3, 2026

A temporary test input method called the real Android `InputConnection` in the
installed APK. An isolated Qt fixture checked exact expected text hashes in both
XWayland and native Wayland. The packaged receiver was used, without a diagnostic
replacement. All 64 recorded cases passed on both APK74 and the reconciled
APK75, including:

- Chinese preedit `ni` → `nih` → `你好`, followed by an unchanged commit.
- Prediction replacement `hellp` → `hello`, without duplicated text.
- Emoji insertion, UTF-16 backspace, code-point deletion and IME Backspace.
- Cursor navigation and insertion in the middle of text.
- Password editor attributes, masked-field edits and preservation of the normal field.
- Rejection of an obsolete focus generation, followed by successful fresh input.
- A native cursor-key event during composition, followed by a new candidate.
- Termination of only the receiver during an active preedit; supervisor recovery
  and the first new composition/commit, with the compositor unchanged.
- A 150-character Chinese commit crossing keymap batch boundaries, then deletion.
- IME Ctrl+A and replacement, cancellation of preedit, and rapid correction/commit
  in a single Android batch edit.

Samsung Keyboard was restored and the temporary test input method was removed.
Installing these candidates required no Android reboot. All 634 checked original
desktop configuration files remained unchanged after installation; input tests
used the separate RC3 guest.

Both parent flavors pass lint and 597 unit tests each (one conditional generated-
payload skip); embedded X11 passes 63 tests. All 13 guest harnesses pass, including
seven IME protocol tests. The native helper build is documented in
[the source README](../../rootfs/text-input/README.md); lifecycle and framing are in
[the launch contract](launch-contract.md#composed-input-host---guest).

## Hands-on confirmation

On APK74, the user confirmed that Samsung Keyboard Chinese candidate selection
and English predictions reach the normal text field, and verified a physical
keyboard and mouse connected over Bluetooth.

On the main-reconciled APK75, the user confirmed external-display output,
keyboard/mouse input while docked, return to the tablet after undocking, and
an audible two-tone speaker test. The compositor PID and start time were
unchanged before/after the dock window, with no recorded crash. Android reports
a completed Wi-Fi association; guest DNS, TLS and HTTPS checks passed.

These physical confirmations are separate from injected input tests. Dependency
PRs must still land before the parent PR; these results do not merge them or
approve distribution signing.
