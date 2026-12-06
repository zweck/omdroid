# Omdroid Agent: the llama.cpp backend

Branch `feat/llamacpp-backend` (worktree `proot-post-llmbackend`, cut from `origin/main` = `e71473c`). The agent app
(`com.phoshdroid.tensorfold`, flavour `tensorfold`) can now select a GGUF model far larger than RAM and have it served by
`llama-server` with smolmaxxing's expert pager, through the same proxy and chat UI as TensorFold. **Nothing here has
run on a phone.** The guest half ran on the host: the shimmed script, the real proxy, and the committed aarch64
`llama-server` under qemu-user with a 175 MB `qwen4exp` fixture.

## STATUS TABLE

Code-final commit `849156c`; the commit after it edits only this file.

| # | Item | Status | Proof |
|---|------|--------|-------|
| 1 | Binary shipped (`ai/bin/llama-server` + MIT licence texts) | PASS | Release asset verified on download (23,268,471 B, sha256 `fd1d073d…`). `llama-server` 15,752,408 B, sha256 `3b15521b…`, byte-identical in the APK rebuilt on `849156c` |
| 2 | Backend abstraction (`InferenceBackend`, catalogue `backend`) | PASS | `InferenceBackendTest` 7/7 |
| 3 | Supervisor (`omdroid-ai.sh` + `ai-engine` launch file) | PASS (host) | `GuestScript` 9/9 with stand-in binaries; the real binary is row 12 |
| 4 | Streaming, cancellation, error surfacing in the proxy | PASS (host) | `ClassifyEngineSseLine` 3/3, `ProxyAgainstLlamaServerStream` 5/5 |
| 5 | Gated catalogue entry | PASS | `ModelAvailabilityTest` 4/4 |
| 6 | Page-size guard (app + guest) | PASS | `PageSizeGuardTest` 4/4; `GuestScript` refuses a 16 KiB page size before starting anything |
| 7 | `:app:test` on `849156c` | PASS | Forced re-run (`--rerun`, no task up to date), 11:55 UTC: 547 tests in each of `testOmdroid{Debug,Release}UnitTest` and `testTensorfold{Debug,Release}UnitTest`, 0 failures, 0 errors, 2 skipped (none of the skips is a new test). 522 existing + 25 new |
| 8 | `:app:lintDebug` | PASS, no new errors | Run on the Kotlin committed as `743151b`; the only later Kotlin change (`09809d0`) edits two comments. `omdroidDebug` 0 errors; `tensorfoldDebug` 4 errors, all `ForegroundServiceType` in `ModelDownloadService.kt:178,349` and `ProotService.kt:162,239`, files this branch does not touch |
| 9 | `:app:assembleTensorfoldDebug` on `849156c` | PASS | Old APK deleted first, `packageTensorfoldDebug` executed. 62,746,529 B; carries `llama-server` (sha256 `3b15521b…`) and the four licence texts. No `rootfs-agent.bin` exists in any worktree, so the APK carries no guest image (`verifyTensorfoldGuestImage` skips) |
| 10 | `ai-mode-test.sh` (existing harness) | PASS | On `2f5e35e`: 37/38, check 10 failed. The tech-demo original of `qwen-demo-server.py` no longer matched the image copy. Fixed in `33d650f` by regenerating the original from the copy; re-run: 38/38, `VERDICT: PASS` |
| 11 | `test_llamacpp_backend.py` | PASS | 18/18 on `33d650f`: 17 host tests + the qemu class |
| 12 | Real `llama-server`, started by the real script, through the real proxy | PASS (qemu-user) | Committed binary, started by `omdroid-ai.sh` from the golden launch file; fixture `qwen4exp-e256-x8.gguf` (175 MB, random weights). Every flag accepted. `/v1/models` and `/health` both 503 while loading, then 200. Tokens (`'2343314a'`) streamed through the proxy. **The fixture's 256-token training context did not block the chat step:** the server capped `n_ctx_slot` at 256, and the slot held 18 tokens when released; the 4096 context itself was never exercised. After the client hung up, the server logged `srv stop: cancel task, id_task = 0`. At exit, `moe-pager: 136 hits, 16 misses (10.5 %) … read 5.1 MB`. No process left behind. **No `expert pager: N tensors` line appeared in any run at the default verbosity (`-lv 3`, what the app runs).** It appeared once, in a direct run at `-lv 4`: `load_all_data: expert pager: 4 tensors, 160.4 MB demand-loaded` |
| 13 | On the phone | NOT RUN | Steps in "First on-device run" |

## Premise corrections (sent to the parent before building)

1. **llama.cpp is MIT, not Apache-2.0.** `llama.cpp/LICENSE` reads "MIT License, Copyright (c) 2023-2026 The ggml
   authors". smolmaxxing is MIT as well. Both texts ship beside the binary, as MIT requires.
2. **"Every existing test unchanged" collided with "add a catalogue entry".** `ModelCatalogueTest` asserted
   `models.size == 2`, the shared-fields test asserts equal app and guest catalogue sizes, and `ai-mode-test.sh` check 9
   asserted `len(models) == 2`. The entry is appended last, so `models[0]`, `models[1]` and `defaultModel()` are
   untouched; exactly those count assertions moved to 3, each with assertions on the new entry. No other existing test
   changed.
3. **There is no Kotlin chat client.** The chat path is WebView → proxy (`qwen-demo-server.py`, 8081) → engine
   `/v1/chat/completions` (SSE). `llama-server` speaks that protocol, so it replaces `vulkan_tf` behind the same proxy
   and UI. The SSE parsing that matters is the proxy's, and its tests are Python, with real sockets. Kotlin tests cover
   backend resolution, gating, the launch builder and the page-size guard.

## Backend contract

```
TensorFoldActivity ── writes ai-model (dir name) ─────────────┐
   │                  writes ai-engine (llama.cpp) or deletes it (TensorFold)
   │                                                           ▼
ProotService.startHeadless ──► /etc/phoshdroid/ai/omdroid-ai.sh
                                 ├─ python3 qwen-demo-server.py --port 8081 --engine unix:/run/user/1000/omdroid-llama.sock
                                 │        (also serving on unix:/run/user/1000/omdroid-proxy.sock)
                                 └─ engine: vulkan_tf serve … --port 8080        (no ai-engine)
                                            llama-server --host /run/user/1000/omdroid-llama.sock   (ai-engine)
WebView ──► 127.0.0.1:8081 (proxy, UI, chats) ──► engine /v1/chat/completions (SSE, unix socket)
Readiness: proxy reachable AND engine answering: TensorFold /v1/models == 200 (120 s); llama.cpp proxy /api/status == 200 (300 s)
```

- **`~/.config/omdroid/ai-engine`** (host → guest, new; also recorded in `launch-contract.md` §17). The app writes
  it atomically for a `llamacpp` entry and deletes it for a TensorFold one, so without it the guest runs exactly the
  TensorFold path it always ran (`GuestScript.test_without_the_launch_file_the_tensorfold_path_is_unchanged`). One
  item per line, read by the script and never sourced: `backend=llamacpp`, `port=<n>`, `env=GGML_MOE_<KEY>=<value>`
  (only `GGML_MOE_[A-Z0-9_]+` keys are exported), `arg=<one argv element>` in order. Format pinned by
  `docs/omarchy/tools/fixtures/ai-engine.golden`: the Kotlin test renders it byte for byte, and the Python test feeds
  the same file to the real script.
- **Backend resolution**: `ModelEntry.backend`, from `backend` in `models.json`; absent means TensorFold, an unknown
  name is a parse error.
- **Re-attach**: after an activity recreation `pollUntilReady()` reads the port back from `ai-engine`, so it polls the
  engine that is actually running.

## Supervisor lifecycle

It is the engine lifecycle the app already had, with nothing added:
- **Start**: Start tap → RAM gate (on `resident_gib`) → page-size guard → `ai-engine` written → `ProotService.startHeadless`.
- **Running**: `omdroid-ai.sh` runs the proxy in the background and `llama-server` as `ENGINE_PID` under the
  existing `trap cleanup EXIT`, tee'd into `~/.local/state/omdroid/ai.log`, and exits with the engine's status.
- **Backgrounded or dismissed**: as for TensorFold, the session keeps running (`ProotService` is a foreground service
  with a wake lock; `TensorFoldActivity.onDestroy` never stops it).
- **Model change**: as for TensorFold, the picker is locked while a session runs; Stop, then Start another model.
- **Stop**: `ProotService.stop` → the trap kills the engine and the proxy (qemu run, row 12: no process left behind).
- **Failure**: a refusal or an engine exit ends the session, and the app shows `Exited (<code>)` with the log tail, never
  a blank screen. The script's refusals name the cause: page size, a missing binary, a missing GGUF, a launch without
  `-lm mmap -nr`, a bad port or backend. Exit 137 adds "killed (SIGKILL), most likely by the low-memory killer: lower
  pager.pool…". A load slower than 300 s ends as the existing timeout failure.

## Catalogue schema (additions to `models.json` v1)

| Field | Where | Meaning |
|---|---|---|
| `backend` | any entry | `"tensorfold"` (default when absent) or `"llamacpp"`; anything else is a parse error |
| `repo_dir` | download spec | folder inside the HF repo (GGUF repos keep one quant per folder); the URL becomes `resolve/<rev>/<repo_dir>/<file>` while the local layout stays flat |
| `model_file` | llamacpp, required | the `.gguf` passed to `-m`; must be one of `files` (first shard; llama.cpp opens `-0000N-of-0000M` beside it) |
| `context` | llamacpp, required | `-c`, 1..262144 |
| `ubatch` | llamacpp, default 8 | `-ub`, 1..512 |
| `resident_gib` | llamacpp, required | RAM the server keeps resident; the RAM gate checks this, never `weights_gib` (the file size) |
| `pager` | llamacpp, required | `{pool, bias, readers[, overlap]}` → `GGML_MOE_POOL`, `GGML_MOE_BIAS` (0..1), `GGML_MOE_READERS` (1..16), `GGML_MOE_OVERLAP` |
| `files` | llamacpp, required | as before (`path`, `bytes`, `sha256`); availability is decided by these files |

The entry: **Qwen4-35B-A3B (llama.cpp)**, `unsloth/Qwen4-35B-A3B-GGUF` @ `85a51187d937…`, `UD-IQ2_XXS` (two shards,
11,876,524,128 + 11,520,258,240 B, sha256 from the HF tree API's LFS oids, no weights downloaded), `weights_gib`
21.79, `resident_gib` 4.5, `context` 4096, `ubatch` 8, pager `pool 64, bias 0.005, readers 4, overlap true` (the
release's own recipe), `status: untested`, licence Apache-2.0 (model card). `resident_gib` is an estimate: 1.62 GiB
dense (`qwen4-llamacpp.md` §2) plus 64 × 40 layers × ~0.77 MiB per IQ2_XXS expert (≈1.9 GiB), plus KV and buffers.

**Availability (the Gemma lesson).** A llamacpp entry counts as installed only when every catalogue file is on disk at
its exact byte size; the directory alone is not enough. Sizes only, no hashing: the downloader verified the sha256
before the atomic rename, and hashing 22 GB on every picker refresh is not an option. On a kernel whose page size is
not 4 KiB the entry is **not listed at all**. A missing entry is offered for download through the unchanged
`ModelDownloader` path, so the existing progress UI works.

## Launch flags and why

Built by `LlamaServerLaunch.build`. The real binary accepted every flag under qemu (row 12).

| Flags | Why |
|---|---|
| `-lm mmap -nr` (always; the script refuses a launch without them) | weights stay on the file mapping. The CPU repack would copy K-quant experts into anonymous RAM (an OOM for a model larger than RAM), and the pager only registers experts that are still mapped |
| `-ub 8` (catalogue) | the pool cannot shrink below what one ubatch selects: a 512-token ubatch selects every expert of a layer and makes the whole expert set resident. smolmaxxing's phone lesson: 4-8 |
| `--no-warmup` | llama.cpp warms a MoE model up through every expert: the same blow-up at load |
| `-cram 0` | the server's prompt cache otherwise holds up to 8192 MiB in RAM (this build's default) |
| `-np 1` | one chat, one slot, one KV cache (default is auto: several slots) |
| `-fit off` | the memory-fitting pass (default on) would re-plan the context and batch the catalogue fixed |
| `-rea off` | Qwen4's template thinks by default; the chat renders content only, and at 2-5 tok/s a long think is minutes of nothing |
| `--alias <path>` | `/v1/models` reports the model directory, as `vulkan_tf` does, so `/api/models` matches the catalogue |
| `--host <runtime socket>` | llama-server listens on `/run/user/1000/omdroid-llama.sock`, the guest session runtime dir (wiped before every session). Loopback TCP to a guest listener hangs on the phone; the launch file's `port=` is only the explicit `OMDROID_AI_ENGINE_TRANSPORT=tcp` fallback (see [llamacpp-unix-socket.md](llamacpp-unix-socket.md)) |
| `--no-webui` | the proxy serves the UI |
| `-t N` | handheld max 4, docked (external display, `DockStatusReader`) max 6. Fast cores have `cpu_capacity` ≥ half the fastest. All fast or unreadable: `min(cap, cores − 2)`, no pinning. Mixed: `min(cap, fast)` pinned with `-C <mask> --cpu-strict 1` |
| env `GGML_MOE_PAGER=1`, `POOL`, `BIAS`, `READERS`, `OVERLAP` | the pager knobs from the catalogue. `BIAS` is lossy: it reroutes toward resident experts |

## Warm engine

The engine is resident, not per request. `omdroid-ai.sh` starts one `llama-server` with the session and keeps it
across messages and conversations; the proxy never launches or restarts it. What a turn costs is decided by the
**prompt prefix**, measured on a Galaxy Z Fold (`Qwen4-35B-A3B`, `IQ2_XXS`, pager on):

| request | prompt tokens | cached | TTFT |
|---|---|---|---|
| cold, first after model load | 201 | 0 | 29,513 ms |
| warm, same prompt | 201 | 197 | 433 ms |
| warm, again | 201 | 197 | 402 ms |
| control, `cache_prompt: false` | 201 | 0 | 18,846 ms |

Cold prefill is flat at ~95-110 ms per token, so 200 tokens of system prompt cost ~20 s of TTFT. Three rules follow,
each enforced by code and a test:

1. **The prefix is byte-stable per conversation.** The first message is `build_system_prompt(chat.system, agent_mode)`;
   nothing per-request (timestamp, session id, model name in prose) may precede the messages list. The proxy's second
   turn in a chat must extend the first turn's message list exactly, or the cache is thrown away.
2. **Every chat request carries `cache_prompt: true`** (`/api/chat`, `/api/chat/stream`, and each agent step). The proxy
   sends `cache_prompt: false` nowhere.
3. **The prefix is warmed once at startup.** After the engine answers `/v1/models`, the proxy sends one throwaway
   completion (`max_tokens: 1`, `stream: true`, `cache_prompt: true`) whose system message is exactly
   `warmup_system_prompt()`, and logs the cold TTFT it measures. The first real message then hits the cache.
   `/api/status` stays 503 until that warm-up has finished, so the app's own progress card covers it, not the user.

**Idle release.** A 4.5 GiB resident engine is not free, so after `ENGINE_IDLE_TIMEOUT_S` without a chat (default
900 s = fifteen minutes) the proxy releases it: it writes `engine.release` into `~/.local/state/omdroid/engine/`, the
script stops `llama-server` (its release watcher polls the file once a second) and waits. The proxy keeps serving the
UI and reports `engine_state: cold`; the next message writes `engine.want`, which makes the script relaunch the engine
with the same argv, and the request waits for it (bounded at 300 s). Configure the timeout with
`OMDROID_AI_ENGINE_IDLE_TIMEOUT_S` or one number in `~/.config/omdroid/ai-engine-idle`; `0` keeps the engine resident
for the whole session. A death nobody asked for (no release file) is a crash and ends the session exactly as before,
SIGKILL hint included.

**What the user sees.** The chat header polls `/api/models` and says `Loading model…`, `Warm · <model>`, or
`Cold · first reply takes ~30 s`; the last one is the honest warning that the reload happens on send, not a stuck chat.

**Telemetry.** Every turn's `stats` (persisted with the assistant message) carry `ttft_s`, `tok_per_sec`, and — when the
engine reports its `timings` frame — `prompt_tokens` and `cached_tokens` (`prompt_n`, `cache_n`). One line per turn goes
to `ai-ui.log`: `demo: turn ttft=0.43s prompt=201 cached=197 tokens=12 tok/s=9.1`. A regression that loses the cache
shows as `cached` collapsing to 0 next to a 20-30 s TTFT.

## Page-size guard

`MP_PG = 4096` is a constant in the pager (`moe-pager-tv.inc:31`): it overlays experts with `mmap(MAP_FIXED)` at 4 KiB
boundaries and asserts, so a 16 KiB-page kernel (an Android 15+ option) aborts at load.

- **App**: `PageSizeGuard.decide(backend, Os.sysconf(_SC_PAGESIZE))` hides llamacpp entries from the picker on any page
  size other than 4096 (or an unreadable one), and refuses again at Start with a plain sentence: "… cannot run on this
  phone: its kernel uses 16 KiB memory pages, and the llama.cpp expert pager in this build only works with 4 KiB
  pages (it would abort while loading the model). TensorFold models are not affected." TensorFold is never refused.
- **Guest**: `omdroid-ai.sh` checks `getconf PAGESIZE` (with a python fallback) before starting anything, for any
  other way in.

## Binary provenance choice

**Committed**, like `vulkan_tf`: the APK build keeps no network dependency, and the bytes that ship are the bytes
reviewed. It is the release tarball's `llama-server`, byte for byte. Provenance, toolchain, sha256s and licences are in
`rootfs/overlay/etc/phoshdroid/ai/bin/README.md`. Licence texts in `ai/bin/licenses/`: llama.cpp (MIT), smolmaxxing
(MIT), nlohmann/json (MIT) and cpp-httplib (MIT), all linked in.

**`llama-cli` is not shipped.** At 15.9 MB it would double the payload, and `llama-server` already covers diagnostics
(`/health`, `/props`, a one-shot `curl` completion, the pager lines in `ai.log`). `llama-cli` and `llama-bench` come
from the same release for a device measurement (step 6 below).

Wiring:
- `syncGuestOverlay` already carried `ai/**`; only its comment changed.
- `GuestOverlay.isExecutable` marks `ai/bin/llama-server` 0755.
- The packager chmods the binary and its licences.
- `verify-agent-image.sh` requires the binary and the two primary licences.

## What is tested, and what is not

- **JUnit, 25 new tests (547 per variant):**
  - `InferenceBackendTest`: resolution, the bundled entry's fields and URL, rejections, RAM gate on `resident_gib`.
  - `ModelAvailabilityTest`: shard and size gating, the unchanged TensorFold rule, fallback selection, picker hiding.
  - `PageSizeGuardTest`.
  - `LlamaServerLaunchTest`: `-lm mmap -nr` across 27 entry/port/thread combinations, every safety flag, the pager
    env, thread plans, the golden launch file, line-format refusals, write/read/clear.
  - `GuestOverlayTest`: `llama-server` is 0755.
- **Python, `docs/omarchy/tools/test_llamacpp_backend.py`** (added to CI; the qemu class skips there):
  - the SSE classifier;
  - the real proxy against a llama-server-shaped stub: frames split across HTTP chunks inside `data:`, inside the
    JSON and inside UTF-8 characters, comment pings, both error-frame shapes, agent-mode `agent_error`, and a hang-up
    that closes the engine stream;
  - the real script with shims: argv and environment exactly as written, the TensorFold path unchanged, every
    refusal, the SIGKILL hint;
  - the committed `llama-server` under qemu-user, launched by the real script from the golden file, through the real
    proxy: readiness, streaming, cancellation in the server, and pager reads (row 12). The fixture's training context
    is 256 tokens, so the server caps `n_ctx_slot` at 256; nothing here measured the 4096 context.
- **Existing harness**: `ai-mode-test.sh` 38/38 PASS on the final proxy (stream, store, agent loop, packager). Its check
  10 requires the tech-demo original of the proxy to match the image copy, so the original carries the same change.
- **Not tested**: anything on the phone, Qwen4 at real scale, memory and speed, proot, the pager's `O_DIRECT` reopen
  on Android storage, the download of 22 GB, `DockStatusReader`/`cpu_capacity` reads on the device. The activity
  wiring compiles and is exercised only through its pure parts.

## First on-device run

1. `getconf PAGESIZE` (adb shell). If it is not 4096 the entry is hidden; stop here.
2. Build and install: `./gradlew :app:assembleTensorfoldDebug` with `rootfs-agent.bin` packaged
   (`rootfs/package-omarchy-rootfs.sh --variant agent`), then `docs/omarchy/tools/install.sh`.
3. Download the entry from the picker: 21.79 GiB. It needs ~22 GB free under the guest home; prefer Wi-Fi. Or push
   both shards into `~/models/Qwen4-35B-A3B-UD-IQ2_XXS-GGUF/` at their exact sizes.
4. Close other apps, select "Qwen4-35B-A3B (llama.cpp)", Start. `adb logcat -s TensorFold` must show
   `wrote ai-engine port=… args=[…]` and `llama threads=…`.
5. Watch `~/.local/state/omdroid/ai.log` for `load_model: loading model …`, then `model loaded`, then `/health`
   turning 200, and VmRSS of `llama-server` against `resident_gib` 4.5.
6. Check the pager registration. At its default verbosity `llama-server` hides the library's INFO lines, so the
   `expert pager: N tensors, X MB demand-loaded` line needs `-lv 4` (measured under qemu: absent at `-lv 3`, present at
   `-lv 4`). The app rewrites `ai-engine` at every Start, so do this by hand in the guest, with the session stopped:
   ```sh
   C=~/.config/omdroid/ai-engine
   env $(grep '^env=' $C | cut -d= -f2-) GGML_MOE_STATS=1 GGML_MOE_VERIFY=1 \
       /etc/phoshdroid/ai/bin/llama-server $(grep '^arg=' $C | cut -d= -f2-) -lv 4
   ```
   Expect 80 tensors (fused gate_up, 40 layers) or 120, plus 2-3 if the MTP block's experts load. 0 means the experts
   are not on the mapping. Ctrl-C prints the `moe-pager:` statistics: miss %, MB read, seconds waited.
7. Measure before trusting any figure: one 200-token answer (tok/s, time to first token). Then
   `llama-bench -m <shard1> -lm mmap -nr -ub 8 -t 4,6 -p 64 -n 32` from the release tarball.

## Most likely to break on hardware

The pager's flash path under proot on Android storage. The pager itself runs inside `llama-server` (row 12, under qemu
on btrfs). At load it reopens the GGUF through `/proc/self/fd/<fd>` with
`O_DIRECT` and asserts the open (`moe-pager-tv.inc:206-213`); its readers then `pread` 4 KiB-aligned expert pages from
the app's encrypted f2fs `/data`. smolmaxxing proved this as the adb shell user, without proot, and the qemu run here
is plain btrfs. If proot's `/proc/self/fd` translation or the storage refuses `O_DIRECT`, `llama-server` aborts at load
with a `GGML_ASSERT`: the app shows `Exited (134)` with the log tail, not a hang. The next suspect is memory: the
4.5 GiB estimate plus Android's page cache under the low-memory killer, exit 137 with the hint. Lower `pager.pool`
first.
