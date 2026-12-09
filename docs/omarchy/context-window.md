# Omdroid Agent: the context window

How many tokens of conversation the agent engine keeps, what that costs in RAM, and how to change it.
The number is **32768** tokens. It is one field in the catalogue, not a constant in any script.

## Where the number lives

`models.json`, entry `qwen4-35b-a3b-iq2xxs-gguf`, field `"context"`. There are two copies and they must
agree, because they are read by different halves of the system:

| Copy | Read by | What it decides |
|---|---|---|
| `app/src/main/assets/models.json` | the host: `ModelCatalogue` → `LlamaServerLaunch.build` renders `-c <context>` into `<rootfs>/home/omarchy/.config/omdroid/ai-engine` | the flags `omdroid-ai.sh` starts `llama-server` with |
| `rootfs/overlay/etc/phoshdroid/ai/models.json` | the guest, staged to `/etc/phoshdroid/ai/models.json`: `prefix_state_key.py --catalogue` pins the model's files and revision from it, and the proxy reads the catalogue for the picker | the prefix-state key, and what the guest believes the catalogue says |

Nothing else caps the conversation:

- The proxy sends **every** stored message: `Handler._build_upstream_messages` is the one history
  assembler, called by the plain stream (`/api/chat/stream`) and by the agent loop. There is no
  trimming, no per-request budget and no `truncate_to` in that path (`truncate_to` in the chat store
  is the UI's edit/delete, not a token budget).
- The web UI shows the window the engine reports (`/api/models` → `/v1/models` → `context_length`);
  it clamps nothing.
- `max_tokens` is the **reply** cap (≤ 4096, `parse_max_tokens` in the proxy) and a different number.
  It is not derived from `context` and must not be mistaken for it.

4096 was our choice, never the model's: the GGUF declares `qwen4exp.context_length = 1048576`.

## What the window costs

Qwen4-35B-A3B is a **hybrid**. From the GGUF header of the shipped download
(`…/Qwen4-35B-A3B-UD-IQ2_XXS-00001-of-00002.gguf`):

| Key | Value |
|---|---|
| `qwen4exp.block_count` | 41 |
| `qwen4exp.attention.recurrent_layers` | `True` on 30 blocks; `False` on 3, 7, 11, 15, 19, 23, 27, 31, 35, 39, 40 (11) |
| `qwen4exp.attention.compress_ratios` | `4` on those same 10 blocks (3…39); `0` on block 40 and on every recurrent block |
| `qwen4exp.attention.head_count_kv` | 2 |
| `qwen4exp.attention.key_length` / `value_length` | 256 / 256 |
| `qwen4exp.attention.indexer.head_count` / `key_length` / `top_k` | 4 / 128 / 2048 |
| `qwen4exp.context_length` | 1048576 |

The engine source (smolmaxxing fork, `src/llama-model.cpp`, `src/llama-memory-hybrid-idx.cpp`,
`src/llama-memory-recurrent.cpp`, `src/llama-kv-cache.cpp`) shows what that becomes at runtime:

- **30 recurrent blocks** hold a fixed recurrent state per sequence (one sequence: `-np 1`), not per
  token: `(d_conv-1) x (d_inner + 2 x n_group x d_state)` conv elements plus `d_state x d_inner` SSM
  state, F32. For this model 30 x (24,576 + 524,288) x 4 B ≈ **63 MiB**, constant — the context size
  does not move it.
- **The 11 full-attention blocks** cache K and V per token: `256 x 2` elements each, so 1024
  elements = 2 KiB per layer per token at F16.
- **The indexer** (QSA, the blocks with compress ratio 4) adds a K-only cache of `128 x 2 = 256`
  elements per layer per token (the two rows are the raw key and the pooled block key; pooling
  changes what attention reads, not how much is cached).

So **27.5 KiB per token** at F16 (22 KiB attention + 5.5 KiB indexer):

| `context` | KV at F16 | KV at `q8_0` (53 %) |
|---|---|---|
| 4096 (previous) | 110 MiB | 58 MiB |
| 8192 | 220 MiB | 117 MiB |
| **32768 (shipped)** | **880 MiB** | **468 MiB** |
| 65536 | 1.72 GiB | 935 MiB |
| 131072 | 3.44 GiB | 1.83 GiB |

Add the catalogue's `resident_gib` 4.5 (dense weights, expert pool, buffers) and ~63 MiB of recurrent
state: the engine holds roughly **5.4 GiB** at 32768 once the window is full.

## Reading the engine's log

The engine streams to `~/.local/state/omdroid/ai.log` (`ai.log` in the guest, `$STATE_DIR`). On a
start these lines are the proof of what was allocated (format strings taken from the shipped binary):

```
llama_memory_hybrid_idx: creating indexer KV cache, size = 32768 cells
llama_kv_cache: size =    704.00 MiB ( 32768 cells,  11 layers,  1/1 seqs), K (f16):    352.00 MiB, V (f16):    352.00 MiB
llama_kv_cache: size =    176.00 MiB ( 32768 cells,  11 layers,  1/1 seqs), K (f16):    176.00 MiB, V (f16):      0.00 MiB
llama_memory_recurrent: size =     62.80 MiB (     1 cells,  30 layers,  1 seqs  0 rs_seq), R (f32): 2.81 MiB, S (f32): 60.00 MiB, ...
llama_kv_cache:        CPU KV buffer size =    ... MiB
```

(Those are the values the arithmetic above predicts for 32768, not a measured run — the space
padding is the binary's right-aligned `%10s`/`%8.2f` fields.)

The first `size =` line is the dense attention cache, the second the indexer (K only). The recurrent
line's `size` counts sequences, not tokens — that is the constant part. The `KV buffer size` lines
are per backend buffer; sum them, or add the K and V of the two `llama_kv_cache: size` lines and
compare against the table. `grep`:

```sh
grep -E 'llama_kv_cache: size|creating indexer|llama_memory_recurrent: size|KV buffer size' \
    ~/.local/state/omdroid/ai.log
```

The K/V fields print the types actually allocated, so a start is also the proof of a cache-type
change (`K (q8_0)`).

## The budget rule

**Never leave the phone under ~2.5 GiB available with the engine resident.** The engine exits 137
when Android's low-memory killer takes it, and `omdroid-ai.sh` says so on the log
(`llama-server was killed (SIGKILL), most likely by the low-memory killer`). Check with the engine up
and a long chat loaded:

```sh
adb -s "$TABLET_SERIAL" shell dumpsys meminfo com.phoshdroid.tensorfold | grep -E 'TOTAL|Free RAM'
```

or, inside the guest, `free -m` and read `available`. Measure **after** a long turn, not at idle: the
KV cache is allocated at startup, but compute buffers and the pager's pool fill as turns run.

## Stepping up

One step at a time, measuring each; the ladder is 32768 → 65536 → 131072.

1. Edit `"context"` in **both** copies (`app/src/main/assets/models.json` and
   `rootfs/overlay/etc/phoshdroid/ai/models.json`). `ModelCatalogueTest` fails if they disagree.
2. Rebuild and install: delete the old APK first (an asset change appends to it otherwise), then
   `./gradlew :app:assembleTensorfoldDebug` and `docs/omarchy/tools/install.sh`. An image repack is
   not needed for a catalogue field; the asset copy is the one the host launches from.
3. Cold start, then read the log lines above. Expected KV: 1.72 GiB at 65536, 3.44 GiB at 131072 (F16).
4. Run a long conversation, then check available memory. Below ~2.5 GiB, step back down.
5. Re-bake the prefix seed (next section).

**Quantized KV.** The shipped binary advertises `--cache-type-k` and `--cache-type-v`, carries the
`q8_0` block type, and logs `enabling flash_attn since it is required for quantized V cache` — it
turns flash attention on itself for a quantized V cache. q8_0 is 53 % of F16, which makes 131072
cost 1.83 GiB instead of 3.44. The launch builder emits no cache-type flags today, so using it means
adding `--cache-type-k q8_0 --cache-type-v q8_0` in `LlamaServerLaunch.build`; **that combination has
not been run on the phone** (the engine may still reject a type for a given backend — the start's log
is the verdict).

`LlamaCppSpec.MAX_CONTEXT` is 262144 and the model's own ceiling is 1048576. There is no reason to
approach either: the cost is linear and the phone's memory is not.

## The prefix seed must be re-baked after a `-c` change

`prefix_state_key.py` derives the `prefix-<key>-<digest>.bin` name from the model files, the engine
binary, **the launch arguments** and the pager environment; only `--host`, `--port`, threads, pinning
and the slot directory are excluded. `-c` is in the key, so changing the context makes every saved
state and the shipped seed belong to a launch that no longer exists.

The guest handles that: `prefix_state_seed_link` compares the seed manifest's key with the key this
launch computed and refuses a mismatch, logging

```
omdroid-ai: the shipped prefix seed is for key <old> and this launch computes <new>; prefilling instead
```

The first start then prefills the ~982-token agent prompt (`~90 s` on the Fold). States already on the
device are renamed only when their key is the single old one (`prefix_state_migrate`); nothing is
restored under a new `-c`.

**Build-time gap, worth knowing before the next version bump:** `stageGuestPrefixSeed`
(`app/build.gradle.kts`) verifies the seed's bytes, its sha256 and its **prompt** digest against the
tree. It does *not* derive the launch key, so a `-c` change alone does not make the build skip the
stale seed: the ~290 MB still ships and is then refused at run time. Re-bake on the phone:

```sh
docs/omarchy/tools/bake-prefix-state.py --serial "$TABLET_SERIAL" \
    --from-file <device>/…/engine-kv/prefix-<key>-<digest>.bin \
    --launch <device>/…/.config/omdroid/ai-engine
```

The device paths and the full procedure are in `docs/omarchy/llamacpp-backend.md` ("Prefix state");
the bake reuses the state file and only relabels it, so it costs one pull, not one prefill.

## When the window fills

Two different behaviours, both from the engine:

- **A prompt at or past the window** is refused:
  `request (N tokens) exceeds the available context size (M tokens), try increasing it`, error type
  `exceed_context_size_error`. The proxy surfaces it as an error message on the reply. This is what a
  conversation looks like once its whole history reaches `-c` — the reason the old 4096 was a hard
  stop after a few thousand tokens, not merely a memory of less.
- **A generation that fills the slot** shifts instead: `slot context shift, n_keep = 0, n_left = N,
  n_discard = N/2`, discarding the oldest half of the prompt. `n_keep` defaults to 0 because the
  proxy sends no `--keep`, so the discarded half includes the system prompt. 32768 moves that from
  ~4k tokens of chat to ~32k.

## What the tests pin

- `ModelCatalogueTest.the two catalogues carry the same llama.cpp launch` — the whole `llamaCpp`
  spec (context, ubatch, pager, resident, model_file) must be equal in both copies, and the shipped
  entry is rendered to show `-c` comes from the catalogue.
- `test_llamacpp_backend.py ContextWindowFromTheCatalogue` — a 6000-word (6000+ token) conversation
  passes through the proxy's own history builder whole, and the catalogue's window holds it plus one
  maximum reply; a second case asserts the window is not the reply cap.

## Verified here, and not

Verified in this round, without a device: the GGUF header values above; the engine's memory classes
and per-token shapes in the fork's source; the log format strings and the cache-type support in the
shipped `llama-server` (`strings`); both catalogues' agreement and the rendered `-c`; the proxy's
history builder against a 6000-token chat.

Not verified: any number measured on the phone — the actual KV lines from the real engine, the
post-turn `MemAvailable` at 32768, and the 65536 / 131072 ladder. Those are the parent's device
round, with the procedure above.
