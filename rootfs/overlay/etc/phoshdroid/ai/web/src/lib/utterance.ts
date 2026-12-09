/**
 * The hold-before-sending policy behind the voice composer, as pure functions.
 *
 * The recogniser ends its own session on its silence threshold and the old page sent the moment a
 * `final` arrived, so a thinking pause submitted the question early. The decision to send now lives
 * here: a `final` arms a hold, any new speech resets it, and the accumulated transcript commits as
 * one message only when the owner has actually stopped.
 *
 * No React, no DOM, no clock: `now` is passed in, so verify/drive.mjs drives the whole state machine
 * under Node's type stripping.
 */

/** How long the page waits after the last speech before it commits. */
export const HOLD_MS = 2200;

/** The shortest suffix/prefix overlap the merge will strip, in words. */
export const MIN_OVERLAP_WORDS = 3;

export interface UtteranceHold {
  /** Finals from consecutive recogniser sessions, already overlap-merged. */
  text: string;
  /** The live partial of the session in progress (not yet a final). */
  partial: string;
  /** Epoch ms when the armed hold commits; 0 when no hold is armed. */
  deadline: number;
  /** Bumped on every commit, so exactly one send is keyed to one commit. */
  seq: number;
}

export function emptyHold(): UtteranceHold {
  return { text: '', partial: '', deadline: 0, seq: 0 };
}

function splitWords(text: string): string[] {
  const trimmed = text.trim();
  return trimmed ? trimmed.split(/\s+/) : [];
}

/** A word without its surrounding punctuation, lowercased: `Running,` and `running` compare equal. */
function compareWord(word: string): string {
  return word.toLowerCase().replace(/^[^\p{L}\p{N}]+|[^\p{L}\p{N}]+$/gu, '');
}

/**
 * Joins one recogniser chunk onto the transcript: the longest suffix/prefix overlap of at least
 * three words is stripped, so the tail the recogniser re-emits at a session boundary does not
 * repeat itself. A shorter overlap is kept — joining two words that only look alike is worse than
 * one repeated word. Case and surrounding punctuation are ignored when comparing.
 */
export function mergeTranscript(previous: string, incoming: string): string {
  const a = splitWords(previous);
  const b = splitWords(incoming);
  if (b.length === 0) return a.join(' ');
  if (a.length === 0) return b.join(' ');
  const longest = Math.min(a.length, b.length);
  for (let n = longest; n >= MIN_OVERLAP_WORDS; n -= 1) {
    let overlap = true;
    for (let i = 0; i < n; i += 1) {
      if (compareWord(a[a.length - n + i]) !== compareWord(b[i])) {
        overlap = false;
        break;
      }
    }
    if (overlap) return [...a, ...b.slice(n)].join(' ');
  }
  return [...a, ...b].join(' ');
}

/** The whole utterance as it would be sent right now: merged finals plus the live partial. */
export function heldText(state: UtteranceHold): string {
  return mergeTranscript(state.text, state.partial);
}

/**
 * A recogniser `final` arrived: fold it into the transcript and arm the hold. `auto` is the
 * `sendOnFinal` preference — false keeps accumulating the transcript but never arms the timer, so
 * only Send now or the stop control commits.
 */
export function armHold(
  state: UtteranceHold,
  finalText: string,
  now: number,
  holdMs: number = HOLD_MS,
  auto: boolean = true,
): UtteranceHold {
  const text = mergeTranscript(state.text, (finalText ?? '').trim());
  return { ...state, text, partial: '', deadline: auto ? now + holdMs : 0 };
}

/**
 * A `partial` arrived: it extends the utterance, and while a hold is armed it restarts the window.
 * That reset is the thinking pause: as long as the owner keeps producing speech nothing is sent.
 */
export function noteSpeech(
  state: UtteranceHold,
  partialText: string,
  now: number,
  holdMs: number = HOLD_MS,
): UtteranceHold {
  const partial = (partialText ?? '').trim();
  return { ...state, partial, deadline: state.deadline > 0 ? now + holdMs : 0 };
}

/** A partial that never became a final (capture died mid-sentence) is not a finished thought. */
export function dropPartial(state: UtteranceHold): UtteranceHold {
  return state.partial ? { ...state, partial: '' } : state;
}

export function isHolding(state: UtteranceHold): boolean {
  return state.deadline > 0;
}

export function remainingMs(state: UtteranceHold, now: number): number {
  return state.deadline > 0 ? Math.max(0, state.deadline - now) : 0;
}

/** True once the window has passed with audible speech in it. Purely a read: commit with `commitHold`. */
export function shouldCommit(state: UtteranceHold, now: number): boolean {
  if (state.deadline <= 0 || now < state.deadline) return false;
  return heldText(state).trim().length > 0;
}

/** The visible countdown, or null when no hold is armed. 2.2 s reads as "sending in 2 s". */
export function countdownLabel(state: UtteranceHold, now: number): string | null {
  if (state.deadline <= 0) return null;
  const seconds = Math.max(1, Math.round(remainingMs(state, now) / 1000));
  return `sending in ${seconds} s`;
}

/** Takes the text to send and returns the cleared machine. */
export function commitHold(state: UtteranceHold): { state: UtteranceHold; text: string } {
  return {
    state: { text: '', partial: '', deadline: 0, seq: state.seq + 1 },
    text: heldText(state).trim(),
  };
}

/** An explicit "that was wrong": drop the transcript and the hold without sending. */
export function cancelHold(state: UtteranceHold): UtteranceHold {
  return { text: '', partial: '', deadline: 0, seq: state.seq };
}
