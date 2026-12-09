import React, { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react';
import {
  ActionBarPrimitive,
  AuiIf,
  ComposerPrimitive,
  MessagePrimitive,
  ThreadPrimitive,
  useAui,
  useAuiState,
  type DataMessagePartProps,
  type TextMessagePartProps,
} from '@assistant-ui/react';
import { AlertTriangle, VolumeX } from 'lucide-react';
import type { EngineState, ToolCardState, ToolDecision, UiMessage } from '../lib/types.ts';
import { formatMessageClock, rowLabel } from '../lib/ascii.ts';
import { micControlState, voiceMenuControlState } from '../lib/composer.ts';
import { liveStatsLineParts, statsLineParts, type StatsLineParts } from '../lib/timeline.ts';
import {
  markVoicePrompt,
  startStreamingSpeech,
  type StreamingSpeechSession,
  type VoiceUiState,
} from '../lib/voice.ts';
import {
  HOLD_MS,
  armHold,
  cancelHold,
  commitHold,
  countdownLabel,
  dropPartial,
  emptyHold,
  heldText,
  noteSpeech,
  shouldCommit,
  type UtteranceHold,
} from '../lib/utterance.ts';
import { voiceModeChrome } from '../lib/voiceMode.ts';
import { LevelMeter } from './LevelMeter.tsx';
import {
  analyzeWorkMask,
  finalAnswerText,
  formatElapsedSeconds,
  stripThinkingForDisplay,
  type WorkMaskAnalysis,
} from '../lib/workingMask.ts';
import { HalftoneFigure, Sparkline, WorkingFigure } from './Ascii.tsx';
import { MarkdownRenderer } from './MarkdownRenderer.tsx';
import { NoticeNote } from './NoticeNote.tsx';
import { ToolCard } from './ToolCard.tsx';

export interface ThreadCallbacksContextValue {
  toolsById: ReadonlyMap<string, ToolCardState>;
  uiMessagesById: ReadonlyMap<string, UiMessage>;
  /** Recent finished turns' tok/s in timeline order, for the stats sparkline. */
  statsSeries: ReadonlyArray<{ id: string; tokPerSec: number }>;
  /** Position of every message in the timeline, printed as the turn label `01`, `02`, … */
  turnIndex: ReadonlyMap<string, number>;
  /** Per-chat, non-persisted disclosure state for the streaming working mask. */
  thinkingOpen: boolean;
  onToggleThinking: () => void;
  onToolDecision: (toolId: string, decision: ToolDecision) => void;
  /** Regenerates the last answer — the Retry on a failed turn and the header's retry path. */
  onRetryLast: () => void;
  /** True for a turn whose answer should be read aloud (hands-free, or a spoken question). */
  speakAnswer: boolean;
}

export const ThreadCallbacksContext = createContext<ThreadCallbacksContextValue>({
  toolsById: new Map(),
  uiMessagesById: new Map(),
  statsSeries: [],
  turnIndex: new Map(),
  thinkingOpen: false,
  onToggleThinking: () => {},
  onToolDecision: () => {},
  onRetryLast: () => {},
  speakAnswer: false,
});

/** The composer client behind ComposerPrimitive, for the voice transcript writes. */
type ComposerApi = {
  setText(text: string): void;
  send(): void;
  getState(): unknown;
};

function composerApi(aui: ReturnType<typeof useAui>): ComposerApi | null {
  try {
    return aui.thread.composer() as unknown as ComposerApi;
  } catch {
    return null;
  }
}

const MarkdownTextPart: React.FC<TextMessagePartProps> = ({ text }) => {
  const display = stripThinkingForDisplay(text);
  if (!display) return null;
  return <MarkdownRenderer text={display} />;
};

const NoticeDataPart: React.FC<DataMessagePartProps> = ({ data }) => {
  const payload = data as { text?: string } | null | undefined;
  const text = typeof payload?.text === 'string' ? payload.text : '';
  return <NoticeNote text={text} />;
};

/**
 * Tool parts never render bare in the thread: pending approvals mount directly below the work
 * row so decisions are never blocked, and running/completed tool cards live collapsed inside the
 * `THINKING >` disclosure both while working and after the answer arrives.
 */
const HiddenToolPart: React.FC = () => null;

const EmptyAssistantPart: React.FC = () => {
  const msgId = useAuiState((s) => s.message.id);
  const { uiMessagesById } = useContext(ThreadCallbacksContext);
  const uiMsg = uiMessagesById.get(msgId);
  if (uiMsg?.isStreaming && (!uiMsg.parts || uiMsg.parts.length === 0)) {
    return (
      <div className="first-token-indicator" role="status" aria-live="polite">
        <span>Waiting for first token…</span>
      </div>
    );
  }
  return null;
};

function ttftLabel(ms: number): string {
  return ms >= 1000 ? `${(ms / 1000).toFixed(2)}s` : `${Math.round(ms)}ms`;
}

/** `tok/s ▁▂▃▅ 9.2 · ttft 1.55s · 10 tok` — every number comes from the turn's own stats. */
const StatsLine: React.FC<{ parts: StatsLineParts; series: number[] }> = ({ parts, series }) => {
  const bits: React.ReactNode[] = [];
  if (parts.tokPerSec !== null) {
    bits.push(
      <span key="tps">
        tok/s {series.length > 2 && <Sparkline values={series} />} {parts.tokPerSec.toFixed(1)}
      </span>,
    );
  }
  if (parts.ttftMs !== null) {
    bits.push(<span key="ttft">ttft {ttftLabel(parts.ttftMs)}</span>);
  }
  if (parts.tokens !== null) {
    bits.push(<span key="tokens">{parts.tokens} tok</span>);
  }
  if (bits.length === 0) return null;
  return (
    <span className="meta-stats">
      {bits.map((bit, index) => (
        <React.Fragment key={index}>
          {index > 0 && (
            <span className="meta-sep" aria-hidden="true">
              {' '}
              ·{' '}
            </span>
          )}
          {bit}
        </React.Fragment>
      ))}
    </span>
  );
};

/** The live line while a turn is arriving: same numbers, same shape. */
function liveStatsText(parts: StatsLineParts): string {
  const bits: string[] = [];
  if (parts.tokPerSec !== null) bits.push(`tok/s ${parts.tokPerSec.toFixed(1)}`);
  if (parts.ttftMs !== null) bits.push(`ttft ${ttftLabel(parts.ttftMs)}`);
  if (parts.tokens !== null) bits.push(`${parts.tokens} tok`);
  return bits.length > 0 ? bits.join(' · ') : 'Waiting for first token…';
}

const UserMessage: React.FC = () => {
  const msgId = useAuiState((s) => s.message.id);
  const { uiMessagesById, turnIndex } = useContext(ThreadCallbacksContext);
  const uiMsg = uiMessagesById.get(msgId);
  const stamp = formatMessageClock(uiMsg?.createdAt);
  const index = turnIndex.get(msgId);

  return (
    <MessagePrimitive.Root className="msg-row msg-row--user">
      <div className="msg-head">
        <span className="msg-label">{index === undefined ? 'you' : `${rowLabel(index)} — you`}</span>
        {stamp && <span className="msg-time">{stamp}</span>}
      </div>
      <div className="msg-bubble msg-bubble--user">
        <MessagePrimitive.Parts />
      </div>
      <div className="msg-footer">
        <span />
        {/* A question can be copied or edited while the answer is still arriving; without the
            bar the footer keeps 44px of empty air. */}
        <ActionBarPrimitive.Root className="msg-actions msg-actions--user">
          <ActionBarPrimitive.Copy className="action-btn" aria-label="Copy message" title="Copy">
            <AuiIf condition={(s) => s.message.isCopied}>
              <span>copied</span>
            </AuiIf>
            <AuiIf condition={(s) => !s.message.isCopied}>
              <span>copy</span>
            </AuiIf>
          </ActionBarPrimitive.Copy>
          <ActionBarPrimitive.Edit
            className="action-btn"
            aria-label="Edit message"
            title="Edit and resend"
          >
            <span>edit</span>
          </ActionBarPrimitive.Edit>
        </ActionBarPrimitive.Root>
      </div>
    </MessagePrimitive.Root>
  );
};

const EditComposer: React.FC = () => {
  return (
    <MessagePrimitive.Root className="msg-row msg-row--user">
      <ComposerPrimitive.Root className="edit-composer">
        <ComposerPrimitive.Input
          className="edit-composer__input"
          aria-label="Edit your message"
          autoFocus
        />
        <div className="edit-composer__actions">
          <ComposerPrimitive.Cancel className="btn btn--ghost btn--xs">
            Cancel
          </ComposerPrimitive.Cancel>
          <ComposerPrimitive.Send className="btn btn--primary btn--xs">
            Save &amp; Send
          </ComposerPrimitive.Send>
        </div>
      </ComposerPrimitive.Root>
    </MessagePrimitive.Root>
  );
};

const WorkDisclosure: React.FC<{
  msgId: string;
  active: boolean;
  startedAtMs: number;
  mask: WorkMaskAnalysis;
  thinkingOpen: boolean;
  onToggleThinking: () => void;
  onToolDecision: (toolId: string, decision: ToolDecision) => void;
}> = ({ msgId, active, startedAtMs, mask, thinkingOpen, onToggleThinking, onToolDecision }) => {
  const [nowMs, setNowMs] = useState<number>(() => Date.now());

  useEffect(() => {
    if (!active) return;
    setNowMs(Date.now());
    const timer = window.setInterval(() => setNowMs(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [active, startedAtMs]);

  const elapsed = formatElapsedSeconds(startedAtMs, nowMs);
  const disclosureId = `work-mask-body-${msgId}`;
  const hiddenToolCount = mask.hiddenParts.filter((p) => p.kind === 'tool').length;
  const stepSummary =
    hiddenToolCount > 0
      ? `${hiddenToolCount} ${hiddenToolCount === 1 ? 'step' : 'steps'}`
      : mask.thinkingText
        ? 'thought'
        : null;
  const activeSubLabel =
    mask.pendingToolParts.length > 0
      ? 'awaiting approval'
      : mask.hasRunningTool
        ? 'running command'
        : stepSummary;

  return (
    <section
      className={`work-mask${active ? ' work-mask--active' : ' work-mask--settled'}`}
      aria-label={active ? 'Agent working' : 'Agent work steps'}
    >
      <div className="work-mask__bar">
        {active ? (
          <div className="work-mask__lead" role="status" aria-live="polite">
            <WorkingFigure />
            <div className="work-mask__status">
              <span className="work-mask__title-line">
                <span className="work-mask__dot" aria-hidden="true" />
                <span className="work-mask__label">working</span>
                <span className="work-mask__elapsed">{elapsed}</span>
              </span>
              {activeSubLabel && <span className="work-mask__sub">{activeSubLabel}</span>}
            </div>
          </div>
        ) : (
          <div className="work-mask__lead">
            <span className="work-mask__summary">{stepSummary ?? 'steps'}</span>
          </div>
        )}
        <button
          type="button"
          className={`work-mask__toggle${thinkingOpen ? ' work-mask__toggle--open' : ''}`}
          aria-expanded={thinkingOpen}
          aria-controls={disclosureId}
          onClick={onToggleThinking}
        >
          <span>thinking</span>
          <span className="work-mask__chev" aria-hidden="true">
            {thinkingOpen ? '▾' : '>'}
          </span>
        </button>
      </div>

      {thinkingOpen && (
        <div id={disclosureId} className="work-mask__body">
          {mask.hiddenParts.map((part) => {
            if (part.kind === 'tool') {
              return <ToolCard key={part.id} card={part.tool} onDecision={onToolDecision} />;
            }
            if (part.kind === 'notice') {
              return <NoticeNote key={part.id} text={part.text} />;
            }
            return null;
          })}
          {mask.thinkingText && <pre className="work-mask__thinking">{mask.thinkingText}</pre>}
          {mask.hiddenParts.length === 0 && !mask.thinkingText && (
            <p className="work-mask__empty">Waiting for the model…</p>
          )}
        </div>
      )}
    </section>
  );
};

const AssistantMessage: React.FC = () => {
  const msgId = useAuiState((s) => s.message.id);
  const isLast = useAuiState((s) => s.message.isLast);
  const {
    uiMessagesById,
    statsSeries,
    turnIndex,
    thinkingOpen,
    onToggleThinking,
    onToolDecision,
    onRetryLast,
    speakAnswer,
  } = useContext(ThreadCallbacksContext);
  const uiMsg = uiMessagesById.get(msgId);

  const isStreaming = Boolean(uiMsg?.isStreaming);
  const truncated = Boolean(uiMsg?.truncated);
  const parts = uiMsg?.parts ?? [];
  const hasAnyParts = parts.length > 0;
  const mask = analyzeWorkMask(uiMsg);
  const showWorkMask = mask.shouldMask;
  const showWorkRow = showWorkMask || mask.hasWork;
  const hasPendingTool = mask.pendingToolParts.length > 0;
  const hasRunningTool = mask.hasRunningTool;
  const liveLabel = isStreaming
    ? hasPendingTool
      ? 'Awaiting tool approval…'
      : hasRunningTool
        ? 'Running shell command…'
        : liveStatsText(liveStatsLineParts(uiMsg?.liveMetrics))
    : null;

  // Speech follows the answer while it streams, so the first sentence is heard after ~12 speakable
  // words instead of after the last token. It starts on the mask's own un-mask signal, feeds the
  // growing answer append-only (re-analysing the same text is a no-op), finishes the remainder once
  // at settle, and a cancelled session (mic tap, stop, new chat) has already dropped its buffer.
  const speechRef = useRef<StreamingSpeechSession | null>(null);
  const answerText = speakAnswer && isStreaming ? finalAnswerText(uiMsg) : '';
  useEffect(() => {
    if (!speakAnswer || !isStreaming || !answerText) return;
    if (!speechRef.current) speechRef.current = startStreamingSpeech();
    speechRef.current.feed(answerText);
  }, [speakAnswer, isStreaming, answerText]);
  useEffect(() => {
    if (!speechRef.current || isStreaming) return;
    speechRef.current.finish();
    speechRef.current = null;
  }, [isStreaming]);
  useEffect(
    () => () => {
      speechRef.current?.finish();
      speechRef.current = null;
    },
    [],
  );

  const stamp = formatMessageClock(uiMsg?.createdAt);
  const index = turnIndex.get(msgId);
  const startedAtMs = uiMsg?.liveMetrics?.startedAtMs ?? uiMsg?.createdAt?.getTime() ?? Date.now();

  const seriesIndex = statsSeries.findIndex((entry) => entry.id === msgId);
  const series =
    seriesIndex >= 0
      ? statsSeries.slice(Math.max(0, seriesIndex - 7), seriesIndex + 1).map((entry) => entry.tokPerSec)
      : [];

  return (
    <MessagePrimitive.Root className="msg-row msg-row--assistant">
      <div className="msg-head">
        <span className="msg-label">
          {index === undefined ? 'agent' : `${rowLabel(index)} — agent`}
        </span>
        {stamp && <span className="msg-time">{stamp}</span>}
      </div>

      <div className={`msg-bubble msg-bubble--assistant${isStreaming && !showWorkMask ? ' msg-bubble--streaming' : ''}`}>
        {showWorkRow && (
          <WorkDisclosure
            msgId={msgId}
            active={showWorkMask}
            startedAtMs={startedAtMs}
            mask={mask}
            thinkingOpen={thinkingOpen}
            onToggleThinking={onToggleThinking}
            onToolDecision={onToolDecision}
          />
        )}
        {mask.pendingToolParts.map((part) => (
          <ToolCard key={part.id} card={part.tool} onDecision={onToolDecision} />
        ))}
        {!showWorkMask && (
          <MessagePrimitive.Parts
            components={{
              Text: MarkdownTextPart,
              Empty: EmptyAssistantPart,
              data: {
                by_name: {
                  notice: NoticeDataPart,
                },
                Fallback: NoticeDataPart,
              },
              tools: {
                Override: HiddenToolPart,
              },
            }}
          />
        )}
        {uiMsg?.errorText && (
          <div className="msg-error" role="alert">
            <AlertTriangle size={14} aria-hidden="true" />
            <span className="msg-error__text">{uiMsg.errorText}</span>
            {isLast && (
              <button
                type="button"
                className="btn btn--outline btn--xs msg-error__retry"
                onClick={onRetryLast}
              >
                <span>Retry</span>
              </button>
            )}
          </div>
        )}
      </div>

      <div className="msg-footer">
        <div className="msg-meta">
          {isStreaming && !showWorkMask && hasAnyParts && liveLabel && (
            <span className="meta-live" role="status" aria-live="polite">
              <span>{liveLabel}</span>
            </span>
          )}
          {truncated && (
            <span className="badge-truncated" title="Generation stopped before completion">
              truncated
            </span>
          )}
          {!isStreaming && uiMsg?.stats && (
            <StatsLine parts={statsLineParts(uiMsg.stats)} series={series} />
          )}
        </div>

        <ActionBarPrimitive.Root className="msg-actions msg-actions--assistant" hideWhenRunning>
          <ActionBarPrimitive.Copy className="action-btn" aria-label="Copy reply" title="Copy">
            <AuiIf condition={(s) => s.message.isCopied}>
              <span>copied</span>
            </AuiIf>
            <AuiIf condition={(s) => !s.message.isCopied}>
              <span>copy</span>
            </AuiIf>
          </ActionBarPrimitive.Copy>
          {isLast && (
            <ActionBarPrimitive.Reload
              className="action-btn"
              aria-label="Regenerate reply"
              title="Regenerate"
            >
              <span>regenerate</span>
            </ActionBarPrimitive.Reload>
          )}
        </ActionBarPrimitive.Root>
      </div>
    </MessagePrimitive.Root>
  );
};

/** True while the thread viewport is scrolled to (near) the bottom. */
function useAtBottom(): boolean {
  const [atBottom, setAtBottom] = useState(true);
  useEffect(() => {
    const el = document.querySelector('.thread-viewport');
    if (!el) return;
    const update = () => {
      const gap = el.scrollHeight - el.scrollTop - el.clientHeight;
      setAtBottom(gap < 48);
    };
    update();
    el.addEventListener('scroll', update, { passive: true });
    const observer =
      typeof MutationObserver === 'undefined' ? null : new MutationObserver(() => update());
    observer?.observe(el, { childList: true, subtree: true, characterData: true });
    return () => {
      el.removeEventListener('scroll', update);
      observer?.disconnect();
    };
  }, []);
  return atBottom;
}

interface VoiceToggleProps {
  prefs: { sendOnFinal: boolean; handsFree: boolean };
  voiceMode: boolean;
  disabled: boolean;
  onToggle: (key: 'sendOnFinal' | 'handsFree') => void;
  onEnterVoiceMode: () => void;
}

/** The voice preferences that need a control rather than a sentence in a dialog. */
const VoicePanel: React.FC<VoiceToggleProps & { panelRef: React.Ref<HTMLDivElement> }> = ({
  prefs,
  voiceMode,
  disabled,
  onToggle,
  onEnterVoiceMode,
  panelRef,
}) => (
  <div className="voice-panel" role="group" aria-label="Voice options" ref={panelRef}>
    <button
      type="button"
      role="switch"
      aria-checked={prefs.sendOnFinal}
      className="voice-option"
      disabled={disabled}
      onClick={() => onToggle('sendOnFinal')}
    >
      <span className="voice-option__text">
        <span className="voice-option__label">Send on final</span>
        <span className="voice-option__sub">Send after the listening pause, not on the first final</span>
      </span>
      <span
        className={`voice-switch${prefs.sendOnFinal ? ' voice-switch--on' : ''}`}
        aria-hidden="true"
      />
    </button>
    <button
      type="button"
      role="switch"
      aria-checked={prefs.handsFree}
      className="voice-option"
      disabled={disabled}
      onClick={() => onToggle('handsFree')}
    >
      <span className="voice-option__text">
        <span className="voice-option__label">Hands-free</span>
        <span className="voice-option__sub">Listen again after each spoken reply</span>
      </span>
      <span
        className={`voice-switch${prefs.handsFree ? ' voice-switch--on' : ''}`}
        aria-hidden="true"
      />
    </button>
    <button
      type="button"
      role="switch"
      aria-checked={voiceMode}
      aria-label="Voice-to-voice mode"
      className="voice-option"
      disabled={disabled}
      onClick={onEnterVoiceMode}
    >
      <span className="voice-option__text">
        <span className="voice-option__label">Voice-to-voice</span>
        <span className="voice-option__sub">No text box, level meter, hands-free turns</span>
      </span>
      <span className={`voice-switch${voiceMode ? ' voice-switch--on' : ''}`} aria-hidden="true" />
    </button>
  </div>
);

interface ChatThreadProps {
  isStreaming: boolean;
  engineOnline: boolean;
  engineModel: string | null;
  engineState: EngineState;
  selectedModel: string;
  bannerError: string | null;
  bootstrapping: boolean;
  hasInstalledModel: boolean | null;
  onDismissError: () => void;
  onRetryError: () => void;
  onStop: () => void;
  voiceAvailable: boolean;
  voice: VoiceUiState;
  voicePrefs: { sendOnFinal: boolean; handsFree: boolean };
  voiceMode: boolean;
  onToggleListening: () => void;
  onResumeListening: () => void;
  onStopSpeaking: () => void;
  onToggleVoicePref: (key: 'sendOnFinal' | 'handsFree') => void;
  onDismissVoiceError: () => void;
  onEnterVoiceMode: () => void;
  onExitVoiceMode: () => void;
}

export const ChatThread: React.FC<ChatThreadProps> = ({
  isStreaming,
  engineOnline,
  engineModel,
  engineState,
  selectedModel,
  bannerError,
  bootstrapping,
  hasInstalledModel,
  onDismissError,
  onRetryError,
  onStop,
  voiceAvailable,
  voice,
  voicePrefs,
  voiceMode,
  onToggleListening,
  onResumeListening,
  onStopSpeaking,
  onToggleVoicePref,
  onDismissVoiceError,
  onEnterVoiceMode,
  onExitVoiceMode,
}) => {
  const aui = useAui();
  const atBottom = useAtBottom();

  // The voice preferences open as a panel inside the composer box: a popover there would cover the
  // very transcript the user is checking.
  const [voiceMenuOpen, setVoiceMenuOpen] = useState(false);
  const voiceMenuRef = useRef<HTMLDivElement | null>(null);
  const voiceBtnRef = useRef<HTMLButtonElement | null>(null);

  useEffect(() => {
    if (!voiceMenuOpen) return;
    const onDown = (event: MouseEvent) => {
      const target = event.target as Node;
      if (voiceMenuRef.current?.contains(target) || voiceBtnRef.current?.contains(target)) return;
      setVoiceMenuOpen(false);
    };
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setVoiceMenuOpen(false);
    };
    document.addEventListener('mousedown', onDown);
    window.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      window.removeEventListener('keydown', onKey);
    };
  }, [voiceMenuOpen]);

  useEffect(() => {
    if (isStreaming) setVoiceMenuOpen(false);
  }, [isStreaming]);

  // Entering voice-to-voice hides the composer the panel lives in: leaving the panel open would
  // pop it back over the thread on exit.
  useEffect(() => {
    if (voiceMode) setVoiceMenuOpen(false);
  }, [voiceMode]);

  // Brief non-colour confirmation when a message is dispatched (cleared on stream end or timer).
  const [justSent, setJustSent] = useState(false);
  const sentTimerRef = useRef<number | null>(null);
  const prevStreamingRef = useRef(isStreaming);

  const flashSent = () => {
    setJustSent(true);
    if (sentTimerRef.current !== null) window.clearTimeout(sentTimerRef.current);
    sentTimerRef.current = window.setTimeout(() => {
      sentTimerRef.current = null;
      setJustSent(false);
    }, 350);
  };

  useEffect(() => {
    const wasStreaming = prevStreamingRef.current;
    prevStreamingRef.current = isStreaming;
    if (!wasStreaming && isStreaming) {
      flashSent();
    } else if (wasStreaming && !isStreaming) {
      if (sentTimerRef.current !== null) {
        window.clearTimeout(sentTimerRef.current);
        sentTimerRef.current = null;
      }
      setJustSent(false);
    }
  }, [isStreaming]);

  useEffect(
    () => () => {
      if (sentTimerRef.current !== null) window.clearTimeout(sentTimerRef.current);
    },
    [],
  );

  // The welcome card is a page, not a conversation: it opens at the top even when it is taller
  // than a short screen. Without this the viewport's bottom anchor shows it already scrolled.
  useEffect(() => {
    const el = document.querySelector('.thread-viewport');
    if (!el) return;
    const reset = () => {
      if (document.querySelector('.welcome-card') && el.scrollTop !== 0) {
        el.scrollTop = 0;
      }
    };
    reset();
    const observer = new MutationObserver(reset);
    observer.observe(el, { childList: true, subtree: true });
    return () => observer.disconnect();
  }, []);

  // ---- the hold-before-sending machine -------------------------------------------------------
  // A recogniser `final` arms a 2.2 s window instead of sending. The transcript merges across
  // sessions (the tail the recogniser re-emits is stripped, never repeated), any new partial
  // restarts the window, and only its expiry — or an explicit Send now / stop — commits. The
  // machine itself is pure (lib/utterance.ts); this component owns the clock and the one send.
  const [hold, setHold] = useState<UtteranceHold>(emptyHold);
  const holdRef = useRef<UtteranceHold>(hold);
  const setHoldState = useCallback(
    (next: UtteranceHold) => {
      holdRef.current = next;
      setHold(next);
    },
    [setHold],
  );
  const [tickAt, setTickAt] = useState<number>(() => Date.now());
  const sendOnFinal = voicePrefs.sendOnFinal;
  const voiceBaseRef = useRef('');
  const lastWrittenRef = useRef<string | null>(null);
  const listeningRef = useRef(false);
  const finalSeqRef = useRef(0);
  // Set between setText() and send(): a partial arriving in that window must not rewrite the
  // composer with a different sentence than the one being sent.
  const sendingRef = useRef(false);

  /** Mirrors the machine into the composer: the text the user typed plus the merged transcript. */
  const writeComposer = useCallback(
    (state: UtteranceHold) => {
      if (sendingRef.current) return;
      const api = composerApi(aui);
      if (!api) return;
      const next = `${voiceBaseRef.current}${heldText(state)}`;
      if (next === lastWrittenRef.current) return;
      lastWrittenRef.current = next;
      api.setText(next);
    },
    [aui],
  );

  /** Commits the held transcript as one message, exactly once. */
  const commitHoldNow = useCallback(() => {
    const { state, text } = commitHold(holdRef.current);
    if (!text) return;
    setHoldState(state);
    const base = voiceBaseRef.current;
    voiceBaseRef.current = '';
    const full = `${base}${text}`.trimStart();
    lastWrittenRef.current = full;
    sendingRef.current = true;
    const api = composerApi(aui);
    api?.setText(full);
    markVoicePrompt();
    window.setTimeout(() => {
      composerApi(aui)?.send();
    }, 0);
  }, [aui, setHoldState]);

  /** "Keep listening": that was wrong — drop the transcript, restore the typed base, stay hot. */
  const handleKeepListening = useCallback(() => {
    setHoldState(cancelHold(holdRef.current));
    const base = voiceBaseRef.current;
    lastWrittenRef.current = base;
    composerApi(aui)?.setText(base);
    onResumeListening();
  }, [aui, onResumeListening, setHoldState]);

  /** An explicit stop: commit what is held (no hold window); stop when nothing was said. */
  const handleStopAndSend = useCallback(() => {
    if (heldText(holdRef.current).trim()) {
      commitHoldNow();
      return;
    }
    if (voice.listening) onToggleListening();
  }, [commitHoldNow, onToggleListening, voice.listening]);

  // A new recognition starts a new utterance; whatever the user had typed stays as the base.
  useEffect(() => {
    if (voice.listening && !listeningRef.current) {
      const api = composerApi(aui);
      const state = api?.getState() as { text?: string } | undefined;
      const existing = typeof state?.text === 'string' ? state.text.trim() : '';
      voiceBaseRef.current = existing ? `${existing} ` : '';
      lastWrittenRef.current = null;
      sendingRef.current = false;
      setHoldState(emptyHold());
    }
    listeningRef.current = voice.listening;
  }, [aui, setHoldState, voice.listening]);

  // A partial extends the utterance and restarts the window while a hold is armed. That reset is
  // the thinking pause: as long as speech keeps arriving, nothing is submitted.
  useEffect(() => {
    if (!voice.listening || sendingRef.current) return;
    if (voice.partial === holdRef.current.partial) return;
    const next = noteSpeech(holdRef.current, voice.partial, Date.now());
    setHoldState(next);
    writeComposer(next);
  }, [setHoldState, voice.listening, voice.partial, writeComposer]);

  // A final arms the hold and never sends by itself; `sendOnFinal: false` keeps accumulating the
  // transcript with no timer, so only Send now or the stop control commits.
  useEffect(() => {
    const final = voice.final;
    if (!final || final.seq === finalSeqRef.current) return;
    finalSeqRef.current = final.seq;
    const next = armHold(holdRef.current, final.text, Date.now(), HOLD_MS, sendOnFinal);
    setHoldState(next);
    writeComposer(next);
  }, [sendOnFinal, setHoldState, voice.final, writeComposer]);

  // Capture stopping for real is not a final: an unfinalised partial is a thought that never
  // finished. The finals already merged keep their hold and commit when the window closes.
  useEffect(() => {
    if (voice.listening || sendingRef.current) return;
    const next = dropPartial(holdRef.current);
    if (next === holdRef.current) return;
    setHoldState(next);
    writeComposer(next);
  }, [setHoldState, voice.listening, writeComposer]);

  // One clock for the countdown and the expiry: while a hold is armed, tick the label and commit
  // the moment the window closes.
  useEffect(() => {
    if (!hold.deadline) return;
    const tick = () => {
      setTickAt(Date.now());
      if (shouldCommit(holdRef.current, Date.now())) commitHoldNow();
    };
    tick();
    const timer = window.setInterval(tick, 120);
    return () => window.clearInterval(timer);
  }, [commitHoldNow, hold.deadline]);

  // A message dispatched by any other route (the Send button, a suggestion) owns the composer
  // now: a pending utterance must not commit a second time behind it.
  useEffect(() => {
    if (!isStreaming) return;
    sendingRef.current = false;
    if (holdRef.current.text || holdRef.current.partial || holdRef.current.deadline) {
      setHoldState(emptyHold());
      voiceBaseRef.current = '';
    }
  }, [isStreaming, setHoldState]);

  // The answer being read aloud outranks the mic in the strip: with continuous capture the page
  // is still listening while the reply plays, and "Listening…" would hide what is happening.
  const voiceStrip = voice.error
    ? {
        kind: 'error' as const,
        icon: <AlertTriangle size={13} aria-hidden="true" />,
        text: voice.error,
      }
    : voice.speaking
      ? {
          kind: 'speaking' as const,
          icon: <VolumeX size={13} aria-hidden="true" />,
          text: voicePrefs.handsFree
            ? 'Reading the answer aloud · the mic reopens after it'
            : 'Reading the answer aloud',
        }
      : voice.listening
        ? { kind: 'listening' as const, icon: null, text: 'Listening…' }
        : null;

  const chrome = voiceModeChrome(voiceMode);
  const holdLabel = countdownLabel(hold, tickAt);
  const holding = holdLabel !== null;
  const dockState = voice.error
    ? voice.error
    : holdLabel
      ? holdLabel
      : voice.speaking
        ? 'Reading the answer aloud'
        : voice.listening
          ? 'Listening…'
          : 'Voice-to-voice · tap speak';

  const modelLabel = engineModel || selectedModel || 'no model';
  const stateLabel = engineState;
  const micState = micControlState(voice.listening, isStreaming);
  const voiceMenuState = voiceMenuControlState(voiceMenuOpen);

  return (
    <ThreadPrimitive.Root className="thread-root">
      {bannerError && (
        <div className="error-banner" role="alert">
          <div className="error-banner__content">
            <AlertTriangle size={15} aria-hidden="true" />
            <span>{bannerError}</span>
          </div>
          <div className="error-banner__actions">
            <button type="button" className="btn btn--outline btn--xs" onClick={onRetryError}>
              Retry
            </button>
            <button type="button" className="btn btn--ghost btn--xs" onClick={onDismissError}>
              Dismiss
            </button>
          </div>
        </div>
      )}

      <ThreadPrimitive.Viewport className="thread-viewport">
        <div className="thread-column">
          <ThreadPrimitive.Empty>
            <div className="welcome-card">
              <h1 className="display">Ask the machine.</h1>
              <p className="manifesto">
                Nothing leaves this phone. The model runs here, the conversation is stored here,
                and the radio stays quiet.
              </p>

              <figure className="figure">
                <HalftoneFigure />
                <figcaption className="figure__cap">
                  fig. a / local model / {modelLabel} · {stateLabel}
                </figcaption>
              </figure>

              {hasInstalledModel === false && (
                <p className="welcome-card__blocked">
                  No model is installed yet. Open the Omdroid Agent control panel, install a model
                  there, and this screen reconnects on its own. Nothing here leaves the phone.
                </p>
              )}
              {hasInstalledModel !== false && bootstrapping && (
                <p className="welcome-card__warming" role="status" aria-live="polite">
                  <span>
                    Starting the local engine — the first reply can take half a minute on a cold
                    start.
                  </span>
                </p>
              )}
              {hasInstalledModel !== false && !engineOnline && !bootstrapping && (
                <p className="welcome-card__offline">
                  Local inference engine is not reachable yet — you can browse or edit saved chats
                  while it starts.
                </p>
              )}

              {hasInstalledModel !== false && (
                <nav className="welcome-suggestions" aria-label="Starter prompts">
                  <ThreadPrimitive.Suggestion
                    className="suggestion-chip"
                    prompt="Give me a concise checklist for debugging Linux shell scripts."
                    send
                  >
                    Shell debugging checklist
                  </ThreadPrimitive.Suggestion>
                  <ThreadPrimitive.Suggestion
                    className="suggestion-chip"
                    prompt="Write a small Python function to parse ISO timestamps and format relative times."
                    send
                  >
                    Python timestamp helper
                  </ThreadPrimitive.Suggestion>
                  <ThreadPrimitive.Suggestion
                    className="suggestion-chip"
                    prompt="Check free disk space and Linux kernel version on this machine."
                    send
                  >
                    Check disk space &amp; kernel
                  </ThreadPrimitive.Suggestion>
                </nav>
              )}

              <div className="welcome__state">
                <span>{modelLabel} · {stateLabel}</span>
                <span>loopback only</span>
              </div>
            </div>
          </ThreadPrimitive.Empty>

          <ThreadPrimitive.Messages
            components={{
              UserMessage,
              EditComposer,
              AssistantMessage,
            }}
          />
        </div>
      </ThreadPrimitive.Viewport>

      <div className="scroll-bottom-wrap">
        <ThreadPrimitive.ScrollToBottom className="scroll-bottom-btn" aria-label="Scroll to bottom">
          <span aria-hidden="true">↓</span>
          {isStreaming && !atBottom && <span className="scroll-bottom-dot" aria-hidden="true" />}
        </ThreadPrimitive.ScrollToBottom>
        {isStreaming && !atBottom && <span className="scroll-bottom-hint">new</span>}
      </div>

      <div className="composer-dock">
        {chrome.dockVisible && (
          <div className="voice-dock" role="region" aria-label="Voice-to-voice mode">
            <div className="voice-dock__head">
              <span className="voice-dock__state" role="status" aria-live="polite">
                {dockState}
              </span>
              <button
                type="button"
                className="voice-dock__exit"
                aria-label="Exit voice mode"
                onClick={onExitVoiceMode}
              >
                exit
              </button>
            </div>
            <LevelMeter active={voiceMode} />
            {heldText(hold) && (
              <div className="voice-dock__transcript" aria-live="polite">
                {heldText(hold)}
              </div>
            )}
            <div className="voice-dock__actions">
              {holding ? (
                <>
                  <button
                    type="button"
                    className="voice-dock__btn voice-dock__btn--primary"
                    onClick={commitHoldNow}
                  >
                    Send now
                  </button>
                  <button type="button" className="voice-dock__btn" onClick={handleKeepListening}>
                    Keep listening
                  </button>
                </>
              ) : (
                <button
                  type="button"
                  className="voice-dock__btn voice-dock__btn--primary"
                  onClick={voice.listening ? handleStopAndSend : onResumeListening}
                >
                  {voice.listening ? 'Stop and send' : 'Speak'}
                </button>
              )}
            </div>
          </div>
        )}
        <ComposerPrimitive.Root
          className={`composer-box${chrome.composerVisible ? '' : ' composer-box--voice-hidden'}`}
          data-sent={justSent ? 'true' : undefined}
        >
          {voiceStrip && (
            <div
              className={`voice-strip${voiceStrip.kind === 'error' ? ' voice-strip--error' : ''}${
                voiceStrip.kind === 'speaking' ? ' voice-strip--speaking' : ''
              }`}
              role="status"
              aria-live="polite"
            >
              {voiceStrip.icon}
              <span className="voice-strip__text">{voiceStrip.text}</span>
              {voiceStrip.kind === 'error' && (
                <button type="button" className="link-btn" onClick={onDismissVoiceError}>
                  dismiss
                </button>
              )}
            </div>
          )}
          {voiceMenuOpen && voiceAvailable && (
            <VoicePanel
              prefs={voicePrefs}
              voiceMode={voiceMode}
              disabled={isStreaming}
              onToggle={onToggleVoicePref}
              onEnterVoiceMode={onEnterVoiceMode}
              panelRef={voiceMenuRef}
            />
          )}

          {holding && chrome.composerVisible && (
            <div className="voice-strip voice-strip--hold" role="status" aria-live="polite">
              <span className="voice-strip__text">{holdLabel}</span>
              <button type="button" className="link-btn" onClick={commitHoldNow}>
                Send now
              </button>
              <button type="button" className="link-btn" onClick={handleKeepListening}>
                Keep listening
              </button>
            </div>
          )}

          <div className="composer-line">
            <ComposerPrimitive.Input
              className="composer-input"
              placeholder={voice.listening ? 'Speak now…' : 'Message'}
              minRows={1}
              rows={1}
              maxRows={6}
              submitMode="enter"
              unstable_insertNewlineOnTouchEnter
              aria-label="Message input"
            />
          </div>

          <div className="composer-bar">
            {voiceAvailable && (
              <>
                {voice.speaking && (
                  <button
                    type="button"
                    className="icon-btn voice-btn voice-btn--speaking"
                    onClick={onStopSpeaking}
                    aria-label="Stop speaking"
                    title="Stop speaking"
                  >
                    <VolumeX size={16} aria-hidden="true" />
                  </button>
                )}
                <button
                  type="button"
                  className={`icon-btn voice-btn${
                    micState.state === 'listening'
                      ? ' voice-btn--live'
                      : micState.state === 'streaming'
                        ? ' voice-btn--streaming'
                        : ''
                  }`}
                  data-mic-state={micState.state}
                  onClick={voice.listening ? handleStopAndSend : onToggleListening}
                  disabled={isStreaming}
                  aria-pressed={voice.listening}
                  aria-label={voice.listening ? 'Stop voice input' : 'Start voice input'}
                  title={
                    isStreaming
                      ? 'Voice input paused while replying'
                      : voice.listening
                        ? 'Stop listening'
                        : voicePrefs.handsFree
                          ? 'Speak to Omdroid Agent · hands-free on'
                          : 'Speak to Omdroid Agent'
                  }
                >
                  <span className="voice-btn__label" aria-hidden="true">
                    {micState.label}
                  </span>
                  {micState.glyph && (
                    <span className="voice-btn__glyph" aria-hidden="true">
                      {micState.glyph}
                    </span>
                  )}
                </button>
                <button
                  type="button"
                  ref={voiceBtnRef}
                  className={`icon-btn voice-menu-btn${voiceMenuState.expanded ? ' voice-menu-btn--open' : ''}`}
                  aria-expanded={voiceMenuState.expanded}
                  aria-label="Voice options"
                  title="Voice options"
                  onClick={() => setVoiceMenuOpen((prev) => !prev)}
                >
                  <span className="voice-menu-btn__label" aria-hidden="true">
                    {voiceMenuState.label}
                  </span>
                  <span className="voice-menu-btn__glyph" aria-hidden="true">
                    {voiceMenuState.glyph}
                  </span>
                </button>
              </>
            )}

            <AuiIf condition={(s) => !s.thread.isRunning}>
              <ComposerPrimitive.Send
                className="send-btn"
                aria-label="Send message"
                data-sent={justSent ? 'true' : undefined}
                onClick={() => flashSent()}
              >
                <span>{justSent ? 'sent' : 'send'}</span>
                <span className="send-btn__key" aria-hidden="true">
                  {justSent ? '·' : '→'}
                </span>
              </ComposerPrimitive.Send>
            </AuiIf>
            <AuiIf condition={(s) => s.thread.isRunning}>
              <button
                type="button"
                className="stop-btn"
                aria-label="Stop generation"
                data-sent={justSent ? 'true' : undefined}
                onClick={onStop}
              >
                <span>stop</span>
                <span className="stop-btn__glyph" aria-hidden="true">
                  ■
                </span>
              </button>
            </AuiIf>
          </div>

          <div className="composer__foot">
            <span>loopback only</span>
            <span>enter sends</span>
          </div>
        </ComposerPrimitive.Root>
      </div>
    </ThreadPrimitive.Root>
  );
};
