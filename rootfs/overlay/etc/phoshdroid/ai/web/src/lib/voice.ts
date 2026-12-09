/**
 * Typed wrapper over the native voice bridge.
 *
 * The native side (stream A of round r20) installs
 *   WebView.addJavascriptInterface(bridge, "OmdroidVoice")
 * on the chat WebView and pushes events back one way with
 *   evaluateJavascript("window.__omdroidVoiceEmit(<json-string-literal>)")
 * Contract: docs/briefs/r20-COMMON.md.
 *
 * No global is touched at module scope: the bridge is looked up through globalThis on each call,
 * so a plain browser (no bridge at all) and the Node verify harness both import this cleanly.
 */

import type { UiAssistantPart } from './types.ts';

export const VOICE_BRIDGE_KEY = 'OmdroidVoice';
export const VOICE_EMIT_KEY = '__omdroidVoiceEmit';

export type VoiceEventType =
  | 'partial'
  | 'final'
  | 'level'
  | 'error'
  | 'end'
  | 'speakStart'
  | 'speakDone';

export interface VoiceEvent {
  type: VoiceEventType;
  /** partial / final: the transcript so far. */
  text?: string;
  /** level: the recogniser's onRmsChanged value, clamped to [-2, 10] by the bridge. */
  db?: number;
  /** error: the SpeechRecognizer error code. */
  code?: number;
  message?: string;
}

export interface VoiceBridge {
  available(): string;
  start(): void;
  stop(): void;
  speak(text: string): void;
  stopSpeaking(): void;
  setWorking?(working: boolean): void;
}

/** Everything the chat surface needs to draw the voice states. */
export interface VoiceUiState {
  listening: boolean;
  partial: string;
  speaking: boolean;
  error: string | null;
  /** The last final transcript, tagged so the composer commits each one exactly once. */
  final: { text: string; seq: number } | null;
}

export const IDLE_VOICE_STATE: VoiceUiState = {
  listening: false,
  partial: '',
  speaking: false,
  error: null,
  final: null,
};

type GlobalBag = Record<string, unknown>;

function globals(): GlobalBag | null {
  return typeof globalThis === 'undefined' ? null : (globalThis as unknown as GlobalBag);
}

export function readVoiceBridge(): VoiceBridge | null {
  const candidate = globals()?.[VOICE_BRIDGE_KEY];
  if (!candidate || typeof candidate !== 'object') return null;
  const bridge = candidate as Partial<VoiceBridge>;
  if (typeof bridge.start !== 'function' || typeof bridge.stop !== 'function') return null;
  if (typeof bridge.speak !== 'function') return null;
  return candidate as VoiceBridge;
}

/** True only when the host injected a bridge and it reports a usable recogniser plus TTS. */
export function isVoiceAvailable(): boolean {
  const bridge = readVoiceBridge();
  if (!bridge || typeof bridge.available !== 'function') return false;
  try {
    return String(bridge.available()) === '1';
  } catch {
    return false;
  }
}

const KNOWN_TYPES: VoiceEventType[] = [
  'partial',
  'final',
  'level',
  'error',
  'end',
  'speakStart',
  'speakDone',
];

/** Validates one bridge payload; anything unrecognised is dropped rather than rendered. */
export function normalizeVoiceEvent(raw: unknown): VoiceEvent | null {
  if (!raw || typeof raw !== 'object') return null;
  const obj = raw as Record<string, unknown>;
  const type = typeof obj.type === 'string' ? obj.type : '';
  if (!KNOWN_TYPES.includes(type as VoiceEventType)) return null;
  const event: VoiceEvent = { type: type as VoiceEventType };
  if (typeof obj.text === 'string') event.text = obj.text;
  if (typeof obj.db === 'number' && Number.isFinite(obj.db)) event.db = obj.db;
  if (typeof obj.code === 'number') event.code = obj.code;
  if (typeof obj.message === 'string') event.message = obj.message;
  return event;
}

const listeners = new Set<(event: VoiceEvent) => void>();
let installedOn: GlobalBag | null = null;

/** Installs window.__omdroidVoiceEmit. Idempotent; safe to call from every subscriber. */
export function installVoiceEmit(): boolean {
  const bag = globals();
  if (!bag) return false;
  if (installedOn === bag && typeof bag[VOICE_EMIT_KEY] === 'function') return true;
  bag[VOICE_EMIT_KEY] = (json: unknown) => {
    let parsed: unknown;
    try {
      parsed = JSON.parse(String(json));
    } catch {
      return; // a malformed frame is not worth a page error
    }
    const event = normalizeVoiceEvent(parsed);
    if (!event) return;
    for (const listener of Array.from(listeners)) {
      try {
        listener(event);
      } catch {
        // one broken listener must not take the channel down
      }
    }
  };
  installedOn = bag;
  return true;
}

export function subscribeVoice(listener: (event: VoiceEvent) => void): () => void {
  installVoiceEmit();
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

/** Starts one recognition. Barge-in: whatever is being read out stops first. */
export function startListening(): boolean {
  const bridge = readVoiceBridge();
  if (!bridge || !isVoiceAvailable()) return false;
  try {
    // A mic tap kills the queued speech AND any pending stream buffer: nothing already generated
    // may speak after the user starts talking.
    stopSpeaking();
    bridge.start();
    return true;
  } catch {
    return false;
  }
}

/** Ends recognition early (leaving the screen, a send, a stop). */
export function stopListening(): void {
  try {
    readVoiceBridge()?.stop();
  } catch {
    // the bridge is gone; nothing to stop
  }
}

export function speakText(text: string): boolean {
  const bridge = readVoiceBridge();
  const trimmed = text.trim();
  if (!bridge || !trimmed) return false;
  try {
    bridge.speak(trimmed);
    return true;
  } catch {
    return false;
  }
}

export function stopSpeaking(): void {
  cancelActiveStreamingSpeech();
  try {
    readVoiceBridge()?.stopSpeaking();
  } catch {
    // the bridge is gone; nothing to stop
  }
}

/**
 * Signals the native host that a turn is streaming (drives a subtle working tone on the phone).
 * Guarded with a typeof check because older native builds do not expose setWorking.
 */
export function setVoiceWorking(working: boolean): void {
  const candidate = globals()?.[VOICE_BRIDGE_KEY];
  if (!candidate || typeof candidate !== 'object') return;
  const bridge = candidate as Partial<VoiceBridge>;
  if (typeof bridge.setWorking !== 'function') return;
  try {
    bridge.setWorking(working);
  } catch {
    // older build or detached bridge: ignore without breaking the turn
  }
}

/**
 * SpeechRecognizer errors are codes; the user gets a sentence. 7/13 are silence and 6/1 are
 * transient, so those read as "try again" rather than as a fault.
 */
export function voiceErrorMessage(event: VoiceEvent): string {
  const code = event.code;
  if (code === 7 || code === 13) return 'No speech heard — tap the mic and try again.';
  if (code === 6 || code === 1) return 'Voice input is busy — try again in a moment.';
  if (code === 9) return 'Microphone permission was refused for the app.';
  if (code === 12) return 'Voice input is not available in this app build.';
  return event.message?.trim() || 'Voice input failed — try again.';
}

let voicePromptPending = false;

/** Marks the next append as a voice transcript. Called just before composer.send(). */
export function markVoicePrompt(): void {
  voicePromptPending = true;
}

/** Reads and clears the mark, so one spoken question speaks only its own answer. */
export function consumeVoicePrompt(): boolean {
  const pending = voicePromptPending;
  voicePromptPending = false;
  return pending;
}

const MIN_CHUNK = 12;
const MAX_CHUNK = 240;

const THINK_TAG = '(?:think|thinking|thought|reasoning)';
const THINK_CLOSED_RE = new RegExp(`<${THINK_TAG}\\b[^>]*>[\\s\\S]*?<\\/${THINK_TAG}>`, 'gi');
const THINK_LEADING_CLOSE_RE = new RegExp(`^[\\s\\S]*?<\\/${THINK_TAG}>`, 'i');
const THINK_UNCLOSED_RE = new RegExp(`<${THINK_TAG}\\b[^>]*>[\\s\\S]*$`, 'gi');

/**
 * Removes thinking/reasoning before the stripper runs. A bare leading `</think>` (template
 * responses without the opening tag) drops everything before it.
 */
function preStripThinking(text: string): string {
  return text
    .replace(THINK_CLOSED_RE, ' ')
    .replace(THINK_LEADING_CLOSE_RE, ' ')
    .replace(THINK_UNCLOSED_RE, ' ');
}

/**
 * Returns only the prose that may be spoken aloud from a settled assistant message:
 * strips thinking/reasoning blocks, fenced code blocks (saying nothing for code blocks),
 * markdown syntax, link URLs, images, table delimiters, and inline code backticks.
 * Returns '' when nothing speakable remains.
 */
export function extractSpeakableText(text: string): string {
  if (!text) return '';
  const stripper = new SpeakableStripper();
  stripper.pushRaw(preStripThinking(text).replace(/\r\n?/g, '\n'));
  stripper.end();
  return stripper.text;
}

/**
 * Extracts only the final assistant answer prose from a settled turn's parts.
 * Tool cards, notices, and any pre-tool narration are excluded; only trailing text parts
 * after the last tool card are spoken. Returns '' if the turn has only tool cards or code.
 */
export function finalAnswerRawFromParts(
  parts: readonly UiAssistantPart[] | undefined,
): string {
  if (!parts || parts.length === 0) return '';
  let lastToolIdx = -1;
  for (let i = 0; i < parts.length; i += 1) {
    if (parts[i].kind === 'tool') lastToolIdx = i;
  }
  return parts
    .slice(lastToolIdx + 1)
    .filter((part): part is Extract<UiAssistantPart, { kind: 'text' }> => part.kind === 'text')
    .map((part) => part.text)
    .join('\n\n');
}

export function speakableAnswerFromParts(
  parts: readonly UiAssistantPart[] | undefined,
): string {
  return extractSpeakableText(finalAnswerRawFromParts(parts));
}

/**
 * Speaks a settled final assistant message once through SpeechChunker so prosody and barge-in
 * behave as before. Returns the spoken chunks (empty when nothing speakable remains).
 */
export function speakFinalAnswer(
  parts: readonly UiAssistantPart[] | undefined,
): string[] {
  const raw = finalAnswerRawFromParts(parts);
  if (!raw) return [];
  const speech = new StreamingSpeech();
  const chunks = [...speech.push(raw), ...speech.finish()];
  const spoken: string[] = [];
  for (const chunk of chunks) {
    if (speakText(chunk)) {
      spoken.push(chunk);
    }
  }
  return spoken;
}

/** Cuts the markdown that reads badly aloud; identifiers, numbers and code words stay. */
export function cleanForSpeech(text: string): string {
  return extractSpeakableText(text);
}


// ---------------------------------------------------------------------------------------------
// Streaming speech: an incremental stripper and chunker
//
// The settled extractor above and the live path below share one stripper, so the chunks spoken
// while an answer streams concatenate to exactly the text a settled answer would be read as.
// The stripper is append-only: `hold` only ever holds lookahead that has not been emitted, and
// every construct is resolved before any of its characters reach the output.
// ---------------------------------------------------------------------------------------------

/** A construct that never resolves (an unclosed fence, say) is given up after this much lookahead. */
const MAX_HOLD = 512;

type StripMode =
  | 'normal'
  | 'fence'
  | 'think'
  | 'inline'
  | 'tag'
  | 'url'
  | 'linkLabel'
  | 'linkTarget'
  | 'imageLabel'
  | 'imageTarget';

function isSpaceChar(ch: string): boolean {
  return ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r';
}

const HttpPrefix = 'http://';
const HttpsPrefix = 'https://';

function wordsIn(text: string): number {
  const trimmed = text.trim();
  return trimmed ? trimmed.split(/\s+/).length : 0;
}

/**
 * Turns raw streamed markdown into speakable prose, one character at a time. Code fences, table
 * rows, thinking blocks, HTML tags, URLs and markdown furniture are dropped; inline code keeps its
 * text. Whitespace collapses to single spaces.
 */
export class SpeakableStripper {
  private out = '';
  private emitted = 0;
  private spacePending = false;
  private hold = '';
  private lineStart = true;
  private mode: StripMode = 'normal';
  private fenceChar = '';
  private fenceLen = 0;
  private inlineLen = 1;
  private label = '';
  private targetClose = ')';
  private thinkName = '';

  get text(): string {
    return this.out;
  }

  /** Appends raw stream text; returns only what became speakable since the previous call. */
  pushRaw(delta: string): string {
    if (!delta) return '';
    this.hold += delta;
    this.run(false);
    return this.take();
  }

  /** Flushes the remaining lookahead at the end of the stream. */
  end(): string {
    this.run(true);
    this.spacePending = false;
    return this.take();
  }

  private take(): string {
    const fresh = this.out.slice(this.emitted);
    this.emitted = this.out.length;
    return fresh;
  }

  private emitChar(ch: string): void {
    if (isSpaceChar(ch)) {
      this.emitSpace();
      return;
    }
    if (this.spacePending && this.out.length > 0) this.out += ' ';
    this.spacePending = false;
    this.out += ch;
  }

  private emitText(text: string): void {
    for (const ch of text) this.emitChar(ch);
  }

  private emitSpace(): void {
    if (this.out.length > 0) this.spacePending = true;
  }

  private run(final: boolean): void {
    let i = 0;
    while (i < this.hold.length) {
      const next = this.step(this.hold, i, final);
      if (next !== null) {
        i = next;
        continue;
      }
      if (final || this.hold.length - i >= MAX_HOLD) {
        // A construct that never resolved: keep the lookahead as plain text rather than lose it.
        this.mode = 'normal';
        this.emitText(this.hold.slice(i));
        i = this.hold.length;
        continue;
      }
      break;
    }
    this.hold = this.hold.slice(i);
  }

  private step(buf: string, i: number, final: boolean): number | null {
    switch (this.mode) {
      case 'fence':
        return this.stepFence(buf, i, final);
      case 'think':
        return this.stepThink(buf, i, final);
      case 'inline':
        return this.stepInline(buf, i, final);
      case 'tag':
        return this.stepTag(buf, i, final);
      case 'url':
        return this.stepUrl(buf, i, final);
      case 'linkLabel':
        return this.stepLinkLabel(buf, i, final);
      case 'linkTarget':
        return this.stepLinkTarget(buf, i, final);
      case 'imageLabel':
        return this.stepImageLabel(buf, i, final);
      case 'imageTarget':
        return this.stepImageTarget(buf, i, final);
      default:
        return this.stepNormal(buf, i, final);
    }
  }

  private stepFence(buf: string, i: number, final: boolean): number | null {
    const nl = buf.indexOf('\n', i);
    if (nl < 0) return final ? buf.length : null;
    const line = buf.slice(i, nl);
    const close = /^ {0,3}(`{3,}|~{3,})\s*$/.exec(line);
    this.emitSpace();
    if (close && close[1][0] === this.fenceChar && close[1].length >= this.fenceLen) {
      this.mode = 'normal';
      this.lineStart = true;
    }
    return nl + 1;
  }

  private stepThink(buf: string, i: number, final: boolean): number | null {
    const close = `</${this.thinkName}>`;
    const at = buf.toLowerCase().indexOf(close, i);
    if (at < 0) return final ? buf.length : null;
    this.mode = 'normal';
    this.emitSpace();
    return at + close.length;
  }

  private stepInline(buf: string, i: number, final: boolean): number | null {
    const rest = buf.slice(i);
    const re = new RegExp('`{' + this.inlineLen + ',}');
    const close = re.exec(rest);
    if (!close) {
      if (!final) return null;
      this.mode = 'normal';
      this.emitText(rest);
      return buf.length;
    }
    this.mode = 'normal';
    this.emitText(rest.slice(0, close.index));
    return i + close.index + close[0].length;
  }

  private stepTag(buf: string, i: number, final: boolean): number | null {
    const gt = buf.indexOf('>', i);
    if (gt < 0) {
      if (!final) return null;
      this.mode = 'normal';
      this.emitText('<' + buf.slice(i));
      return buf.length;
    }
    const inner = buf.slice(i, gt);
    this.mode = 'normal';
    if (/^(?:think|thinking|thought|reasoning)$/i.test(inner.trim())) {
      // An opening reasoning tag that the settled pre-strip did not see (streamed raw): skip to
      // its close so reasoning can never be read out.
      this.thinkName = inner.trim().toLowerCase();
      this.mode = 'think';
      return gt + 1;
    }
    const isTag = /^\/?[a-zA-Z][a-zA-Z0-9-]*(?:\s[^>]*)?\/?$/.test(inner);
    const isAutolink = /^(?:https?:\/\/|mailto:)/i.test(inner);
    if (isTag || isAutolink) this.emitSpace();
    else this.emitText('<' + inner + '>');
    return gt + 1;
  }

  private stepUrl(buf: string, i: number, final: boolean): number | null {
    for (let k = i; k < buf.length; k += 1) {
      const ch = buf[k];
      if (isSpaceChar(ch) || ')]}>\'"'.includes(ch)) {
        this.mode = 'normal';
        this.emitSpace();
        return k;
      }
    }
    if (!final) return null;
    this.mode = 'normal';
    this.emitSpace();
    return buf.length;
  }

  private stepLinkLabel(buf: string, i: number, final: boolean): number | null {
    const close = buf.indexOf(']', i);
    if (close < 0) {
      if (!final) return null;
      this.mode = 'normal';
      this.emitText('[' + buf.slice(i));
      return buf.length;
    }
    this.label = buf.slice(i, close);
    const next = buf[close + 1];
    if (next === undefined) {
      // A delta can land exactly between "]" and "(": wait for the next character before deciding
      // whether this is a link label or a literal bracket, or the brackets leak into the speech.
      if (!final) return null;
      this.mode = 'normal';
      this.emitText('[' + this.label + ']');
      return close + 1;
    }
    if (next === '(') {
      this.targetClose = ')';
      this.mode = 'linkTarget';
      return close + 2;
    }
    if (next === '[') {
      this.targetClose = ']';
      this.mode = 'linkTarget';
      return close + 2;
    }
    this.mode = 'normal';
    this.emitText('[' + this.label + ']');
    return close + 1;
  }

  private stepLinkTarget(buf: string, i: number, final: boolean): number | null {
    const close = buf.indexOf(this.targetClose, i);
    if (close < 0) {
      if (!final) return null;
      this.mode = 'normal';
      this.emitText(this.label);
      return buf.length;
    }
    this.mode = 'normal';
    this.emitText(this.label);
    return close + 1;
  }

  private stepImageLabel(buf: string, i: number, final: boolean): number | null {
    const close = buf.indexOf(']', i);
    if (close < 0) return final ? buf.length : null;
    if (buf[close + 1] === undefined && !final) return null;
    this.mode = 'imageTarget';
    this.targetClose = ')';
    return buf[close + 1] === '(' ? close + 2 : close + 1;
  }

  private stepImageTarget(buf: string, i: number, final: boolean): number | null {
    const close = buf.indexOf(this.targetClose, i);
    if (close < 0) return final ? buf.length : null;
    this.mode = 'normal';
    this.emitSpace();
    return close + 1;
  }

  /**
   * Line-start markdown: fences, tables, headings, quotes, lists, rules and link definitions.
   * Constructs that only need their own prefix (a fence run, a heading marker, a list bullet) are
   * decided as soon as the prefix is unambiguous, so a one-line answer streams immediately; only
   * the genuinely line-wide checks (a table row, a rule, a link definition) wait for the newline.
   */
  private stepLineStart(buf: string, i: number, final: boolean): number | null | false {
    const nl = buf.indexOf('\n', i);
    const end = nl < 0 ? buf.length : nl;
    const line = buf.slice(i, end);
    const lead = line.length - line.trimStart().length;
    const body = line.slice(lead);
    const complete = nl >= 0 || final;
    const nextLine = nl < 0 ? buf.length : nl + 1;

    if (complete) {
      if (/^\|/.test(body) || /^\|?\s*:?-{2,}:?\s*(?:\|\s*:?-{2,}:?\s*)+\|?\s*$/.test(body)) {
        this.emitSpace(); // a table row (or its separator) is not read out
        return nextLine;
      }
      if (/^\[[^\]]+\]:/.test(body)) {
        this.emitSpace(); // a link definition line is not read out
        return nextLine;
      }
      if (body.trim().length > 0 && /^(?:[-*_]\s*){3,}$/.test(body)) {
        this.emitSpace(); // a horizontal rule
        return nextLine;
      }
    }

    const fence = /^(`{3,}|~{3,})/.exec(body);
    if (fence) {
      this.fenceChar = fence[1][0];
      this.fenceLen = fence[1].length;
      this.mode = 'fence';
      this.emitSpace();
      return nextLine;
    }
    const heading = /^#{1,6}\s+/.exec(body);
    if (heading) {
      this.lineStart = false;
      return i + lead + heading[0].length;
    }
    const quote = /^>+\s?/.exec(body);
    if (quote) {
      this.lineStart = false;
      return i + lead + quote[0].length;
    }
    if (/^[-*+]\s/.test(body)) {
      this.lineStart = false;
      return i + lead + 2;
    }
    const ordered = /^\d+[.)]\s/.exec(body);
    if (ordered) {
      this.lineStart = false;
      return i + lead + ordered[0].length;
    }

    if (!complete) {
      // Is this prefix still on its way to being a line construct? If not, read it as prose now.
      const undecided =
        /^(`{1,2}|~{1,2})$/.test(body) ||
        /^#{1,6}$/.test(body) ||
        /^>+$/.test(body) ||
        /^[-*+]$/.test(body) ||
        /^[-*_]{2,}$/.test(body) ||
        /^\d+[.)]?$/.test(body) ||
        /^\[[^\]]*\]?:?$/.test(body) ||
        /^\|/.test(body);
      if (undecided && buf.length - i < MAX_HOLD) return null;
    }
    this.lineStart = false;
    return false;
  }

  private stepNormal(buf: string, i: number, final: boolean): number | null {
    const ch = buf[i];
    if (ch === '\n') {
      this.emitSpace();
      this.lineStart = true;
      return i + 1;
    }
    if (this.lineStart) {
      const marked = this.stepLineStart(buf, i, final);
      if (marked !== false) return marked;
    }
    if (ch === '`') {
      let run = 0;
      while (i + run < buf.length && buf[i + run] === '`') run += 1;
      if (i + run >= buf.length && !final) return null;
      this.inlineLen = run;
      this.mode = 'inline';
      return i + run;
    }
    if (ch === '!') {
      if (buf[i + 1] === undefined) return final ? i + 1 : null;
      if (buf[i + 1] === '[') {
        this.mode = 'imageLabel';
        return i + 2;
      }
      this.emitChar('!');
      return i + 1;
    }
    if (ch === '[') {
      this.mode = 'linkLabel';
      return i + 1;
    }
    if (ch === '<') {
      const nextCh = buf[i + 1];
      if (nextCh === undefined) return final ? i + 1 : null;
      if (/^<(?:https?:\/\/|mailto:)/i.test(buf.slice(i, i + 10))) {
        this.mode = 'tag';
        return i + 1;
      }
      if (/[a-zA-Z/]/.test(nextCh)) {
        this.mode = 'tag';
        return i + 1;
      }
      this.emitChar('<');
      return i + 1;
    }
    if (ch === 'h' || ch === 'H') {
      const rest = buf.slice(i);
      const scheme = /^https?:\/\//i.exec(rest);
      if (scheme) {
        this.mode = 'url';
        return i + scheme[0].length;
      }
      // A bare URL must never be read out: hold while this could still become one ("h", "http:").
      const lower = rest.toLowerCase();
      if (!final && (HttpPrefix.startsWith(lower) || HttpsPrefix.startsWith(lower))) return null;
    }
    if (ch === '*' || ch === '~') return i + 1;
    if (ch === '_') {
      const prev = i > 0 ? buf[i - 1] : '';
      const next = buf[i + 1];
      if (next === undefined && !final) return null;
      const prevWord = /[A-Za-z0-9]/.test(prev);
      const nextWord = next !== undefined && /[A-Za-z0-9]/.test(next);
      if (prevWord && nextWord) this.emitChar('_');
      return i + 1;
    }
    if (ch === '<') return i + 1;
    this.emitChar(ch);
    return i + 1;
  }
}

export interface StreamingSpeechLimits {
  /** The first chunk may go at a sentence end once this many words have accumulated. */
  firstSentenceWords: number;
  /** ... or unconditionally once this many words are pending. */
  firstMaxWords: number;
  /** Later chunks go at a sentence end with at least this many words. */
  nextSentenceWords: number;
  /** ... and anything still pending at this many words is split. */
  hardMaxWords: number;
}

export const STREAMING_SPEECH_LIMITS: StreamingSpeechLimits = {
  firstSentenceWords: 10,
  firstMaxWords: 15,
  nextSentenceWords: 6,
  hardMaxWords: 30,
};

/** Index just after the ender of the first sentence with at least `minWords` words before it. */
function sentenceCut(text: string, minWords: number): number {
  const enders = /[.!?\u2026]/g;
  let match: RegExpExecArray | null;
  while ((match = enders.exec(text)) !== null) {
    const at = match.index + 1;
    if (at < text.length && !isSpaceChar(text[at])) continue; // "3.5", "e.g" mid-word
    if (wordsIn(text.slice(0, at)) >= minWords) return at;
  }
  return -1;
}

/** Index just after the n-th word, preferring a comma that closes the run. */
function wordCut(text: string, n: number): number {
  const words: Array<[number, number]> = [];
  const re = /\S+/g;
  let match: RegExpExecArray | null;
  while ((match = re.exec(text)) !== null) {
    words.push([match.index, match.index + match[0].length]);
    if (words.length >= n + 1) break;
  }
  if (words.length === 0) return -1;
  // The last token in a stream may still be arriving: cutting there would split a word in two, so
  // fall back to the word before it (and wait when there is nothing complete yet).
  const growingTail = words[words.length - 1][1] >= text.length;
  let target = Math.min(n, words.length);
  if (growingTail) target -= 1;
  if (target < 1) return -1;
  target = Math.min(target, words.length);
  for (let w = target - 1; w >= Math.max(0, target - 3); w -= 1) {
    const [, end] = words[w];
    if (text[end - 1] === ',') return end;
  }
  return words[target - 1][1];
}

/**
 * The streaming speaker: an incremental stripper plus the chunk boundaries that make a local
 * voice start talking after ~12 words instead of after the whole answer. Pure — it returns the
 * chunks to speak and never touches the bridge.
 */
export class StreamingSpeech {
  private stripper = new SpeakableStripper();
  private pending = '';
  private released = false;
  private all: string[] = [];
  private readonly limits: StreamingSpeechLimits;

  constructor(limits: Partial<StreamingSpeechLimits> = {}) {
    this.limits = { ...STREAMING_SPEECH_LIMITS, ...limits };
  }

  /** Every chunk returned so far, in order. */
  get spoken(): string[] {
    return [...this.all];
  }

  push(delta: string): string[] {
    this.pending += this.stripper.pushRaw(delta);
    return this.take(false);
  }

  finish(): string[] {
    this.pending += this.stripper.end();
    return this.take(true);
  }

  private take(final: boolean): string[] {
    const out: string[] = [];
    for (;;) {
      const text = this.pending;
      const cut = !this.released
        ? this.nextCut(text, this.limits.firstSentenceWords, this.limits.firstMaxWords)
        : this.nextCut(text, this.limits.nextSentenceWords, this.limits.hardMaxWords);
      if (cut <= 0) break;
      const chunk = text.slice(0, cut).trim();
      this.pending = text.slice(cut).replace(/^\s+/, '');
      this.released = true;
      if (chunk) out.push(chunk);
    }
    if (final) {
      const tail = this.pending.trim();
      this.pending = '';
      if (tail) out.push(tail);
    }
    this.all.push(...out);
    return out;
  }

  private nextCut(text: string, sentenceWords: number, maxWords: number): number {
    const sentence = sentenceCut(text, sentenceWords);
    if (sentence > 0) return sentence;
    if (wordsIn(text) >= maxWords) return wordCut(text, maxWords);
    return -1;
  }
}

/**
 * One turn's streaming speech against the live bridge. `feed` takes the answer text as it grows
 * (append-only, so the mask re-analysing the same text costs nothing); `finish` releases the
 * remainder at settle; `cancel` (a mic tap, a stop, a new turn) leaves nothing to speak.
 */
export class StreamingSpeechSession {
  private speech = new StreamingSpeech();
  private fed = '';
  private done = false;
  private dead = false;
  private spokenChunks: string[] = [];

  get spoken(): string[] {
    return [...this.spokenChunks];
  }

  get settled(): boolean {
    return this.done || this.dead;
  }

  feed(answerTextSoFar: string): string[] {
    if (this.done || this.dead) return [];
    if (!answerTextSoFar.startsWith(this.fed)) return []; // rewritten text: never re-speak it
    const delta = answerTextSoFar.slice(this.fed.length);
    if (!delta) return [];
    this.fed = answerTextSoFar;
    return this.release(this.speech.push(delta));
  }

  finish(): string[] {
    if (this.done || this.dead) return [];
    this.done = true;
    return this.release(this.speech.finish());
  }

  cancel(): void {
    this.dead = true;
    this.fed = '';
  }

  private release(chunks: string[]): string[] {
    const out: string[] = [];
    if (this.dead) return out;
    for (const chunk of chunks) {
      if (speakText(chunk)) {
        this.spokenChunks.push(chunk);
        out.push(chunk);
      }
    }
    return out;
  }
}

let activeSpeech: StreamingSpeechSession | null = null;

/** Starts one turn's streaming speech; an earlier turn's session is dropped first. */
export function startStreamingSpeech(): StreamingSpeechSession {
  stopSpeaking();
  const session = new StreamingSpeechSession();
  activeSpeech = session;
  return session;
}

export function activeStreamingSpeech(): StreamingSpeechSession | null {
  return activeSpeech;
}

/** Forgets the active session and drops its pending buffer (no bridge call). */
function cancelActiveStreamingSpeech(): void {
  const session = activeSpeech;
  activeSpeech = null;
  session?.cancel();
}

/**
 * Splits a streaming reply into sentence-sized pieces for the speech queue: one utterance starts
 * sooner, and a stopped turn has less queued behind it.
 */
export class SpeechChunker {
  private buffer = '';

  add(text: string): string[] {
    this.buffer += text;
    return this.take(false);
  }

  flush(): string[] {
    return this.take(true);
  }

  private take(final: boolean): string[] {
    const out: string[] = [];
    const enders = /[.!?\u2026](?=\s|$)/g;
    for (;;) {
      enders.lastIndex = 0;
      let cut = -1;
      let match: RegExpExecArray | null;
      while ((match = enders.exec(this.buffer)) !== null) {
        if (final || match.index + 1 >= MIN_CHUNK) {
          cut = match.index + 1;
          break;
        }
      }
      if (cut <= 0) break;
      out.push(this.buffer.slice(0, cut));
      this.buffer = this.buffer.slice(cut).replace(/^\s+/, '');
    }
    if (this.buffer.length > MAX_CHUNK) {
      const space = this.buffer.lastIndexOf(' ', MAX_CHUNK);
      const cut = space > MIN_CHUNK ? space : MAX_CHUNK;
      out.push(this.buffer.slice(0, cut));
      this.buffer = this.buffer.slice(cut).replace(/^\s+/, '');
    }
    if (final && this.buffer.trim()) {
      out.push(this.buffer);
      this.buffer = '';
    } else if (final) {
      this.buffer = '';
    }
    // A single long sentence is still held to MAX_CHUNK: a spoken reply should start, not wait for
    // 600 characters to queue up.
    const chunks: string[] = [];
    for (const piece of out) {
      let rest = piece;
      while (rest.length > MAX_CHUNK) {
        const space = rest.lastIndexOf(' ', MAX_CHUNK);
        const cut = space > MIN_CHUNK ? space : MAX_CHUNK;
        chunks.push(rest.slice(0, cut));
        rest = rest.slice(cut).replace(/^\s+/, '');
      }
      if (rest.trim()) chunks.push(rest);
    }
    return chunks.map(cleanForSpeech).filter((chunk) => chunk.length > 0);
  }
}
