#!/usr/bin/env node
// Screenshots of the built UI in headless Chromium, driven over the DevTools protocol, against
// the real proxy and verify/stub-engine.py. Nothing leaves 127.0.0.1.
//
//   node verify/screens.mjs [--proxy <qwen-demo-server.py>] [--out <dir>] [--browser <path>]
//
// When the proxy has no web/ route (pre-v2), a small front server serves the bundle and
// forwards /api/* to it, so the page stays same-origin either way.

import { spawn } from 'node:child_process';
import { cpSync, createReadStream, existsSync, mkdirSync, mkdtempSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { createServer, request } from 'node:http';
import { createServer as createNetServer } from 'node:net';
import { tmpdir } from 'node:os';
import { dirname, extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { contrastRatio } from '../src/lib/composer.ts';

const here = dirname(fileURLToPath(import.meta.url));
const webDir = resolve(here, '..');
const aiDir = resolve(webDir, '..');
const argv = process.argv.slice(2);
const opt = (name, fallback) => {
  const i = argv.indexOf(name);
  return i >= 0 && i + 1 < argv.length ? argv[i + 1] : fallback;
};
const proxySrc = resolve(opt('--proxy', join(aiDir, 'qwen-demo-server.py')));
const outDir = resolve(opt('--out', join(tmpdir(), 'omdroid-chat-ui-shots')));
const browserBin = opt('--browser', ['/usr/bin/chromium', '/usr/sbin/chromium', '/usr/bin/google-chrome-stable'].find((p) => existsSync(p)));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const children = [];
process.on('exit', () => children.forEach((c) => c.kill('SIGTERM')));
const freePort = () =>
  new Promise((res) => {
    const s = createNetServer();
    s.listen(0, '127.0.0.1', () => {
      const { port } = s.address();
      s.close(() => res(port));
    });
  });
function launch(cmd, args, env, readyRe) {
  return new Promise((res, rej) => {
    const child = spawn(cmd, args, { env: { ...process.env, ...env }, stdio: ['ignore', 'pipe', 'pipe'] });
    children.push(child);
    let log = '';
    const onData = (b) => {
      log += b.toString();
      const m = readyRe && log.match(readyRe);
      if (m) res(m);
    };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => rej(new Error(`${cmd} exited ${code}: ${log.slice(-300)}`)));
    if (!readyRe) res(null);
  });
}
async function waitHttp(url) {
  for (let i = 0; i < 150; i += 1) {
    try {
      const r = await fetch(url);
      await r.arrayBuffer();
      return;
    } catch {
      await sleep(100);
    }
  }
  throw new Error(`no answer from ${url}`);
}

// ---- servers
const sandbox = mkdtempSync(join(tmpdir(), 'omdroid-chat-ui-shots-'));
const home = join(sandbox, 'home');
mkdirSync(join(home, 'models', 'Qwen3.5-9B-MLX-4bit'), { recursive: true });
const sandAi = join(sandbox, 'ai');
mkdirSync(join(sandAi, 'web'), { recursive: true });
cpSync(proxySrc, join(sandAi, 'qwen-demo-server.py'));
cpSync(join(aiDir, 'models.json'), join(sandAi, 'models.json'));
cpSync(join(webDir, 'index.html'), join(sandAi, 'web', 'index.html'));
cpSync(join(webDir, 'assets'), join(sandAi, 'web', 'assets'), { recursive: true });

const stubPort = Number((await launch('python3', [join(here, 'stub-engine.py'), '0'], {}, /listening on (\d+)/))[1]);
const proxyPort = await freePort();
await launch(
  'python3',
  [join(sandAi, 'qwen-demo-server.py'), '--port', String(proxyPort), '--engine', `http://127.0.0.1:${stubPort}`],
  { HOME: home, TENSORFOLD_MODELS_JSON: join(sandAi, 'models.json'), PYTHONDONTWRITEBYTECODE: '1' },
  null,
);
const API = `http://127.0.0.1:${proxyPort}`;
await waitHttp(`${API}/api/status`);

let origin = API;
const servesWeb = (await (await fetch(`${API}/`)).text()).includes('/assets/');
if (!servesWeb) {
  const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css' };
  const front = createServer((req, res) => {
    if (req.url.startsWith('/api/')) {
      const up = request(`${API}${req.url}`, { method: req.method, headers: req.headers }, (r) => {
        res.writeHead(r.statusCode, r.headers);
        r.pipe(res);
      });
      req.pipe(up);
      return;
    }
    const rel = req.url === '/' ? 'index.html' : normalize(req.url.split('?')[0]).replace(/^\/+/, '');
    const file = join(sandAi, 'web', rel);
    if (!file.startsWith(join(sandAi, 'web')) || !existsSync(file) || !statSync(file).isFile()) {
      res.writeHead(404).end();
      return;
    }
    res.writeHead(200, { 'content-type': types[extname(file)] ?? 'application/octet-stream' });
    createReadStream(file).pipe(res);
  });
  const frontPort = await freePort();
  await new Promise((r) => front.listen(frontPort, '127.0.0.1', r));
  origin = `http://127.0.0.1:${frontPort}`;
}

// Seed the sidebar, newest last: the app opens the most recent chat on load.
const post = (path, body) =>
  fetch(API + path, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(body) });
for (const title of ['Shell debugging checklist', 'Python timestamp helper', 'Battery drain on standby']) {
  await (await post('/api/chats', { title })).arrayBuffer();
}
await (await post('/api/chat/stream', { prompt: 'How do I check free disk space?', agent: false })).text();

// ---- browser
const devtools = await launch(
  browserBin,
  [
    '--headless=new',
    '--remote-debugging-port=0',
    `--user-data-dir=${join(sandbox, 'chrome')}`,
    '--no-first-run',
    '--no-default-browser-check',
    '--disable-background-networking',
    '--disable-component-update',
    '--disable-extensions',
    '--disable-sync',
    '--hide-scrollbars',
    '--disable-gpu',
    'about:blank',
  ],
  {},
  /DevTools listening on (ws:\/\/127\.0\.0\.1:(\d+)\/\S+)/,
);
const targets = await (await fetch(`http://127.0.0.1:${devtools[2]}/json/list`)).json();
const ws = new WebSocket(targets.find((t) => t.type === 'page').webSocketDebuggerUrl);
await new Promise((res, rej) => {
  ws.onopen = res;
  ws.onerror = rej;
});
let seq = 0;
const waiting = new Map();
const requests = [];
ws.onmessage = (m) => {
  const msg = JSON.parse(m.data);
  if (msg.method === 'Network.requestWillBeSent') requests.push(msg.params.request.url);
  const w = msg.id && waiting.get(msg.id);
  if (!w) return;
  waiting.delete(msg.id);
  if (msg.error) w.rej(new Error(JSON.stringify(msg.error)));
  else w.res(msg.result);
};
const cdp = (method, params = {}) =>
  new Promise((res, rej) => {
    const id = (seq += 1);
    waiting.set(id, { res, rej });
    ws.send(JSON.stringify({ id, method, params }));
  });
const js = async (expr) => {
  const r = await cdp('Runtime.evaluate', { expression: expr, awaitPromise: true, returnByValue: true });
  if (r.exceptionDetails) throw new Error(`${expr}: ${r.exceptionDetails.text}`);
  return r.result.value;
};
async function until(expr, what, ms = 15000) {
  const t0 = Date.now();
  while (Date.now() - t0 < ms) {
    if (await js(expr)) return;
    await sleep(100);
  }
  throw new Error(`timed out waiting for ${what}`);
}
const click = (sel) => js(`(() => { const el = document.querySelector(${JSON.stringify(sel)}); if (!el) throw new Error('no ${sel}'); el.click(); return true; })()`);
// The title row keeps one overflow control; settings and export live inside its sheet.
async function openMore() {
  await click('button[aria-label="More actions"]');
  await until(`!!document.querySelector('.more-sheet')`, 'more sheet');
}
async function closeMore() {
  await click('button[aria-label="Close more"]');
  await sleep(250);
}
async function type(text) {
  await js(`document.querySelector('textarea[aria-label="Message input"]').focus()`);
  await cdp('Input.insertText', { text });
}
async function clearInput() {
  const len = await js(`(() => {
    const el = document.querySelector('textarea[aria-label="Message input"]');
    if (!el) return 0;
    el.focus();
    el.setSelectionRange(0, el.value.length);
    return el.value.length;
  })()`);
  if (len > 0) {
    await cdp('Input.dispatchKeyEvent', { type: 'keyDown', key: 'Backspace', code: 'Backspace', windowsVirtualKeyCode: 8 });
    await cdp('Input.dispatchKeyEvent', { type: 'keyUp', key: 'Backspace', code: 'Backspace', windowsVirtualKeyCode: 8 });
    await until(`document.querySelector('textarea[aria-label="Message input"]').value === ''`, 'cleared input', 4000);
  }
}
async function blurInput() {
  await js(`(() => { if (document.activeElement && document.activeElement.blur) document.activeElement.blur(); return true; })()`);
}
async function viewport(width, height, scheme) {
  await cdp('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: 2, mobile: width < 900 });
  await cdp('Emulation.setEmulatedMedia', { features: [{ name: 'prefers-color-scheme', value: scheme }] });
  await sleep(300);
}
mkdirSync(outDir, { recursive: true });
const shots = [];
async function shot(name) {
  await sleep(250);
  const { data } = await cdp('Page.captureScreenshot', { format: 'png' });
  const file = join(outDir, `${name}.png`);
  writeFileSync(file, Buffer.from(data, 'base64'));
  shots.push(file);
}

await cdp('Page.enable');
await cdp('Network.enable');
await cdp('Runtime.enable');
// A browser has no native voice bridge. Stand one in before the page loads, so the voice surface
// is driven over the documented contract rather than photographed as absent.
await cdp('Page.addScriptToEvaluateOnNewDocument', {
  source: `window.OmdroidVoice = {
    available: () => '1',
    start() { window.__voiceStarts = (window.__voiceStarts || 0) + 1; },
    stop() {},
    speak(text) {
      window.__spoken = (window.__spoken || []).concat(text);
      const body = document.querySelector('.msg-bubble--streaming .md-body, .msg-row--assistant .md-body');
      window.__spokenLog = (window.__spokenLog || []).concat({
        text: String(text),
        workingActive: Boolean(window.__workingActive),
        maskActive: Boolean(document.querySelector('.work-mask--active')),
        stopButton: Boolean(document.querySelector('.stop-btn')),
        answerChars: body ? (body.textContent || '').length : 0,
      });
    },
    stopSpeaking() { window.__stopSpeaks = (window.__stopSpeaks || 0) + 1; },
    setWorking(working) {
      window.__workingActive = Boolean(working);
      window.__workingLog = (window.__workingLog || []).concat(Boolean(working));
    },
  };`,
});
await viewport(412, 892, 'dark');
// `?embed=0` keeps the page masthead while the harness's voice bridge is up, which is the
// standalone case; the embedded frame asks for `?embed=1` explicitly.
await cdp('Page.navigate', { url: `${origin}/?embed=0` });
await until(`!!document.querySelector('.msg-bubble--assistant .md-code-block')`, 'the seeded chat');
// Appearance: with nothing stored the page follows the system, so a phone in dark mode opens
// night and the app's own night palette is what the user meets.
const bootTheme = await js(`document.documentElement.getAttribute('data-theme')`);
const bootBg = await js(`getComputedStyle(document.body).backgroundColor`);
if (bootTheme !== 'night') {
  throw new Error(`theme: no stored preference under a dark system rendered "${bootTheme}", not night`);
}
if (bootBg !== 'rgb(12, 12, 13)') {
  throw new Error(`theme: the night page is ${bootBg}`);
}
await shot('00-chat-night');
// The rest of this run audits the paper page, which is an explicit stored choice.
await js(`window.localStorage.setItem('omdroid.ui.theme', 'paper'); true`);
await cdp('Page.navigate', { url: `${origin}/?embed=0` });
await until(`!!document.querySelector('.msg-bubble--assistant .md-code-block')`, 'the seeded chat');
const paperTheme = await js(`document.documentElement.getAttribute('data-theme')`);
const paperBg = await js(`getComputedStyle(document.body).backgroundColor`);
if (paperTheme !== 'paper') {
  throw new Error(`theme: a stored paper choice rendered "${paperTheme}"`);
}
if (paperBg !== 'rgb(242, 239, 233)') {
  throw new Error(`theme: the paper page is ${paperBg}`);
}
await js(`window.__themeSentinel = 'alive'; true`);
if (await js(`!!document.querySelector('.halftone')`)) {
  throw new Error('motion: the empty-state figure is still mounted over an open chat');
}
if (await js(`document.body.textContent.includes('[image:')`)) {
  throw new Error('markdown: a bracketed image fallback is still rendered');
}
const userParaMargin = await js(
  `getComputedStyle(document.querySelector('.msg-bubble--user > *')).marginBottom`,
);
if (userParaMargin !== '0px') {
  throw new Error(`layout: the user question still carries ${userParaMargin} of dead air`);
}
await shot('01-chat-paper');
// ---- r20 human vs agent turn surface check (paper) ----
const auditTurnSurfaces = async (themeName) => {
  const s = await js(`(() => {
    const userRow = document.querySelector('.msg-row--user');
    const agentRow = document.querySelector('.msg-row--assistant');
    if (!userRow || !agentRow) return null;
    const us = getComputedStyle(userRow);
    const as = getComputedStyle(agentRow);
    const pageBg = getComputedStyle(document.body).backgroundColor;
    const userBody = userRow.querySelector('.msg-bubble--user');
    const userLabel = userRow.querySelector('.msg-label');
    const userAction = userRow.querySelector('.action-btn');
    const agentBody = agentRow.querySelector('.msg-bubble--assistant');
    const agentLabel = agentRow.querySelector('.msg-label');
    const agentMeta = agentRow.querySelector('.meta-stats') || agentRow.querySelector('.msg-time');
    return {
      pageBg,
      userBg: us.backgroundColor,
      agentBg: as.backgroundColor,
      userBorderLeft: parseFloat(us.borderLeftWidth) || 0,
      userBorderTop: parseFloat(us.borderTopWidth) || 0,
      userBorderRight: parseFloat(us.borderRightWidth) || 0,
      userBorderBottom: parseFloat(us.borderBottomWidth) || 0,
      userRadius: us.borderRadius,
      userShadow: us.boxShadow,
      userBodyColor: userBody ? getComputedStyle(userBody).color : null,
      userLabelColor: userLabel ? getComputedStyle(userLabel).color : null,
      userActionColor: userAction ? getComputedStyle(userAction).color : null,
      agentBodyColor: agentBody ? getComputedStyle(agentBody).color : null,
      agentLabelColor: agentLabel ? getComputedStyle(agentLabel).color : null,
      agentMetaColor: agentMeta ? getComputedStyle(agentMeta).color : null,
    };
  })()`);
  if (!s) throw new Error(`turns(${themeName}): missing user or agent row`);
  if (s.userBg === s.pageBg || s.userBg === 'rgba(0, 0, 0, 0)') {
    throw new Error(`turns(${themeName}): user row does not have a distinct wash (${s.userBg} vs ${s.pageBg})`);
  }
  if (s.agentBg !== 'rgba(0, 0, 0, 0)' && s.agentBg !== s.pageBg) {
    throw new Error(`turns(${themeName}): agent row is not bare paper (${s.agentBg})`);
  }
  if (s.userBorderLeft !== 1 || s.userBorderTop !== 0 || s.userBorderRight !== 0 || s.userBorderBottom !== 0) {
    throw new Error(`turns(${themeName}): user row borders wrong (${JSON.stringify(s)})`);
  }
  if (s.userRadius !== '0px' || s.userShadow !== 'none') {
    throw new Error(`turns(${themeName}): user row has radius or shadow (${s.userRadius} / ${s.userShadow})`);
  }
  const checkAA = (name, fg, bg) => {
    const r = contrastRatio(fg, bg);
    if (r < 4.5) throw new Error(`turns(${themeName}) ${name}: ${r.toFixed(2)}:1 < 4.5:1 (${fg} on ${bg})`);
    return Number(r.toFixed(2));
  };
  return {
    userBg: s.userBg,
    pageBg: s.pageBg,
    userBody: checkAA('user-body', s.userBodyColor, s.userBg),
    userLabel: checkAA('user-label', s.userLabelColor, s.userBg),
    userAction: checkAA('user-action', s.userActionColor, s.userBg),
    agentBody: checkAA('agent-body', s.agentBodyColor, s.pageBg),
    agentLabel: checkAA('agent-label', s.agentLabelColor, s.pageBg),
    agentMeta: checkAA('agent-meta', s.agentMetaColor, s.pageBg),
  };
};
const paperTurnAudit = await auditTurnSurfaces('paper');
await shot('turns-paper-411x892');

// ---- r20 user turn body size: the question reads at body size, like the answer ----
// A sentence the user types used to fill the screen at 26px (23px on a phone) against the
// answer's 15px. Both bubbles must now compute the same size at both target widths, in both
// themes, and the inline edit box that shares the user row must read at body size too.
const turnBodyType = () =>
  js(`(() => {
    const u = document.querySelector('.msg-bubble--user');
    const a = document.querySelector('.msg-bubble--assistant');
    if (!u || !a) return null;
    const us = getComputedStyle(u);
    const as = getComputedStyle(a);
    return {
      user: parseFloat(us.fontSize),
      agent: parseFloat(as.fontSize),
      userLine: parseFloat(us.lineHeight),
      agentLine: parseFloat(as.lineHeight),
      tracking: us.letterSpacing,
      theme: document.documentElement.getAttribute('data-theme'),
    };
  })()`);
const turnBodyRows = [];
for (const [w, h] of [[411, 892], [890, 613]]) {
  for (const themeName of ['paper', 'night']) {
    await viewport(w, h, 'dark');
    await js(`document.documentElement.setAttribute('data-theme', ${JSON.stringify(themeName)}); true`);
    await sleep(200);
    const t = await turnBodyType();
    if (!t) throw new Error(`turn-type ${w}x${h} ${themeName}: a turn bubble is missing`);
    if (Math.abs(t.user - t.agent) > 0.5) {
      throw new Error(`turn-type ${w}x${h} ${themeName}: the question reads ${t.user}px against the answer's ${t.agent}px`);
    }
    if (t.tracking !== 'normal' && parseFloat(t.tracking) !== 0) {
      throw new Error(`turn-type ${w}x${h} ${themeName}: the question still tracks ${t.tracking}`);
    }
    turnBodyRows.push({ view: `${w}x${h}`, theme: themeName, question: t.user, answer: t.agent, line: t.userLine });
  }
}
await viewport(411, 892, 'dark');
await js(`document.documentElement.setAttribute('data-theme', 'paper'); true`);
await sleep(150);
const editOpened = await js(`(() => {
  const edit = document.querySelector('.msg-actions--user .action-btn[aria-label="Edit message"]');
  if (!edit) return false;
  edit.click();
  return true;
})()`);
if (!editOpened) throw new Error('turn-type: the user row has no edit action to inspect');
await until(`!!document.querySelector('.edit-composer__input')`, 'inline edit composer');
const editType = await js(`(() => {
  const el = document.querySelector('.edit-composer__input');
  const a = document.querySelector('.msg-bubble--assistant');
  return { edit: parseFloat(getComputedStyle(el).fontSize), agent: parseFloat(getComputedStyle(a).fontSize) };
})()`);
if (Math.abs(editType.edit - editType.agent) > 0.5) {
  throw new Error(`turn-type: the inline edit reads ${editType.edit}px against the answer's ${editType.agent}px`);
}
await js(`(() => { const c = document.querySelector('.edit-composer .btn--ghost'); if (c) c.click(); return true; })()`);
await until(`!document.querySelector('.edit-composer__input')`, 'inline edit composer closed', 5000);
console.log(`TURN_TYPE ${JSON.stringify({ rows: turnBodyRows, edit: editType.edit })}`);
// the unfolded tablet, chat open: one left margin for the page, and the actions stay on the
// stats line (a wrapped footer is how `copy regenerate` disappeared at this width)
await viewport(890, 613, 'dark');
const wideAlign = await js(`(() => {
  const box = (sel) => {
    const el = document.querySelector(sel);
    if (!el) return null;
    const b = el.getBoundingClientRect();
    return { left: Math.round(b.left), right: Math.round(b.right), w: Math.round(b.width) };
  };
  const acts = [...document.querySelectorAll('.msg-actions')].map((el) => {
    const b = el.getBoundingClientRect();
    return {
      w: Math.round(b.width),
      right: Math.round(b.right),
      btns: [...el.querySelectorAll('.action-btn')].map((x) => Math.round(x.getBoundingClientRect().width)),
    };
  });
  return {
    row: box('.topbar__row'),
    col: box('.thread-column'),
    composer: box('.composer-box'),
    fig: box('.figure'),
    acts,
  };
})()`);
for (const key of ['row', 'col', 'composer']) {
  if (!wideAlign[key]) throw new Error(`wide: ${key} is missing (${JSON.stringify(wideAlign)})`);
  if (Math.abs(wideAlign[key].left - wideAlign.col.left) > 1) {
    throw new Error(`wide: ${key} starts at ${wideAlign[key].left}, the thread at ${wideAlign.col.left}`);
  }
  if (Math.abs(wideAlign[key].right - wideAlign.col.right) > 1) {
    throw new Error(`wide: ${key} ends at ${wideAlign[key].right}, the thread at ${wideAlign.col.right}`);
  }
}
if (wideAlign.acts.length === 0) throw new Error('wide: no message action bar rendered');
for (const a of wideAlign.acts) {
  if (a.w === 0 || a.btns.length === 0 || a.btns.some((w) => w === 0)) {
    throw new Error(`wide: a message action bar collapsed (${JSON.stringify(a)})`);
  }
  if (a.right > wideAlign.col.right + 1) {
    throw new Error(`wide: an action bar overflows the column (${JSON.stringify(a)})`);
  }
}
await shot('01c-chat-890x613-paper');
await viewport(412, 892, 'dark');
if (!(await js(`!!document.querySelector('.topbar__mast .topbar__brand')`))) {
  throw new Error('embed: a plain tab lost the masthead');
}

// the host's chrome: ?embed=1 hides the page masthead and keeps the title row
await cdp('Page.navigate', { url: `${origin}/?embed=1` });
await until(`!!document.querySelector('.msg-bubble--assistant .md-code-block')`, 'the seeded chat (embedded)');
const embedState = await js(`(() => ({
  mast: !!document.querySelector('.topbar__mast'),
  chats: !!document.querySelector('.chats-btn'),
  more: !!document.querySelector('.more-btn'),
  status: !!document.querySelector('.topbar__status .status-dot'),
  title: (document.querySelector('.topbar__title') || {}).textContent || '',
}))()`);
if (embedState.mast) {
  throw new Error('embed: the page masthead is still printed under the host chrome');
}
if (!embedState.chats || !embedState.more || !embedState.status || !embedState.title) {
  throw new Error(`embed: the title row lost a control (${JSON.stringify(embedState)})`);
}
await shot('01b-embed-paper');
await cdp('Page.navigate', { url: `${origin}/?embed=0` });
await until(`!!document.querySelector('.msg-bubble--assistant .md-code-block')`, 'the seeded chat (standalone)');
await js(`window.__themeSentinel = 'alive'; true`);

// ---- r20 embedded header gap: the host owns the status-bar inset ----
// The tablet's WebView reports env(safe-area-inset-top) = 41px, and the header used to spend it as
// padding: a band of empty paper under the native masthead. Headless Chromium cannot emulate
// env() (no Emulation.setSafeAreaInsets in this build), so the page's own inset input is driven
// straight, with the device's number. Embedded must reserve none of it; standalone must keep its
// spacing untouched.
const HOST_INSET_TOP_PX = 41;
const measureTopGap = () =>
  js(`(() => {
    const bar = document.querySelector('.topbar');
    const row = document.querySelector('.topbar__row');
    const mast = document.querySelector('.topbar__mast');
    if (!bar || !row) return null;
    return {
      rowTop: Number(row.getBoundingClientRect().top.toFixed(2)),
      padTop: parseFloat(getComputedStyle(bar).paddingTop),
      mast: !!mast,
      mastTop: mast ? Number(mast.getBoundingClientRect().top.toFixed(2)) : null,
      marker: document.documentElement.getAttribute('data-embed'),
      reservedInset: getComputedStyle(document.documentElement).getPropertyValue('--inset-top').trim(),
    };
  })()`);
const simulateHostInset = () =>
  js(`document.documentElement.style.setProperty('--host-inset-top', '${HOST_INSET_TOP_PX}px'); true`);

await viewport(890, 613, 'dark');
await cdp('Page.navigate', { url: `${origin}/?embed=1` });
await until(`!!document.querySelector('.msg-bubble--assistant .md-code-block')`, 'the seeded chat (embedded, 890)');
await simulateHostInset();
await sleep(200);
const embedGap = await measureTopGap();
if (!embedGap) throw new Error('embed gap: no .topbar__row at 890x613');
if (embedGap.marker !== '1') throw new Error(`embed gap: the root carries data-embed=${embedGap.marker}`);
await shot('01d-embed-890x613-paper');
if (Math.abs(embedGap.rowTop) > 0.5) {
  throw new Error(
    `embed gap: the title row starts ${embedGap.rowTop}px below the page top with a ${HOST_INSET_TOP_PX}px host inset - the page reserves the status bar a second time`,
  );
}

await cdp('Page.navigate', { url: `${origin}/?embed=0` });
await until(`!!document.querySelector('.msg-bubble--assistant .md-code-block')`, 'the seeded chat (standalone, 890)');
await simulateHostInset();
await sleep(200);
const standaloneGap = await measureTopGap();
if (!standaloneGap || !standaloneGap.mast) throw new Error('standalone gap: the page masthead is missing');
await shot('01e-standalone-890x613-paper');
if (Math.abs(standaloneGap.mastTop - HOST_INSET_TOP_PX) > 0.5) {
  throw new Error(
    `standalone gap: the masthead starts at ${standaloneGap.mastTop}px under a ${HOST_INSET_TOP_PX}px host inset (the standalone spacing moved)`,
  );
}
console.log(
  `TOP_GAP ${JSON.stringify({
    hostInset: HOST_INSET_TOP_PX,
    embeddedRowTop: embedGap.rowTop,
    embeddedReserved: embedGap.reservedInset,
    standaloneMastTop: standaloneGap.mastTop,
    standaloneRowTop: standaloneGap.rowTop,
    standaloneReserved: standaloneGap.reservedInset,
  })}`,
);
await js(`document.documentElement.style.removeProperty('--host-inset-top'); true`);
// This block navigated, so the sentinel the later theme-switch check reads has to be set again.
await js(`window.__themeSentinel = 'alive'; true`);
await viewport(412, 892, 'dark');

// ---- r20 sidebar CSS icon & left-edge swipe drawer gestures (411, 384, and open-icon wide) ----
async function pointerDrag(x0, y0, x1, y1, steps = 8) {
  await cdp('Input.dispatchMouseEvent', { type: 'mousePressed', x: x0, y: y0, button: 'left', buttons: 1, clickCount: 1 });
  for (let i = 1; i <= steps; i += 1) {
    const t = i / steps;
    await cdp('Input.dispatchMouseEvent', {
      type: 'mouseMoved',
      x: x0 + (x1 - x0) * t,
      y: y0 + (y1 - y0) * t,
      button: 'left',
      buttons: 1,
    });
    await sleep(16);
  }
  await cdp('Input.dispatchMouseEvent', { type: 'mouseReleased', x: x1, y: y1, button: 'left', buttons: 0, clickCount: 1 });
  await sleep(260);
}

const inspectSidebarControl = () =>
  js(`(() => {
    const btn = document.querySelector('.chats-btn');
    const aside = document.querySelector('.sidebar');
    if (!btn || !aside) return null;
    const br = btn.getBoundingClientRect();
    const bs = getComputedStyle(btn);
    const bars = [...btn.querySelectorAll('.chats-icon__bar')].map((b) => {
      const r = b.getBoundingClientRect();
      return { w: r.width, h: r.height, top: r.top, bottom: r.bottom };
    });
    const as = getComputedStyle(aside);
    return {
      text: (btn.textContent || '').trim(),
      ariaLabel: btn.getAttribute('aria-label'),
      ariaExpanded: btn.getAttribute('aria-expanded'),
      openClass: btn.classList.contains('chats-btn--open'),
      w: br.width,
      h: br.height,
      borderWidth: parseFloat(bs.borderTopWidth) || 0,
      borderStyle: bs.borderTopStyle,
      borderColor: bs.borderTopColor,
      bg: bs.backgroundColor,
      bars,
      drawerOpen: aside.classList.contains('sidebar--open'),
      drawerDragging: aside.classList.contains('sidebar--dragging'),
      drawerInlineTransform: aside.style.transform || '',
      drawerTransition: as.transitionDuration,
      drawerLeft: aside.getBoundingClientRect().left,
    };
  })()`);

function assertSidebarIconState(snap, expectedOpen, label) {
  if (!snap) throw new Error(`${label}: sidebar control missing`);
  if (snap.text !== '') throw new Error(`${label}: sidebar button still carries text "${snap.text}"`);
  if (snap.ariaLabel !== 'Toggle conversations sidebar') {
    throw new Error(`${label}: wrong aria-label "${snap.ariaLabel}"`);
  }
  if (snap.ariaExpanded !== String(expectedOpen)) {
    throw new Error(`${label}: expected aria-expanded=${expectedOpen}, got ${snap.ariaExpanded}`);
  }
  if (snap.openClass !== expectedOpen) {
    throw new Error(`${label}: chats-btn--open mismatch (${snap.openClass} vs ${expectedOpen})`);
  }
  if (snap.w < 43.5 || snap.h < 43.5) {
    throw new Error(`${label}: sidebar icon button ${snap.w}x${snap.h}px (< 44x44)`);
  }
  if (snap.borderWidth < 1 || snap.borderStyle !== 'solid') {
    throw new Error(`${label}: sidebar icon lost hairline border (${snap.borderWidth}px ${snap.borderStyle})`);
  }
  if (snap.bars.length !== 3) {
    throw new Error(`${label}: expected 3 CSS bars, got ${snap.bars.length}`);
  }
  for (const bar of snap.bars) {
    if (bar.h < 1 || bar.h > 2) throw new Error(`${label}: bar height out of 1-1.5px range (${bar.h}px)`);
  }
  if (!expectedOpen) {
    if (Math.abs(snap.bars[0].w - snap.bars[1].w) > 0.5 || Math.abs(snap.bars[1].w - snap.bars[2].w) > 0.5) {
      throw new Error(`${label}: closed icon bars are not equal width (${JSON.stringify(snap.bars)})`);
    }
  } else {
    if (snap.bars[1].w >= snap.bars[0].w - 3) {
      throw new Error(`${label}: open icon middle bar did not shorten (${JSON.stringify(snap.bars)})`);
    }
  }
  if (snap.drawerOpen !== expectedOpen || snap.drawerDragging || snap.drawerInlineTransform !== '') {
    throw new Error(`${label}: drawer settled dirty (${JSON.stringify(snap)})`);
  }
}

for (const [w, h, tag] of [[411, 892, '411x892'], [384, 896, '384x896']]) {
  await viewport(w, h, 'dark');
  const closedSnap = await inspectSidebarControl();
  assertSidebarIconState(closedSnap, false, `drawer-closed-${tag}`);
  await shot(`drawer-closed-${tag}-paper`);

  // Mid-screen horizontal drag must NOT open drawer.
  await pointerDrag(120, 320, 260, 320);
  assertSidebarIconState(await inspectSidebarControl(), false, `mid-drag-${tag}`);

  // Vertical drag near the left edge must NOT open drawer.
  await pointerDrag(12, 300, 18, 430);
  assertSidebarIconState(await inspectSidebarControl(), false, `edge-vertical-${tag}`);

  // Short left-edge drag (<40px) must snap back closed with no half-open state.
  await pointerDrag(10, 320, 34, 320);
  assertSidebarIconState(await inspectSidebarControl(), false, `edge-short-${tag}`);

  // Horizontal drag inside a wide code block must NOT open the drawer.
  const codePoint = await js(`(() => {
    const pre = document.querySelector('.md-code-pre');
    if (!pre) return null;
    pre.scrollIntoView({ block: 'center' });
    const r = pre.getBoundingClientRect();
    return { x: Math.round(r.left + 4), y: Math.round(r.top + r.height / 2), sw: pre.scrollWidth, cw: pre.clientWidth };
  })()`);
  if (codePoint && codePoint.sw > codePoint.cw + 1) {
    await pointerDrag(codePoint.x, codePoint.y, codePoint.x + 120, codePoint.y);
    assertSidebarIconState(await inspectSidebarControl(), false, `code-block-drag-${tag}`);
  }

  // Valid left-edge swipe (>=40px, ratio >=1.2) opens the drawer cleanly.
  await pointerDrag(10, 320, 120, 328);
  const openSnap = await inspectSidebarControl();
  assertSidebarIconState(openSnap, true, `drawer-open-${tag}`);
  if (Math.abs(openSnap.drawerLeft) > 1) {
    throw new Error(`drawer-open-${tag}: open drawer left=${openSnap.drawerLeft}`);
  }
  await shot(`drawer-open-${tag}-paper`);

  // Mirror leftward swipe on the open drawer closes it cleanly without firing a row button click.
  await pointerDrag(240, 320, 110, 328);
  assertSidebarIconState(await inspectSidebarControl(), false, `drawer-mirror-close-${tag}`);
  if (await js(`!!document.querySelector('.chat-row__input')`)) {
    throw new Error(`drawer-mirror-close-${tag}: close swipe accidentally triggered a sidebar button click`);
  }
}

// Escape still closes an edge-swiped drawer; reduced motion snaps with zero transition duration.
await viewport(411, 892, 'dark');
await pointerDrag(10, 320, 120, 320);
assertSidebarIconState(await inspectSidebarControl(), true, 'escape-open-411');
await cdp('Input.dispatchKeyEvent', { type: 'keyDown', key: 'Escape', code: 'Escape', windowsVirtualKeyCode: 27 });
await cdp('Input.dispatchKeyEvent', { type: 'keyUp', key: 'Escape', code: 'Escape', windowsVirtualKeyCode: 27 });
await sleep(260);
assertSidebarIconState(await inspectSidebarControl(), false, 'escape-close-411');

await cdp('Emulation.setEmulatedMedia', {
  features: [
    { name: 'prefers-color-scheme', value: 'dark' },
    { name: 'prefers-reduced-motion', value: 'reduce' },
  ],
});
await sleep(120);
await pointerDrag(10, 320, 120, 320);
const reducedOpen = await inspectSidebarControl();
assertSidebarIconState(reducedOpen, true, 'reduced-motion-open-411');
if (reducedOpen.drawerTransition !== '0s') {
  throw new Error(`reduced-motion swipe kept transitionDuration=${reducedOpen.drawerTransition}`);
}
await pointerDrag(240, 320, 110, 320);
assertSidebarIconState(await inspectSidebarControl(), false, 'reduced-motion-close-411');
await cdp('Emulation.setEmulatedMedia', {
  features: [
    { name: 'prefers-color-scheme', value: 'dark' },
    { name: 'prefers-reduced-motion', value: 'no-preference' },
  ],
});

// Open-state icon frame: docked sidebar open at 960x640 puts .chats-btn--open visibly in the header.
await viewport(960, 640, 'dark');
const desktopOpenIcon = await inspectSidebarControl();
assertSidebarIconState(desktopOpenIcon, true, 'drawer-icon-open-desktop');
await shot('drawer-icon-open-paper');

await viewport(412, 892, 'dark');
await click('button[aria-label="Toggle conversations sidebar"]');
await sleep(400);
await shot('03-sidebar-open-paper');
await click('button[aria-label="Close sidebar"]');
await sleep(300);
await openMore();
await click('button[aria-label="Chat settings"]');
await until(`!!document.querySelector('[aria-labelledby="settings-dialog-title"]')`, 'settings sheet');
await shot('03b-settings-sheet-paper');
await click('button[aria-label="Close settings"]');
await sleep(250);
await openMore();
await shot('03c-more-sheet-paper');
await closeMore();
await sleep(300);
await click('button[aria-label="Toggle conversations sidebar"]');
await sleep(400);
await click('.sidebar__new-btn');
await sleep(400);
if (await js(`!!document.querySelector('button[aria-label="Close sidebar"]') && getComputedStyle(document.querySelector('button[aria-label="Close sidebar"]')).display !== 'none' && !!document.querySelector('.sidebar--open')`)) {
  await click('button[aria-label="Close sidebar"]');
  await sleep(300);
}

// r20: the empty state (the wordmark's home), plus the same screen at the smallest phone width the
// app targets, where the wordmark must shrink rather than wrap.
await until(`!!document.querySelector('.welcome-card')`, 'empty state');

// ---- motion, proved rather than photographed ----
// (a) reduced motion: the sphere must be bit-identical after 700ms and no transition may run.
const media = (reduced) =>
  cdp('Emulation.setEmulatedMedia', {
    features: [
      { name: 'prefers-color-scheme', value: 'dark' },
      { name: 'prefers-reduced-motion', value: reduced ? 'reduce' : 'no-preference' },
    ],
  });
await media(true);
await sleep(300);
const stillA = await js(`document.querySelector('.halftone')?.textContent ?? ''`);
const durations = await js(
  `['.sidebar', '.halftone', '.welcome-card'].map((s) => { const el = document.querySelector(s); return el ? getComputedStyle(el).transitionDuration : 'absent'; }).join(',')`,
);
await sleep(700);
const stillB = await js(`document.querySelector('.halftone')?.textContent ?? ''`);
if (!stillA) throw new Error('motion: no .halftone in the empty state');
if (stillA !== stillB) throw new Error('motion: the sphere turned under prefers-reduced-motion');
if (durations.split(',').some((d) => d !== '0s' && d !== 'absent')) {
  throw new Error(`motion: a transition still runs under reduce (${durations})`);
}
await shot('02b-empty-paper');

// (b) the live sphere at two phases, 600ms apart, with the character diff printed.
await media(false);
await sleep(250);
const phase0 = await js(`document.querySelector('.halftone')?.textContent ?? ''`);
await shot('19-sphere-t0-paper');
await sleep(600);
const phase1 = await js(`document.querySelector('.halftone')?.textContent ?? ''`);
await shot('20-sphere-t600-paper');
const padRows = (text) => text.split('\n').map((row) => row.padEnd(50, ' ')).join('\n');
const grid0 = padRows(phase0);
const grid1 = padRows(phase1);
const inkChars = [...grid0].filter((ch) => ch !== ' ' && ch !== '\n').length;
const changedChars = [...grid0].filter((ch, i) => ch !== grid1[i]).length;
console.log(
  `SPHERE ink=${inkChars} changed=${changedChars} (${((changedChars / Math.max(1, inkChars)) * 100).toFixed(1)}% in 600ms)`,
);
if (changedChars < 40) throw new Error('motion: the sphere did not turn in 600ms');

// (c) hidden page: the sphere must hold its frame, then pick up again when the page returns.
await js(
  `Object.defineProperty(document, 'hidden', { configurable: true, get: () => true }); document.dispatchEvent(new Event('visibilitychange')); true`,
);
await sleep(200);
const hiddenA = await js(`document.querySelector('.halftone')?.textContent ?? ''`);
await sleep(500);
const hiddenB = await js(`document.querySelector('.halftone')?.textContent ?? ''`);
if (hiddenA !== hiddenB) throw new Error('motion: the sphere kept turning while the page was hidden');
console.log('SPHERE hidden=static (500ms)');
await js(
  `Object.defineProperty(document, 'hidden', { configurable: true, get: () => false }); document.dispatchEvent(new Event('visibilitychange')); true`,
);
await sleep(200);

await viewport(360, 640, 'dark');
await shot('02c-empty-360x640-paper');

// The signature plate must never be switched off. Four viewports: the shipped phone, a small
// phone, his folded phone and the unfolded tablet (613 CSS px tall), each with the empty state live.
const emptyViews = [
  [411, 892, null],
  [360, 640, null],
  [384, 896, '02e-empty-384x896-paper'],
  [890, 613, '02d-empty-890x613-paper'],
];
for (const [w, h, name] of emptyViews) {
  await viewport(w, h, 'dark');
  const fig = await js(`(() => {
    const el = document.querySelector('.figure');
    const half = document.querySelector('.halftone');
    const starters = document.querySelector('.welcome-suggestions');
    const dock = document.querySelector('.composer-dock');
    if (!el) return { missing: true };
    const b = el.getBoundingClientRect();
    const hb = half ? half.getBoundingClientRect() : null;
    const sb = starters ? starters.getBoundingClientRect() : null;
    const db = dock ? dock.getBoundingClientRect() : null;
    const head = document.querySelector('.display');
    const hd = head ? head.getBoundingClientRect() : null;
    const vp = document.querySelector('.thread-viewport');
    const vb = vp ? vp.getBoundingClientRect() : null;
    return {
      display: getComputedStyle(el).display,
      headlineVisible: hd && vb ? hd.top >= vb.top - 0.5 : null,
      headTop: hd ? Math.round(hd.top) : null,
      vpTop: vb ? Math.round(vb.top) : null,
      startersBottom: sb ? Math.round(sb.bottom) : null,
      dockTop: db ? Math.round(db.top) : null,
      scrollH: vp ? vp.scrollHeight : null,
      clientH: vp ? vp.clientHeight : null,
      w: Math.round(b.width),
      h: Math.round(b.height),
      sphere: hb ? { w: Math.round(hb.width), h: Math.round(hb.height), glyphs: (half.textContent || '').length } : null,
      starterCount: document.querySelectorAll('.suggestion-chip').length,
      startersAbove: sb && db ? sb.bottom <= db.top + 0.5 : null,
    };
  })()`);
  if (fig.missing) throw new Error(`figure: the empty state has no plate at ${w}x${h}`);
  if (fig.display === 'none' || fig.h < 20) {
    throw new Error(`figure: hidden at ${w}x${h} (${JSON.stringify(fig)})`);
  }
  if (!fig.sphere || fig.sphere.h < 40 || fig.sphere.glyphs < 300) {
    throw new Error(`figure: the halftone collapsed at ${w}x${h} (${JSON.stringify(fig)})`);
  }
  if (fig.starterCount !== 3) {
    throw new Error(`empty: expected 3 unconditional starter prompts at ${w}x${h}, got ${fig.starterCount}`);
  }
  if (!fig.startersAbove) {
    throw new Error(`figure: the starters fell below the fold at ${w}x${h} (${JSON.stringify(fig)})`);
  }
  if (!fig.headlineVisible) {
    throw new Error(`figure: the empty state opened scrolled at ${w}x${h} (${JSON.stringify(fig)})`);
  }
  if (name) await shot(name);
}
await viewport(412, 892, 'dark');
await viewport(412, 892, 'dark');

await type('long-stream');
await click('button[aria-label="Send message"]');
await until(`!!document.querySelector('.meta-live') && /tok\\/s/.test(document.querySelector('.meta-live').textContent)`, 'live tok/s');
await sleep(800);
await shot('04-streaming-paper');
await click('button[aria-label="Stop generation"]');
await until(`!!document.querySelector('.badge-truncated') && !!document.querySelector('button[aria-label="Send message"]')`, 'truncated badge', 8000);
await shot('05-stopped-truncated-paper');

// Agent mode is always on: no toggle and no intro dialog — asking for the kernel raises a tool
// approval card directly.
await type('Which kernel is this phone running?');
await click('button[aria-label="Send message"]');
await until(`!!document.querySelector('.tool-card[data-tool-status="pending"]')`, 'pending approval card');
if (await js(`!!document.querySelector('[aria-labelledby="agent-intro-title"]')`)) {
  throw new Error('agent: intro dialog appeared even though agent mode is always on');
}
await shot('07-agent-approval-pending-paper');

// Soft keyboard open: the layout viewport shrinks; the composer must stay on screen.
await viewport(412, 470, 'dark');
const composer = await js(`(() => { const r = document.querySelector('.composer-box').getBoundingClientRect(); return [Math.round(r.top), Math.round(r.bottom), innerHeight]; })()`);
await shot('09-keyboard-open-paper');

await click('.tool-card[data-tool-status="pending"] .btn--primary');
await until(`!document.querySelector('.tool-card[data-tool-status="pending"]') && !!document.querySelector('button[aria-label="Send message"]') && (document.body.textContent || '').includes('The command finished')`, 'approved command result');
if (await js(`!!document.querySelector('.tool-card')`)) {
  throw new Error('settled turn re-expanded bare tool card into thread while THINKING > was collapsed');
}
await viewport(1280, 800, 'light');
await openMore();
await click('button[aria-label="Export chat"]');
await until(`!!document.querySelector('.export-popover')`, 'export menu');
await click('.export-popover__item:nth-of-type(3)');
await until(`/copied markdown/i.test(document.querySelector('.export-popover')?.textContent ?? '')`, 'copy feedback', 4000);
await shot('10b-export-menu-copied-paper');
await closeMore();
await sleep(1200);
await viewport(1280, 800, 'dark');
await shot('11-desktop-docked-paper');

// ---- r20: hover actions, conversation search, the voice surface
await viewport(1280, 800, 'dark');
const rowBox = await js(`(() => {
  const el = document.querySelector('.msg-row--assistant');
  if (!el) return null;
  el.scrollIntoView({ block: 'center' });
  const r = el.getBoundingClientRect();
  return [Math.round(r.left + r.width / 2), Math.round(r.top + 24)];
})()`);
const opacityBefore = await js(`(() => { const el = document.querySelector('.msg-row--assistant .msg-actions'); return el ? getComputedStyle(el).opacity : 'missing'; })()`);
if (rowBox) {
  await cdp('Input.dispatchMouseEvent', { type: 'mouseMoved', x: rowBox[0], y: rowBox[1], button: 'none' });
}
await sleep(300);
const opacityAfter = await js(`(() => { const el = document.querySelector('.msg-row--assistant .msg-actions'); return el ? getComputedStyle(el).opacity : 'missing'; })()`);
const hoverMedia = await js(`matchMedia('(hover: hover) and (pointer: fine)').matches`);
await shot('12-message-actions-hover-paper');

await viewport(412, 892, 'dark');
await click('button[aria-label="Toggle conversations sidebar"]');
await sleep(400);
await js(`document.getElementById('chat-search').focus()`);
await cdp('Input.insertText', { text: 'python' });
await sleep(350);
const searchRows = await js(`document.querySelectorAll('.chat-row').length`);
await shot('13-sidebar-search-paper');
await click('button[aria-label="Clear search"]');
await sleep(250);
const clearedRows = await js(`document.querySelectorAll('.chat-row').length`);
await click('button[aria-label="Close sidebar"]');
await sleep(300);

await click('button[aria-label="Start voice input"]');
await until(`!!document.querySelector('.voice-strip')`, 'listening strip');
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'partial', text: 'which kernel is this phone running' }))`);
await until(`document.querySelector('.composer-input').value.length > 10`, 'partial transcript in the input');
await shot('14-voice-listening-paper');

await click('button[aria-label="Voice options"]');
await until(`!!document.querySelector('.voice-panel')`, 'voice menu');
const openMenu = await js(`(() => {
  const btn = document.querySelector('button[aria-label="Voice options"]');
  const lbl = btn ? btn.querySelector('.voice-menu-btn__label') : null;
  if (!btn || !lbl) return null;
  const s = getComputedStyle(btn);
  const ls = getComputedStyle(lbl);
  const r = btn.getBoundingClientRect();
  return {
    text: (btn.textContent || '').trim(),
    expanded: btn.getAttribute('aria-expanded'),
    w: r.width,
    h: r.height,
    bg: s.backgroundColor,
    color: s.color,
    borderWidth: parseFloat(s.borderTopWidth) || 0,
    borderColor: s.borderTopColor,
    underline: ls.textDecorationLine,
    pageBg: getComputedStyle(document.body).backgroundColor,
  };
})()`);
if (
  !openMenu ||
  openMenu.expanded !== 'true' ||
  !openMenu.text.toLowerCase().includes('voice') ||
  !openMenu.text.includes('▾') ||
  openMenu.w < 43.5 ||
  openMenu.h < 43.5 ||
  openMenu.borderWidth < 2 ||
  openMenu.bg === 'rgba(0, 0, 0, 0)' ||
  !openMenu.underline.includes('underline')
) {
  throw new Error(`voice-menu open state invalid: ${JSON.stringify(openMenu)}`);
}
if (contrastRatio(openMenu.color, openMenu.bg) < 4.5) {
  throw new Error(`voice-menu open contrast < 4.5:1 (${JSON.stringify(openMenu)})`);
}
await shot('15-voice-menu-paper');
await click('.voice-option');
await sleep(200);
await click('button[aria-label="Voice options"]');
await sleep(150);

await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'final', text: 'and the kernel version' }))`);
await sleep(250);
const committed = await js(`document.querySelector('.composer-input').value`);
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'speakStart' }))`);
await until(`!!document.querySelector('.voice-strip--speaking')`, 'speaking strip');
await shot('16-voice-speaking-paper');
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'speakDone' }))`);
const voiceStarts = await js(`window.__voiceStarts || 0`);

// ---- r21: voice-to-voice mode, the ASCII level meter and the hold before sending ----
// The r20 block above left a transcript in the box and capture running: clear it, end capture
// without a send, and reopen the mic so the base text this mode sees is empty.
await clearInput();
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'end' }))`);
await sleep(150);
await click('button[aria-label="Start voice input"]');
await until(`!!document.querySelector('button[aria-label="Stop voice input"]')`, 'capture on a clean box');
await click('button[aria-label="Voice options"]');
await until(`!!document.querySelector('.voice-panel')`, 'voice panel for the mode');
// The block above left send-on-final off; the hold commit below is exactly that preference.
const modeSendOnFinal = await js(`document.querySelector('.voice-option')?.getAttribute('aria-checked')`);
if (modeSendOnFinal !== 'true') {
  await click('.voice-option');
  await sleep(120);
}
await click('button[aria-label="Voice-to-voice mode"]');
await until(`!!document.querySelector('.voice-dock')`, 'voice-to-voice dock');
const startsAtMode = await js(`window.__voiceStarts || 0`);
const modeChrome = await js(`(() => {
  const box = document.querySelector('.composer-box');
  const input = document.querySelector('.composer-input');
  const meter = document.querySelector('.level-meter');
  input?.focus();
  return {
    boxDisplay: box ? getComputedStyle(box).display : 'missing',
    inputVisible: Boolean(input && input.offsetParent !== null),
    focusTaken: document.activeElement === input,
    dock: Boolean(document.querySelector('.voice-dock')),
    meter: meter ? meter.textContent : '',
  };
})()`);
if (modeChrome.boxDisplay !== 'none') {
  throw new Error(`voice mode: the composer is still displayed (${modeChrome.boxDisplay})`);
}
if (modeChrome.inputVisible || modeChrome.focusTaken) {
  throw new Error(`voice mode: the composer is still visible/focusable (${JSON.stringify(modeChrome)})`);
}
if (!modeChrome.dock) throw new Error('voice mode: no voice dock');
if (!modeChrome.meter || modeChrome.meter.length < 12) {
  throw new Error(`voice mode: the meter is ${JSON.stringify(modeChrome.meter)} (want >= 12 columns)`);
}
if (!/^_+$/.test(modeChrome.meter)) {
  throw new Error(`voice mode: the idle meter is not a flat line (${JSON.stringify(modeChrome.meter)})`);
}
await shot('19-voice-mode-paper');

// The meter is level-driven: a loud burst moves it, a quiet one is flat again, and with no
// level events at all it never animates on its own (the idle-animation FAIL).
const levelBurst = async (dbExpr) =>
  js(`(async () => {
    for (let i = 0; i < 16; i += 1) {
      window.__omdroidVoiceEmit(JSON.stringify({ type: 'level', db: ${dbExpr} }));
      await new Promise((resolve) => setTimeout(resolve, 75));
    }
    return true;
  })()`);
await levelBurst('6 + (i % 4)');
const meterLoud = await js(`document.querySelector('.level-meter').textContent`);
await shot('19b-voice-meter-loud-paper');
await levelBurst('i % 3 === 0 ? -1 : -2');
const meterQuiet = await js(`document.querySelector('.level-meter').textContent`);
if (meterLoud === modeChrome.meter || new Set([...meterLoud]).size < 2) {
  throw new Error(`voice mode: the meter did not move with speech (${JSON.stringify(meterLoud)})`);
}
if (meterQuiet !== modeChrome.meter) {
  throw new Error(`voice mode: a quiet room is not flat (${JSON.stringify(meterQuiet)})`);
}
if (meterLoud === meterQuiet) {
  throw new Error('voice mode: the loud and quiet frames are identical');
}
await sleep(700);
const idleMeterA = await js(`document.querySelector('.level-meter').textContent`);
await sleep(350);
const idleMeterB = await js(`document.querySelector('.level-meter').textContent`);
if (idleMeterA !== idleMeterB || !/^_+$/.test(idleMeterA)) {
  throw new Error(`voice mode: the meter animates with no level events (${JSON.stringify({ idleMeterA, idleMeterB })})`);
}

// The hold: a final arms a window instead of sending. The dock counts down, the message is not
// in the thread, and it lands only when the window closes — the owner's "it submits while you're
// thinking".
const userRowsBefore = await js(`document.querySelectorAll('.msg-row--user').length`);
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'partial', text: 'check the disk usage' }))`);
await sleep(120);
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'final', text: 'check the disk usage' }))`);
await until(
  `/sending in \\d s/.test(document.querySelector('.voice-dock__state')?.textContent || '')`,
  'the hold countdown',
  3000,
);
const heldNow = await js(`({
  state: document.querySelector('.voice-dock__state')?.textContent || '',
  transcript: document.querySelector('.voice-dock__transcript')?.textContent || '',
  userRows: document.querySelectorAll('.msg-row--user').length,
  sendNow: Boolean(document.querySelector('.voice-dock__btn--primary')),
})`);
if (heldNow.userRows !== userRowsBefore) {
  throw new Error(`the hold sent the question early (${JSON.stringify(heldNow)})`);
}
if (!heldNow.state.includes('sending in')) {
  throw new Error(`the hold has no countdown (${JSON.stringify(heldNow)})`);
}
if (!heldNow.transcript.includes('check the disk usage')) {
  throw new Error(`the dock does not show the held transcript (${JSON.stringify(heldNow)})`);
}
if (!heldNow.sendNow) throw new Error('the hold has no Send now control');
await shot('19c-voice-hold-paper');
await until(
  `document.querySelectorAll('.msg-row--user').length === ${userRowsBefore + 1} && ` +
    `[...document.querySelectorAll('.msg-row--user')].some((row) => row.textContent.includes('check the disk usage'))`,
  'the held question to send when the window closed',
  8000,
);
await until(`!!document.querySelector('button[aria-label="Send message"]')`, 'the held turn to settle', 20000);
await shot('19d-voice-mode-answered-paper');

// The mode outlives the bridge: `end` and an error do not drop it, and after `speakDone` capture
// reopens by itself (hands-free, which the mode implies).
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'end' }))`);
await sleep(200);
const inMode = () =>
  js(`Boolean(document.querySelector('.voice-dock')) && getComputedStyle(document.querySelector('.composer-box')).display === 'none'`);
if (!(await inMode())) throw new Error('an end event dropped voice-to-voice mode');
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'error', code: 7, message: 'no speech' }))`);
await sleep(200);
if (!(await inMode())) throw new Error('an error dropped voice-to-voice mode');
const startsBeforeDone = await js(`window.__voiceStarts || 0`);
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'speakStart' }))`);
await sleep(150);
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'speakDone' }))`);
await until(`(window.__voiceStarts || 0) > ${startsBeforeDone}`, 'the mode to re-arm capture after speakDone', 4000);
const modeStartsAfterDone = await js(`window.__voiceStarts || 0`);
await shot('19e-voice-mode-rearmed-paper');

// Explicit exit: the composer comes back and the dock goes.
await click('button[aria-label="Exit voice mode"]');
await until(`!document.querySelector('.voice-dock')`, 'the voice dock to close');
await until(`getComputedStyle(document.querySelector('.composer-box')).display !== 'none'`, 'the composer back');
const exitState = await js(`({
  listening: document.querySelector('button[aria-label="Stop voice input"]') !== null,
  composer: getComputedStyle(document.querySelector('.composer-box')).display,
})`);
if (exitState.listening) throw new Error('voice mode exit left capture running');
if (exitState.composer === 'none') throw new Error('voice mode exit did not restore the composer');
if (await js(`!!document.querySelector('.voice-strip--error .link-btn')`)) {
  await click('.voice-strip--error .link-btn');
}
await clearInput();
await blurInput();
const voiceModeLog = {
  columns: modeChrome.meter.length,
  loud: meterLoud,
  quiet: meterQuiet,
  startsAtMode,
  startsAfterSpeakDone: modeStartsAfterDone,
};

// r20: the failure path. Taking the page offline makes the next send fail for real, so the live
// turn renders its error with Retry — no stubbed state.
await viewport(412, 892, 'dark');
await cdp('Network.emulateNetworkConditions', {
  offline: true,
  latency: 0,
  downloadThroughput: 0,
  uploadThroughput: 0,
});
await type(' offline ping');
await click('button[aria-label="Send message"]');
await until(`!!document.querySelector('.msg-error')`, 'error state with retry', 15000);
await shot('17-error-retry-paper');
await cdp('Network.emulateNetworkConditions', {
  offline: false,
  latency: 0,
  downloadThroughput: -1,
  uploadThroughput: -1,
});

// r20: a sent turn at the 360x640 minimum, where every glyph frame has the least room.
await viewport(360, 640, 'dark');
const snap360 = await js(`(() => {
  const box = document.querySelector('.composer-box');
  const bar = document.querySelector('.composer-bar');
  const btns = bar ? [...bar.querySelectorAll('button')] : [];
  const rects = btns.map((el) => {
    const r = el.getBoundingClientRect();
    return { text: (el.textContent || '').trim(), left: r.left, right: r.right, top: r.top, w: r.width, h: r.height };
  });
  const b = box ? box.getBoundingClientRect() : null;
  return { box: b ? { left: b.left, right: b.right } : null, rects };
})()`);
if (!snap360.box || snap360.rects.length !== 3) {
  throw new Error(`360x640: expected 3 composer controls (MIC, VOICE, SEND), got ${JSON.stringify(snap360)}`);
}
for (const r of snap360.rects) {
  if (r.w < 43.5 || r.h < 43.5) throw new Error(`360x640: control < 44x44 (${JSON.stringify(r)})`);
  if (Math.abs(r.top - snap360.rects[0].top) > 2) throw new Error(`360x640: control wrapped (${JSON.stringify(snap360.rects)})`);
  if (/\bagent\b/i.test(r.text)) throw new Error(`360x640: AGENT control still exists (${JSON.stringify(r)})`);
}
if (
  Math.abs(snap360.rects[0].left - snap360.box.left) > 1.5 ||
  Math.abs(snap360.rects[snap360.rects.length - 1].right - snap360.box.right) > 1.5
) {
  throw new Error(`360x640: 3-control row does not fill box edge-to-edge (${JSON.stringify(snap360)})`);
}
await shot('18-chat-360x640-paper');

// wide viewport, the tablet's CSS size at dpr 2: the composer must be one row
await viewport(1252, 1128, 'light');
const wide = await js(`(() => {
  const box = document.querySelector('.composer-box');
  const line = document.querySelector('.composer-line');
  const input = document.querySelector('.composer-input');
  const bar = document.querySelector('.composer-bar');
  const send = document.querySelector('.send-btn');
  const mic = document.querySelector('button[aria-label="Start voice input"]');
  if (!box || !line || !input || !bar || !send || !mic) {
    return { missing: [!!box, !!line, !!input, !!bar, !!send, !!mic] };
  }
  const cb = box.getBoundingClientRect();
  const ib = input.getBoundingClientRect();
  const bb = bar.getBoundingClientRect();
  const sb = send.getBoundingClientRect();
  const mb = mic.getBoundingClientRect();
  const mid = (r) => r.top + r.height / 2;
  return {
    missing: null,
    dySend: Math.round(mid(sb) - mid(ib)),
    dyMic: Math.round(mid(mb) - mid(ib)),
    inputRight: Math.round(ib.right),
    barLeft: Math.round(bb.left),
    sendInside: sb.right <= cb.right + 0.5 && sb.bottom <= innerHeight + 0.5,
    micInside: mb.right <= cb.right + 0.5 && mb.bottom <= innerHeight + 0.5,
    boxInView: cb.bottom <= innerHeight + 0.5,
    overlaps: sb.left < ib.right - 0.5 || mb.left < ib.right - 0.5,
  };
})()`);
if (wide.missing) {
  throw new Error(`wide: the composer row is missing a part (${JSON.stringify(wide.missing)})`);
}
if (Math.abs(wide.dySend) > 8 || Math.abs(wide.dyMic) > 8) {
  throw new Error(`wide: SEND or the mic left the input's row (${wide.dySend}px, ${wide.dyMic}px)`);
}
if (!wide.sendInside || !wide.micInside || !wide.boxInView) {
  throw new Error(`wide: a composer control is clipped (${JSON.stringify(wide)})`);
}
if (wide.overlaps) {
  throw new Error(`wide: the Message field runs under the controls (${JSON.stringify(wide)})`);
}
if (wide.barLeft < wide.inputRight - 1) {
  throw new Error(`wide: the input column overlaps the control column (${JSON.stringify(wide)})`);
}
await shot('18b-wide-composer-paper');

// ---- r20 composer affordances: 8 states across all 3 target viewports + live contrast audit ----
const inspectComposer = () =>
  js(`(() => {
    const pageBg = getComputedStyle(document.body).backgroundColor;
    const dock = document.querySelector('.composer-dock');
    const box = document.querySelector('.composer-box');
    const line = document.querySelector('.composer-line');
    const input = document.querySelector('.composer-input');
    const bar = document.querySelector('.composer-bar');
    const foot = document.querySelector('.composer__foot');
    const mic = document.querySelector('button[aria-label="Start voice input"], button[aria-label="Stop voice input"]');
    const menu = document.querySelector('button[aria-label="Voice options"]');
    const send = document.querySelector('.send-btn');
    const stop = document.querySelector('.stop-btn');
    const primary = send || stop;
    const rect = (el) => {
      if (!el) return null;
      const r = el.getBoundingClientRect();
      return { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height };
    };
    const style = (el) => {
      if (!el) return null;
      const s = getComputedStyle(el);
      return {
        color: s.color,
        bg: s.backgroundColor,
        borderColor: s.borderTopColor,
        borderWidth: parseFloat(s.borderTopWidth) || 0,
        borderStyle: s.borderTopStyle,
        outlineColor: s.outlineColor,
        outlineWidth: parseFloat(s.outlineWidth) || 0,
        outlineStyle: s.outlineStyle,
        opacity: parseFloat(s.opacity),
        padTop: parseFloat(s.paddingTop) || 0,
        padBottom: parseFloat(s.paddingBottom) || 0,
        padLeft: parseFloat(s.paddingLeft) || 0,
        padRight: parseFloat(s.paddingRight) || 0,
        radius: s.borderRadius,
        shadow: s.boxShadow,
        fontWeight: s.fontWeight,
      };
    };
    const arrow = send ? send.querySelector('.send-btn__key') : null;
    const menuLabel = menu ? menu.querySelector('.voice-menu-btn__label') : null;
    const col = document.querySelector('.thread-column');
    const agentControls = [
      ...document.querySelectorAll('#agent-mode-toggle, .agent-switch, [aria-labelledby="agent-intro-title"]'),
      ...(dock
        ? [...dock.querySelectorAll('button, [role="switch"], [role="button"], input, select')].filter((el) =>
            /\bagent\b/i.test((el.textContent || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.id || '')),
          )
        : []),
    ].map((el) => ({ tag: el.tagName, id: el.id, text: (el.textContent || '').trim(), role: el.getAttribute('role') }));
    const controls = [
      ['mic', mic],
      ['menu', menu],
      [send ? 'send' : 'stop', primary],
    ].filter(([, el]) => !!el).map(([name, el]) => ({
      name,
      disabled: !!el.disabled,
      text: (el.textContent || '').trim(),
      role: el.getAttribute('role'),
      ariaExpanded: el.getAttribute('aria-expanded'),
      micState: el.getAttribute('data-mic-state'),
      rect: rect(el),
      style: style(el),
    }));
    const barStyle = bar ? getComputedStyle(bar) : null;
    return {
      theme: document.documentElement.getAttribute('data-theme'),
      innerWidth,
      innerHeight,
      pageBg,
      colRect: rect(col),
      boxRect: rect(box),
      lineRect: rect(line),
      inputRect: rect(input),
      inputStyle: style(input),
      inputValue: input ? input.value : '',
      barRect: rect(bar),
      barSep: barStyle ? { top: parseFloat(barStyle.borderTopWidth) || 0, left: parseFloat(barStyle.borderLeftWidth) || 0 } : null,
      footStyle: style(foot),
      arrowColor: arrow ? getComputedStyle(arrow).color : null,
      menuUnderline: menuLabel ? getComputedStyle(menuLabel).textDecorationLine : '',
      agentControls,
      controls,
    };
  })()`);

const assertControls44 = (snap, label) => {
  if (!snap.boxRect || !snap.inputRect) throw new Error(`${label}: composer missing`);
  if (snap.agentControls.length > 0) {
    throw new Error(`${label}: AGENT control must not exist in composer (${JSON.stringify(snap.agentControls)})`);
  }
  if (snap.controls.length !== 3) {
    throw new Error(`${label}: expected 3 composer controls (MIC, VOICE, SEND/STOP), got ${snap.controls.length}`);
  }
  for (const c of snap.controls) {
    if (c.rect.width < 43.5 || c.rect.height < 43.5) {
      throw new Error(`${label}: ${c.name} is ${c.rect.width.toFixed(1)}x${c.rect.height.toFixed(1)}px (< 44x44)`);
    }
    if (c.style.borderWidth < 1 || c.style.borderStyle === 'none') {
      throw new Error(`${label}: ${c.name} has no visible border (${JSON.stringify(c.style)})`);
    }
    if (c.style.shadow !== 'none') {
      throw new Error(`${label}: ${c.name} has shadow ${c.style.shadow}`);
    }
    if (c.rect.right > snap.boxRect.right + 1 || c.rect.left < snap.boxRect.left - 1) {
      throw new Error(`${label}: ${c.name} escaped composer-box (${JSON.stringify(c.rect)} vs ${JSON.stringify(snap.boxRect)})`);
    }
    if (c.rect.bottom > snap.innerHeight + 1) {
      throw new Error(`${label}: ${c.name} clipped below viewport (${c.rect.bottom} > ${snap.innerHeight})`);
    }
  }
  // All controls in the bar must sit on one clean row (no wrap).
  const firstTop = snap.controls[0]?.rect.top ?? 0;
  for (const c of snap.controls) {
    if (Math.abs(c.rect.top - firstTop) > 2) {
      throw new Error(`${label}: ${c.name} wrapped onto a second row (top ${c.rect.top} vs ${firstTop})`);
    }
  }
  // On phone widths (< 820px), MIC · VOICE ▴ · SEND → must fill the composer row honestly edge-to-edge.
  if (snap.innerWidth < 820) {
    const first = snap.controls[0].rect;
    const last = snap.controls[snap.controls.length - 1].rect;
    if (Math.abs(first.left - snap.boxRect.left) > 1.5 || Math.abs(last.right - snap.boxRect.right) > 1.5) {
      throw new Error(`${label}: controls do not fill the row edge-to-edge (${first.left}..${last.right} vs ${snap.boxRect.left}..${snap.boxRect.right})`);
    }
  }
  // No pairwise overlap among controls in the bar.
  for (let i = 0; i < snap.controls.length; i += 1) {
    for (let j = i + 1; j < snap.controls.length; j += 1) {
      const a = snap.controls[i].rect;
      const b = snap.controls[j].rect;
      const overlapX = Math.min(a.right, b.right) - Math.max(a.left, b.left);
      const overlapY = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
      if (overlapX > 0.5 && overlapY > 0.5) {
        throw new Error(`${label}: ${snap.controls[i].name} overlaps ${snap.controls[j].name}`);
      }
    }
  }
};

const assertZeroShift = (before, after, label) => {
  const keys = ['top', 'bottom', 'left', 'right', 'width', 'height'];
  for (const k of keys) {
    const dIn = Math.abs(after.inputRect[k] - before.inputRect[k]);
    if (dIn > 0.5) {
      throw new Error(`${label}: composer-input ${k} shifted by ${dIn.toFixed(2)}px (${before.inputRect[k]} -> ${after.inputRect[k]})`);
    }
  }
  if (Math.abs(after.boxRect.height - before.boxRect.height) > 0.5) {
    throw new Error(`${label}: composer-box height shifted (${before.boxRect.height} -> ${after.boxRect.height})`);
  }
  const sendBefore = before.controls.find((c) => c.name === 'send');
  const sendAfter = after.controls.find((c) => c.name === 'send');
  if (sendBefore && sendAfter && Math.abs(sendAfter.rect.width - sendBefore.rect.width) > 0.5) {
    throw new Error(`${label}: SEND width shifted (${sendBefore.rect.width} -> ${sendAfter.rect.width})`);
  }
};

const measuredContrasts = { paper: {}, night: {} };
const recordContrast = (theme, key, fg, bg, min) => {
  const ratio = contrastRatio(fg, bg);
  if (ratio < min) {
    throw new Error(`contrast(${theme} ${key}): ${ratio.toFixed(2)}:1 < ${min}:1 (fg=${fg}, bg=${bg})`);
  }
  measuredContrasts[theme][key] = Number(ratio.toFixed(2));
  return ratio;
};

const composerSizes = [
  [384, 896, 470],
  [411, 892, 470],
  [890, 613, 320],
];

for (const [w, h, kbH] of composerSizes) {
  const tag = `c-${w}x${h}`;
  await viewport(w, h, 'dark');
  await clearInput();
  await blurInput();
  await sleep(150);

  // 1. idle
  const idle = await inspectComposer();
  assertControls44(idle, `${tag} idle`);
  if (idle.inputStyle.borderWidth < 1 || idle.inputStyle.borderStyle !== 'solid') {
    throw new Error(`${tag} idle: field has no solid border (${JSON.stringify(idle.inputStyle)})`);
  }
  if (
    idle.inputStyle.padTop < 12 ||
    idle.inputStyle.padBottom < 12 ||
    idle.inputStyle.padLeft < 12 ||
    idle.inputStyle.padRight < 12
  ) {
    throw new Error(`${tag} idle: field padding < 12px (${JSON.stringify(idle.inputStyle)})`);
  }
  if (idle.inputRect.height < 44) {
    throw new Error(`${tag} idle: field height ${idle.inputRect.height} < 44px`);
  }
  if (w >= 820) {
    if (Math.abs(idle.boxRect.left - idle.colRect.left) > 1 || Math.abs(idle.boxRect.right - idle.colRect.right) > 1) {
      throw new Error(`${tag} idle: wide composer does not match 720px thread column`);
    }
    if (idle.barSep.left < 1) throw new Error(`${tag} idle: wide vertical hairline separator missing`);
  } else if (idle.barSep.top < 1) {
    throw new Error(`${tag} idle: narrow horizontal hairline separator missing`);
  }
  const idleMic = idle.controls.find((c) => c.name === 'mic');
  const idleMenu = idle.controls.find((c) => c.name === 'menu');
  const idleSend = idle.controls.find((c) => c.name === 'send');
  if (!idleMic || idleMic.text.toLowerCase() !== 'mic' || idleMic.micState !== 'idle') {
    throw new Error(`${tag} idle: mic should read MIC (${JSON.stringify(idleMic)})`);
  }
  if (!idleMenu || !idleMenu.text.toLowerCase().includes('voice') || !idleMenu.text.includes('▴') || idleMenu.ariaExpanded !== 'false') {
    throw new Error(`${tag} idle: voice menu should read VOICE ▴ (${JSON.stringify(idleMenu)})`);
  }
  recordContrast('paper', 'field-border-rest', idle.inputStyle.borderColor, idle.pageBg, 3);
  recordContrast('paper', 'control-border-rest', idleMic.style.borderColor, idle.pageBg, 3);
  recordContrast('paper', 'control-text-rest', idleMic.style.color, idle.pageBg, 4.5);
  recordContrast('paper', 'voice-menu-closed-border', idleMenu.style.borderColor, idle.pageBg, 3);
  recordContrast('paper', 'voice-menu-closed-text', idleMenu.style.color, idle.pageBg, 4.5);
  recordContrast('paper', 'disabled-send-border', idleSend.style.borderColor, idle.pageBg, 3);
  recordContrast('paper', 'disabled-send-text', idleSend.style.color, idle.pageBg, 4.5);
  recordContrast('paper', 'microcopy-text', idle.footStyle.color, idle.pageBg, 4.5);
  await shot(`${tag}-01-idle-paper`);

  // 2. focused (empty -> 2px vermilion focus ring + raised 2px ink boundary, 0px shift)
  await js(`document.querySelector('.composer-input').focus()`);
  await sleep(120);
  const focused = await inspectComposer();
  assertControls44(focused, `${tag} focused`);
  assertZeroShift(idle, focused, `${tag} idle->focused`);
  if (focused.inputStyle.outlineStyle !== 'solid' || focused.inputStyle.outlineWidth < 2) {
    throw new Error(`${tag} focused: 2px focus ring missing (${JSON.stringify(focused.inputStyle)})`);
  }
  if (focused.inputStyle.borderWidth < 2) {
    throw new Error(`${tag} focused: raised 2px boundary missing (${JSON.stringify(focused.inputStyle)})`);
  }
  if (focused.inputStyle.padTop < 12 || focused.inputStyle.padLeft < 12) {
    throw new Error(`${tag} focused: inner padding dropped below 12px`);
  }
  recordContrast('paper', 'focus-ring-on-paper', focused.inputStyle.outlineColor, focused.pageBg, 3);
  recordContrast('paper', 'focus-ring-on-field', focused.inputStyle.outlineColor, focused.inputStyle.bg, 3);
  recordContrast('paper', 'field-border-focus', focused.inputStyle.borderColor, focused.pageBg, 3);
  recordContrast('paper', 'typed-text-focus', focused.inputStyle.color, focused.inputStyle.bg, 4.5);
  await shot(`${tag}-02-focused-paper`);

  // 3. typing: first character must land with 0px layout shift, SEND becomes filled ink block
  await cdp('Input.insertText', { text: 'C' });
  await sleep(100);
  const firstChar = await inspectComposer();
  assertZeroShift(focused, firstChar, `${tag} focused->first-char`);
  const readySend = firstChar.controls.find((c) => c.name === 'send');
  if (!readySend || readySend.disabled) {
    throw new Error(`${tag} typing: SEND did not enable after first char`);
  }
  recordContrast('paper', 'send-ready-fill', readySend.style.bg, firstChar.pageBg, 3);
  recordContrast('paper', 'send-ready-text', readySend.style.color, readySend.style.bg, 4.5);
  recordContrast('paper', 'send-ready-arrow', firstChar.arrowColor, readySend.style.bg, 4.5);
  await cdp('Input.insertText', { text: 'heck disk usage on /data' });
  await sleep(100);
  const typing = await inspectComposer();
  assertControls44(typing, `${tag} typing`);
  await shot(`${tag}-03-typing-paper`);

  // 4. voice menu open: VOICE ▾ with 2px ink border, fill, underline, and panel expanded
  await click('button[aria-label="Voice options"]');
  await until(`!!document.querySelector('.voice-panel')`, `${tag} voice menu open`);
  await sleep(120);
  const voiceOpen = await inspectComposer();
  assertControls44(voiceOpen, `${tag} voice-open`);
  const vMenu = voiceOpen.controls.find((c) => c.name === 'menu');
  if (
    !vMenu ||
    vMenu.ariaExpanded !== 'true' ||
    !vMenu.text.toLowerCase().includes('voice') ||
    !vMenu.text.includes('▾') ||
    vMenu.style.borderWidth < 2 ||
    vMenu.style.bg === 'rgba(0, 0, 0, 0)' ||
    !voiceOpen.menuUnderline.includes('underline')
  ) {
    throw new Error(`${tag} voice-open: VOICE ▾ state wrong (${JSON.stringify({ vMenu, u: voiceOpen.menuUnderline })})`);
  }
  recordContrast('paper', 'voice-menu-open-text', vMenu.style.color, vMenu.style.bg, 4.5);
  recordContrast('paper', 'voice-menu-open-border', vMenu.style.borderColor, voiceOpen.pageBg, 3);
  await shot(`${tag}-04-voice-open-paper`);
  await click('button[aria-label="Voice options"]');
  await sleep(120);

  // 5. listening: MIC ■ with changed border & fill (greyscale distinct)
  await clearInput();
  await click('button[aria-label="Start voice input"]');
  await until(`!!document.querySelector('.voice-strip')`, `${tag} listening strip`);
  await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'partial', text: 'check disk usage on data' }))`);
  await until(`document.querySelector('.composer-input').value.includes('check disk')`, `${tag} partial transcript`);
  await sleep(120);
  const listening = await inspectComposer();
  assertControls44(listening, `${tag} listening`);
  const liveMic = listening.controls.find((c) => c.name === 'mic');
  if (!liveMic || liveMic.micState !== 'listening' || !liveMic.text.includes('■') || liveMic.style.borderWidth < 2 || liveMic.style.bg === 'rgba(0, 0, 0, 0)') {
    throw new Error(`${tag} listening: mic state wrong (${JSON.stringify(liveMic)})`);
  }
  recordContrast('paper', 'mic-listening-text', liveMic.style.color, liveMic.style.bg, 4.5);
  recordContrast('paper', 'mic-listening-border', liveMic.style.borderColor, listening.pageBg, 3);
  await shot(`${tag}-05-listening-paper`);
  await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'end' }))`);
  await sleep(120);
  await clearInput();

  // 6. streaming: STOP ■ bordered 2px block + MIC disabled ghost >=3:1 (keeps real MIC label)
  await type('long-stream');
  await click('button[aria-label="Send message"]');
  await until(`!!document.querySelector('.stop-btn') && !!document.querySelector('.meta-live')`, `${tag} streaming`);
  await sleep(450);
  const streaming = await inspectComposer();
  assertControls44(streaming, `${tag} streaming`);
  const streamMic = streaming.controls.find((c) => c.name === 'mic');
  const stopBtn = streaming.controls.find((c) => c.name === 'stop');
  if (!streamMic || streamMic.micState !== 'streaming' || streamMic.text.toLowerCase() !== 'mic' || !streamMic.disabled || streamMic.style.opacity !== 1) {
    throw new Error(`${tag} streaming: mic state wrong (${JSON.stringify(streamMic)})`);
  }
  if (!stopBtn || !stopBtn.text.includes('■') || stopBtn.style.borderWidth < 2) {
    throw new Error(`${tag} streaming: stop button state wrong (${JSON.stringify(stopBtn)})`);
  }
  recordContrast('paper', 'stop-text', stopBtn.style.color, stopBtn.style.bg, 4.5);
  recordContrast('paper', 'stop-border', stopBtn.style.borderColor, streaming.pageBg, 3);
  recordContrast('paper', 'mic-streaming-border', streamMic.style.borderColor, streaming.pageBg, 3);
  recordContrast('paper', 'mic-streaming-text', streamMic.style.color, streaming.pageBg, 4.5);
  await shot(`${tag}-06-streaming-paper`);
  await click('button[aria-label="Stop generation"]');
  await until(`!!document.querySelector('button[aria-label="Send message"]')`, `${tag} stopped`, 8000);
  await sleep(150);

  // 7. disabled send: whitespace-only keeps SEND disabled as hairline ghost (>=3:1 border, >=4.5:1 text)
  await clearInput();
  await type('   ');
  await sleep(120);
  const dis = await inspectComposer();
  assertControls44(dis, `${tag} disabled-send`);
  const disSend = dis.controls.find((c) => c.name === 'send');
  if (!disSend || !disSend.disabled || disSend.style.opacity !== 1 || disSend.style.bg !== 'rgba(0, 0, 0, 0)') {
    throw new Error(`${tag} disabled-send: SEND should be transparent hairline ghost with opacity 1 (${JSON.stringify(disSend)})`);
  }
  recordContrast('paper', 'disabled-send-border', disSend.style.borderColor, dis.pageBg, 3);
  recordContrast('paper', 'disabled-send-text', disSend.style.color, dis.pageBg, 4.5);
  await shot(`${tag}-07-disabled-send-paper`);

  // 8. keyboard open: short viewport with focused composer completely on screen
  await clearInput();
  await viewport(w, kbH, 'dark');
  await js(`document.querySelector('.composer-input').focus()`);
  await sleep(150);
  const kb = await inspectComposer();
  assertControls44(kb, `${tag} keyboard-open`);
  if (kb.boxRect.top < 0 || kb.boxRect.bottom > kb.innerHeight + 0.5) {
    throw new Error(`${tag} keyboard-open: composer off screen (${kb.boxRect.top}/${kb.boxRect.bottom}/${kb.innerHeight})`);
  }
  if (kb.inputStyle.outlineStyle !== 'solid' || kb.inputStyle.outlineWidth < 2) {
    throw new Error(`${tag} keyboard-open: focus ring lost`);
  }
  await shot(`${tag}-08-keyboard-open-paper`);
}


// ---- the alternative palette, chosen in the sheet: no reload, one attribute write ----
await viewport(412, 892, 'dark');
await openMore();
await click('button[aria-label="Chat settings"]');
await until(`!!document.querySelector('[data-theme-option="night"]')`, 'theme control');
await shot('21-settings-sheet-paper-control');
await click('[data-theme-option="night"]');
await sleep(250);
const nightTheme = await js(`document.documentElement.getAttribute('data-theme')`);
const nightBg = await js(`getComputedStyle(document.body).backgroundColor`);
if (nightTheme !== 'night') throw new Error(`theme: choosing night rendered "${nightTheme}"`);
if (nightBg !== 'rgb(12, 12, 13)') throw new Error(`theme: the night page is ${nightBg}`);
if ((await js(`window.__themeSentinel`)) !== 'alive') throw new Error('theme: the switch reloaded the page');
await shot('21b-settings-sheet-night');
await click('button[aria-label="Close settings"]');
await sleep(250);
await shot('21c-chat-night');
const nightTurnAudit = await auditTurnSurfaces('night');
await shot('turns-night-411x892');
console.log(`TURN_SURFACES ${JSON.stringify({ paper: paperTurnAudit, night: nightTurnAudit })}`);

// Night-mode live contrast audit on the composer.
await clearInput();
await blurInput();
await sleep(120);
const nightIdle = await inspectComposer();
assertControls44(nightIdle, 'night idle');
const nMic = nightIdle.controls.find((c) => c.name === 'mic');
const nMenu = nightIdle.controls.find((c) => c.name === 'menu');
const nDisSend = nightIdle.controls.find((c) => c.name === 'send');
recordContrast('night', 'field-border-rest', nightIdle.inputStyle.borderColor, nightIdle.pageBg, 3);
recordContrast('night', 'control-border-rest', nMic.style.borderColor, nightIdle.pageBg, 3);
recordContrast('night', 'control-text-rest', nMic.style.color, nightIdle.pageBg, 4.5);
recordContrast('night', 'voice-menu-closed-border', nMenu.style.borderColor, nightIdle.pageBg, 3);
recordContrast('night', 'voice-menu-closed-text', nMenu.style.color, nightIdle.pageBg, 4.5);
recordContrast('night', 'disabled-send-border', nDisSend.style.borderColor, nightIdle.pageBg, 3);
recordContrast('night', 'disabled-send-text', nDisSend.style.color, nightIdle.pageBg, 4.5);
recordContrast('night', 'microcopy-text', nightIdle.footStyle.color, nightIdle.pageBg, 4.5);

await js(`document.querySelector('.composer-input').focus()`);
await sleep(100);
const nightFocus = await inspectComposer();
recordContrast('night', 'focus-ring-on-paper', nightFocus.inputStyle.outlineColor, nightFocus.pageBg, 3);
recordContrast('night', 'focus-ring-on-field', nightFocus.inputStyle.outlineColor, nightFocus.inputStyle.bg, 3);
recordContrast('night', 'field-border-focus', nightFocus.inputStyle.borderColor, nightFocus.pageBg, 3);
recordContrast('night', 'typed-text-focus', nightFocus.inputStyle.color, nightFocus.inputStyle.bg, 4.5);

await cdp('Input.insertText', { text: 'Night contrast check' });
await sleep(100);
const nightTyping = await inspectComposer();
const nReadySend = nightTyping.controls.find((c) => c.name === 'send');
recordContrast('night', 'send-ready-fill', nReadySend.style.bg, nightTyping.pageBg, 3);
recordContrast('night', 'send-ready-text', nReadySend.style.color, nReadySend.style.bg, 4.5);
recordContrast('night', 'send-ready-arrow', nightTyping.arrowColor, nReadySend.style.bg, 4.5);

await click('button[aria-label="Voice options"]');
await until(`!!document.querySelector('.voice-panel')`, 'night voice menu');
await sleep(100);
const nightMenu = await inspectComposer();
const nOpenMenu = nightMenu.controls.find((c) => c.name === 'menu');
recordContrast('night', 'voice-menu-open-text', nOpenMenu.style.color, nOpenMenu.style.bg, 4.5);
recordContrast('night', 'voice-menu-open-border', nOpenMenu.style.borderColor, nightMenu.pageBg, 3);
await click('button[aria-label="Voice options"]');
await sleep(100);

await click('button[aria-label="Start voice input"]');
await until(`!!document.querySelector('.voice-strip')`, 'night listening');
await sleep(100);
const nightLive = await inspectComposer();
assertControls44(nightLive, 'night live');
const nLiveMic = nightLive.controls.find((c) => c.name === 'mic');
recordContrast('night', 'mic-listening-text', nLiveMic.style.color, nLiveMic.style.bg, 4.5);
recordContrast('night', 'mic-listening-border', nLiveMic.style.borderColor, nightLive.pageBg, 3);
await shot('21d-composer-night-active');
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'end' }))`);

// ---- live end-to-end check: final-only speech + guarded setWorking(true/false) ----
await viewport(411, 892, 'dark');
await clearInput();
await click('button[aria-label="Voice options"]');
await until(`!!document.querySelector('.voice-panel')`, 'voice panel for final-only check');
const sendOnFinalChecked = await js(`document.querySelector('.voice-option')?.getAttribute('aria-checked')`);
if (sendOnFinalChecked !== 'true') {
  await click('.voice-option');
  await sleep(120);
}
await click('button[aria-label="Voice options"]');
await sleep(120);
await js(`window.__workingLog = []; window.__spokenLog = []; window.__spoken = []; true`);
await click('button[aria-label="Start voice input"]');
await until(`!!document.querySelector('.voice-strip')`, 'listening for voice-final-only');
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'final', text: 'voice-final-only' }))`);
await until(`!!document.querySelector('.tool-card[data-tool-status="pending"]')`, 'voice-final-only tool approval', 12000);
const midStreamState = await js(`({ working: window.__workingLog || [], spoken: window.__spokenLog || [] })`);
if (!midStreamState.working.includes(true)) {
  throw new Error(`setWorking(true) was not called during stream (${JSON.stringify(midStreamState)})`);
}
if (midStreamState.spoken.length !== 0) {
  throw new Error(`speech fired mid-stream during reasoning/tool step (${JSON.stringify(midStreamState)})`);
}
await click('.tool-card[data-tool-status="pending"] .btn--primary');
await until(`!document.querySelector('.tool-card[data-tool-status="pending"]') && !!document.querySelector('button[aria-label="Send message"]')`, 'voice-final-only settled', 12000);
await sleep(200);
const finalSpeechState = await js(`({ working: window.__workingLog || [], spoken: window.__spokenLog || [] })`);
if (
  finalSpeechState.working.length < 2 ||
  finalSpeechState.working[0] !== true ||
  finalSpeechState.working[finalSpeechState.working.length - 1] !== false
) {
  throw new Error(`setWorking did not bracket stream true->false (${JSON.stringify(finalSpeechState.working)})`);
}
if (finalSpeechState.spoken.length === 0) {
  throw new Error('final-only speech spoke nothing after turn settled');
}
if (finalSpeechState.spoken.some((entry) => entry.maskActive)) {
  throw new Error(`speech fired while the reasoning/tool mask was up (${JSON.stringify(finalSpeechState.spoken)})`);
}
const spokenJoined = finalSpeechState.spoken.map((e) => e.text).join(' ');
if (spokenJoined !== 'The system is healthy. See status docs or run uptime.') {
  throw new Error(`final-only speech mismatch: "${spokenJoined}"`);
}
console.log(`FINAL_SPEECH working=${JSON.stringify(finalSpeechState.working)} spoken=${JSON.stringify(spokenJoined)}`);

// ---- r20 streaming speech: the first chunk lands while the answer is still arriving ----
// The answer is four sentences (12, 10, 9, 7 words): the first chunk must go at the end of the
// first, while the turn is still streaming, and the rest must follow as their sentences complete.
const STREAM_ANSWER =
  'Checking the disk is the first step and it takes two commands. ' +
  'Run df -h to see every mount and its free space. ' +
  'Then du -sh sorts the biggest folders for you. ' +
  'Delete carefully and empty the trash afterwards.';
await viewport(411, 892, 'dark');
await click('button[aria-label="Toggle conversations sidebar"]');
await sleep(300);
await click('.sidebar__new-btn');
await until(`!!document.querySelector('.welcome-card')`, 'fresh chat for streaming speech');
// send-on-final must still be on from the block above; make sure rather than assume.
await click('button[aria-label="Voice options"]');
await until(`!!document.querySelector('.voice-panel')`, 'voice panel for streaming speech');
const streamSendOnFinal = await js(`document.querySelector('.voice-option')?.getAttribute('aria-checked')`);
if (streamSendOnFinal !== 'true') {
  await click('.voice-option');
  await sleep(150);
}
await click('button[aria-label="Voice options"]');
await sleep(150);
await js(`window.__spokenLog = []; window.__spoken = []; window.__workingLog = []; true`);
await click('button[aria-label="Start voice input"]');
await until(`!!document.querySelector('.voice-strip')`, 'listening for streaming speech');
await js(`window.__omdroidVoiceEmit(JSON.stringify({ type: 'final', text: 'speech-stream' }))`);
await until(`(window.__spokenLog || []).length > 0`, 'the first spoken chunk', 20000);
await until(`!!document.querySelector('button[aria-label="Send message"]')`, 'streaming speech turn settled', 25000);
await sleep(400);
const streamSpeech = await js(`(() => {
  const body = document.querySelector('.msg-row--assistant .md-body');
  return {
    spoken: window.__spokenLog || [],
    working: window.__workingLog || [],
    finalChars: body ? (body.textContent || '').length : 0,
  };
})()`);
const streamFirst = streamSpeech.spoken[0];
if (!streamFirst) throw new Error('streaming speech: nothing was spoken');
const streamFirstWords = streamFirst.text.split(/\s+/).length;
if (streamFirstWords < 10 || streamFirstWords > 16) {
  throw new Error(`streaming speech: first chunk ${streamFirstWords} words (${streamFirst.text})`);
}
if (!streamFirst.stopButton) {
  throw new Error(`streaming speech: the first chunk arrived after the stream had ended (${JSON.stringify(streamFirst)})`);
}
if (streamFirst.maskActive) {
  throw new Error(`streaming speech: spoke while the working mask was up (${JSON.stringify(streamFirst)})`);
}
if (!(streamFirst.answerChars > 0 && streamFirst.answerChars < streamSpeech.finalChars)) {
  throw new Error(
    `streaming speech: the first chunk landed at ${streamFirst.answerChars}/${streamSpeech.finalChars} answer chars — not before the last token`,
  );
}
const streamSpoken = streamSpeech.spoken.map((entry) => entry.text).join(' ').replace(/\s+/g, ' ').trim();
if (streamSpoken !== STREAM_ANSWER) {
  throw new Error(`streaming speech text mismatch:\n got: ${streamSpoken}\n want: ${STREAM_ANSWER}`);
}
if (streamSpeech.spoken.length < 3) {
  throw new Error(`streaming speech: only ${streamSpeech.spoken.length} chunk(s) for a four-sentence answer`);
}
await shot('22-streaming-speech-paper');
console.log(
  `STREAM_SPEECH first=${streamFirstWords} words at ${streamFirst.answerChars}/${streamSpeech.finalChars} chars · chunks=${streamSpeech.spoken.length} · ${streamSpoken}`,
);
// Leave the drawer as the next block expects to find it: closed.
if (
  await js(
    `!!document.querySelector('button[aria-label="Close sidebar"]') && !!document.querySelector('.sidebar--open')`,
  )
) {
  await click('button[aria-label="Close sidebar"]');
  await sleep(250);
}

// ---- r20 working mask: collapsed, animated ASCII, expanded THINKING >, answer replaces mask, reduced-motion hold ----
// Switch back to paper theme cleanly so working-mask frames read on gallery paper.
await openMore();
await click('button[aria-label="Chat settings"]');
await until(`!!document.querySelector('[data-theme-option="paper"]')`, 'paper theme control');
await click('[data-theme-option="paper"]');
await sleep(150);
await click('button[aria-label="Close settings"]');
await sleep(150);
// Start a fresh chat so THINKING > is guaranteed default collapsed on this chat.
await click('button[aria-label="Toggle conversations sidebar"]');
await sleep(300);
await click('.sidebar__new-btn');
await until(`!!document.querySelector('.welcome-card')`, 'fresh chat for working mask');
await viewport(411, 892, 'dark');

await type('work-mask-demo');
await click('button[aria-label="Send message"]');
await until(`!!document.querySelector('.tool-card[data-tool-status="pending"]')`, 'work-mask-demo pending tool', 12000);
await click('.tool-card[data-tool-status="pending"] .btn--primary');

// 1) Collapsed working mask during step-2 thinking (completed tool card hidden inside disclosure).
await until(
  `!!document.querySelector('.work-mask--active') && !document.querySelector('.tool-card') && document.querySelector('.work-mask__toggle')?.getAttribute('aria-expanded') === 'false'`,
  'collapsed working mask hiding completed tool',
  12000,
);
const artT0 = await js(`document.querySelector('.work-mask__art')?.textContent || ''`);
const maskCollapsed = await js(`(() => {
  const lbl = document.querySelector('.work-mask__label')?.textContent?.trim() || '';
  const elapsed = document.querySelector('.work-mask__elapsed')?.textContent?.trim() || '';
  const btn = document.querySelector('.work-mask__toggle');
  return {
    label: lbl,
    elapsed,
    expanded: btn?.getAttribute('aria-expanded'),
    toggleText: btn?.textContent?.trim() || '',
    toggleH: btn ? btn.getBoundingClientRect().height : 0,
    hiddenTools: document.querySelectorAll('.tool-card').length,
  };
})()`);
if (
  maskCollapsed.label.toLowerCase() !== 'working' ||
  !/^\d+s$/.test(maskCollapsed.elapsed) ||
  maskCollapsed.expanded !== 'false' ||
  !maskCollapsed.toggleText.toLowerCase().includes('thinking') ||
  maskCollapsed.toggleH < 43.5 ||
  maskCollapsed.hiddenTools !== 0
) {
  throw new Error(`work-mask collapsed invalid: ${JSON.stringify(maskCollapsed)}`);
}
await shot('work-mask-collapsed-paper');
const artT1 = await js(`document.querySelector('.work-mask__art')?.textContent || ''`);
if (!artT0 || !artT1 || artT0 === artT1) {
  throw new Error(`work-mask ASCII art did not animate (${JSON.stringify({ artT0, artT1 })})`);
}

// 2) Expand THINKING > disclosure: tool card and live thinking text appear inside .work-mask__body.
await click('.work-mask__toggle');
await until(
  `document.querySelector('.work-mask__toggle')?.getAttribute('aria-expanded') === 'true' && !!document.querySelector('.work-mask__body .tool-card')`,
  'expanded working mask showing hidden tool card',
  5000,
);
const expandedThinkingLen = await js(`(document.querySelector('.work-mask__thinking')?.textContent || '').trim().length`);
if (expandedThinkingLen < 5) {
  throw new Error(`work-mask expanded had no thinking text (len=${expandedThinkingLen})`);
}
await shot('work-mask-expanded-paper');

// Collapse back before the answer arrives so we verify the work stays collapsed on its own.
await click('.work-mask__toggle');
await until(
  `document.querySelector('.work-mask__toggle')?.getAttribute('aria-expanded') === 'false' && !document.querySelector('.tool-card')`,
  'collapsed working mask before answer',
  4000,
);

// 3) The moment the final answer starts, the animated WORKING panel ends, THINKING > stays
//    collapsed in place (no bare tool card in the thread), and the answer streams below it.
await until(
  `!document.querySelector('.work-mask--active') && !document.querySelector('.work-mask__art') && !!document.querySelector('.work-mask--settled') && (document.querySelector('.msg-bubble--streaming .md-body')?.textContent || '').includes('The system')`,
  'final answer replacing animated mask while THINKING > stays collapsed',
  12000,
);
const answerState = await js(`({
  activeMask: !!document.querySelector('.work-mask--active'),
  settledRow: !!document.querySelector('.work-mask--settled'),
  expanded: document.querySelector('.work-mask__toggle')?.getAttribute('aria-expanded'),
  bareTools: document.querySelectorAll('.tool-card').length,
})`);
if (answerState.activeMask || !answerState.settledRow || answerState.expanded !== 'false' || answerState.bareTools !== 0) {
  throw new Error(`work-mask answer transition invalid: ${JSON.stringify(answerState)}`);
}
await shot('work-mask-answer-paper');

// 4) After the turn settles, tools/thinking stay collapsed under THINKING > until opened explicitly.
await until(`!!document.querySelector('button[aria-label="Send message"]')`, 'work-mask-demo settled', 12000);
const settledState = await js(`({
  activeMask: !!document.querySelector('.work-mask--active'),
  settledRow: !!document.querySelector('.work-mask--settled'),
  expanded: document.querySelector('.work-mask__toggle')?.getAttribute('aria-expanded'),
  bareTools: document.querySelectorAll('.tool-card').length,
  answerText: (document.querySelector('.msg-bubble--assistant .md-body')?.textContent || '').trim(),
})`);
if (
  settledState.activeMask ||
  !settledState.settledRow ||
  settledState.expanded !== 'false' ||
  settledState.bareTools !== 0 ||
  !settledState.answerText.includes('The system check succeeded.')
) {
  throw new Error(`work-mask settled state invalid: ${JSON.stringify(settledState)}`);
}
await shot('work-mask-settled-paper');

// Opening THINKING > on the settled turn reveals the completed tool card and thinking block on demand.
await click('.work-mask__toggle');
await until(
  `document.querySelector('.work-mask__toggle')?.getAttribute('aria-expanded') === 'true' && !!document.querySelector('.work-mask__body .tool-card[data-tool-status="ok"]') && (document.querySelector('.work-mask__thinking')?.textContent || '').trim().length > 5`,
  'settled THINKING > expands tool card and thinking on demand',
  4000,
);
await click('.work-mask__toggle');
await until(`document.querySelector('.work-mask__toggle')?.getAttribute('aria-expanded') === 'false' && !document.querySelector('.tool-card')`, 'settled THINKING > re-collapses', 4000);
// Leave chat A expanded so switching to a fresh chat below proves per-chat default-collapsed state.
await click('.work-mask__toggle');
await until(`document.querySelector('.work-mask__toggle')?.getAttribute('aria-expanded') === 'true'`, 'chat A expanded before switch', 4000);

// 5) Per-chat state: a new chat starts collapsed again; under prefers-reduced-motion: reduce, art holds byte-identical.
await click('button[aria-label="Toggle conversations sidebar"]');
await sleep(300);
await click('.sidebar__new-btn');
await until(`!!document.querySelector('.welcome-card')`, 'fresh chat for reduced-motion work-mask hold');
await cdp('Emulation.setEmulatedMedia', {
  features: [
    { name: 'prefers-color-scheme', value: 'dark' },
    { name: 'prefers-reduced-motion', value: 'reduce' },
  ],
});
await sleep(120);
await type('work-mask-hold');
await click('button[aria-label="Send message"]');
await until(`!!document.querySelector('.work-mask__art')`, 'reduced-motion working mask', 8000);
const holdState = await js(`({
  expanded: document.querySelector('.work-mask__toggle')?.getAttribute('aria-expanded'),
  artA: document.querySelector('.work-mask__art')?.textContent || '',
})`);
if (holdState.expanded !== 'false') {
  throw new Error(`new chat did not default THINKING > collapsed (got ${holdState.expanded})`);
}
await sleep(600);
const holdArtB = await js(`document.querySelector('.work-mask__art')?.textContent || ''`);
if (!holdState.artA || holdState.artA !== holdArtB) {
  throw new Error(`work-mask ASCII art moved under prefers-reduced-motion (${JSON.stringify({ a: holdState.artA, b: holdArtB })})`);
}
await until(`!document.querySelector('.work-mask--active') && !!document.querySelector('button[aria-label="Send message"]')`, 'work-mask-hold settled', 12000);
await cdp('Emulation.setEmulatedMedia', {
  features: [
    { name: 'prefers-color-scheme', value: 'dark' },
    { name: 'prefers-reduced-motion', value: 'no-preference' },
  ],
});
console.log(`WORK_MASK animated=true expanded_thinking_chars=${expandedThinkingLen} reduced_motion_hold=static`);

console.log(`COMPOSER_CONTRASTS ${JSON.stringify(measuredContrasts)}`);

const offBox = requests.filter((u) => !u.startsWith(origin) && !u.startsWith('data:') && !u.startsWith('about:'));
console.log(`page requests: ${requests.length}, outside ${origin}: ${offBox.length ? offBox.join(' ') : 'none'}`);
console.log(`origin ${origin} (${servesWeb ? 'proxy web/ route' : 'front server'})`);
console.log(`composer box top/bottom/innerHeight with keyboard open: ${composer.join('/')}`);
console.log(`message-actions opacity, no hover -> hovered: ${opacityBefore} -> ${opacityAfter} (this browser matches hover:hover: ${hoverMedia})`);
console.log(`sidebar search "python": ${searchRows} row(s); cleared: ${clearedRows} row(s)`);
console.log(`voice: bridge starts ${voiceStarts}; committed transcript ${JSON.stringify(committed)}`);
console.log(
  `VOICE_MODE columns=${voiceModeLog.columns} starts=${voiceModeLog.startsAtMode}->${voiceModeLog.startsAfterSpeakDone} ` +
    `loud=${JSON.stringify(voiceModeLog.loud)} quiet=${JSON.stringify(voiceModeLog.quiet)}`,
);
for (const f of shots) console.log(f);
ws.close();
children.forEach((c) => c.kill('SIGTERM'));
await sleep(800);
rmSync(sandbox, { recursive: true, force: true, maxRetries: 5 });
process.exit(0);
