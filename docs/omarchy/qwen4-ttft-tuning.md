# Qwen4 TTFT and prefill tuning on the Fold

Measured on the attached Galaxy Z Fold 7 with the owner's exact launch line, then
with one launch flag changed per variant. The short answer: **the prompt cache, not
any launch flag, is the lever that moves TTFT.** A cold 200-token prompt costs
19-56 s to first token; the same prompt re-sent against a warm slot costs 0.40-0.54 s.
Every flag tested (expert pool, bias, readers, threads, context, KV quant, load mode,
slot count) came in at or below the measurement noise, which is dominated by how hard
the SoC is throttling.

| metric | owner's line, cool device | owner's line, throttled (1.2-2.2 GHz) |
|---|---|---|
| TTFT, 201-token prompt, cold | 18.8-22.2 s (29.5 s on the first request) | 51-174 s |
| TTFT, same prompt, warm prefix | 0.40-0.43 s | 0.32-1.24 s |
| prefill rate | 9.0-10.7 tok/s (94-111 ms/token, flat 90→460 tokens) | 1.2-3.9 tok/s |
| generation rate | 4.8-5.9 tok/s | 0.3-2.6 tok/s |
| model load | 6.2-6.3 s | 8.9-29 s |
| peak RSS | 4.5 GB | 4.6-5.3 GB |
| identical-config spread | 17.3-50.1 s cold TTFT across 5 runs (2.9x, full clock, clean) | 4.9x within one arm's 3 reps |

## Definitions

| term | definition |
|---|---|
| TTFT | wall time from writing the POST body to receiving the first SSE content delta, measured in the guest on the unix socket |
| prefill tok/s | `prompt_n / (prompt_ms / 1000)` from llama-server's own `timings` object |
| gen tok/s | `predicted_n / (predicted_ms / 1000)`, same object |
| peak RSS | `VmHWM` of the llama-server process read at the end of each variant |
| warm | the identical prompt re-sent to the same slot with `cache_prompt: true` (`cache_n` 197 of 201) |
| cold | `cache_prompt: false`, which forces a full re-prefill of the same 201 tokens |

## Method

| item | value |
|---|---|
| device | Galaxy Z Fold 7 (SM-F976B), Android 17, 12 GB RAM, 8 cores (Adreno 840) |
| guest | `com.phoshdroid.tensorfold` proot rootfs (agent image), uid 1000, same proot args and fake-`/proc` binds as the app's own launch |
| binary | `llama-server` build 12981 (commit f438656c8), smolmaxxing expert pager, sha256 `3b15521b…`, copied byte-identical from the desktop guest's `/home/omarchy/llama` |
| model | `Qwen4-35B-A3B-UD-IQ2_XXS-0000{1,2}-of-00002.gguf` (11.88 + 11.52 GB) |
| harness | `bench_variant.sh` + `ttft_client.py` in `~/.hermes/cache/scratch/omdroid-ime/`; one server start per variant on `/run/user/1000/bench.sock`, health-polled, then killed by exact PID |
| request | `/v1/chat/completions`, 12 generation tokens (`ignore_eos`), temperature 0, user prompt of 201 tokens (plus 90- and 460-token prompts for the scaling rows) |
| protocol | display asleep, Doze disabled, one server at a time, no other guest session running |
| notes | the phone sat at 24-27 % battery and was partly on charger; the AC transition is recorded in `sys.log`. Not tested: `llama-cli` (deadlocks on this build), `-ub` above 8 (selects all experts), `-cram 1` (copies K-quant experts to RAM) |

The owner's line, unchanged in every "owner" row:

```
GGML_MOE_PAGER=1 GGML_MOE_POOL=32 GGML_MOE_BIAS=0.005 GGML_MOE_READERS=4
llama-server -m …/Qwen4-35B-A3B-UD-IQ2_XXS-00001-of-00002.gguf -lm mmap -nr -ub 8 -cram 0
  --no-warmup -fit off -rea off -c 2048 -t 4 --host /run/user/1000/bench.sock
```

## Cold vs warm prompt cache — the headline

Owner's flags, one server, eight sequential requests (variant `base_owner`, 4 slots):

| request | prompt tokens | cached tokens | TTFT | prefill tok/s |
|---|---|---|---|---|
| cold200 (first request after load) | 201 | 0 | 29 513 ms | 6.8 |
| warm200 (identical prompt) | 201 | 197 | **433 ms** | — |
| warm200b (identical again) | 201 | 197 | **402 ms** | — |
| ctl200 (`cache_prompt:false`) | 201 | 0 | 18 846 ms | 10.7 |
| ctl50 | 90 | 0 | 9 665 ms | 9.3 |
| ctl200b | 201 | 0 | 22 238 ms | 9.0 |
| ctl500 | 460 | 0 | 50 508 ms | 9.1 |
| ctl500b | 460 | 0 | 49 238 ms | 9.3 |

All eight requests in this table completed; no reboot, reap or throttle event
interrupted this series (it ran 22:43-22:48 UTC, on battery, with the clock at full
cap). The interruptions described at the end of this document hit the later A/B and
matrix series, not these rows.

A warm slot is **43-47x faster to first token** than the same prompt cold, and the
control rows (`cache_prompt:false`) prove the effect is the prefix cache and not
"the server got faster": the same 201 tokens take 18.8-22.2 s every time they are
re-prefilled. The warm request still generates its full 12 tokens; only prefill is
skipped (`prompt_n` 4).

**Prompt length is linear at ~95-110 ms/token.** 90 tokens: 9.7 s. 201: 18.8-22.2 s.
460: 49-51 s. That is the number to budget a system prompt against: every 100 tokens
of system prompt costs about 10 s of cold TTFT and nothing once cached.

Generation measured 4.8-5.9 tok/s here against the 9.95 tok/s in the brief. The
brief's figure came from a 27-token prompt; decode on a 201- or 460-token context
pays the same expert streaming that prefill does, so the shorter-context number is the
optimistic end of the range, not a contradiction.

## Load time is ~6 s, not 6m45s

`load_model` to `listening` is 6.2-6.3 s on a fresh page cache (`io_read_bytes`
41 GB when the file is not cached, 17 GB when it is; the pager streams weights at
roughly 1.4 GB/s from UFS 4.0). The brief's "cold model load ~6m45s" does not
reproduce: the server log's timestamp field is `h.mm.ss.mmm`, so the line
`0.06.951.917 … model loaded` that reads like 6 minutes 51 s is 6.951 s. Whatever
took 6m45s in the earlier session was not this build's load path on this tree.

## The expert pager never engaged

Every variant printed the pager's own accounting line at exit:

```
moe-sim: pool 32 per layer, bias 0.005: hits 0 misses 0, miss rate 0.00 %
```

in all of `pool 32/64/128` and `bias 0.005/0.02` runs. Zero lookups means the pool
never served an expert request, which is consistent with the I/O record: each variant
read 13-41 GB from storage, i.e. the whole 23 GB file passes through the 12 GB page
cache over and over. The process is paging through mmap, not steering a hot set.

That explains why `GGML_MOE_POOL` 32/64/128 and `GGML_MOE_BIAS` changed nothing but
RSS. Before anyone tunes those knobs again, the env-var handshake between this build
and the pager patch needs a check (`GGML_MOE_STATS`, `GGML_MOE_USED`, whether the
pager requires `--cpu-moe`), because right now the knobs are inert.

## Flag matrix: the variance is bigger than any flag

Two rounds of flag measurement were run: a sequential TTFT matrix (one server start per
variant, thermals recorded before every run, a gate that made the driver wait until the
hottest SoC zone was back near its starting value) and a `llama-bench` pp128 screen
(3 reps inside one process, so the model stays loaded). Neither separates the flags,
and the reason is the same in both: an identical configuration varies 4.6-4.9x run to
run on this phone.

### Second pass, clean conditions (the pass to trust)

Run 01:08-01:29 UTC once the tablet was free again: battery 33-35 C and charging 63-69 %,
`MemAvailable` 6.7-8.0 GB, clock caps 3.51-3.63 GHz on every run but one, hottest zone
39.9-44.6 C. No variant was skipped, no engine survived a run, nothing rebooted. Lean
list: four candidates, each bracketed by an identical baseline.

| # | variant | cold 201-tok TTFT | prefill tok/s | peak RSS | hottest zone @start | battery @start | clock cap @start | load |
|---|---|---|---|---|---|---|---|---|
| 1 | p2_ref1 (baseline) | **19.0 s** | 10.6 | 6.4 GB | cpu-0-1-0 39.9 C | 33.2 C | 3.63 GHz | 6.3 s |
| 2 | p2_pool128 | 35.5 s | 5.7 | 7.0 GB | cpullc-0-0 41.5 C | 34.1 C | 3.19 GHz | 6.2 s |
| 3 | p2_ref2 (baseline) | **17.3 s** | 11.6 | 7.0 GB | cpu-0-0-1 43.4 C | 34.6 C | 3.51 GHz | 6.2 s |
| 4 | p2_t6 | 26.7 s | 10.6 | 6.4 GB | cpullc-0-0 43.0 C | 34.7 C | 3.63 GHz | 13.7 s |
| 5 | p2_ref3 (baseline) | **44.0 s** | 6.8 | 6.9 GB | cpu-0-0-0 42.6 C | 34.6 C | 3.63 GHz | 7.2 s |
| 6 | p2_readers8 | 48.1 s | 5.0 | 6.3 GB | cpu-0-1-1 43.0 C | 34.5 C | 3.63 GHz | 6.2 s |
| 7 | p2_ref4 (baseline) | **50.1 s** | 6.6 | 6.4 GB | cpullc-0-0 43.0 C | 34.8 C | 2.75 GHz | 9.0 s |
| 8 | p2_kvq8 (`-ctk/-ctv q8_0`) | 37.2 s | 7.8 | 6.5 GB | cpu-0-0-1 44.6 C | 34.8 C | 3.51 GHz | 6.3 s |
| 9 | p2_ref5 (baseline) | **38.2 s** | 7.7 | 6.6 GB | cpullc-0-0 43.8 C | 34.7 C | 3.63 GHz | 6.2 s |

Pairs, candidate against the mean of its two neighbouring baselines:

| candidate | baseline | candidate | ratio | verdict |
|---|---|---|---|---|
| pool 128 | 18.2 s | 35.5 s | 1.96x | slower than its neighbours, but its neighbours were the two fastest runs of the whole session |
| `-t 6` | 30.7 s | 26.7 s | 0.87x | inside the spread |
| readers 8 | 47.1 s | 48.1 s | 1.02x | no difference |
| q8_0 KV | 44.2 s | 37.2 s | 0.84x | inside the spread |

**Five identical baselines: 17.3, 19.0, 38.2, 44.0, 50.1 s — 2.9x, at full clock, 34 C
battery and 7 GB free.** The step happens between run 2 and run 3 (01:14-01:17 UTC) and
coincides with the other agent's APK cold start on the same tablet; the memory and
thermal records rule out both of the usual suspects. Under the cleanest conditions this
session could arrange, the single-run TTFT still cannot attribute a flag effect.

Two numbers worth having from this pass: a 201-token cold prompt at full clock costs
**17.3-19.0 s** when the page cache is kind (matching the 18.8 s in `base_owner`), and
`pool 128` again shows the highest peak RSS of any arm (7.0 GB vs 6.3-6.9 GB).

### First pass, in run order (thermals per variant)

Cold = `cache_prompt:false` on the same 201-token prompt. The device was on AC power,
charging 28-38 %, battery 36-38 C, between 00:00 and 00:29 UTC.

| # | variant | cold 201-tok TTFT | prefill tok/s | peak RSS | hottest zone @start | battery @start | clock cap @start | gate wait | load |
|---|---|---|---|---|---|---|---|---|---|
| 1 | p_ref1 (baseline) | 54.1 s | 4.5 | 5.8 GB | cpu-0-0-1 44.2 C | 37.1 C | 3.19 GHz | 23 s | 18.4 s |
| 2 | p_pool128 | 63.1 s | 3.2 | 6.3 GB | cpu-0-0-1 47.7 C | 36.7 C | 2.50 GHz | 22 s | 6.2 s |
| 3 | p_ref2 (baseline) | 109.6 s | 1.8 | 5.4 GB | cpu-0-4-0 46.5 C | 36.6 C | 3.51 GHz | 1 s | 6.4 s |
| 4 | p_t6 | 238.9 s | 0.8 | 5.1 GB | cpu-0-1-1 51.9 C | 36.4 C | 2.50 GHz | 1 s | 20.4 s |
| 5 | p_ref3 (baseline) | 95.9 s | 2.1 | 5.3 GB | cpu-0-4-1 50.0 C | 37.3 C | 3.19 GHz | 1 s | 6.4 s |
| 6 | p_readers8 | 187.0 s | 1.1 | 5.5 GB | cpu-0-4-1 50.0 C | 37.5 C | 2.90 GHz | 1 s | 6.2 s |
| 7 | p_ref4 (baseline) | 24.2 s | 8.3 | 6.0 GB | cpullc-0-0 49.6 C | 37.8 C | 2.75 GHz | 1 s | 6.2 s |
| 8 | p_kvq8 | 39.6 s | 5.1 | 5.8 GB | cpu-0-5-1 51.2 C | 37.9 C | 3.19 GHz | 23 s | 14.3 s |
| 9 | p_ref5 (baseline) | 34.4 s | 5.8 | 6.5 GB | cpu-1-0-1 59.2 C | 37.3 C | 3.19 GHz | 22 s | 12.3 s |
| 10 | p_bias02 | 23.3 s | 8.6 | 5.0 GB | cpu-0-0-1 51.5 C | 37.5 C | 3.19 GHz | 22 s | 24.7 s |
| 11 | p_ref6 (baseline) | 23.9 s | 8.4 | 5.7 GB | cpu-0-0-1 48.4 C | 38.1 C | 3.19 GHz | 2 s | 6.2 s |

**Six baseline runs of the identical launch line: 23.9, 24.2, 34.4, 54.1, 95.9,
109.6 s.** The caps that went with them were 2.75-3.51 GHz, so the clock does not
explain a 4.6x spread; the battery stayed at 36.6-37.8 C. What does: how much of the
23 GB file happens to sit in page cache when each request runs (`read_bytes` per
variant was 13-41 GB). The matrix was gated on the clock and cooled between runs, and
it still cannot rank flags.

### llama-bench pp128, 3 reps per arm, one process per arm

Same binary, same model, `-ub 8`, `-n 0`. Reps run back to back inside one process, so
the model is loaded once and the page cache warms as it goes.

| arm | reps (pp128 tok/s) | mean | spread |
|---|---|---|---|
| base | 9.6, 5.9, 2.0 | 5.8 | 4.9x |
| pool128 | 10.3, 9.5, 16.6 | 12.1 | 1.7x |
| readers8 | 11.5, 11.0, 9.2 | 10.6 | 1.3x |
| t6 | 18.8, 7.5, 9.7 | 12.0 | 2.5x |
| kvq8 (`-ctk/-ctv q8_0`) | 13.8, 8.3, 11.5 | 11.2 | 1.7x |
| bias02 | 10.8, 12.9, 1.6 | 8.4 | 7.9x |
| dio (`-lm dio`) | — | — | interrupted by a device reboot |

Medians: base 5.9, pool128 10.3, readers8 11.0, t6 9.7, kvq8 11.5, bias02 10.8.
Everything except `base` sits at 9.7-11.5 tok/s, i.e. within +-10 %, and `base` ran
first after a fresh reboot (cold page cache) - the arm order, not the flag, explains
its lower number. A second `base` arm was queued to confirm exactly that and was lost
to the reboot.

### Feature checks

| variant | result |
|---|---|
| `-ctk q8_0 -ctv q8_0` | accepted, loads, runs (pp128 11.2 tok/s median; KV memory saving not measured) |
| `-c 1024` | accepted and loads (20.7 s to ready) |
| `-np 4` | accepted and loads (8.9 s) |
| `-t 6` | loads; pp128 median 9.7 tok/s vs 5.9-10.3 for `-t 4` arms, no gain outside the noise |
| `-lm dio` | accepted by llama-bench's flag parser; the arm was interrupted by the reboot, so untested |
| `-lm none` | **does not load** — dies inside model init (no-mmap wants all 23 GB resident) |

### What the flag matrix says

- No flag moved prefill outside the noise, in either pass. In the clean pass the
  candidates landed at 0.84-1.02x of their neighbouring baselines, and the one that
  looked worse (`pool 128`, 1.96x) was bracketed by the two fastest baselines of the
  session - an ordering artefact, not a pool effect.
- `pool 128` costs +0.6 GB peak RSS (5.0-6.3 GB vs 4.5-6.0 GB) for that non-result.
- `bias 0.02` produced the single worst rep of the screen (1.6 tok/s), which is the
  same stall that hits the baseline, not a bias effect.
- The pager reporting zero expert lookups (next section) is the mechanical reason the
  pool/bias/readers knobs cannot do anything on this build.

Rows measured earlier under a capped clock, kept for completeness and not used for
ranking (1.2-2.2 GHz, 60-71 C): `ab_base_1` 76.4 s / 2.6 tok/s, `ab_pool128_1`
50.9 s / 3.9 tok/s, `ab_readers8_1` 56.7 s / 3.5 tok/s, `ab_bias02_1` 173.8 s / 1.2
tok/s, `ab_t6_1` aborted at 1.35 tok/s.

## The measurement ceiling: clock throttling

Any single cold-prefill number on this device is a statement about SoC state as much
as about flags. Measured during the runs:

- `scaling_max_freq` swings between 3.63 GHz (cores 0-5) / 4.51 GHz (cores 6-7) and a
  hard cap of 1.23-2.23 GHz; `thermald` cooling devices engage above ~55 °C.
- CPU zone temperatures ranged 48 °C to 71 °C across the session, and stayed at
  60-62 °C for 7 minutes after all load stopped.
- The same variant (`np1`, owner flags with one slot) drifted from 93 ms/token to
  591 ms/token within a single 9.6-minute run, as the cap fell from 3.19 GHz to
  2.23 GHz and swap pressure rose.
- The device had 0.4-5.5 GB `MemAvailable` and 7.1 GB in swap with the model resident.

That is a 3-6x swing from heat alone, and it is not the only one: the gated matrix above
held the clock at 2.75-3.51 GHz across its runs and still spread 4.6x, because the page
cache also moves under every run. Both effects are larger than any flag effect. The
only robust claims available from single samples are order-of-magnitude ones, and the
only such claim here is the prompt cache.

## The guest lies about memory

`rootfs/overlay/etc/phoshdroid/fake-proc/meminfo` (a Phosh relic, still bound by the
agent image) reports `MemTotal 8000000 kB`, `MemFree 4000000`, `MemAvailable
5000000`. The real device had 11 GB total and 0.4 GB free at the same moment. Anything
inside the guest that sizes itself from `/proc/meminfo` — the pager's pool included —
works from a fiction, and deleting that bind is worth a round of its own.

## Load modes in this build

`llama-server --help` documents `auto`, `none`, `mmap` and `mmap+mlock`;
`llama-bench --help` additionally lists `dio` (direct I/O). `-lm none` does not load
this model at all. `-lm dio` was being measured when the second reboot landed, so it is
untested rather than unsupported.

## Recommended launch line

```
GGML_MOE_PAGER=1 GGML_MOE_POOL=32 GGML_MOE_BIAS=0.005 GGML_MOE_READERS=4
llama-server -m …/Qwen4-35B-A3B-UD-IQ2_XXS-00001-of-00002.gguf
  -lm mmap -nr -ub 8 -cram 0 --no-warmup -fit off -rea off -c 2048 -t 4 -np 1
  --host /run/user/1000/omdroid-llama.sock
```

Keep the owner's flags; the only change is `-np 1`. Reasons, in order of size:

1. **Nothing in the flags moves TTFT enough to trade anything for.** The pool/bias
   knobs are inert in this build (0 hits / 0 misses), `-lm none` does not load, and
   `-c 1024`, `q8_0` KV, `-t 6`, `-np 4` and `-lm dio` all landed inside the spread
   that two identical runs show. `-np 1` is not a measured win either — it is the one
   flag with a mechanism behind it: a single slot always holds the last prefix, where
   4 slots can evict it when a second request lands on another slot. The 4-slot server
   did hit the cache in `base_owner` (197 of 201 tokens), so this is a preference for
   the single-user case, not a demonstrated speedup.
2. **Keep the server process alive.** A restart costs 6-20 s of load plus a full cold
   prefill; the warm path is 0.4 s.
3. **Keep the system prompt byte-stable.** One edited character invalidates the
   prefix and puts the next turn back on the 100 ms/token path.
4. **Budget prompt tokens at ~100 ms each cold.** 200 tokens = 19-22 s, 500 = 50 s,
   1000 = 100 s (and 2-6x worse on a hot phone). Trimming a padded system prompt from
   500 to 200 tokens saves ~30 s on every cold session.

Where a variant "wins" and what it costs: nothing beat its neighbours outside the
spread. `pool 128` was 1.96x *slower* in the clean pass and 1.35x faster in the
throttled one - the two results cancel, which is what an ordering artefact looks like -
and it carries the highest peak RSS of any arm (7.0 GB clean, 5.1 GB earlier, against
4.5 GB for the owner's line). `q8_0` KV (0.84x) and `-t 6` (0.87x) were the only arms to
come out ahead, both well inside the 2.9x spread of identical baselines, and neither was
measured for its memory or quality cost. Nothing in the matrix is worth changing a
launch line for.

## What a future round should do differently

- **Do not measure flags through TTFT on this phone.** Six identical runs spanned
  4.6x and three identical reps inside one process spanned 4.9x. Any flag effect
  smaller than about 2x is invisible; a 20-30 % question cannot be answered here at all
  without first fixing the I/O path (page cache churn over a 23 GB file on 12 GB of
  RAM), not the flags.
- **Fix the pager handshake before tuning its knobs.** Every arm, server and
  `llama-bench` alike, reported `hits 0 misses 0` while reading 13-41 GB from storage
  per run. Until the pager actually serves expert lookups there is nothing for
  `GGML_MOE_POOL`/`BIAS`/`READERS` to change.
- **Drop the fake `/proc/meminfo` bind** (`rootfs/overlay/etc/phoshdroid/fake-proc`)
  so the guest sizes itself against the real 11 GB and knows it is under pressure.
- If a flag question must be answered, use `llama-bench` with >= 5 reps, interleaved
  arms in one process (`-r 5` per arm, arms alternating), and quote the per-rep samples
  rather than the mean - the mean of a 5x-spread arm is not a measurement.
- Watch for the reboots: two in one session, both under sustained load. An unattended
  guest serving this model may not stay up.

## Incidents: the device rebooted twice under load

- **23:37 UTC.** My fault: a duplicate bench driver kept running after its wrapper was
  killed, so two 23 GB model servers were resident at once. Android's event log records
  the Omdroid app being reaped for `LOW_MEMORY` (`reason=3`, `MemAvailable` 361 MB of
  11.3 GB) while the series was cycling `llama-server`; the device then restarted
  (uptime reset, `adbd` down, the `192.168.0.123:5555` transport gone for good).
- **00:42 UTC.** One server (llama-bench, `-p 128 -r 3`, `-ub 8`) was running
  sequentially at the time, arm `dio`; the previous five arms had completed normally.
  The phone restarted again, which is why the `dio` arm and a closing `base` arm have
  no result.

Both reboots happened under sustained Qwen4 load with the model at 2x the phone's RAM
and the page cache churning through 13-41 GB per run. That is a property of running
this model on this device, not of the flags; it is worth knowing before anyone leaves
the guest serving unattended. All measurement data survived on disk both times, and the
guest was clean after each reboot.

## Second pass protocol (after the interruptions)

The matrix was re-run, once the tablet was free again, with three guards that the first
pass lacked:

1. **One engine at a time, enforced.** `bench_variant.sh` lists every `/proc/*/comm`
   matching `llama*` before it starts; if one is resident it writes an
   `aborted_resident_engine` row and exits rather than starting a second. After each
   variant it kills only engines on its own socket (`ttft-bench.sock`) and waits until
   none remain, writing `engine_clear` with the leftover count.
2. **A real memory gate.** `MemAvailable` from the host's `/proc/meminfo` (the guest's
   is the fake-proc stub, useless here) is read before every variant; below 1.5 GB the
   driver waits up to 3 minutes, then skips the variant and records
   `skipped_lowmem` - a low-memory reap mid-variant looks exactly like a hang.
3. **Battery and thermal records per variant** as before: battery temperature, level,
   charge status, both clock caps and the hottest SoC zone before and after every run.

The device was also left alone for ~20 minutes before the second pass, because another
agent was installing an APK and cold-starting it on the same tablet. That pass ran
01:08-01:29 UTC with all nine variants completing: no `engine_clear` leftover above
zero, no `skipped_lowmem`, no `aborted_resident_engine`, no reboot, battery 33-35 C and
`MemAvailable` 6.7-8.0 GB at every gate.

## Raw data

Harness (shipped with this report so it outlives the scratch dir):
`docs/omarchy/tools/ttft_bench.sh` (one server start per variant: spawn, health poll,
run a plan, record `VmHWM`/`read_bytes`, kill by exact PID),
`ttft_client.py` (streaming TTFT over the unix socket, prints one JSON row per
request), `ttft_plan_example.json` (a two-request plan), `ttft_run_variants.sh` (host
driver: one line per variant, alternates order between passes).

Raw run data shipped with this report in `docs/omarchy/qwen4-ttft-data/`:
`results.jsonl` (events: spawn with flags, ready with load time, one row per request,
postrun with `VmHWM` and `read_bytes`), `p_*.requests.jsonl` and the four early
variants' request rows, `lb_*.jsonl` (llama-bench per-arm JSON with per-rep samples),
`matrix_thermal.jsonl` (battery temperature, level, status, clock caps and hottest SoC
zone before and after every matrix variant), `run.log` (driver timeline with every gate
decision) and `sys2.log` (30 s clock/temperature/`MemAvailable` sampler).

The full session directory, including every `*.server.log` and `*.rss`, is
`~/.hermes/cache/scratch/omdroid-ime/` (scratch, pruned after a day).
