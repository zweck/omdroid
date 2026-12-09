#!/usr/bin/env node
// Drives the real proxy (qwen-demo-server.py) against verify/stub-engine.py and checks the
// SSE frames and tool-card states the chat UI renders, through the UI's own modules:
// src/lib/api.ts (fetch + SSE reader), sse.ts (frame normaliser), timeline.ts (live turn
// reducer, persisted-chat mapper), toolState.ts (card state machine) and export.ts.
//
//   node verify/drive.mjs [--proxy <qwen-demo-server.py>] [--tool-style json|sh] [--keep]
//
// No browser, device or network: every server binds 127.0.0.1 on a free port, the proxy runs
// from a throwaway copy with HOME pointed at a throwaway directory, so no real chat is touched.
// Prints a PASS/FAIL table; exits 1 when any check fails.

import { spawn } from 'node:child_process';
import { cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  ApiError,
  createChat,
  deleteChat,
  fetchModels,
  fetchStatus,
  getChat,
  listChats,
  patchChat,
  stopAgentRun,
  streamChatTurn,
  submitAgentDecision,
} from '../src/lib/api.ts';
import {
  buildTimelineFromServerMessages,
  createLiveTurnState,
  formatLiveMetricsBadge,
  reduceLiveTurn,
  statsLineParts,
} from '../src/lib/timeline.ts';
import {
  ASCII_RAMP,
  BLOCK_RAMP,
  HALFTONE_FPS,
  HALFTONE_LIGHT,
  HALFTONE_RAMP,
  HALFTONE_STEP,
  WORKING_COLS,
  WORKING_FPS,
  WORKING_PERIOD_FRAMES,
  WORKING_ROWS,
  halftoneFigure,
  rowLabel,
  sparklineGlyphs,
  workingFigure,
} from '../src/lib/ascii.ts';
import {
  analyzeWorkMask,
  formatElapsedSeconds,
  splitStreamingText,
  stripThinkingForDisplay,
} from '../src/lib/workingMask.ts';
import { sphereMotionAllowed } from '../src/lib/motion.ts';
import { DEFAULT_THEME_CHOICE, resolveTheme } from '../src/lib/theme.ts';
import { isEmbedded } from '../src/lib/embed.ts';
import {
  MIN_CONTROL_PX,
  MIN_FIELD_PADDING_PX,
  MIN_TEXT_CONTRAST,
  MIN_UI_CONTRAST,
  contrastRatio,
  micControlState,
  primaryActionState,
  voiceMenuControlState,
} from '../src/lib/composer.ts';
import {
  applyToolDecisionAccepted,
  applyToolDecisionFailed,
  formatToolStatusLabel,
  markToolDecisionPending,
} from '../src/lib/toolState.ts';
import { buildJsonExport, buildMarkdownExport } from '../src/lib/export.ts';
import { DEFAULT_CHAT_SETTINGS } from '../src/lib/types.ts';
import { filterChats } from '../src/lib/search.ts';
import {
  SpeechChunker,
  StreamingSpeech,
  activeStreamingSpeech,
  extractSpeakableText,
  finalAnswerRawFromParts,
  isVoiceAvailable,
  normalizeVoiceEvent,
  setVoiceWorking,
  speakFinalAnswer,
  speakText,
  speakableAnswerFromParts,
  startListening,
  startStreamingSpeech,
  stopListening,
  stopSpeaking,
  subscribeVoice,
  voiceErrorMessage,
} from '../src/lib/voice.ts';
import {
  HOLD_MS,
  armHold,
  cancelHold,
  commitHold,
  countdownLabel,
  dropPartial,
  emptyHold,
  heldText,
  mergeTranscript,
  noteSpeech,
  shouldCommit,
} from '../src/lib/utterance.ts';
import {
  LEVEL_MAX_DB,
  LEVEL_MIN_DB,
  METER_COLUMNS,
  clampLevel,
  isFlatFrame,
  levelIndex,
  meterFrame,
} from '../src/lib/meter.ts';
import { shouldResumeCapture, voiceModeChrome, voiceModeSurvives } from '../src/lib/voiceMode.ts';
import {
  DRAWER_COMMIT_DISTANCE_PX,
  DRAWER_EDGE_ZONE_PX,
  DRAWER_HORIZONTAL_RATIO,
  DRAWER_TRAVEL_THRESHOLD_PX,
  beginDrawerGesture,
  drawerDragOffsetPx,
  drawerDragProgress,
  finishDrawerGesture,
  isHorizontalRatioMet,
  updateDrawerGesture,
} from '../src/lib/drawerGesture.ts';

const here = dirname(fileURLToPath(import.meta.url));
const webDir = resolve(here, '..');
const aiDir = resolve(webDir, '..');
const argv = process.argv.slice(2);
const opt = (name, fallback) => {
  const i = argv.indexOf(name);
  return i >= 0 && i + 1 < argv.length ? argv[i + 1] : fallback;
};
const proxySrc = resolve(opt('--proxy', join(aiDir, 'qwen-demo-server.py')));
// A proxy that documents the v2 tool schema gets ```json tool calls; an older one gets ```sh.
const toolStyle = opt('--tool-style', readFileSync(proxySrc, 'utf8').includes('"tool": "shell"') ? 'json' : 'sh');
const keep = argv.includes('--keep');
const GREETING = 'Hello! How can I help today?';

// ---------------------------------------------------------------- results
const results = [];
async function check(id, name, fn) {
  process.stderr.write(`${id} `);
  try {
    const out = await fn();
    if (out && typeof out === 'object' && 'skip' in out) {
      results.push({ id, name, status: 'SKIP', detail: out.skip });
    } else {
      results.push({ id, name, status: 'PASS', detail: typeof out === 'string' ? out : '' });
    }
  } catch (err) {
    results.push({ id, name, status: 'FAIL', detail: err instanceof Error ? err.message : String(err) });
  }
}
function assert(cond, msg) {
  if (!cond) throw new Error(msg);
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ---------------------------------------------------------------- processes
const children = [];
function freePort() {
  return new Promise((res, rej) => {
    const srv = createServer();
    srv.once('error', rej);
    srv.listen(0, '127.0.0.1', () => {
      const { port } = srv.address();
      srv.close(() => res(port));
    });
  });
}
function launch(cmd, args, env, readyRe) {
  return new Promise((res, rej) => {
    const child = spawn(cmd, args, { env: { ...process.env, ...env }, stdio: ['ignore', 'pipe', 'pipe'] });
    children.push(child);
    let log = '';
    const onData = (buf) => {
      log += buf.toString();
      const m = readyRe ? log.match(readyRe) : null;
      if (m) res({ child, match: m, log: () => log });
    };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => rej(new Error(`${cmd} ${args[0]} exited ${code}: ${log.slice(-300)}`)));
    if (!readyRe) res({ child, match: null, log: () => log });
  });
}
async function waitHttp(url, timeoutMs = 15000) {
  const t0 = Date.now();
  for (;;) {
    try {
      const r = await realFetch(url);
      await r.arrayBuffer();
      return r.status;
    } catch {
      if (Date.now() - t0 > timeoutMs) throw new Error(`no answer from ${url}`);
      await sleep(100);
    }
  }
}
function cleanup() {
  for (const c of children) {
    try {
      c.kill('SIGTERM');
    } catch {
      // already gone
    }
  }
}
process.on('exit', cleanup);

// ---------------------------------------------------------------- sandbox
const sandbox = mkdtempSync(join(tmpdir(), 'omdroid-chat-ui-'));
const home = join(sandbox, 'home');
mkdirSync(join(home, 'models', 'Qwen3.5-9B-MLX-4bit'), { recursive: true });
const sandAi = join(sandbox, 'ai');
mkdirSync(join(sandAi, 'web'), { recursive: true });
cpSync(proxySrc, join(sandAi, 'qwen-demo-server.py'));
cpSync(join(aiDir, 'models.json'), join(sandAi, 'models.json'));
// Only what ships: index.html and assets/ (README.md is not served content).
cpSync(join(webDir, 'index.html'), join(sandAi, 'web', 'index.html'));
cpSync(join(webDir, 'assets'), join(sandAi, 'web', 'assets'), { recursive: true });

const realFetch = globalThis.fetch;
let API = '';
let rawLog = [];
// The UI calls relative /api/... URLs; point them at the proxy and tee the SSE body so the
// raw frame names can be reported next to what the normaliser made of them.
globalThis.fetch = async (input, init) => {
  const rel = typeof input === 'string' && input.startsWith('/');
  const resp = await realFetch(rel ? API + input : input, init);
  if (rel && input === '/api/chat/stream' && resp.body) {
    const dec = new TextDecoder();
    const sink = rawLog;
    const tee = new TransformStream({
      transform(chunk, ctl) {
        sink.push(dec.decode(chunk, { stream: true }));
        ctl.enqueue(chunk);
      },
    });
    return new Response(resp.body.pipeThrough(tee), { status: resp.status, headers: resp.headers });
  }
  return resp;
};

function rawTypes(log) {
  const seen = [];
  for (const line of log.join('').split('\n')) {
    if (!line.startsWith('data:')) continue;
    const payload = line.slice(5).trim();
    let name = payload === '[DONE]' ? '[DONE]' : '?';
    if (name === '?') {
      try {
        const obj = JSON.parse(payload);
        name = typeof obj.type === 'string' ? obj.type : Array.isArray(obj.choices) ? 'openai-chunk' : '?';
      } catch {
        name = 'unparsed';
      }
    }
    if (seen[seen.length - 1] !== name) seen.push(name);
  }
  return seen;
}

// ---------------------------------------------------------------- UI mirrors
// Same steps App.tsx takes: reduce every event onto the live turn, and on a button press
// mark the card deciding, POST the decision, then apply the accepted or failed result.
const textOf = (live) =>
  (live.message.parts ?? []).filter((p) => p.kind === 'text').map((p) => p.text).join('');
const toolOf = (live, id) =>
  (live.message.parts ?? []).find((p) => p.kind === 'tool' && (id === undefined || p.id === id))?.tool;
const setTool = (live, id, fn) => ({
  ...live,
  message: {
    ...live.message,
    parts: (live.message.parts ?? []).map((p) => (p.kind === 'tool' && p.id === id ? { ...p, tool: fn(p.tool) } : p)),
  },
});
const stateOf = (live, id) => {
  const t = toolOf(live, id);
  return t ? `${t.status}${t.deciding ? '+deciding' : ''}${t.decisionExpired ? '+expired' : ''}` : 'none';
};

async function decide(ctx, id, decision) {
  ctx.live = setTool(ctx.live, id, markToolDecisionPending);
  ctx.trace.push(`click-${decision}:${stateOf(ctx.live, id)}`);
  try {
    await submitAgentDecision(id, decision);
    ctx.live = setTool(ctx.live, id, (c) => applyToolDecisionAccepted(c, decision));
    ctx.trace.push(`accepted:${stateOf(ctx.live, id)}`);
  } catch (err) {
    const status = err instanceof ApiError ? err.status : undefined;
    ctx.live = setTool(ctx.live, id, (c) => applyToolDecisionFailed(c, String(err), status));
    ctx.trace.push(`rejected-${status}:${stateOf(ctx.live, id)}`);
  }
}

// Runs one turn through the UI's streamChatTurn. `onRequest(ev, ctx)` stands in for the user.
async function turn(payload, { onRequest, abortAfterTokens } = {}) {
  rawLog = [];
  const controller = new AbortController();
  const ctx = {
    chatId: payload.chat_id,
    runId: undefined,
    live: createLiveTurnState('live', Date.now()),
    events: [],
    trace: [],
    pending: [],
    tokens: 0,
    aborted: false,
    firstBadge: '',
  };
  ctx.firstBadge = formatLiveMetricsBadge(ctx.live.message.liveMetrics);
  // A turn that waits on a decision nobody sends would hang until the proxy's own timeout.
  const timer = setTimeout(() => {
    ctx.timedOut = true;
    controller.abort();
  }, 30000);
  try {
    await streamChatTurn(payload, controller.signal, {
      onHeaders: ({ chatId, runId }) => {
        if (chatId) ctx.chatId = chatId;
        if (runId) ctx.runId = runId;
      },
      onEvent: (ev) => {
        ctx.events.push(ev);
        ctx.live = reduceLiveTurn(ctx.live, ev, Date.now());
        if (ev.kind === 'chat' && ev.runId) ctx.runId = ev.runId;
        if (ev.kind === 'token') ctx.tokens += 1;
        if (ev.kind === 'tool_request') {
          ctx.trace.push(`request:${stateOf(ctx.live, ev.id)}`);
          if (onRequest) ctx.pending.push(onRequest(ev, ctx));
        } else if (ev.kind === 'tool_status') {
          ctx.trace.push(`status:${stateOf(ctx.live, ev.id)}`);
        } else if (ev.kind === 'tool_result') {
          ctx.trace.push(`result:${stateOf(ctx.live, ev.id)}`);
        }
        if (abortAfterTokens && ctx.tokens >= abortAfterTokens && !ctx.aborted) {
          ctx.aborted = true;
          controller.abort();
          // App.stopOngoingStream: abort the fetch, then ask the proxy to stop the run.
          ctx.pending.push(stopAgentRun({ run_id: ctx.runId, chat_id: ctx.chatId }));
        }
      },
    });
  } catch (err) {
    if (!((ctx.aborted || ctx.timedOut) && err && err.name === 'AbortError')) throw err;
  } finally {
    clearTimeout(timer);
  }
  if (ctx.timedOut) throw new Error(`turn "${payload.prompt}" still streaming after 30 s: ${kinds(ctx).join(',')}`);
  await Promise.all(ctx.pending);
  ctx.raw = rawTypes(rawLog);
  return ctx;
}

async function waitForChat(chatId, pred, timeoutMs = 5000) {
  const t0 = Date.now();
  for (;;) {
    const chat = await getChat(chatId);
    if (pred(chat) || Date.now() - t0 > timeoutMs) return chat;
    await sleep(100);
  }
}
const lastMsg = (chat) => chat.messages[chat.messages.length - 1] ?? {};
const kinds = (ctx) => ctx.events.map((e) => e.kind);
const finalStatus = (ctx, card) => {
  const done = ctx.events.find((e) => e.kind === 'done');
  return `${card ? formatToolStatusLabel(card) : '-'} / done=${done ? done.reason : 'none'}`;
};
function assertMonotonic(trace) {
  const finals = ['ok', 'error', 'denied', 'stopped'];
  let final = null;
  for (const step of trace) {
    const st = step.split(':')[1].split('+')[0];
    if (final && st !== final) throw new Error(`card left final state ${final} for ${st}: ${trace.join(' > ')}`);
    if (finals.includes(st)) final = st;
  }
}

// ---------------------------------------------------------------- run
async function main() {
  const stub = await launch('python3', [join(here, 'stub-engine.py'), '0'], { STUB_TOOL_STYLE: toolStyle }, /listening on (\d+)/);
  const enginePort = Number(stub.match[1]);
  const proxyPort = await freePort();
  await launch(
    'python3',
    [join(sandAi, 'qwen-demo-server.py'), '--port', String(proxyPort), '--engine', `http://127.0.0.1:${enginePort}`],
    { HOME: home, TENSORFOLD_MODELS_JSON: join(sandAi, 'models.json'), PYTHONDONTWRITEBYTECODE: '1' },
    null,
  );
  API = `http://127.0.0.1:${proxyPort}`;
  await waitHttp(`${API}/api/status`);
  const staticPort = await freePort();
  await launch('python3', ['-m', 'http.server', String(staticPort), '--bind', '127.0.0.1', '--directory', join(sandAi, 'web')], {}, null);
  const STATIC = `http://127.0.0.1:${staticPort}`;
  await waitHttp(`${STATIC}/`);

  const indexHtml = readFileSync(join(webDir, 'index.html'), 'utf8');
  const refs = [...indexHtml.matchAll(/\s(?:src|href)="([^"]+)"/g)].map((m) => m[1]);

  // ---- static bundle
  await check('S1', 'index.html references only /assets/... files that exist', async () => {
    assert(refs.length >= 2, `expected a script and a stylesheet, found ${refs.length}`);
    for (const ref of refs) {
      assert(/^\/assets\/[A-Za-z0-9._-]+$/.test(ref), `non-/assets/ reference: ${ref}`);
      assert(existsSync(join(webDir, ref)), `missing file for ${ref}`);
    }
    assert(!/https?:\/\//.test(indexHtml), 'index.html names an http(s) URL');
    return refs.join(', ');
  });
  await check('S2', 'python3 -m http.server serves / and every asset', async () => {
    const root = await realFetch(`${STATIC}/`);
    assert(root.status === 200 && (await root.text()) === indexHtml, `/ -> ${root.status}`);
    const types = [];
    for (const ref of refs) {
      const r = await realFetch(STATIC + ref);
      await r.arrayBuffer();
      const ct = r.headers.get('content-type') ?? '';
      assert(r.status === 200, `${ref} -> ${r.status}`);
      assert(ref.endsWith('.js') ? /javascript/.test(ct) : ref.endsWith('.css') ? /css/.test(ct) : true, `${ref} type ${ct}`);
      types.push(ct.split(';')[0]);
    }
    return types.join(', ');
  });
  await check('S3', 'proxy serves web/ at / with long-cached /assets/*, refuses traversal', async () => {
    const root = await realFetch(`${API}/`);
    const body = await root.text();
    if (body !== indexHtml) return { skip: 'this proxy serves its built-in PAGE at / (no web/ route)' };
    const js = refs.find((r) => r.endsWith('.js'));
    const r = await realFetch(API + js);
    await r.arrayBuffer();
    assert(r.status === 200 && /javascript/.test(r.headers.get('content-type') ?? ''), `${js} -> ${r.status}`);
    const cc = r.headers.get('cache-control') ?? '';
    assert(/max-age=\d{5,}/.test(cc), `asset cache-control: ${cc}`);
    for (const bad of ['/assets/%2e%2e/qwen-demo-server.py', '/%2e%2e/qwen-demo-server.py', '/assets/../../models.json']) {
      const b = await realFetch(API + bad);
      const txt = await b.text();
      assert(b.status !== 200 || !txt.includes('def main'), `traversal ${bad} -> ${b.status}`);
    }
    return `asset cache-control "${cc}"`;
  });

  // ---- models and chats CRUD
  await check('M1', '/api/models marks installed models; /api/status names the engine model', async () => {
    const m = await fetchModels();
    const st = await fetchStatus();
    const installed = m.models.filter((x) => x.installed).map((x) => x.id);
    // Compare against the catalogue the sandbox copied, so a new entry does not fail the check.
    const catalogue = JSON.parse(readFileSync(join(sandAi, 'models.json'), 'utf8'));
    assert(m.models.length === catalogue.models.length, `models: ${m.models.length} of ${catalogue.models.length}`);
    assert(installed.length === 1 && installed[0] === 'qwen35-9b-mlx4', `installed: ${installed}`);
    assert(m.engine_up === true && st.model === 'stub-qwen', `engine_up=${m.engine_up} status=${st.model}`);
    return `installed=[${installed}] engine_up=${m.engine_up} context=${m.context_length}`;
  });
  let crudId = '';
  await check('C1', 'new chat via POST /api/chats appears in /api/chats', async () => {
    const c = await createChat({ title: 'CRUD check' });
    crudId = c.id;
    const list = await listChats();
    assert(list.some((x) => x.id === c.id), 'created chat missing from the list');
    return `id=${c.id}`;
  });
  await check('C2', 'fresh chat settings equal the UI defaults (Reset to defaults target)', async () => {
    const c = await getChat(crudId);
    const got = { system: c.system, temperature: c.temperature, max_tokens: c.max_tokens, seed: c.seed };
    assert(JSON.stringify(got) === JSON.stringify(DEFAULT_CHAT_SETTINGS), `server ${JSON.stringify(got)} vs UI ${JSON.stringify(DEFAULT_CHAT_SETTINGS)}`);
    return JSON.stringify(got);
  });
  await check('C3', 'rename via PATCH title shows in the sidebar list', async () => {
    await patchChat(crudId, { title: 'Renamed chat' });
    const list = await listChats();
    assert(list.find((x) => x.id === crudId)?.title === 'Renamed chat', 'title not updated');
    return 'Renamed chat';
  });
  await check('C4', 'per-chat settings PATCH, then Reset to defaults PATCH', async () => {
    const custom = { system: 'Answer in one line.', temperature: 0.7, max_tokens: 512, seed: 42 };
    const a = await patchChat(crudId, custom);
    assert(a.system === custom.system && a.temperature === 0.7 && a.max_tokens === 512 && a.seed === 42, `patched: ${JSON.stringify(a)}`);
    const b = await patchChat(crudId, { ...DEFAULT_CHAT_SETTINGS });
    const got = { system: b.system, temperature: b.temperature, max_tokens: b.max_tokens, seed: b.seed };
    assert(JSON.stringify(got) === JSON.stringify(DEFAULT_CHAT_SETTINGS), `reset: ${JSON.stringify(got)}`);
    return 'custom -> defaults';
  });
  await check('C5', 'delete removes the chat (GET is 404, gone from the list)', async () => {
    await deleteChat(crudId);
    let status = 0;
    try {
      await getChat(crudId);
    } catch (err) {
      status = err instanceof ApiError ? err.status : -1;
    }
    const list = await listChats();
    assert(status === 404 && !list.some((x) => x.id === crudId), `GET after delete -> ${status}`);
    return 'GET 404';
  });

  // ---- plain streaming
  let plain;
  await check('P1', 'plain chat: token deltas append in order, Send->Stop running state ends', async () => {
    plain = await turn({ prompt: 'hello', agent: false });
    assert(textOf(plain.live) === GREETING, `text "${textOf(plain.live)}"`);
    assert(plain.tokens === 5 && kinds(plain).at(-1) === 'raw_done', `events ${kinds(plain).join(',')}`);
    assert(plain.live.message.isStreaming === false, 'still streaming after [DONE]');
    assert(plain.chatId, 'no x-chat-id header');
    return `raw: ${plain.raw.join(' > ')}`;
  });
  await check('P2', 'first-token indicator, then live tok/s and TTFT badge', async () => {
    const m = plain.live.message.liveMetrics;
    assert(plain.firstBadge === 'Waiting for first token…', `before first token: ${plain.firstBadge}`);
    assert(m && m.firstTokenAtMs !== null && m.tokenCount === 5 && m.tokensPerSec > 0, `metrics ${JSON.stringify(m)}`);
    const badge = formatLiveMetricsBadge(m);
    assert(/tok\/s/.test(badge) && /TTFT/.test(badge), badge);
    return badge;
  });
  await check('P3', 'reply persisted with stats; reloaded timeline matches the stream', async () => {
    const chat = await waitForChat(plain.chatId, (c) => lastMsg(c).role === 'assistant' || lastMsg(c).type === 'assistant');
    const tl = buildTimelineFromServerMessages(chat.id, chat.messages);
    assert(tl.length === 2 && tl[1].role === 'assistant', `turns ${tl.length}`);
    const text = tl[1].parts.filter((p) => p.kind === 'text').map((p) => p.text).join('');
    assert(text === GREETING && !tl[1].truncated, `persisted "${text}" truncated=${tl[1].truncated}`);
    assert(tl[1].stats && tl[1].stats.tokens === 5, `stats ${JSON.stringify(tl[1].stats)}`);
    return JSON.stringify(tl[1].stats);
  });
  await check('P4', 'Stop mid-stream: fetch aborted, proxy persists truncated: true, badge shows', async () => {
    const ctx = await turn({ prompt: 'long-stream', agent: false }, { abortAfterTokens: 5 });
    assert(ctx.aborted, 'not aborted');
    const chat = await waitForChat(ctx.chatId, (c) => Boolean(lastMsg(c).truncated));
    const last = lastMsg(chat);
    assert(last.truncated === true && last.content && last.content.length < 2000, `last ${JSON.stringify(last).slice(0, 160)}`);
    const tl = buildTimelineFromServerMessages(chat.id, chat.messages);
    assert(tl.at(-1).truncated === true, 'timeline turn not truncated');
    return `persisted "${last.content.trim().slice(0, 40)}…" truncated=true`;
  });

  // ---- agent mode
  await check('A1', 'agent: a greeting renders prose and raises no approval card', async () => {
    const ctx = await turn({ prompt: 'hello', agent: true });
    assert(!kinds(ctx).includes('tool_request') && !toolOf(ctx.live), `events ${kinds(ctx).join(',')}`);
    assert(textOf(ctx.live) === GREETING, `text "${textOf(ctx.live)}"`);
    const done = ctx.events.find((e) => e.kind === 'done');
    assert(done && done.reason === 'stop' && !done.truncated, `done ${JSON.stringify(done)}`);
    return `raw: ${ctx.raw.join(' > ')}`;
  });
  await check('A2', 'agent: prose plus a tool block is chat text with a quiet notice', async () => {
    // Deny anything a pre-v2 proxy asks, so its turn ends instead of waiting for a decision.
    const ctx = await turn({ prompt: 'mixed', agent: true }, { onRequest: (ev, c) => decide(c, ev.id, 'deny') });
    const notice = ctx.live.message.parts.find((p) => p.kind === 'notice');
    if (!kinds(ctx).includes('notice') && kinds(ctx).includes('tool_request')) {
      if (toolStyle === 'sh') return { skip: 'pre-v2 proxy: no prose guard, the fence is run as a command' };
    }
    assert(!kinds(ctx).includes('tool_request'), 'a tool_request was raised');
    assert(notice && notice.text.length > 0, `no notice part: ${kinds(ctx).join(',')}`);
    assert(textOf(ctx.live).includes('Sure, this prints the kernel'), 'prose missing');
    return `notice "${notice.text.slice(0, 70)}"`;
  });

  let approveRun;
  await check('A3', 'tool card: approve -> pending, deciding, running, ok', async () => {
    approveRun = await turn({ prompt: 'run-ok', agent: true }, { onRequest: (ev, ctx) => decide(ctx, ev.id, 'approve') });
    const ev = approveRun.events.find((e) => e.kind === 'tool_request');
    assert(ev && ev.command === 'echo verify-ok', `request ${JSON.stringify(ev)}`);
    if (toolStyle === 'json') assert(ev.why === 'prove the approve path', `why ${ev.why}`);
    const t = approveRun.trace;
    assert(t[0] === `request:pending` && t.includes(`click-approve:pending+deciding`), t.join(' > '));
    assertMonotonic(t);
    const card = toolOf(approveRun.live, ev.id);
    assert(card.status === 'ok' && card.exitCode === 0 && card.output.includes('verify-ok') && card.approval === 'approve', JSON.stringify(card));
    assert(!/"tool"\s*:\s*"shell"|```sh/.test(textOf(approveRun.live)), 'tool fence leaked into the rendered text');
    assert(textOf(approveRun.live).includes('The command finished'), 'follow-up reply missing');
    return `${t.join(' > ')} | ${finalStatus(approveRun, card)}`;
  });
  await check('A4', 'tool card: deny -> pending, deciding, denied; command never runs', async () => {
    const ctx = await turn({ prompt: 'run-ok', agent: true }, { onRequest: (ev, c) => decide(c, ev.id, 'deny') });
    const ev = ctx.events.find((e) => e.kind === 'tool_request');
    const t = ctx.trace;
    assertMonotonic(t);
    const card = toolOf(ctx.live, ev.id);
    assert(t.includes('click-deny:pending+deciding') && card.status === 'denied' && card.approval === 'deny', `${t.join(' > ')} ${JSON.stringify(card)}`);
    assert(!card.output.includes('verify-ok'), 'denied command produced output');
    return `${t.join(' > ')} | ${finalStatus(ctx, card)}`;
  });
  let autoChat = '';
  await check('A5', 'tool card: auto -> running and ok; chat auto_run persisted for the banner', async () => {
    const ctx = await turn({ prompt: 'run-ok', agent: true }, { onRequest: (ev, c) => decide(c, ev.id, 'auto') });
    autoChat = ctx.chatId;
    const ev = ctx.events.find((e) => e.kind === 'tool_request');
    const card = toolOf(ctx.live, ev.id);
    assertMonotonic(ctx.trace);
    assert(card.status === 'ok' && card.approval === 'auto' && card.autoRun, JSON.stringify(card));
    assert(ctx.live.autoRun === true, 'live turn did not flag auto-run');
    const chat = await getChat(autoChat);
    assert(chat.auto_run === true, `chat.auto_run=${chat.auto_run}`);
    return `${ctx.trace.join(' > ')} | ${finalStatus(ctx, card)} | chat.auto_run=true`;
  });
  await check('A6', 'auto-run chat: next command starts running with no buttons; banner can turn it off', async () => {
    const ctx = await turn({ prompt: 'run-ok', agent: true, chat_id: autoChat }, { onRequest: () => Promise.resolve() });
    const ev = ctx.events.find((e) => e.kind === 'tool_request');
    assert(ev && ev.autoRun === true && ctx.trace[0] === 'request:running', ctx.trace.join(' > '));
    const card = toolOf(ctx.live, ev.id);
    assert(card.status === 'ok' && card.approval === 'auto', JSON.stringify(card));
    const off = await patchChat(autoChat, { auto_run: false });
    const again = await getChat(autoChat);
    assert(off.auto_run === false && again.auto_run === false, `auto_run after PATCH ${again.auto_run}`);
    return `${ctx.trace.join(' > ')} | PATCH auto_run=false -> ${again.auto_run}`;
  });
  await check('A7', 'tool card: failing command -> error chip with exit code', async () => {
    const ctx = await turn({ prompt: 'run-fail', agent: true }, { onRequest: (ev, c) => decide(c, ev.id, 'approve') });
    const ev = ctx.events.find((e) => e.kind === 'tool_request');
    const card = toolOf(ctx.live, ev.id);
    assertMonotonic(ctx.trace);
    assert(card.status === 'error' && card.exitCode !== 0 && card.exitCode !== null, JSON.stringify(card));
    return `${ctx.trace.join(' > ')} | ${finalStatus(ctx, card)}`;
  });
  await check('A8', 'policy-blocked command: no approval asked, denied card from the result', async () => {
    const ctx = await turn({ prompt: 'run-policy', agent: true }, { onRequest: (ev, c) => decide(c, ev.id, 'approve') });
    assert(!kinds(ctx).includes('tool_request'), 'approval was requested for sudo');
    const card = toolOf(ctx.live);
    assert(card && card.status === 'denied' && card.approval === 'policy', JSON.stringify(card));
    return `${ctx.trace.join(' > ')} | ${finalStatus(ctx, card)}`;
  });
  await check('A9', 'Stop while approval pending -> stopped chip, turn truncated', async () => {
    const ctx = await turn({ prompt: 'run-stop', agent: true }, {
      onRequest: async (ev, c) => {
        c.trace.push(`stop:${stateOf(c.live, ev.id)}`);
        await stopAgentRun({ run_id: c.runId, chat_id: c.chatId });
      },
    });
    const ev = ctx.events.find((e) => e.kind === 'tool_request');
    const card = toolOf(ctx.live, ev.id);
    const done = ctx.events.find((e) => e.kind === 'done');
    assert(card.status === 'stopped' && done && done.truncated === true, `${JSON.stringify(card)} ${JSON.stringify(done)}`);
    assert(ctx.live.message.truncated === true, 'live turn not truncated');
    return `${ctx.trace.join(' > ')} | ${finalStatus(ctx, card)}`;
  });
  await check('A10', 'decision for an unknown/expired id -> 404, card disables its buttons', async () => {
    const ctx = { live: createLiveTurnState('x'), trace: [] };
    ctx.live = reduceLiveTurn(ctx.live, { kind: 'tool_request', id: 'gone-123', command: 'true' });
    await decide(ctx, 'gone-123', 'approve');
    const card = toolOf(ctx.live, 'gone-123');
    assert(ctx.trace.at(-1) === 'rejected-404:pending+expired' && !card.deciding, ctx.trace.join(' > '));
    return ctx.trace.join(' > ');
  });
  await check('A11', 'agent Stop mid-stream: truncated: true persisted', async () => {
    const ctx = await turn({ prompt: 'long-stream', agent: true }, { abortAfterTokens: 5 });
    const chat = await waitForChat(ctx.chatId, (c) => Boolean(lastMsg(c).truncated));
    assert(lastMsg(chat).truncated === true, `last ${JSON.stringify(lastMsg(chat)).slice(0, 160)}`);
    return `persisted ${chat.messages.length} messages, last truncated`;
  });
  await check('A12', 'reloaded chat rebuilds the tool cards from type: "tool" messages', async () => {
    const chat = await getChat(approveRun.chatId);
    const tl = buildTimelineFromServerMessages(chat.id, chat.messages);
    const cards = tl.flatMap((m) => (m.parts ?? []).filter((p) => p.kind === 'tool').map((p) => p.tool));
    assert(cards.length === 1 && cards[0].status === 'ok' && cards[0].command === 'echo verify-ok', JSON.stringify(cards));
    if (toolStyle === 'json') assert(cards[0].why === 'prove the approve path', `why ${cards[0].why}`);
    return `${cards.length} card: ${formatToolStatusLabel(cards[0])}, approval=${cards[0].approval}`;
  });
  await check('A13', 'root card: root request carries the flag, waits for approval and keeps it on the result', async () => {
    if (toolStyle !== 'json') return { skip: 'the v1 sh proxy has no root flag' };
    let card = null;
    const ctx = await turn({ prompt: 'run-root', agent: true }, {
      onRequest: async (ev, c) => {
        card = toolOf(c.live, ev.id);
        assert(card && card.root === true, `root flag missing on the request card: ${JSON.stringify(card)}`);
        assert(card.status === 'pending' && card.autoRun === false, `root card did not wait: ${card.status}/${card.autoRun}`);
        await decide(c, ev.id, 'approve');
      },
    });
    assert(card, 'no root approval card appeared');
    const final = toolOf(ctx.live, card.id);
    assert(final && final.root === true, `root flag lost on the result card: ${JSON.stringify(final)}`);
    if (final.status === 'ok') {
      // A host with a passwordless sudo can actually run it; the card must still be root.
      assert(final.output.includes('root-verify-ok'), final.output);
    } else {
      // No guest broker on the host: the run must fail in one line, never hang.
      assert(final.status === 'error', `expected ok or error, got ${final.status}`);
      assert(/root|sudo/i.test(final.output), final.output);
    }
    return `root=${final.root} ${final.status} · ${final.output.split('\\n')[0].slice(0, 70)}`;
  });
  // ---- r20 additions: sidebar search, the voice wrapper, speech chunking
  await check('F1', 'sidebar search: terms match titles case-insensitively; blank returns all', async () => {
    const chats = [
      { id: 'a', title: 'Shell debugging checklist', updated: '' },
      { id: 'b', title: 'Python timestamp helper', updated: '' },
      { id: 'c', title: 'Battery drain on standby', updated: '' },
    ];
    assert(filterChats(chats, '').length === 3, 'empty query filtered something out');
    assert(filterChats(chats, '   ').length === 3, 'blank query filtered something out');
    assert(filterChats(chats, 'TIMESTAMP').map((c) => c.id).join() === 'b', 'case-insensitive title match');
    assert(filterChats(chats, 'drain standby').map((c) => c.id).join() === 'c', 'all terms must match');
    assert(filterChats(chats, 'zzz').length === 0, 'no-match query returned rows');
    return 'all=3 · TIMESTAMP=1 · "drain standby"=1 · zzz=0';
  });
  await check('F2', 'stats line: the turn\'s own numbers, and a sparkline that never invents a bar', async () => {
    const chat = await getChat(plain.chatId);
    const tl = buildTimelineFromServerMessages(chat.id, chat.messages);
    const parts = statsLineParts(tl[1].stats);
    assert(parts.tokens === 5, `tokens ${JSON.stringify(parts)}`);
    assert(parts.tokPerSec !== null && parts.tokPerSec > 0, `tok/s ${JSON.stringify(parts)}`);
    assert(parts.ttftMs !== null && parts.ttftMs >= 0, `ttft ${JSON.stringify(parts)}`);
    const glyphs = sparklineGlyphs([1, 4, 2, 9]);
    const idx = [...glyphs].map((g) => [...BLOCK_RAMP].indexOf(g));
    assert(glyphs.length === 4 && idx.every((i) => i >= 0), `glyphs ${glyphs}`);
    assert(idx[1] > idx[0] && idx[3] > idx[1] && idx[2] < idx[1], `not monotonic: ${glyphs}`);
    assert(sparklineGlyphs([]) === '' && sparklineGlyphs([0, -2, Number.NaN]) === '', 'bar for no data');
    assert(sparklineGlyphs([3, 3, 3]) === BLOCK_RAMP[3].repeat(3), `flat: ${sparklineGlyphs([3, 3, 3])}`);
    assert(sparklineGlyphs([1, 2], ['_', '#']) === '_#' && ASCII_RAMP.includes('*'), 'ascii ramp');
    return `tok=${parts.tokens} tps=${parts.tokPerSec} ttft=${parts.ttftMs}ms ${glyphs}`;
  });
  await check('F3', 'chat list: every row prints the same fixed-width index', async () => {
    assert(rowLabel(0) === '01' && rowLabel(1) === '02', `first two rows: ${rowLabel(0)},${rowLabel(1)}`);
    assert(rowLabel(9) === '10' && rowLabel(0).length === 2, 'index is not two digits');
    assert(rowLabel(0) === rowLabel(0), 'index is not stable');
    return `${rowLabel(0)} ${rowLabel(1)} ${rowLabel(9)}`;
  });
  await check('F4', 'empty-state figure: 30 deterministic halftone rows from the density ramp', async () => {
    const figure = halftoneFigure(30, 50);
    const rows = figure.split('\n');
    assert(rows.length === 30, `rows ${rows.length}`);
    assert(figure === halftoneFigure(30, 50), 'the figure is not deterministic');
    const allowed = new Set([...HALFTONE_RAMP]);
    assert(rows.every((row) => row.length <= 50), 'a row is wider than the grid');
    assert(rows.every((row) => [...row].every((ch) => allowed.has(ch))), 'a glyph is off the ramp');
    assert(figure.includes('@') && figure.includes(' '), 'the figure lost its light or dark end');
    assert(!rows.some((row) => /^\s*$/.test(row)), 'a blank row inside the figure');
    return `${rows.length} rows, ${figure.replace(/\n/g, '').length} glyphs`;
  });
  await check('F5', 'motion: 8 fps sphere, deterministic phases, gate wins, cheap per frame', async () => {
    // The gate is one pure rule: reduced motion or a hidden page means no frames at all.
    assert(sphereMotionAllowed(true, false) === false, 'reduced motion still turns the sphere');
    assert(sphereMotionAllowed(false, true) === false, 'a hidden page still turns the sphere');
    assert(sphereMotionAllowed(false, false) === true, 'visible, welcome motion was blocked');
    assert(HALFTONE_FPS === 8, `fps cap ${HALFTONE_FPS}`);

    const pad = (figure) =>
      figure
        .split('\n')
        .map((row) => row.padEnd(50, ' '))
        .join('\n');
    const first = halftoneFigure(30, 50, 0.14, HALFTONE_LIGHT, 0);
    const again = halftoneFigure(30, 50, 0.14, HALFTONE_LIGHT, 0);
    assert(first === again, 'the same phase printed two different figures');
    const later = halftoneFigure(30, 50, 0.14, HALFTONE_LIGHT, 600 / (1000 / HALFTONE_FPS) * HALFTONE_STEP);
    assert(pad(first) !== pad(later), 'the sphere printed the same frame 600ms later');
    const a = pad(first);
    const b = pad(later);
    const ink = [...a].filter((ch) => ch !== ' ' && ch !== '\n').length;
    const changed = [...a].filter((ch, i) => ch !== b[i]).length;
    assert(ink > 800, `only ${ink} characters in the grid`);
    assert(changed / ink > 0.1, `only ${changed}/${ink} characters changed in 600ms`);

    const started = performance.now();
    for (let n = 0; n < 120; n += 1) {
      halftoneFigure(30, 50, 0.14, HALFTONE_LIGHT, n * HALFTONE_STEP);
    }
    const perFrame = (performance.now() - started) / 120;
    assert(perFrame < 2, `${perFrame.toFixed(3)} ms per frame is over the 2 ms budget`);
    return `${ink} glyphs, ${changed} changed per 600ms, ${perFrame.toFixed(3)} ms/frame`;
  });
  await check('F6', 'theme: auto by default (system), paper/night on explicit request', async () => {
    // Since the agent panel gained a dark mode the page follows the system unless the user stores
    // an explicit choice, so the panel chrome and the page it hosts resolve the same appearance.
    assert(DEFAULT_THEME_CHOICE === 'auto', `default choice is ${DEFAULT_THEME_CHOICE}`);
    assert(resolveTheme(undefined, true) === 'night', 'an unset choice did not follow a dark system');
    assert(resolveTheme(undefined, false) === 'paper', 'an unset choice did not follow a light system');
    assert(resolveTheme(null, true) === 'night', 'a missing value did not follow the dark system');
    assert(resolveTheme('', false) === 'paper', 'an empty value did not follow the light system');
    assert(resolveTheme('paper', true) === 'paper', 'stored paper was lost over a dark system');
    assert(resolveTheme('night', false) === 'night', 'stored night was lost over a light system');
    assert(
      resolveTheme('auto', true) === 'night' && resolveTheme('auto', false) === 'paper',
      'auto does not follow the system',
    );
    assert(resolveTheme('garbage', false) === 'paper', 'an unknown value is not paper');
    return 'auto default follows the system · explicit paper/night win';
  });
  await check('F7', 'embed: the native bridge or ?embed=1 hides the page masthead', async () => {
    assert(isEmbedded('', false) === false, 'a plain tab is treated as embedded');
    assert(isEmbedded('?embed=1', false) === true, '?embed=1 was ignored');
    assert(isEmbedded('?x=1&embed=1', false) === true, '?embed=1 later in the string was ignored');
    assert(isEmbedded('?embed=true', false) === true, '?embed=true was ignored');
    assert(isEmbedded('?embed=0', true) === false, '?embed=0 did not override the bridge');
    assert(isEmbedded('?embed=false', true) === false, '?embed=false did not override the bridge');
    assert(isEmbedded('?embedded=1', false) === false, 'a longer flag was treated as embed');
    assert(isEmbedded('', true) === true, 'the bridge did not mark the page embedded');
    return 'flag wins (1/0) · else the bridge · a plain tab keeps the masthead';
  });

  // ---- r20 composer affordances: boundary, >=44px targets, >=3:1 disabled send, focus ring
  const stylesCss = readFileSync(join(webDir, 'src', 'styles.css'), 'utf8');
  const chatThreadTsx = readFileSync(join(webDir, 'src', 'components', 'ChatThread.tsx'), 'utf8');
  const appTsx = readFileSync(join(webDir, 'src', 'App.tsx'), 'utf8');
  const apiTs = readFileSync(join(webDir, 'src', 'lib', 'api.ts'), 'utf8');
  const typesTs = readFileSync(join(webDir, 'src', 'lib', 'types.ts'), 'utf8');
  const storageTs = readFileSync(join(webDir, 'src', 'lib', 'storage.ts'), 'utf8');
  const headerBarTsx = readFileSync(join(webDir, 'src', 'components', 'HeaderBar.tsx'), 'utf8');
  const asciiTsx = readFileSync(join(webDir, 'src', 'components', 'Ascii.tsx'), 'utf8');
  const parseCssVars = (block) => {
    const out = {};
    for (const m of block.matchAll(/(--[a-z0-9-]+)\s*:\s*([^;]+);/gi)) {
      out[m[1]] = m[2].trim();
    }
    return out;
  };
  const cssRule = (selector) => {
    const esc = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const re = new RegExp(`(?:^|\\n)\\s*${esc}\\s*\\{([^}]*)\\}`, 'g');
    const chunks = [];
    for (const m of stylesCss.matchAll(re)) chunks.push(m[1]);
    return chunks.join('\n');
  };
  const pxVal = (block, prop) => {
    const m = block.match(new RegExp(`(?:^|[;\\s])${prop}\\s*:\\s*(\\d+(?:\\.\\d+)?)px`, 'i'));
    return m ? Number(m[1]) : null;
  };
  const rootMatch = stylesCss.match(/:root\s*\{([^}]*)\}/);
  const nightMatch = stylesCss.match(/:root\[data-theme='night'\]\s*\{([^}]*)\}/);
  const paperVars = rootMatch ? parseCssVars(rootMatch[1]) : {};
  const nightVars = nightMatch ? { ...paperVars, ...parseCssVars(nightMatch[1]) } : {};

  await check('F8', 'composer field: 1px boundary, >=12px padding, >=44px tall, 2px focus ring', async () => {
    const field = cssRule('.composer-input');
    const focus = cssRule('.composer-input:focus,\n.composer-input:focus-visible');
    const placeholder = cssRule('.composer-input::placeholder');
    assert(field.length > 0, '.composer-input rule missing');
    assert(/border\s*:\s*1px\s+solid\s+var\(--control-border\)/.test(field), `field border missing: ${field}`);
    assert(!/border\s*:\s*0\b/.test(field), 'field still strips border');
    const minH = pxVal(field, 'min-height');
    assert(minH !== null && minH >= MIN_CONTROL_PX, `field min-height ${minH}px < ${MIN_CONTROL_PX}px`);
    const padMatch = field.match(/padding\s*:\s*(\d+)px\s+(\d+)px/);
    assert(padMatch && Number(padMatch[1]) >= MIN_FIELD_PADDING_PX && Number(padMatch[2]) >= MIN_FIELD_PADDING_PX, `field padding: ${field}`);
    assert(/caret-color\s*:/.test(field), 'caret-color not set');
    assert(/border-radius\s*:\s*0\b/.test(field), 'field border-radius is not 0');

    assert(focus.length > 0, '.composer-input focus rule missing');
    assert(/outline\s*:\s*2px\s+solid\s+var\(--accent\)/.test(focus), `focus ring missing: ${focus}`);
    assert(!/outline\s*:\s*none/.test(focus), 'focus still suppresses outline');
    assert(/border\s*:\s*2px\s+solid\s+var\(--ink\)/.test(focus), `raised focus boundary missing: ${focus}`);
    const focusPad = focus.match(/padding\s*:\s*(\d+)px\s+(\d+)px/);
    assert(focusPad && Number(focusPad[1]) >= MIN_FIELD_PADDING_PX && Number(focusPad[2]) >= MIN_FIELD_PADDING_PX, `focus padding < 12px`);
    // 1px border + 13px pad === 2px border + 12px pad => 0px shift on focus.
    assert(Number(padMatch[1]) + 1 === Number(focusPad[1]) + 2, 'vertical border+padding shifts on focus');
    assert(Number(padMatch[2]) + 1 === Number(focusPad[2]) + 2, 'horizontal border+padding shifts on focus');

    assert(/opacity\s*:\s*1\b/.test(placeholder) && /color\s*:\s*var\(--ink-3\)/.test(placeholder), `placeholder rule: ${placeholder}`);
    const pRing = contrastRatio(paperVars['--accent'], paperVars['--paper']);
    const nRing = contrastRatio(nightVars['--accent'], nightVars['--paper']);
    assert(pRing >= MIN_UI_CONTRAST && nRing >= MIN_UI_CONTRAST, `focus ring contrast ${pRing.toFixed(2)} / ${nRing.toFixed(2)}`);
    return `1px->2px boundary · pad ${padMatch[1]}/${focusPad[1]}px · min-h ${minH}px · ring ${pRing.toFixed(2)}/${nRing.toFixed(2)}:1`;
  });

  await check('F9', 'composer controls: every control >=44x44 px, bordered, greyscale-distinct states', async () => {
    const idleMic = micControlState(false, false);
    const liveMic = micControlState(true, false);
    const streamMic = micControlState(false, true);
    assert(idleMic.state === 'idle' && idleMic.label === 'mic' && idleMic.glyph === '', JSON.stringify(idleMic));
    assert(liveMic.state === 'listening' && liveMic.label === 'mic' && liveMic.glyph === '■', JSON.stringify(liveMic));
    assert(streamMic.state === 'streaming' && streamMic.label === 'mic' && streamMic.glyph === '', JSON.stringify(streamMic));
    assert(
      primaryActionState(false, false, false) === 'disabled' &&
        primaryActionState(true, false, false) === 'ready' &&
        primaryActionState(false, false, true) === 'sent' &&
        primaryActionState(false, true, false) === 'streaming',
      'primary action state machine',
    );

    const sharedPrimary = cssRule('.send-btn,\n.stop-btn');
    const checks = [
      ['.voice-btn', cssRule('.voice-btn')],
      ['.voice-menu-btn', cssRule('.voice-menu-btn')],
      ['.send-btn', `${sharedPrimary}\n${cssRule('.send-btn')}`],
      ['.stop-btn', `${sharedPrimary}\n${cssRule('.stop-btn')}`],
    ];
    for (const [sel, block] of checks) {
      const h = pxVal(block, 'min-height') ?? pxVal(block, 'height');
      const w = pxVal(block, 'min-width') ?? pxVal(block, 'width');
      assert(h !== null && h >= MIN_CONTROL_PX, `${sel} height ${h}px < ${MIN_CONTROL_PX}px`);
      assert(w !== null && w >= MIN_CONTROL_PX, `${sel} width ${w}px < ${MIN_CONTROL_PX}px`);
      assert(/border\s*:\s*[12]px\s+solid\s+var\(--/.test(block), `${sel} missing solid border`);
    }
    assert(cssRule('.agent-switch') === '', '.agent-switch rule still exists in styles.css');
    const micLive = cssRule('.voice-btn--live');
    assert(/border\s*:\s*2px\s+solid/.test(micLive) && /background\s*:\s*var\(--accent-ink\)/.test(micLive), 'mic live border/fill');
    const sendActive = cssRule('.send-btn:active:not(:disabled)');
    const sendSent = cssRule(".send-btn[data-sent='true']");
    assert(/border\s*:\s*2px\s+solid/.test(sendActive) && /background\s*:\s*var\(--field-press\)/.test(sendActive), 'send pressed non-colour state');
    assert(/border\s*:\s*2px\s+solid/.test(sendSent) && /background\s*:\s*var\(--field-on\)/.test(sendSent), 'send sent non-colour state');
    const bar = cssRule('.composer-bar');
    assert(/border-top\s*:\s*1px\s+solid\s+var\(--hair\)/.test(bar), 'hairline separating field from controls missing');
    return 'mic/voice/send/stop >=44x44 · bordered · mic=MIC/MIC ■/MIC(disabled) · hairline present · no agent switch';
  });

  await check('F10', 'composer contrast: text >=4.5:1, boundaries >=3:1, disabled send >=3:1 (both themes)', async () => {
    const disabledSend = cssRule('.send-btn:disabled');
    assert(/opacity\s*:\s*1\b/.test(disabledSend), 'disabled send still relies on opacity < 1');
    assert(/background\s*:\s*transparent\b/.test(disabledSend), 'disabled send is not a hairline ghost');
    assert(/border\s*:\s*1px\s+solid\s+var\(--control-disabled-border\)/.test(disabledSend), 'disabled send missing hairline border');

    const summary = [];
    for (const [name, v] of [['paper', paperVars], ['night', nightVars]]) {
      const textPairs = [
        ['typed', v['--ink'], v['--paper']],
        ['typed-focus', v['--ink'], v['--field-focus']],
        ['placeholder', v['--ink-3'], v['--paper']],
        ['placeholder-focus', v['--ink-3'], v['--field-focus']],
        ['send-ready', v['--paper'], v['--ink']],
        ['send-disabled-text', v['--ink-3'], v['--paper']],
        ['send-pressed', v['--ink'], v['--field-press']],
        ['stop-text', v['--accent-ink'], v['--paper']],
        ['mic-live-text', v['--paper'], v['--accent-ink']],
        ['voice-menu-open-text', v['--ink'], v['--field-on']],
      ];
      for (const [label, fg, bg] of textPairs) {
        const r = contrastRatio(fg, bg);
        assert(r >= MIN_TEXT_CONTRAST, `${name} ${label}: ${r.toFixed(2)}:1 < ${MIN_TEXT_CONTRAST}:1`);
      }
      const uiPairs = [
        ['field-border', v['--control-border'], v['--paper']],
        ['disabled-send-border', v['--control-disabled-border'], v['--paper']],
        ['focus-ring', v['--accent'], v['--paper']],
        ['focus-ring-field', v['--accent'], v['--field-focus']],
      ];
      for (const [label, fg, bg] of uiPairs) {
        const r = contrastRatio(fg, bg);
        assert(r >= MIN_UI_CONTRAST, `${name} ${label}: ${r.toFixed(2)}:1 < ${MIN_UI_CONTRAST}:1`);
      }
      summary.push(
        `${name}: dis-border=${contrastRatio(v['--control-disabled-border'], v['--paper']).toFixed(2)} dis-txt=${contrastRatio(v['--ink-3'], v['--paper']).toFixed(2)} border=${contrastRatio(v['--control-border'], v['--paper']).toFixed(2)} ring=${contrastRatio(v['--accent'], v['--paper']).toFixed(2)}`,
      );
    }
    return summary.join(' | ');
  });

  await check('F11', 'composer guardrails: no shadows/gradients/pills; inset, motion & aria contracts intact', async () => {
    const composerSection = stylesCss.slice(
      stylesCss.indexOf('/* ---- composer ---- */'),
      stylesCss.indexOf('/* ---- dialogs: hairline sheets ---- */'),
    );
    assert(composerSection.length > 200, 'composer section not found');
    assert(!/box-shadow\s*:/i.test(composerSection), 'composer introduces box-shadow');
    assert(!/gradient\s*\(/i.test(composerSection), 'composer introduces a gradient');
    const radii = [...composerSection.matchAll(/border-radius\s*:\s*([^;]+);/gi)].map((m) => m[1].trim());
    assert(radii.every((r) => r === '0' || r === '0px'), `non-zero border-radius in composer: ${radii.join(', ')}`);
    assert(
      /\.composer-dock,\s*\.composer-box,\s*\.composer-line,\s*\.composer-input,\s*\.composer__foot\s*\{\s*transform:\s*none\s*!important;\s*animation:\s*none\s*!important;\s*\}/m.test(
        stylesCss,
      ),
      'keyboard-inset transform/animation guardrail removed',
    );
    for (const token of [
      'aria-label="Message input"',
      'aria-label="Send message"',
      'aria-label="Stop generation"',
      'aria-label="Voice options"',
      'submitMode="enter"',
      'unstable_insertNewlineOnTouchEnter',
    ]) {
      assert(chatThreadTsx.includes(token), `ChatThread.tsx lost ${token}`);
    }
    return 'no shadow/gradient/pill · inset & reduced-motion guardrails · aria & keyboard intact';
  });
  await check('F12', 'voice menu control: labelled VOICE ▴/▾, >=44px, open fill/underline, aria-expanded', async () => {
    const closed = voiceMenuControlState(false);
    const open = voiceMenuControlState(true);
    assert(closed.label === 'voice' && closed.glyph === '▴' && closed.expanded === false, JSON.stringify(closed));
    assert(open.label === 'voice' && open.glyph === '▾' && open.expanded === true, JSON.stringify(open));
    assert(chatThreadTsx.includes('aria-expanded={voiceMenuState.expanded}'), 'aria-expanded missing on voice menu');
    assert(chatThreadTsx.includes('aria-label="Voice options"'), 'aria-label="Voice options" missing');
    assert(chatThreadTsx.includes('voiceMenuState.label') && chatThreadTsx.includes('voiceMenuState.glyph'), 'VOICE label/glyph missing');
    const menuBase = cssRule('.voice-menu-btn');
    const menuLabel = cssRule('.voice-menu-btn__label');
    const menuOpen = cssRule('.voice-menu-btn--open');
    const menuOpenLabel = cssRule('.voice-menu-btn--open .voice-menu-btn__label');
    assert((pxVal(menuBase, 'min-height') ?? 0) >= MIN_CONTROL_PX && (pxVal(menuBase, 'min-width') ?? 0) >= MIN_CONTROL_PX, 'voice menu < 44px');
    assert(/text-transform\s*:\s*uppercase/.test(menuLabel), 'voice menu label not tracked caps');
    assert(/border\s*:\s*2px\s+solid\s+var\(--ink\)/.test(menuOpen) && /background\s*:\s*var\(--field-on\)/.test(menuOpen), 'voice menu open fill/border missing');
    assert(/text-decoration\s*:\s*underline/.test(menuOpenLabel), 'voice menu open underline missing');
    const pOpen = contrastRatio(paperVars['--ink'], paperVars['--field-on']);
    const nOpen = contrastRatio(nightVars['--ink'], nightVars['--field-on']);
    assert(pOpen >= MIN_TEXT_CONTRAST && nOpen >= MIN_TEXT_CONTRAST, `voice menu open contrast ${pOpen.toFixed(2)}/${nOpen.toFixed(2)}`);
    return `VOICE ▴/▾ · >=44px · open fill+underline+2px · contrast ${pOpen.toFixed(2)}/${nOpen.toFixed(2)}:1`;
  });
  await check('F13', 'agent always on: no AGENT control, agent:true unconditional, intro dialog removed', async () => {
    assert(!existsSync(join(webDir, 'src', 'components', 'AgentIntroDialog.tsx')), 'AgentIntroDialog.tsx still exists');
    const composerSlice = chatThreadTsx.slice(chatThreadTsx.indexOf('<div className="composer-dock">'));
    for (const forbidden of ['agent-mode-toggle', 'agent-switch', 'agentMode', 'onToggleAgentMode', 'AgentIntroDialog']) {
      assert(!chatThreadTsx.includes(forbidden), `ChatThread.tsx still mentions ${forbidden}`);
    }
    assert(!/role="switch"/i.test(composerSlice), 'composer still contains a role="switch" control');
    assert(!/aria-checked/i.test(composerSlice), 'composer still contains aria-checked');
    assert(!/>\s*agent\s*</i.test(composerSlice), 'composer still renders an AGENT label');
    assert(chatThreadTsx.includes('Check disk space &amp; kernel'), '3rd starter prompt missing');
    assert(!chatThreadTsx.includes('suggestion-chip--agent'), 'dead .suggestion-chip--agent class remains');

    assert(/\bagent\s*:\s*true\b/.test(appTsx), 'App.tsx does not unconditionally send agent: true');
    assert(/warmAgentPrefix\(\)/.test(appTsx), 'App.tsx does not warm the agent prefix on boot');
    for (const forbidden of ['agentMode', 'agentIntro', 'AgentIntroDialog', 'fetchPrefs', 'updatePrefs']) {
      assert(!appTsx.includes(forbidden), `App.tsx still mentions ${forbidden}`);
    }
    assert(!/fetchPrefs|updatePrefs|agent_intro_seen/.test(apiTs), 'api.ts still carries agent_intro prefs');
    assert(!/UiPrefs|agent_intro_seen/.test(typesTs), 'types.ts still carries UiPrefs/agent_intro_seen');
    assert(!/agent/i.test(storageTs), 'storage.ts carries an agent-mode key');
    assert(!/\.agent-switch|\.intro-lead|\.intro-list|\.suggestion-chip--agent/.test(stylesCss), 'dead agent/intro CSS remains');
    return 'no AGENT control · agent:true + warmAgentPrefix on boot · 3 starters · intro dialog & prefs gone';
  });
  await check('F14', 'sidebar icon: 3 CSS hairlines (no CHATS text or U+2630), aria-expanded, open bar shift', async () => {
    const chatsBtnSlice = headerBarTsx.slice(
      headerBarTsx.indexOf('className={`chats-btn'),
      headerBarTsx.indexOf('</button>', headerBarTsx.indexOf('className={`chats-btn')) + 9,
    );
    assert(chatsBtnSlice.includes('aria-label="Toggle conversations sidebar"'), 'sidebar aria-label lost');
    assert(chatsBtnSlice.includes('aria-expanded={sidebarOpen}'), 'aria-expanded missing on sidebar toggle');
    assert((chatsBtnSlice.match(/chats-icon__bar--/g) ?? []).length === 3, 'sidebar icon does not render 3 CSS bars');
    assert(!/>\s*chats\s*</i.test(chatsBtnSlice), 'CHATS word still rendered inside sidebar toggle');
    assert(!headerBarTsx.includes('\u2630') && !stylesCss.includes('\u2630'), 'U+2630 trigram glyph must not be used');

    const btnRule = cssRule('.chats-btn');
    const openBtnRule = cssRule('.chats-btn--open');
    const iconRule = cssRule('.chats-icon');
    const barRule = cssRule('.chats-icon__bar');
    const midOpenRule = cssRule('.chats-btn--open .chats-icon__bar--mid');
    assert((pxVal(btnRule, 'width') ?? 0) >= MIN_CONTROL_PX && (pxVal(btnRule, 'height') ?? 0) >= MIN_CONTROL_PX, `chats-btn size: ${btnRule}`);
    assert(/border\s*:\s*1px\s+solid\s+var\(--control-border\)/.test(btnRule), 'chats-btn missing hairline border');
    assert(/border-radius\s*:\s*0\b/.test(btnRule), 'chats-btn border-radius not 0');
    assert((pxVal(iconRule, 'gap') ?? 0) === 3 && (pxVal(iconRule, 'width') ?? 0) === 14, `chats-icon geometry: ${iconRule}`);
    const barH = pxVal(barRule, 'height');
    const barW = pxVal(barRule, 'width');
    const midOpenW = pxVal(midOpenRule, 'width');
    assert(barH !== null && barH >= 1 && barH <= 1.5 && barW === 14, `bar geometry: ${barRule}`);
    assert(midOpenW !== null && midOpenW < barW, `open state must shorten middle bar (${midOpenW} vs ${barW})`);
    assert(/border-color\s*:\s*var\(--ink\)/.test(openBtnRule) && /background\s*:\s*var\(--field-on\)/.test(openBtnRule), 'open state hairline/fill missing');
    assert(/\.chats-btn,\s*\.chats-icon__bar/m.test(stylesCss), 'chats icon missing from reduced-motion block');

    const pBorder = contrastRatio(paperVars['--control-border'], paperVars['--paper']);
    const nBorder = contrastRatio(nightVars['--control-border'], nightVars['--paper']);
    const pOpenBar = contrastRatio(paperVars['--ink'], paperVars['--field-on']);
    const nOpenBar = contrastRatio(nightVars['--ink'], nightVars['--field-on']);
    assert(pBorder >= MIN_UI_CONTRAST && nBorder >= MIN_UI_CONTRAST, `chats-btn border contrast ${pBorder}/${nBorder}`);
    assert(pOpenBar >= MIN_TEXT_CONTRAST && nOpenBar >= MIN_TEXT_CONTRAST, `chats-btn open bar contrast ${pOpenBar}/${nOpenBar}`);
    return `44x44 · 3x(14x${barH}px, 3px gap) · open mid=${midOpenW}px · border ${pBorder.toFixed(2)}/${nBorder.toFixed(2)}:1`;
  });
  await check('F15', 'drawer edge swipe: 24px edge, 8px commit, 40px travel, 1.2 ratio, scroll guards & snap', async () => {
    assert(DRAWER_EDGE_ZONE_PX === 24 && DRAWER_COMMIT_DISTANCE_PX === 8, 'unexpected edge/deadzone constants');
    assert(DRAWER_TRAVEL_THRESHOLD_PX === 40 && DRAWER_HORIZONTAL_RATIO === 1.2, 'unexpected travel/ratio constants');
    assert(isHorizontalRatioMet(12, 10) && !isHorizontalRatioMet(11, 10), 'ratio boundary check');

    const baseOpen = {
      pointerId: 1,
      startX: 12,
      startY: 200,
      isNarrow: true,
      drawerOpen: false,
      modalOpen: false,
      inHorizontalScroller: false,
      inEditableTarget: false,
      inDrawerOrScrim: false,
    };
    assert(beginDrawerGesture({ ...baseOpen, startX: 30 }) === null, 'armed outside 24px edge zone');
    assert(beginDrawerGesture({ ...baseOpen, isNarrow: false }) === null, 'armed on desktop docked layout');
    assert(beginDrawerGesture({ ...baseOpen, modalOpen: true }) === null, 'armed while modal open');
    assert(beginDrawerGesture({ ...baseOpen, inHorizontalScroller: true }) === null, 'stole horizontal code/table scroller');
    assert(beginDrawerGesture({ ...baseOpen, inEditableTarget: true }) === null, 'stole editable input drag');

    // Tap / jitter under 8px stays armed and never commits.
    let g = beginDrawerGesture(baseOpen);
    assert(g !== null && g.phase === 'armed', 'failed to arm in edge zone');
    g = updateDrawerGesture(g, 17, 201);
    assert(g.phase === 'armed' && drawerDragOffsetPx(g, 300) === null, 'committed under 8px deadzone');
    const tapOut = finishDrawerGesture(g, 17, 201);
    assert(tapOut.nextOpen === false && tapOut.committed === false, JSON.stringify(tapOut));

    // Vertical scroll cancels at >=8px.
    const vert = updateDrawerGesture(beginDrawerGesture(baseOpen), 15, 212);
    assert(vert.phase === 'cancelled', `vertical scroll did not cancel: ${vert.phase}`);
    assert(finishDrawerGesture(vert, 80, 220).nextOpen === false, 'cancelled vertical scroll still opened drawer');

    // Valid edge swipe tracks finger and commits open when >=40px and ratio >=1.2.
    let openSwipe = beginDrawerGesture(baseOpen);
    openSwipe = updateDrawerGesture(openSwipe, 24, 202);
    assert(openSwipe.phase === 'dragging', 'valid horizontal move did not commit');
    const off = drawerDragOffsetPx(openSwipe, 300);
    assert(off === -288 && Math.abs(drawerDragProgress(off, 300) - 0.04) < 0.001, `drag offset ${off}`);
    const opened = finishDrawerGesture(openSwipe, 68, 210);
    assert(opened.nextOpen === true && opened.committed === true, JSON.stringify(opened));

    // Ratio failure at release (<1.2) snaps back closed.
    const steep = finishDrawerGesture(openSwipe, 56, 240);
    assert(steep.nextOpen === false && steep.committed === true, `steep drag opened: ${JSON.stringify(steep)}`);

    // Short committed drag (<40px) snaps back closed (never half-open).
    const shortDrag = finishDrawerGesture(openSwipe, 40, 200);
    assert(shortDrag.nextOpen === false && shortDrag.committed === true, `short drag opened: ${JSON.stringify(shortDrag)}`);

    // Mirror leftward swipe closes an open drawer; vertical swipe cancels for list scroll.
    const baseClose = { ...baseOpen, startX: 220, drawerOpen: true, inDrawerOrScrim: true };
    assert(beginDrawerGesture({ ...baseClose, inDrawerOrScrim: false }) === null, 'close armed outside drawer/scrim');
    const closeVert = updateDrawerGesture(beginDrawerGesture(baseClose), 218, 214);
    assert(closeVert.phase === 'cancelled', 'vertical scroll in open drawer did not cancel');
    let closeSwipe = updateDrawerGesture(beginDrawerGesture(baseClose), 205, 201);
    assert(closeSwipe.phase === 'dragging' && drawerDragOffsetPx(closeSwipe, 300) === -15, 'close drag offset');
    const closed = finishDrawerGesture(closeSwipe, 160, 205);
    assert(closed.nextOpen === false && closed.committed === true, JSON.stringify(closed));
    const abortClose = finishDrawerGesture(closeSwipe, 195, 200);
    assert(abortClose.nextOpen === true && abortClose.committed === true, 'short close did not snap open');

    return `edge=${DRAWER_EDGE_ZONE_PX}px commit=${DRAWER_COMMIT_DISTANCE_PX}px travel=${DRAWER_TRAVEL_THRESHOLD_PX}px ratio=${DRAWER_HORIZONTAL_RATIO}`;
  });
  await check('F16', 'human vs agent turns: subtle wash + 1px ink-3 left rule, bare agent, AA >=4.5:1 both themes', async () => {
    assert(paperVars['--user-turn-bg'] && paperVars['--user-turn-bg'] !== paperVars['--paper'], 'paper --user-turn-bg missing or identical to paper');
    assert(nightVars['--user-turn-bg'] && nightVars['--user-turn-bg'] !== nightVars['--paper'], 'night --user-turn-bg missing or identical to paper');

    const userRow = cssRule('.msg-row--user');
    const agentRow = cssRule('.msg-row--assistant');
    assert(/background\s*:\s*var\(--user-turn-bg\)/.test(userRow), `user row wash missing: ${userRow}`);
    assert(/border-left\s*:\s*1px\s+solid\s+var\(--ink-3\)/.test(userRow), `user row 1px ink-3 left rule missing: ${userRow}`);
    assert(/border-top\s*:\s*0\b/.test(userRow) && /border-right\s*:\s*0\b/.test(userRow) && /border-bottom\s*:\s*0\b/.test(userRow), 'user row must not be a bordered box');
    assert(/border-radius\s*:\s*0\b/.test(userRow) && /box-shadow\s*:\s*none\b/.test(userRow), 'user row must have no radius or shadow');
    assert(/background\s*:\s*transparent\b/.test(agentRow), `agent row must stay bare paper: ${agentRow}`);

    const summary = [];
    for (const [name, v] of [['paper', paperVars], ['night', nightVars]]) {
      const surfaces = [
        ['user', v['--user-turn-bg']],
        ['agent', v['--paper']],
      ];
      const mins = [];
      for (const [surf, bg] of surfaces) {
        for (const [role, fg] of [['ink', v['--ink']], ['ink2', v['--ink-2']], ['ink3', v['--ink-3']]]) {
          const r = contrastRatio(fg, bg);
          assert(r >= MIN_TEXT_CONTRAST, `${name} ${surf} ${role} on ${bg}: ${r.toFixed(2)}:1 < ${MIN_TEXT_CONTRAST}:1`);
          if (role === 'ink' || role === 'ink2') mins.push(`${surf}-${role}=${r.toFixed(2)}`);
        }
      }
      summary.push(`${name}(${v['--user-turn-bg']} vs ${v['--paper']}): ${mins.join(' ')}`);
    }
    return summary.join(' | ');
  });
  await check('F17', 'working mask: hides pre-answer thinking/tools, clears on first answer char, per-chat state', async () => {
    const baseMsg = { id: 'm1', role: 'assistant', createdAt: new Date(), parts: [], isStreaming: true };
    // Empty streaming turn -> masked.
    assert(analyzeWorkMask(baseMsg).shouldMask === true, 'empty streaming turn was not masked');
    // Unclosed <think> / closed <think> with only whitespace / partial `<th` prefix -> masked.
    const thinkOnly = analyzeWorkMask({ ...baseMsg, parts: [{ kind: 'text', id: 't1', text: '<think>planning steps' }] });
    assert(thinkOnly.shouldMask === true && thinkOnly.thinkingText === 'planning steps', JSON.stringify(thinkOnly));
    const thinkClosed = analyzeWorkMask({ ...baseMsg, parts: [{ kind: 'text', id: 't1', text: '<think>done</think>\n  ' }] });
    assert(thinkClosed.shouldMask === true && thinkClosed.thinkingText === 'done', JSON.stringify(thinkClosed));
    assert(splitStreamingText('<th').answer === '' && splitStreamingText('<think').answer === '', 'partial think tag leaked');
    // Protocol tool fence streaming -> masked.
    assert(splitStreamingText('```json\n{"tool":"shell","command":"uname"}').isToolFenceOnly === true, 'json tool fence not masked');
    assert(splitStreamingText('```sh\nuname -a').isToolFenceOnly === true, 'sh tool fence not masked');
    // Non-tool python code block -> NOT masked.
    assert(splitStreamingText('```python\nprint(1)\n```').answer.includes('print(1)'), 'python code answer delayed');
    // Running & completed tool cards with no trailing answer -> masked & hidden inside disclosure.
    const okTool = { kind: 'tool', id: 'c1', tool: { id: 'c1', command: 'uname', status: 'ok', exitCode: 0, output: 'Linux', approval: 'approve', autoRun: false } };
    const pendingTool = { kind: 'tool', id: 'c2', tool: { id: 'c2', command: 'uname', status: 'pending', exitCode: null, output: '', approval: 'pending', autoRun: false } };
    const afterTool = analyzeWorkMask({ ...baseMsg, parts: [okTool] });
    assert(afterTool.shouldMask === true && afterTool.hiddenParts.length === 1, JSON.stringify(afterTool));
    // Pending tool card stays visible outside collapsed disclosure so approvals are never blocked.
    const withPending = analyzeWorkMask({ ...baseMsg, parts: [pendingTool] });
    assert(withPending.shouldMask === true && withPending.pendingToolParts.length === 1, JSON.stringify(withPending));
    // First token of final answer drops the animated mask while keeping tools/thinking under THINKING >.
    const answerAfterThink = analyzeWorkMask({ ...baseMsg, parts: [okTool, { kind: 'text', id: 't2', text: '<think>ok</think>\nThe kernel is Linux.' }] });
    assert(
      answerAfterThink.shouldMask === false &&
        answerAfterThink.hasFinalAnswer === true &&
        answerAfterThink.hasWork === true &&
        answerAfterThink.hiddenParts.length === 1 &&
        answerAfterThink.thinkingText === 'ok',
      JSON.stringify(answerAfterThink),
    );
    assert(stripThinkingForDisplay('<think>secret</think>\nVisible.') === 'Visible.', 'display leaked <think>');
    // Plain streaming prose drops mask on token 1 (zero delay) and needs no THINKING > row.
    const plainStream = analyzeWorkMask({ ...baseMsg, parts: [{ kind: 'text', id: 't1', text: 'Hello' }] });
    assert(plainStream.shouldMask === false && plainStream.hasWork === false, JSON.stringify(plainStream));
    // Settled turn with tool/thinking keeps them collapsed under THINKING > (never re-expands bare); plain settled turn has no work row.
    const settledWithTool = analyzeWorkMask({ ...baseMsg, isStreaming: false, parts: [okTool, { kind: 'text', id: 't2', text: '<think>done</think>\nSummary.' }] });
    assert(
      settledWithTool.shouldMask === false &&
        settledWithTool.hasWork === true &&
        settledWithTool.hiddenParts.length === 1 &&
        settledWithTool.thinkingText === 'done',
      JSON.stringify(settledWithTool),
    );
    const settledPlain = analyzeWorkMask({ ...baseMsg, isStreaming: false, parts: [{ kind: 'text', id: 't1', text: 'Plain answer.' }] });
    assert(settledPlain.shouldMask === false && settledPlain.hasWork === false, JSON.stringify(settledPlain));
    assert(formatElapsedSeconds(1000, 4200) === '3s' && formatElapsedSeconds(5000, 4000) === '0s', 'elapsed formatting');
    // Per-chat in-memory state only (never persisted to localStorage); bare tool parts suppressed in MessagePrimitive.Parts.
    assert(appTsx.includes('thinkingOpenByChat') && !storageTs.toLowerCase().includes('thinking'), 'thinking disclosure state must be per-chat and non-persisted');
    assert(chatThreadTsx.includes('aria-expanded={thinkingOpen}') && chatThreadTsx.includes('work-mask__toggle') && chatThreadTsx.includes('HiddenToolPart'), 'THINKING disclosure / HiddenToolPart missing');
    return 'masks pre-answer · stays collapsed post-answer & settled · pending approval visible · per-chat non-persisted';
  });
  await check('F18', 'working ASCII figure: 8 fps, 3x13 pure ASCII, deterministic, textContent-only, reduced-motion hold', async () => {
    assert(WORKING_FPS === 8 && WORKING_ROWS === 3 && WORKING_COLS === 13, 'working figure dimensions/fps mismatch');
    const f0 = workingFigure(0);
    const f0Again = workingFigure(0);
    const f4 = workingFigure(4);
    const fWrap = workingFigure(WORKING_PERIOD_FRAMES);
    assert(f0 === f0Again && f0 === fWrap, 'workingFigure not deterministic or periodic');
    const rows = f0.split('\n');
    const allowed = new Set([...HALFTONE_RAMP]);
    assert(rows.length === WORKING_ROWS && rows.every((r) => r.length === WORKING_COLS), `grid shape: ${rows.length}x${rows[0]?.length}`);
    assert(rows.every((r) => [...r].every((ch) => allowed.has(ch))), 'workingFigure used non-ASCII / off-ramp glyph');
    const changed = [...f0].filter((ch, i) => ch !== '\n' && ch !== f4[i]).length;
    assert(changed >= 12, `too few cells changed over 500ms: ${changed}`);
    assert(asciiTsx.includes('export const WorkingFigure') && asciiTsx.includes('preRef.current.textContent = workingFigure('), 'WorkingFigure must update via textContent');
    assert(!/requestAnimationFrame\s*\(|getContext\s*\(\s*['"]webgl/i.test(asciiTsx), 'Ascii.tsx violated motion budget');
    assert(/\.work-mask__toggle/.test(stylesCss.slice(stylesCss.lastIndexOf('@media (prefers-reduced-motion: reduce)'))), 'work-mask toggle missing from reduced-motion rule');
    return `${WORKING_ROWS}x${WORKING_COLS} @ ${WORKING_FPS}fps · ${changed}/${WORKING_ROWS * WORKING_COLS} cells change in 500ms · textContent-only`;
  });
  await check('F19', 'turns: the question reads at body size, and so does the inline edit box', async () => {
    const userBody = cssRule('.msg-bubble--user');
    const agentBody = cssRule('.msg-bubble--assistant');
    const uSize = pxVal(userBody, 'font-size');
    const aSize = pxVal(agentBody, 'font-size');
    assert(uSize !== null && aSize !== null, 'a turn bubble has no font-size');
    assert(Math.abs(uSize - aSize) <= 0.5, `question ${uSize}px vs answer ${aSize}px`);
    assert(!/font-size\s*:\s*[23]\dpx/.test(userBody), `a headline size survived for the question: ${userBody}`);
    assert(!/letter-spacing\s*:\s*-\d/.test(userBody), 'the question still tracks tight');
    const editSize = pxVal(cssRule('.edit-composer__input'), 'font-size');
    assert(editSize !== null && Math.abs(editSize - aSize) <= 0.5, `inline edit reads ${editSize}px against ${aSize}px`);
    return `question ${uSize}px = answer ${aSize}px · inline edit ${editSize}px`;
  });
  await check('F20', 'embedded page: reserves no status-bar inset above its header row, standalone untouched', async () => {
    const topbar = cssRule('.topbar');
    assert(/padding-top\s*:\s*max\(0px,\s*var\(--inset-top\)\)/.test(topbar), `the header does not read --inset-top: ${topbar}`);
    assert(!/env\(safe-area-inset-top\)/.test(topbar), 'the header still reserves env(safe-area-inset-top) itself');
    assert(/--host-inset-top\s*:\s*env\(safe-area-inset-top/.test(stylesCss), 'the page has no --host-inset-top input');
    assert(/:root\s*\{[^}]*--inset-top\s*:\s*var\(--host-inset-top\)/.test(stylesCss), '--inset-top does not default to the host inset');
    const embedRule = cssRule(":root[data-embed='1']");
    assert(/--inset-top\s*:\s*0px/.test(embedRule), `the embedded marker does not zero the top inset: ${embedRule}`);
    const embedTs = readFileSync(join(webDir, 'src', 'lib', 'embed.ts'), 'utf8');
    const mainTsx = readFileSync(join(webDir, 'src', 'main.tsx'), 'utf8');
    assert(/export function markEmbeddedRoot/.test(embedTs), 'lib/embed.ts has no markEmbeddedRoot()');
    assert(/markEmbeddedRoot\(\)/.test(mainTsx), 'main.tsx does not mark the root at boot');
    return 'header reads --inset-top · embedded marker zeroes it · root marked at boot';
  });
  await check('F21', 'streaming speech: first chunk is 10-16 words and lands before the last token', async () => {
    const answer =
      'Checking the disk is the first step and it takes two commands. ' +
      'Run df -h to see every mount and its free space. ' +
      'Then du -sh sorts the biggest folders for you, before you delete anything at all.';
    const speech = new StreamingSpeech();
    const chunks = [];
    const deltas = answer.match(/[\s\S]{1,9}/g) ?? [];
    let firstAt = -1;
    deltas.forEach((delta, i) => {
      const got = speech.push(delta);
      if (got.length > 0 && firstAt < 0) firstAt = i;
      chunks.push(...got);
    });
    chunks.push(...speech.finish());
    assert(chunks.length >= 3, `chunks: ${JSON.stringify(chunks)}`);
    const words = chunks[0].split(/\s+/).length;
    assert(words >= 10 && words <= 16, `first chunk ${words} words: ${chunks[0]}`);
    assert(chunks[0] === 'Checking the disk is the first step and it takes two commands.', `first chunk: ${chunks[0]}`);
    assert(firstAt >= 0 && firstAt < deltas.length - 1, `first chunk at delta ${firstAt + 1}/${deltas.length}`);
    return `first chunk ${words} words at delta ${firstAt + 1}/${deltas.length} · ${chunks.length} chunks`;
  });
  await check('F22', 'streaming speech: every word once, none lost - chunks concatenate to the speakable text', async () => {
    // minChunks reflects the chunk rules: the table answer is nine words, so it is spoken once.
    const answers = [
      ['Two commands cover it:\n\n1. `df -h` shows free space per mount\n2. `du -sh ~/*` finds the biggest folders\n\n**Tip:** sort by size before deleting anything.', 2],
      ['Usage summary:\n\n| Mount | Used |\n| --- | --- |\n| / | 41% |\n\nEverything is within budget, so carry on.', 1],
      [Array.from({ length: 30 }, (_, i) => `Sentence number ${i + 1} keeps going for a while.`).join(' '), 5],
    ];
    for (const [answer, minChunks] of answers) {
      const speech = new StreamingSpeech();
      const chunks = [];
      for (const delta of answer.match(/[\s\S]{1,7}/g) ?? []) chunks.push(...speech.push(delta));
      chunks.push(...speech.finish());
      const joined = chunks.join(' ').replace(/\s+/g, ' ').trim();
      const settled = extractSpeakableText(answer);
      assert(joined === settled, `concat != settled:\n spoken: ${joined}\n settled: ${settled}`);
      assert(chunks.length >= minChunks, `chunks: ${chunks.length} < ${minChunks}`);
    }
    // The settled helper and the streaming class share the stripper, so a turn spoken at settle is
    // word-for-word the turn spoken while it streamed.
    const bridged = [];
    globalThis.OmdroidVoice = {
      available: () => '1',
      start() {},
      stop() {},
      speak(text) {
        bridged.push(text);
      },
      stopSpeaking() {},
    };
    try {
      const parts = [{ kind: 'text', id: 'p0', text: answers[0][0] }];
      const settledChunks = speakFinalAnswer(parts);
      const raw = finalAnswerRawFromParts(parts);
      const streamed = new StreamingSpeech();
      const streamedChunks = [];
      for (const delta of raw.match(/[\s\S]{1,5}/g) ?? []) streamedChunks.push(...streamed.push(delta));
      streamedChunks.push(...streamed.finish());
      // Boundaries may land differently (one push vs a delta stream); the words must not.
      const words = (chunks) => chunks.join(' ').replace(/\s+/g, ' ').trim();
      assert(words(settledChunks) === words(streamedChunks), `settled != streamed:\n ${words(settledChunks)}\n ${words(streamedChunks)}`);
      assert(words(bridged) === words(streamedChunks), 'the bridge did not receive the streamed chunks');
    } finally {
      delete globalThis.OmdroidVoice;
    }
    return '3 answers: concat == settled · settled == streamed · no dup, no loss';
  });
  await check('F23', 'streaming speech: a fenced block and a URL mid-answer are never read out', async () => {
    const answer = [
      'The logs live at https://example.com/logs/today and the runbook is [the handbook](https://example.com/handbook).',
      '',
      '```sh',
      'ls -la /var/log',
      'tail -n 20 /var/log/syslog',
      '```',
      '',
      'Nothing else to see here.',
    ].join('\n');
    const speech = new StreamingSpeech();
    const chunks = [];
    for (const delta of answer.match(/[\s\S]{1,8}/g) ?? []) chunks.push(...speech.push(delta));
    chunks.push(...speech.finish());
    const joined = chunks.join(' ');
    for (const forbidden of ['https://', 'example.com', 'ls -la', 'tail -n', '```']) {
      assert(!joined.includes(forbidden), `spoke "${forbidden}": ${joined}`);
    }
    assert(joined.includes('The logs live at') && joined.includes('the handbook'), `prose lost: ${joined}`);
    assert(joined.includes('Nothing else to see here.'), `prose lost: ${joined}`);
    return `fence + URL silent · "${joined}"`;
  });
  await check('F24', 'streaming speech: a mic tap stops the queue; a code-only answer is silent', async () => {
    const spoken = [];
    const bridge = {
      available: () => '1',
      started: 0,
      start() {
        this.started += 1;
      },
      stop() {},
      speak(text) {
        spoken.push(text);
      },
      stopSpeaking() {},
    };
    globalThis.OmdroidVoice = bridge;
    try {
      const session = startStreamingSpeech();
      session.feed('Checking the disk is the first step and it takes two commands. Run df -h to see');
      const beforeTap = spoken.length;
      assert(beforeTap >= 1, `nothing spoken before the tap: ${JSON.stringify(spoken)}`);
      // A mic tap is stopSpeaking(): the queued chunks and the pending buffer both die.
      assert(startListening() === true && bridge.started === 1, 'the mic did not start');
      session.feed(' every mount and its free space. Then du -sh sorts the biggest folders for you.');
      session.finish();
      assert(spoken.length === beforeTap, `spoke after the mic tap: ${JSON.stringify(spoken)}`);
      assert(activeStreamingSpeech() === null, 'the session outlived the mic tap');

      const codeOnly = [
        '```sh',
        'df -h / /sdcard',
        'du -sh ~/*',
        '```',
        '',
        '| Mount | Used |',
        '| --- | --- |',
        '| / | 41% |',
      ].join('\n');
      const silence = new StreamingSpeech();
      const spokenSilence = [];
      for (const delta of codeOnly.match(/[\s\S]{1,6}/g) ?? []) spokenSilence.push(...silence.push(delta));
      spokenSilence.push(...silence.finish());
      assert(spokenSilence.length === 0, `code-only answer spoke: ${JSON.stringify(spokenSilence)}`);
      return `tap silenced ${beforeTap} chunk(s) and the pending buffer · code-only silent`;
    } finally {
      delete globalThis.OmdroidVoice;
      stopSpeaking();
    }
  });
  await check('V1', 'voice: no bridge -> unavailable, start/speak are no-ops, nothing throws', async () => {
    assert(isVoiceAvailable() === false, 'reported available without a bridge');
    assert(startListening() === false, 'startListening() claimed to start');
    assert(speakText('hello') === false, 'speakText() claimed to speak');
    stopListening();
    stopSpeaking();
    return 'available=0 start=0 speak=0';
  });
  await check('V2', 'voice: one emit function fans out every documented event and drops junk', async () => {
    const seen = [];
    const bridge = {
      started: 0,
      spoken: [],
      available: () => '1',
      start() {
        this.started += 1;
      },
      stop() {},
      speak(text) {
        this.spoken.push(text);
      },
      stopSpeaking() {},
    };
    globalThis.OmdroidVoice = bridge;
    const off = subscribeVoice((event) => seen.push(event));
    assert(isVoiceAvailable() === true, 'available()=1 read as unavailable');
    assert(startListening() === true && bridge.started === 1, 'start did not reach the bridge');
    assert(speakText('  read this  ') === true && bridge.spoken.join('|') === 'read this', `speak: ${JSON.stringify(bridge.spoken)}`);
    const emit = globalThis.__omdroidVoiceEmit;
    assert(typeof emit === 'function', 'the page emit function was not installed');
    for (const frame of [
      { type: 'partial', text: 'hel' },
      { type: 'final', text: 'hello there' },
      { type: 'level', db: 4.5 },
      { type: 'error', code: 7, message: 'no speech' },
      { type: 'end' },
      { type: 'speakStart' },
      { type: 'speakDone' },
    ]) {
      emit(JSON.stringify(frame));
    }
    emit('{not json');
    emit(JSON.stringify({ type: 'subscribe', text: 'nope' }));
    off();
    emit(JSON.stringify({ type: 'final', text: 'after unsubscribe' }));
    const order = seen.map((e) => e.type).join(',');
    assert(order === 'partial,final,level,error,end,speakStart,speakDone', `fan-out: ${order}`);
    assert(seen[1].text === 'hello there', `final text: ${seen[1].text}`);
    assert(seen[2].db === 4.5, `level db: ${seen[2].db}`);
    assert(voiceErrorMessage(seen[3]).includes('No speech heard'), voiceErrorMessage(seen[3]));
    delete globalThis.OmdroidVoice;
    return `7 events in order, 2 junk frames dropped, unsubscribe held`;
  });
  await check('V3', 'speech chunks: sentences at enders, markdown stripped, tail flushed', async () => {
    const chunker = new SpeechChunker();
    const spoken = [];
    for (const token of ['Two commands cover it. ', 'Use **df -h** first. ', 'Then `du -sh` per folder']) {
      spoken.push(...chunker.add(token));
    }
    assert(spoken.length === 2, `mid-stream chunks: ${JSON.stringify(spoken)}`);
    assert(spoken[0] === 'Two commands cover it.', spoken[0]);
    assert(spoken[1] === 'Use df -h first.', spoken[1]);
    const tail = chunker.flush();
    assert(tail.length === 1 && tail[0] === 'Then du -sh per folder', JSON.stringify(tail));
    assert(chunker.flush().length === 0, 'flush() repeated');
    const long = new SpeechChunker();
    const parts = long.add(`${'word '.repeat(120)}.`);
    assert(parts.length >= 2 && parts.every((p) => p.length <= 300), `long sentence -> ${parts.map((p) => p.length)}`);
    return `${spoken.length} sentence chunks + tail "${tail[0]}"; 600 B sentence -> ${parts.length} chunks`;
  });
  await check('V4', 'speakable text: strips thinking, fenced code, markdown & links; code/tool-only -> empty', async () => {
    const complex = [
      '<think>Secret chain of thought about uname.</think>',
      '## Disk Status',
      'The **root** volume is healthy.',
      '',
      '```bash',
      'df -h / /sdcard',
      'echo "never read code"',
      '```',
      '',
      '~~~python',
      'print("tilde fence neither")',
      '~~~',
      '',
      '| Mount | Used |',
      '| --- | --- |',
      '| / | 41% |',
      '',
      'Check [the docs](https://example.com/guide) or run `df -h` for `disk_usage_mb` details and _clean_ prose.',
      '![chart](https://example.com/chart.png)',
    ].join('\n');
    const cleaned = extractSpeakableText(complex);
    assert(cleaned.includes('Disk Status') && cleaned.includes('The root volume is healthy.'), cleaned);
    assert(cleaned.includes('Check the docs or run df -h for disk_usage_mb details and clean prose.'), cleaned);
    for (const forbidden of ['Secret chain', 'df -h / /sdcard', 'never read code', 'tilde fence', 'https://', '```', '~~~', '**', '|']) {
      assert(!cleaned.includes(forbidden), `speakable text leaked "${forbidden}": ${cleaned}`);
    }
    assert(extractSpeakableText('leading template reasoning\n</think>\nFinal answer.') === 'Final answer.', 'leading </think> leaked');
    assert(extractSpeakableText('Hello.<think>unclosed thinking') === 'Hello.', 'unclosed <think> leaked');
    assert(extractSpeakableText('```sh\necho only-code\n```') === '', 'code-only message spoke text');
    assert(extractSpeakableText('<think>only thinking</think>') === '', 'thinking-only message spoke text');

    const toolOnly = [{ kind: 'tool', id: 't1', tool: { id: 't1', command: 'uname', status: 'ok', exitCode: 0, output: 'Linux', approval: 'approve', autoRun: false } }];
    assert(speakableAnswerFromParts(toolOnly) === '', 'tool-only turn spoke text');
    const multiStep = [
      { kind: 'text', id: 'p0', text: 'Pre-tool narration that must not be read.' },
      toolOnly[0],
      { kind: 'notice', id: 'n1', text: 'Quiet notice that must not be read.' },
      { kind: 'text', id: 'p1', text: '<think>More thinking</think>\nOnly the **final** answer.\n```sh\nrm -rf /nope\n```' },
    ];
    assert(speakableAnswerFromParts(multiStep) === 'Only the final answer.', speakableAnswerFromParts(multiStep));
    return 'thinking/fences/urls/tools stripped · snake_case preserved · code-only & tool-only silent';
  });
  await check('V5', 'final-only speech & guarded setWorking: reasoning + tool stream speaks only final answer', async () => {
    // Structural check: App.tsx must not speak per token and must wrap streaming in setVoiceWorking.
    const onEventSlice = appTsx.slice(appTsx.indexOf('onEvent: (ev) => {'), appTsx.indexOf('setEngineOnline(true)'));
    assert(!/speakText|chunker|speakFinalAnswer/.test(onEventSlice), 'App.tsx still speaks inside onEvent token loop');
    assert(appTsx.includes('setVoiceWorking(true)') && appTsx.includes('setVoiceWorking(false)'), 'App.tsx missing setVoiceWorking(true/false)');
    // Speech now streams from the thread: the app marks the turn and never speaks a settled
    // message itself, and ChatThread starts, feeds and finishes the session.
    assert(!appTsx.includes('speakFinalAnswer('), 'App.tsx still speaks the settled answer itself');
    assert(appTsx.includes('setSpeakAnswer(speakTurn)'), 'App.tsx does not mark the turn as spoken');
    assert(chatThreadTsx.includes('startStreamingSpeech('), 'ChatThread does not start the streaming speech');
    assert(chatThreadTsx.includes('.feed(answerText)'), 'ChatThread does not feed the streamed answer');
    assert(chatThreadTsx.includes('.finish()'), 'ChatThread does not finish the streaming speech at settle');

    // Absent bridge & older bridge without setWorking must never throw.
    delete globalThis.OmdroidVoice;
    setVoiceWorking(true);
    setVoiceWorking(false);
    globalThis.OmdroidVoice = { available: () => '1', start() {}, stop() {}, speak() {}, stopSpeaking() {} };
    setVoiceWorking(true);
    setVoiceWorking(false);

    // Full bridge: run a real proxy+stub stream with reasoning + tool result + code block + link.
    const workingLog = [];
    const spokenLog = [];
    let spokenDuringStream = 0;
    let streaming = false;
    globalThis.OmdroidVoice = {
      available: () => '1',
      start() {},
      stop() {},
      speak(text) {
        if (streaming) spokenDuringStream += 1;
        spokenLog.push(text);
      },
      stopSpeaking() {},
      setWorking(v) {
        workingLog.push(Boolean(v));
      },
    };
    try {
      streaming = false;
      setVoiceWorking(true);
      const ctx = await turn(
        { prompt: 'voice-final-only', agent: true },
        { onRequest: (ev, c) => decide(c, ev.id, 'approve') },
      );
      const textParts = (ctx.live.message.parts ?? []).filter((p) => p.kind === 'text');
      const preAnswer = textParts.length > 1 ? textParts[0].text : '';
      const fullRaw = textParts.map((p) => p.text).join('\n\n');

      // The reasoning phase speaks nothing, even fed through the streaming path.
      const session = startStreamingSpeech();
      if (preAnswer) session.feed(preAnswer);
      assert(spokenLog.length === 0 && spokenDuringStream === 0, `spoke during reasoning: ${JSON.stringify(spokenLog)}`);

      // The answer phase speaks as it streams: chunks arrive before the answer is complete.
      streaming = true;
      let fed = preAnswer;
      for (const piece of fullRaw.slice(preAnswer.length).match(/[\s\S]{1,9}/g) ?? []) {
        fed += piece;
        session.feed(fed);
      }
      const tailChunks = session.finish();
      streaming = false;
      setVoiceWorking(false);
      assert(spokenDuringStream > 0, 'no chunk spoke while the answer was streaming');

      const joined = spokenLog.join(' ');
      assert(workingLog.length === 2 && workingLog[0] === true && workingLog[1] === false, `workingLog=${JSON.stringify(workingLog)}`);
      // The live answer is ten words in two sentences: the first sentence ends too early, so the
      // single chunk goes at the second sentence's end — the chunked case is F21's longer answer.
      assert(spokenLog.length === session.spoken.length && spokenLog.length >= 1, `chunks=${JSON.stringify(spokenLog)}`);
      assert(tailChunks.length === 0, `unexpected tail chunks: ${JSON.stringify(tailChunks)}`);
      assert(joined === 'The system is healthy. See status docs or run uptime.', `spoken="${joined}"`);
      for (const bad of ['Internal reasoning', 'summarize cleanly', 'kernel-raw-output-42', 'never-speak-this-code', 'https://']) {
        assert(!joined.includes(bad), `final speech leaked "${bad}": ${joined}`);
      }
      return `working=[true,false] · reasoning silent · streamed ${spokenLog.length} chunk(s) · final="${joined}"`;
    } finally {
      delete globalThis.OmdroidVoice;
    }
  });
  // ---- r21: the hold before sending, the transcript merge, voice-to-voice mode and the meter ----
  await check('H1', `hold: a final arms ${HOLD_MS} ms, commits once on expiry, never before`, async () => {
    const t0 = 1_000_000;
    let state = armHold(emptyHold(), 'which kernel is this phone running', t0);
    assert(HOLD_MS === 2200, `HOLD_MS=${HOLD_MS}`);
    assert(!shouldCommit(state, t0), 'committed the instant the final arrived');
    assert(!shouldCommit(state, t0 + HOLD_MS - 1), 'committed before the window closed');
    assert(shouldCommit(state, t0 + HOLD_MS), 'did not commit when the window closed');
    assert(countdownLabel(state, t0) === 'sending in 2 s', `countdown at arm: ${countdownLabel(state, t0)}`);
    assert(countdownLabel(state, t0 + 1800) === 'sending in 1 s', `countdown near expiry: ${countdownLabel(state, t0 + 1800)}`);
    const first = commitHold(state);
    state = first.state;
    assert(first.text === 'which kernel is this phone running', first.text);
    assert(!shouldCommit(state, t0 + HOLD_MS + 10_000), 'committed twice');
    assert(state.seq === 1, `seq ${state.seq}`);
    return `armed ${HOLD_MS} ms · silent until expiry · one commit`;
  });
  await check('H2', 'hold: a partial resets the window and extends the transcript (the thinking pause)', async () => {
    const t0 = 2_000_000;
    let state = armHold(emptyHold(), 'how much disk space is left', t0);
    state = noteSpeech(state, 'on the data partition', t0 + 1500);
    assert(!shouldCommit(state, t0 + HOLD_MS), 'the old deadline still committed after new speech');
    assert(shouldCommit(state, t0 + 1500 + HOLD_MS), 'the reset window never committed');
    const first = commitHold(state);
    assert(
      first.text === 'how much disk space is left on the data partition',
      `reset transcript: ${JSON.stringify(first.text)}`,
    );
    const kept = cancelHold(state);
    assert(kept.text === '' && kept.partial === '' && kept.deadline === 0, 'Keep listening kept the transcript');
    // A partial that never became a final is not a finished thought.
    const dropped = dropPartial(noteSpeech(armHold(emptyHold(), 'run df', t0), 'minus h', t0 + 100));
    assert(heldText(dropped) === 'run df', `a dropped partial leaked: ${heldText(dropped)}`);
    return `deadline reset +${HOLD_MS} ms after the partial · "${first.text}"`;
  });
  await check('H3', 'hold: sendOnFinal:false arms no timer, so nothing ever auto-commits', async () => {
    const t0 = 3_000_000;
    let state = armHold(emptyHold(), 'what changed in the launcher', t0, HOLD_MS, false);
    assert(countdownLabel(state, t0) === null, 'a countdown rendered with auto-send off');
    assert(!shouldCommit(state, t0 + HOLD_MS * 100), 'auto-committed with sendOnFinal off');
    state = armHold(state, 'since the last release', t0 + 100, HOLD_MS, false);
    assert(
      heldText(state) === 'what changed in the launcher since the last release',
      `transcript with auto off: ${heldText(state)}`,
    );
    const manual = commitHold(state);
    assert(manual.text === 'what changed in the launcher since the last release', manual.text);
    return 'no timer, no countdown, transcript kept, explicit commit works';
  });
  await check('H4', 'transcript merge: the re-emitted tail collapses once; short overlaps and case are safe', async () => {
    const cases = [
      [
        'which kernel is this phone running',
        'this phone running a custom build',
        'which kernel is this phone running a custom build',
      ],
      ['check the disk', 'Check The Disk usage', 'check the disk usage'],
      // A two-word overlap is under the contract's three-word floor: kept, not guessed at.
      ['free space on data', 'on data and cache', 'free space on data on data and cache'],
      ['one two three four', 'two three four five', 'one two three four five'],
      ['', 'first words here', 'first words here'],
      ['only previous', '', 'only previous'],
    ];
    for (const [prev, next, want] of cases) {
      const got = mergeTranscript(prev, next);
      assert(got === want, `merge(${JSON.stringify(prev)}, ${JSON.stringify(next)}) = ${JSON.stringify(got)}`);
    }
    return `${cases.length} merges · repeated tail stripped once, no word doubled`;
  });
  await check('H5', 'voice mode: composer hidden, dock+meter shown, survives every bridge event', async () => {
    const on = voiceModeChrome(true);
    const off = voiceModeChrome(false);
    assert(on.composerVisible === false && on.dockVisible === true && on.meterVisible === true, JSON.stringify(on));
    assert(off.composerVisible === true && off.dockVisible === false && off.meterVisible === false, JSON.stringify(off));
    for (const type of ['partial', 'final', 'level', 'end', 'error', 'speakStart', 'speakDone']) {
      assert(voiceModeSurvives(type), `the mode dropped on ${type}`);
    }
    assert(!voiceModeSurvives('exit'), 'the mode control does not leave the mode');
    return 'composer hidden · dock+meter shown · 7 events survive, exit leaves';
  });
  await check('H6', 'voice mode: capture reopens after speakDone, not mid-answer or mid-stream', async () => {
    const base = {
      wasSpeaking: true,
      speaking: false,
      listening: false,
      available: true,
      streaming: false,
      error: false,
    };
    assert(shouldResumeCapture({ ...base, modeActive: true, handsFree: false }), 'the mode did not re-arm');
    assert(shouldResumeCapture({ ...base, modeActive: false, handsFree: true }), 'hands-free did not re-arm');
    assert(!shouldResumeCapture({ ...base, modeActive: false, handsFree: false }), 're-armed with neither lever');
    assert(!shouldResumeCapture({ ...base, modeActive: true, handsFree: true, speaking: true }), 're-armed mid-utterance');
    assert(!shouldResumeCapture({ ...base, modeActive: true, handsFree: true, wasSpeaking: false }), 're-armed without speakDone');
    assert(!shouldResumeCapture({ ...base, modeActive: true, handsFree: true, streaming: true }), 're-armed mid-answer');
    assert(!shouldResumeCapture({ ...base, modeActive: true, handsFree: true, listening: true }), 're-armed over live capture');
    assert(shouldResumeCapture({ ...base, modeActive: true, handsFree: true, error: true }), 'the mode gave up after a mic error');
    assert(!shouldResumeCapture({ ...base, modeActive: false, handsFree: true, error: true }), 'hands-free retried through a mic error');
    return 're-arms in mode/hands-free only, after speakDone, never mid-stream';
  });
  await check('L1', 'level meter: >=12 ASCII columns, flat when silent, louder is taller', async () => {
    const flat = meterFrame([]);
    assert(flat.length === METER_COLUMNS && METER_COLUMNS >= 12, `columns ${flat.length}`);
    assert(isFlatFrame(flat), `silent frame is not flat: ${flat}`);
    assert(/^[_]+$/.test(flat), `silent frame is not the floor glyph: ${flat}`);
    const loud = meterFrame([...Array(16).keys()].map((i) => 6 + (i % 4)));
    const quiet = meterFrame([...Array(16).keys()].map((i) => (i % 3 === 0 ? -1 : -2)));
    assert(loud !== quiet, `loud and quiet frames are identical: ${loud}`);
    assert(isFlatFrame(quiet), `a quiet room still shimmered: ${quiet}`);
    assert(!isFlatFrame(loud) && new Set([...loud]).size >= 2, `a loud frame does not move: ${loud}`);
    assert(levelIndex(LEVEL_MAX_DB) === ASCII_RAMP.length - 1 && levelIndex(LEVEL_MIN_DB) === 0, 'ramp ends');
    assert(clampLevel(99) === LEVEL_MAX_DB && clampLevel(-99) === LEVEL_MIN_DB, 'clamp bounds');
    assert(clampLevel(Number.NaN) === LEVEL_MIN_DB, 'NaN is not the floor');
    assert(meterFrame([10], 12).length === 12, 'a column-count override is ignored');
    return `16 columns · silent "${flat.slice(0, 6)}…" · loud "${loud}" · quiet flat`;
  });
  await check('L2', 'level event: the bridge frame carries db and junk is still dropped', async () => {
    const ev = normalizeVoiceEvent({ type: 'level', db: 7.5 });
    assert(ev && ev.type === 'level' && ev.db === 7.5, JSON.stringify(ev));
    assert(normalizeVoiceEvent({ type: 'level', db: 'loud' })?.db === undefined, 'a non-numeric db was kept');
    assert(normalizeVoiceEvent({ type: 'level' }) !== null, 'a level frame without db was dropped');
    assert(normalizeVoiceEvent({ type: 'volume', db: 1 }) === null, 'an unknown event type was accepted');
    return 'level{db} accepted · bad db dropped · unknown types rejected';
  });
  await check('E1', 'Markdown and JSON exports carry the prompt, the command and its output', async () => {
    const chat = await getChat(approveRun.chatId);
    const md = buildMarkdownExport(chat);
    const json = JSON.parse(buildJsonExport(chat));
    assert(md.includes('run-ok') && md.includes('echo verify-ok') && md.includes('verify-ok'), md.slice(0, 200));
    assert(Array.isArray(json.messages) && json.messages.length === chat.messages.length, 'JSON export messages');
    return `md ${md.length} B, json ${json.messages.length} messages`;
  });
}

let crashed = null;
try {
  await main();
} catch (err) {
  crashed = err;
}
cleanup();
const w = [4, 78, 6];
const pad = (s, n) => (s.length > n ? s.slice(0, n - 1) + '…' : s.padEnd(n));
console.log(`\nchat UI checks: proxy=${proxySrc} tool-style=${toolStyle}`);
console.log(`${pad('ID', w[0])} ${pad('Check', w[1])} ${pad('Result', w[2])} Detail`);
for (const r of results) console.log(`${pad(r.id, w[0])} ${pad(r.name, w[1])} ${pad(r.status, w[2])} ${r.detail}`);
const failed = results.filter((r) => r.status === 'FAIL').length;
const passed = results.filter((r) => r.status === 'PASS').length;
const skipped = results.filter((r) => r.status === 'SKIP').length;
if (crashed) console.log(`HARNESS ERROR: ${crashed.stack ?? crashed}`);
console.log(`\n${passed} PASS, ${failed} FAIL, ${skipped} SKIP`);
if (!keep) rmSync(sandbox, { recursive: true, force: true });
else console.log(`sandbox kept at ${sandbox}`);
process.exit(failed || crashed ? 1 : 0);
