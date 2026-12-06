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
} from '../src/lib/timeline.ts';
import {
  applyToolDecisionAccepted,
  applyToolDecisionFailed,
  formatToolStatusLabel,
  markToolDecisionPending,
} from '../src/lib/toolState.ts';
import { buildJsonExport, buildMarkdownExport } from '../src/lib/export.ts';
import { DEFAULT_CHAT_SETTINGS } from '../src/lib/types.ts';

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
