/**
 * Voice-to-voice mode as pure policy: what chrome the mode owns, when capture reopens by itself,
 * and which bridge events the mode must survive.
 *
 * The mode is not a second voice path — it is the existing hands-free capture with the text
 * composer taken away and the level meter added. App and ChatThread read these helpers directly, so
 * verify/drive.mjs tests the decisions the page actually makes rather than a copy of them.
 */

export interface VoiceModeChrome {
  /** The text composer stays in the DOM (tests and the send path need it) but is never shown. */
  composerVisible: boolean;
  dockVisible: boolean;
  meterVisible: boolean;
}

export function voiceModeChrome(active: boolean): VoiceModeChrome {
  return active
    ? { composerVisible: false, dockVisible: true, meterVisible: true }
    : { composerVisible: true, dockVisible: false, meterVisible: false };
}

export interface ResumeCaptureArgs {
  /** The answer was being read out until this render. */
  wasSpeaking: boolean;
  speaking: boolean;
  listening: boolean;
  available: boolean;
  streaming: boolean;
  error: boolean;
  modeActive: boolean;
  handsFree: boolean;
}

/**
 * After a spoken answer finishes, does capture reopen without a tap? Hands-free is the lever and
 * voice-to-voice mode implies it; a mic error outside the mode waits for the user, while the mode
 * keeps trying because the user asked for a conversation, not a button.
 */
export function shouldResumeCapture(args: ResumeCaptureArgs): boolean {
  if (!args.wasSpeaking || args.speaking || args.listening) return false;
  if (!args.available || args.streaming) return false;
  if (!args.modeActive && !args.handsFree) return false;
  if (args.error && !args.modeActive) return false;
  return true;
}

/**
 * Every event the bridge can emit. The mode outlives all of them: only the explicit mode control
 * (or stopping the session) leaves it, never an `end` or an `error`.
 */
const MODE_PRESERVING: ReadonlySet<string> = new Set([
  'partial',
  'final',
  'level',
  'end',
  'error',
  'speakStart',
  'speakDone',
]);

export function voiceModeSurvives(type: string): boolean {
  return MODE_PRESERVING.has(type);
}
