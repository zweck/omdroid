# Releases 0.0.37-alpha (desktop) and 0.1.12-alpha (agent)

Round: publish both Omdroid packages from one host, rewrite the README so a
stranger can act on it.

Branch `release/0.0.37-agent`, cut from `origin/main` = `25708dc` (contains PR
#120, the llama.cpp unix-socket backend). Merged as PR #121 into `main` =
`2abf5b2`, whose tree is identical to the release commit `9788ac1`.

## STATUS TABLE

| # | Item | Status | Proof |
|---|------|--------|-------|
| 1 | Version bump: desktop 36 -> 37, agent 40 -> 41 | PASS | `app/build.gradle.kts`: `0.0.37-alpha` (vc 37), `0.1.12-alpha` (vc 41) |
| 2 | `:app:assembleTensorfoldDebug` (agent APK) | PASS | `BUILD SUCCESSFUL in 1m 39s`; APK 349,571,140 B; aapt2 `versionCode='41' versionName='0.1.12-alpha'`; carries `assets/bootstrap.bin`, `assets/rootfs-agent.bin`, `assets/models.json` |
| 3 | `./rootfs/package-omarchy-rootfs.sh` (desktop guest image) | PASS | `PKG_EXIT=0`; `rootfs.bin` 984,203,942 B, 72,589 members; `desktop.bin` 26,138,661 B; overlay applied (fake root, uv 0.13.12, `/etc/phoshdroid/ai`, cage + wlroots + libliftoff) |
| 3b | Agent guest image verification | PASS | `verify-agent-image.sh`: `Members: 24996, compressed 206M, VERDICT: PASS`; the image carries `etc/phoshdroid/ai/bin/llama-server`, `omdroid-ai.sh`, `qwen-demo-server.py`, `models.json` |
| 4 | `:app:assembleOmdroidDebug` (desktop APK) | PASS | `BUILD SUCCESSFUL in 39s`; APK 1,144,934,995 B; aapt2 `versionCode='37' versionName='0.0.37-alpha'`; carries `rootfs.bin` (984,203,942), `bootstrap.bin` (71,844,011), `desktop.bin` (26,138,661), `desktop.properties`, `models.json` |
| 4b | `verifyOmdroidAssets` executed (not skipped) | PASS | `rootfs.bin 984203942, bootstrap.bin 71844011, desktop.bin 26138661, models.json 4204; desktop.properties matches desktop.bin; 0 image overlay(s)` |
| 5 | `./gradlew :app:test` | PASS | in `:app:test :app:lintDebug --continue`: `BUILD SUCCESSFUL in 3m 15s`; 2,192 tests across the four variants (252 result files), 0 failures, 0 errors |
| 6 | `./gradlew :app:lintDebug` | PASS (known 4) | `omdroidDebug` 0 errors; `tensorfoldDebug` exactly 4, all `ForegroundServiceType` -- the pre-existing four in `ModelDownloadService.kt` / `ProotService.kt` |
| 7 | Leak gate | PASS | `git diff --cached \| grep -nE "/home/phil\|\.hermes\|192\.168\.\|100\.[0-9]+\.\|72c03583\|SM[-_]F9"` -- no match (exit 1) |
| 8 | Release `v0.1.12-alpha` with the agent APK | PASS | published by the owner at 17:01:26Z; asset 349,571,140 B, GitHub digest `sha256:c391366277635597c53aa68bbc955835ea248ad242bd880bf9d844057e01cd89`; `releases/latest` answers `v0.1.12-alpha` |
| 9 | Release `v0.0.37-alpha` with the desktop APK | PASS | asset `omdroid-0.0.37-alpha.apk`, 1,144,934,995 B, GitHub digest `sha256:61d5f541c884e7579ed8a1c3ecd5a269d20583d76ed0cee48b959976a6983d68` (byte-identical to this round's build); the release is a pre-release |
| 10 | README rewritten for both packages | PASS | `README.md`, 591 lines; a download table for both packages with sizes and sha256s |
| 11 | Pull request | PASS (merged) | PR #121 "release: 0.0.37-alpha and Omdroid Agent 0.1.12-alpha", merged into `main` at 17:01:26Z by the owner |

## Assets

| Asset | Bytes | sha256 |
|---|---|---|
| `omdroid-agent-0.1.12-alpha.apk` | 349,571,140 | `c391366277635597c53aa68bbc955835ea248ad242bd880bf9d844057e01cd89` |
| `omdroid-0.0.37-alpha.apk` | 1,144,934,995 | `61d5f541c884e7579ed8a1c3ecd5a269d20583d76ed0cee48b959976a6983d68` |

The agent APK's two images are byte-identical to the build measured on the device
(`bootstrap.bin` sha256 `0aaedff7...`, `rootfs-agent.bin` sha256 `b31fa0d5...`); the
only difference from that measured build is the version stamp, vc 40 -> 41.

## Premise checks

- **"The agent guest image and bootstrap now ship in the APK" -- not a change.**
  0.1.11 already shipped both: its APK carries `assets/rootfs-agent.bin`
  (207,949,647 B) and `assets/bootstrap.bin` (91,623,594 B). What changed is their
  content: the new image (214,978,089 B) carries `ai/bin/llama-server` and the
  unix-socket supervisor, and the catalogue has the Qwen4 entry (`models.json`
  3,092 -> 4,204 B). The release notes describe that instead of claiming the image
  is new to the APK.
- The agent APK described in the brief (349,572,784 B, sha256 `fb6b5c63...`, built
  from `25708dc` in the `build/agent-image` worktree) was rebuilt here from the
  same commit so the published APK reports its own version; its assets were copied
  from that worktree and hash to the same digests.
- `rootfs/overlays/` does not exist in this tree, so the desktop APK carries no
  delta overlay (`syncGuestImageOverlays` NO-SOURCE). The image itself is new, so an
  update extracts the new base over the existing tree.
- No device was attached (`adb devices` empty): neither APK was installed this
  round.

## Notes for the owner

- **The agent release carries the "latest" badge.** GitHub allows one per repo;
  `releases/latest` answers `v0.1.12-alpha`, and the README links each package to
  its own tag (`/releases/tag/v0.1.12-alpha`, `/releases/tag/v0.0.37-alpha`) rather
  than to `/releases/latest`.
- The agent release is a full release, not a pre-release: that is how it was
  published, and it is also what GitHub requires for the latest badge (a pre-release
  cannot be marked latest). The desktop release is a pre-release, as 0.0.32 to
  0.0.36 were; `gh release edit v0.0.37-alpha --prerelease=false` if you would
  rather it were a full release too.
- **Tag names are mixed for the agent line now:** `v0.1.12-alpha` (as the brief
  specified) beside `omdroid-agent-v0.1.11-alpha` and older. The desktop line is
  unchanged.
- The PR was merged by the owner before this round finished, so the tags were
  created against `main`'s merge commit `2abf5b2`, which has the same tree as the
  release commit `9788ac1`.
