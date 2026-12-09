# The voice page: hold before sending, voice-to-voice mode, the level meter

The chat page at `/` in the agent guest (`rootfs/overlay/etc/phoshdroid/ai/web/`) keeps every
voice decision in its own code. The Android recogniser ends its own session on its own silence
threshold, so the moment a `final` arrives is **not** the moment the owner stopped talking. The
page therefore waits before it sends, and voice-to-voice mode removes the text composer entirely.

The bridge contract is `CONTRACT.md` (round 21): `partial{text}`, `final{text}`, `level{db}`,
`error{code,message}`, `end`, `speakStart`, `speakDone`. A `final` no longer ends capture; the
bridge restarts the recogniser and `end` is the only signal that capture truly stopped. Every
`level` carries the recogniser's `onRmsChanged`, clamped to `[-2, 10]`, at most every 80 ms.

## The hold

`src/lib/utterance.ts` is the whole state machine, as pure functions on a plain object:

| Event | Effect |
|---|---|
| `final` | merge the chunk into the transcript, arm a **2200 ms** window (`HOLD_MS`) |
| `partial` or `final` while armed | extend the transcript, restart the window |
| window closes | commit the accumulated transcript as **one** message |
| Send now | commit immediately |
| Keep listening | drop the transcript and restore the typed text — "that was wrong" |
| the mic's stop control | commit immediately (no window) |
| `sendOnFinal: false` (the existing preference) | no timer at all: only Send now or stop commits |

While a hold is armed the strip above the composer reads `sending in 2 s` and carries **Send now**
and **Keep listening**. In voice-to-voice mode the same countdown and controls live in the dock.

Finals from consecutive recogniser sessions are joined by `mergeTranscript`: the longest
suffix/prefix overlap of **at least three words** is stripped (case and surrounding punctuation
ignored), so the tail the recogniser re-emits at a session boundary does not repeat. A shorter
overlap is kept rather than guessed at. A partial that never became a final is dropped when
capture ends — an unfinished word is not a finished thought.

## Voice-to-voice mode

`src/lib/voiceMode.ts` holds the policy; `App.tsx` owns the flag and `ChatThread.tsx` renders it.

- Enter from the voice panel (**VOICE ▴ → Voice-to-voice**). Entering implies **hands-free**, which
  is the existing lever that reopens the microphone after a spoken answer.
- The text composer stays in the DOM — the send path and the harnesses use it — but
  `.composer-box--voice-hidden` sets `display: none`, so it is not visible, not focusable and takes
  no taps. The dock replaces it: state line, level meter, transcript, Send now / Keep listening or
  Speak / Stop and send.
- The mode leaves only on its own **exit** control. `end`, an error, `speakStart`/`speakDone` and
  `partial`/`final`/`level` all leave it running (`voiceModeSurvives`); `end` and errors only end
  the current capture.
- After `speakDone` the microphone reopens by itself (`shouldResumeCapture`): in the mode or with
  hands-free, never mid-answer, never over a live capture. Outside the mode a microphone error
  waits for a tap; inside the mode it keeps trying, because the owner asked for a conversation.

## The meter

`src/lib/meter.ts` turns the last 24 `level` samples into one row of 16 columns from the fixed
ASCII ramp `_ - = + * # @ %` (`ASCII_RAMP` in `src/lib/ascii.ts`). At or below `0` dB the column
is the floor glyph, so a quiet room is a flat line; above it the level scales across the ramp.

`src/components/LevelMeter.tsx` subscribes to the voice channel itself, so 12 Hz of microphone data
re-renders that one row and nothing else. It throttles to the contract's 60 ms floor and settles to
the flat line once, 520 ms after the last sample. There is **no idle animation**: with no `level`
events the frame is static, and `verify/screens.mjs` asserts exactly that.

## Verifying without a device

```bash
cd rootfs/overlay/etc/phoshdroid/ai/web
npm run typecheck
npm run build                      # rebuilds the committed index.html + assets/
node verify/drive.mjs              # ~64 checks; H/L cover this page's policy
node verify/screens.mjs            # headless Chromium; shots 19…19e cover the mode and meter
bash verify/static-checks.sh       # bundle size, forbidden strings, URLs
```

`drive.mjs` drives the pure modules directly: **H1** the window never commits early and commits
once, **H2** a partial resets it and extends the transcript, **H3** `sendOnFinal: false` never
auto-commits, **H4** the merge collapses a repeated tail, **H5/H6** the mode hides the composer,
survives every bridge event and re-arms after `speakDone`, **L1/L2** the meter's columns, silence
and the `level{db}` payload. `screens.mjs` proves the DOM side: the composer is `display: none` and
cannot take focus, the meter is flat with no events, a loud burst and a quiet one differ, a final
counts down without sending and the message lands when the window closes, `end`/`error` keep the
mode and `speakDone` increments the bridge's `start()` count.

The Kotlin half (continuous capture, `onRmsChanged` → `level`) is the sibling stream of the same
round; until it ships, an older bridge simply never emits `level`, and the meter stays flat.
